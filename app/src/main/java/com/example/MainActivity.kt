package com.example

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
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
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : ComponentActivity() {
  private var webView: WebView? = null
  private var isPageLoaded: Boolean = false
  private lateinit var aiViewModel: AiViewModel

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
  }

  override fun onPause() {
    webView?.onPause()
    super.onPause()
  }

  override fun onDestroy() {
    webView?.let {
      it.removeJavascriptInterface("VibeAiBridge")
      (it.parent as? ViewGroup)?.removeView(it)
      it.destroy()
    }
    webView = null
    super.onDestroy()
  }
}
