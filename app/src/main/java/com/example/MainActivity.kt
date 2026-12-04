package com.example

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.appopen.AppOpenAd
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : ComponentActivity() {
  private var webView: WebView? = null
  private var isPageLoaded: Boolean = false
  private lateinit var aiViewModel: AiViewModel
  @Volatile
  private var rewardedAd: RewardedAd? = null
  private var isAdLoading: Boolean = false
  private val adRetryHandler = Handler(Looper.getMainLooper())
  private val adRetryRunnable = Runnable {
    if (!isFinishing && !isDestroyed) {
      loadRewardedAd()
    }
  }
  private val adCheckSeq = AtomicInteger(0)
  @Volatile
  private var appOpenAd: AppOpenAd? = null
  private var isAppOpenLoading: Boolean = false
  private var appOpenLoadFinished: Boolean = false
  private var startupLoadingEnded: Boolean = false
  private var appOpenHandledThisLaunch: Boolean = false
  private var startupAdCheckCompleted: Boolean = false
  private var startupAdBlocked: Boolean = false
  private var startupAppOpenEligible: Boolean = false
  private val appOpenTimeoutHandler = Handler(Looper.getMainLooper())
  private val appOpenTimeoutRunnable = Runnable {
    finishStartupLoading(allowShowAd = false)
  }

  companion object {
    private const val APP_OPEN_AD_UNIT_ID = "ca-app-pub-3940256099942544/9257395921" // Replace with my real App Open ad unit ID from AdMob
  }

  private val rewardedAdUnitId: String
    get() = if (BuildConfig.DEBUG) {
      "ca-app-pub-3940256099942544/5224354917"
    } else {
      "ca-app-pub-3279111850417768/8159002981"
    }

  inner class VibeAiBridge {
    @JavascriptInterface
    fun isAvailable(): Boolean = true

    @JavascriptInterface
    fun askGemini(prompt: String) {
      val trimmed = prompt.trim()
      if (trimmed.isEmpty()) return
      runOnUiThread {
        aiViewModel.generateStream(trimmed)
      }
    }

    @JavascriptInterface
    fun resetAi() {
      runOnUiThread {
        aiViewModel.resetState()
      }
    }
  }

  inner class AndroidAdsBridge {
    @JavascriptInterface
    fun isAdReady(): Boolean = rewardedAd != null

    @JavascriptInterface
    fun showRewardedAd() {
      runOnUiThread {
        displayRewardedAd()
      }
    }

    @JavascriptInterface
    fun checkAdService() {
      runOnUiThread {
        runAdBlockerCheck()
      }
    }
  }

  private fun isDeviceOffline(): Boolean {
    return try {
      val cm = getSystemService(ConnectivityManager::class.java) ?: return true
      val network = cm.activeNetwork ?: return true
      val caps = cm.getNetworkCapabilities(network) ?: return true
      !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (_: Throwable) {
      false
    }
  }

  private fun probeHttpHead(urlString: String, timeoutMs: Int): Boolean {
    var conn: HttpURLConnection? = null
    return try {
      val url = URL(urlString)
      conn = (url.openConnection() as HttpURLConnection).apply {
        requestMethod = "HEAD"
        connectTimeout = timeoutMs
        readTimeout = timeoutMs
        instanceFollowRedirects = true
        useCaches = false
      }
      val code = conn.responseCode
      code in 200..399
    } catch (_: Throwable) {
      false
    } finally {
      try {
        conn?.disconnect()
      } catch (_: Throwable) {
      }
    }
  }

  private fun runAdBlockerCheck(isStartupCheck: Boolean = false) {
    if (isFinishing || isDestroyed || !isPageLoaded) return
    val seq = adCheckSeq.incrementAndGet()
    lifecycleScope.launch {
      val isBlocked = try {
        withContext(Dispatchers.IO) {
          if (isDeviceOffline()) {
            false
          } else {
            val adReachable = probeHttpHead(
              "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
              5000
            )
            if (adReachable) {
              false
            } else if (isDeviceOffline()) {
              false
            } else {
              // Confirm general internet works so dead Wi-Fi / offline networks are never misclassified as ad-blocking
              probeHttpHead("https://clients3.google.com/generate_204", 3000)
            }
          }
        }
      } catch (_: Throwable) {
        false
      }

      if (seq == adCheckSeq.get() && !isFinishing && !isDestroyed && isPageLoaded) {
        if (isStartupCheck && !startupLoadingEnded) {
          startupAdCheckCompleted = true
          startupAdBlocked = isBlocked
          tryProceedFromStartupLoading()
        } else {
          deliverStartupResultToWeb(isBlocked)
        }
      }
    }
  }

  private fun deliverStartupResultToWeb(isBlocked: Boolean) {
    val wv = webView ?: return
    wv.post {
      wv.evaluateJavascript(
        "window.__onAdBlockerCheckResult && window.__onAdBlockerCheckResult($isBlocked);",
        null
      )
    }
  }

  private fun loadAppOpenAdForStartup() {
    try {
      if (startupLoadingEnded || appOpenHandledThisLaunch || isAppOpenLoading || appOpenAd != null || isFinishing || isDestroyed) {
        return
      }
      if (isDeviceOffline()) {
        appOpenLoadFinished = true
        tryProceedFromStartupLoading()
        return
      }
      isAppOpenLoading = true
      val request = AdRequest.Builder().build()
      AppOpenAd.load(
        this,
        APP_OPEN_AD_UNIT_ID,
        request,
        object : AppOpenAd.AppOpenAdLoadCallback() {
          override fun onAdLoaded(ad: AppOpenAd) {
            runOnUiThread {
              isAppOpenLoading = false
              appOpenLoadFinished = true
              if (startupLoadingEnded || appOpenHandledThisLaunch || isFinishing || isDestroyed) {
                return@runOnUiThread
              }
              appOpenAd = ad
              tryProceedFromStartupLoading()
            }
          }

          override fun onAdFailedToLoad(loadAdError: LoadAdError) {
            runOnUiThread {
              isAppOpenLoading = false
              appOpenLoadFinished = true
              appOpenAd = null
              tryProceedFromStartupLoading()
            }
          }
        }
      )
    } catch (_: Throwable) {
      isAppOpenLoading = false
      appOpenLoadFinished = true
      appOpenAd = null
      tryProceedFromStartupLoading()
    }
  }

  private fun tryProceedFromStartupLoading() {
    if (!isPageLoaded || !startupAdCheckCompleted || startupLoadingEnded || appOpenHandledThisLaunch) {
      return
    }
    if (startupAdBlocked || !startupAppOpenEligible || isDeviceOffline()) {
      finishStartupLoading(allowShowAd = false)
      return
    }
    if (appOpenAd != null) {
      finishStartupLoading(allowShowAd = true)
      return
    }
    if (appOpenLoadFinished) {
      finishStartupLoading(allowShowAd = false)
      return
    }
    appOpenTimeoutHandler.removeCallbacks(appOpenTimeoutRunnable)
    appOpenTimeoutHandler.postDelayed(appOpenTimeoutRunnable, 2000L)
  }

  private fun finishStartupLoading(allowShowAd: Boolean) {
    appOpenTimeoutHandler.removeCallbacks(appOpenTimeoutRunnable)
    if (startupLoadingEnded) return
    startupLoadingEnded = true
    appOpenHandledThisLaunch = true

    val ad = if (allowShowAd) appOpenAd else null
    appOpenAd = null

    if (ad == null || isFinishing || isDestroyed) {
      deliverStartupResultToWeb(startupAdBlocked)
      return
    }

    ad.fullScreenContentCallback = object : FullScreenContentCallback() {
      override fun onAdDismissedFullScreenContent() {
        deliverStartupResultToWeb(false)
      }

      override fun onAdFailedToShowFullScreenContent(adError: AdError) {
        deliverStartupResultToWeb(false)
      }
    }

    try {
      webView?.evaluateJavascript(
        "window.__onAppOpenAdShowing && window.__onAppOpenAdShowing();",
        null
      )
      ad.show(this)
    } catch (_: Throwable) {
      deliverStartupResultToWeb(false)
    }
  }

  private fun loadRewardedAd() {
    if (rewardedAd != null || isAdLoading || isFinishing || isDestroyed) return
    isAdLoading = true
    adRetryHandler.removeCallbacks(adRetryRunnable)

    val adRequest = AdRequest.Builder().build()
    RewardedAd.load(
      this,
      rewardedAdUnitId,
      adRequest,
      object : RewardedAdLoadCallback() {
        override fun onAdLoaded(ad: RewardedAd) {
          isAdLoading = false
          rewardedAd = ad
          ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdShowedFullScreenContent() {
              rewardedAd = null
            }

            override fun onAdFailedToShowFullScreenContent(adError: AdError) {
              rewardedAd = null
              notifyWebAdFailed()
              loadRewardedAd()
            }

            override fun onAdDismissedFullScreenContent() {
              rewardedAd = null
              loadRewardedAd()
            }
          }
        }

        override fun onAdFailedToLoad(loadAdError: LoadAdError) {
          isAdLoading = false
          rewardedAd = null
          adRetryHandler.removeCallbacks(adRetryRunnable)
          adRetryHandler.postDelayed(adRetryRunnable, 8000L)
        }
      }
    )
  }

  private fun displayRewardedAd() {
    val ad = rewardedAd
    if (ad == null) {
      notifyWebAdFailed()
      if (!isAdLoading) {
        loadRewardedAd()
      }
      return
    }

    ad.show(this) {
      notifyWebAdRewarded()
    }
  }

  private fun notifyWebAdRewarded() {
    val wv = webView ?: return
    wv.post {
      wv.evaluateJavascript("window.onAdRewarded && window.onAdRewarded();", null)
    }
  }

  private fun notifyWebAdFailed() {
    val wv = webView ?: return
    wv.post {
      wv.evaluateJavascript("window.onAdFailed && window.onAdFailed();", null)
    }
  }

  private fun pushAiStateToWebView(uiState: AiUiState) {
    if (!isPageLoaded) return
    val (status, payload) = when (uiState) {
      is AiUiState.Idle -> "idle" to ""
      is AiUiState.Loading -> "loading" to ""
      is AiUiState.Streaming -> "streaming" to uiState.text
      is AiUiState.Success -> "success" to uiState.text
      is AiUiState.Error -> "error" to uiState.message
    }
    val quotedPayload = JSONObject.quote(payload)
    webView?.evaluateJavascript(
      "window.__onVibeAiState && window.__onVibeAiState('$status', $quotedPayload);",
      null
    )
  }

  private fun loadGameFromAssetFallback(targetWebView: WebView) {
    try {
      val html = assets.open("vibe_tycoon.html").bufferedReader().use { it.readText() }
      targetWebView.loadDataWithBaseURL(
        "file:///android_asset/",
        html,
        "text/html",
        "UTF-8",
        null
      )
    } catch (_: Throwable) {
      // Keep primary error state if asset cannot be read
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  @Suppress("DEPRECATION")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    // STEP 1: Configure Firebase App Check with launch intent before UI, ViewModels, or Firebase calls
    configureAppCheck(this, intent)

    MobileAds.initialize(this) {
      runOnUiThread {
        loadRewardedAd()
        loadAppOpenAdForStartup()
      }
    }

    aiViewModel = ViewModelProvider(this)[AiViewModel::class.java]

    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(Color.parseColor("#54121B")),
      navigationBarStyle = SystemBarStyle.dark(Color.parseColor("#140D10"))
    )

    val rootContainer = FrameLayout(this).apply {
      setBackgroundColor(Color.parseColor("#140D10"))
      layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
    }

    ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
      val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
      view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
      windowInsets
    }

    var fallbackAttempted = false
    val wv = WebView(this).apply {
      layoutParams = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
      setBackgroundColor(Color.parseColor("#120D10"))
      isVerticalScrollBarEnabled = false
      isHorizontalScrollBarEnabled = false
      overScrollMode = View.OVER_SCROLL_NEVER

      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        mediaPlaybackRequiresUserGesture = false
        setSupportZoom(false)
        builtInZoomControls = false
        displayZoomControls = false
        useWideViewPort = false
        loadWithOverviewMode = false
        allowFileAccess = true
        allowContentAccess = true
        allowFileAccessFromFileURLs = true
        allowUniversalAccessFromFileURLs = true
        cacheMode = WebSettings.LOAD_DEFAULT
      }

      addJavascriptInterface(VibeAiBridge(), "VibeAiBridge")
      addJavascriptInterface(AndroidAdsBridge(), "AndroidAds")

      webChromeClient = WebChromeClient()
      webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(
          view: WebView?,
          request: WebResourceRequest?
        ): Boolean {
          val url = request?.url?.toString() ?: return true
          return !url.startsWith("file:///android_asset/")
        }

        override fun onPageFinished(view: WebView?, url: String?) {
          super.onPageFinished(view, url)
          isPageLoaded = true
          pushAiStateToWebView(aiViewModel.uiState.value)
          if (!startupLoadingEnded && view != null) {
            view.evaluateJavascript(
              "(function(){ return window.__vibeIsAppOpenEligible ? window.__vibeIsAppOpenEligible() : false; })()"
            ) { result ->
              startupAppOpenEligible = (result == "true")
              runAdBlockerCheck(isStartupCheck = true)
            }
          } else {
            runAdBlockerCheck(isStartupCheck = false)
          }
        }

        override fun onReceivedError(
          view: WebView?,
          request: WebResourceRequest?,
          error: android.webkit.WebResourceError?
        ) {
          super.onReceivedError(view, request, error)
          if (request?.isForMainFrame == true && !fallbackAttempted && view != null) {
            fallbackAttempted = true
            loadGameFromAssetFallback(view)
          }
        }
      }
    }

    webView = wv
    rootContainer.addView(wv)
    setContentView(rootContainer)
    ViewCompat.requestApplyInsets(rootContainer)

    wv.loadUrl("file:///android_asset/vibe_tycoon.html")

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        aiViewModel.uiState.collect { uiState ->
          pushAiStateToWebView(uiState)
        }
      }
    }

    onBackPressedDispatcher.addCallback(
      this,
      object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
          val activeWebView = webView
          if (activeWebView == null || !isPageLoaded) {
            isEnabled = false
            onBackPressedDispatcher.onBackPressed()
            return
          }
          activeWebView.evaluateJavascript(
            "(function(){ return window.__vibeBackPress ? window.__vibeBackPress() : false; })()"
          ) { result ->
            if (result != "true") {
              isEnabled = false
              onBackPressedDispatcher.onBackPressed()
            }
          }
        }
      }
    )
  }

  override fun onResume() {
    super.onResume()
    webView?.onResume()
    if (isPageLoaded && startupLoadingEnded) {
      runAdBlockerCheck(isStartupCheck = false)
    }
  }

  override fun onPause() {
    webView?.onPause()
    super.onPause()
  }

  override fun onDestroy() {
    adRetryHandler.removeCallbacks(adRetryRunnable)
    appOpenTimeoutHandler.removeCallbacks(appOpenTimeoutRunnable)
    appOpenAd = null
    webView?.let {
      it.removeJavascriptInterface("VibeAiBridge")
      it.removeJavascriptInterface("AndroidAds")
      (it.parent as? ViewGroup)?.removeView(it)
      it.destroy()
    }
    webView = null
    super.onDestroy()
  }
}
