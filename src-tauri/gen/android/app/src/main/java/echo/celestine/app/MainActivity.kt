package echo.celestine.app

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.WebView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : TauriActivity() {
  private var bridge: CloneBridge? = null
  private var splashOverlay: FrameLayout? = null
  private var splashView: NativeSplashView? = null
  private var splashWebView: WebView? = null
  private var splashDismissed = false
  private var splashDismissScheduled = false
  private var splashDismissGeneration = 0

  // Wry calls this from setWebView() during super.onCreate(), before
  // Rust loads the frontend URL. Attaching the JavascriptInterface
  // here (instead of polling the view tree afterwards) guarantees
  // window.LocalClone exists when the page's scripts first run:
  // addJavascriptInterface() after a page has loaded is not visible
  // to that already-loaded page until a reload, which was the
  // "Native bridge unavailable" device bug.
  override fun onWebViewCreate(webView: WebView) {
    // Keep the WebView invisible until the native splash finishes:
    // the first thing drawn is the splash animation, never the app
    // UI with an animation appearing over it afterwards.
    if (!splashDismissed) webView.visibility = View.INVISIBLE
    splashWebView = webView
    super.onWebViewCreate(webView)
    disableZoom(webView)
    applyStatusBarInset(webView)
    ensureBridge().attach(webView)
  }

  // Pinch/double-tap zoom made the UI look broken (user feedback
  // 2026-12-27): disable WebView zoom entirely. Scrolling and taps
  // are unaffected; viewport meta + CSS touch-action agree.
  private fun disableZoom(webView: WebView) {
    webView.settings.setSupportZoom(false)
    webView.settings.builtInZoomControls = false
    webView.settings.displayZoomControls = false
  }

  private fun ensureBridge(): CloneBridge {
    var b = bridge
    if (b == null) {
      b = CloneBridge(this)
      bridge = b
    }
    return b
  }

  // Stage 20 header fix: enableEdgeToEdge() is NOT used anymore.
  // It drew the WebView under the status bar, and padding the
  // WebView itself did not move the page on the user's phone
  // (WebView ignores its own padding for page layout; screenshot
  // 2026-12-26 still showed the title under the clock). Without
  // edge-to-edge the window content starts below the status bar
  // by default. As a second layer, apply the real status-bar
  // inset as top padding on the WebView's PARENT container and
  // as a top margin on the WebView, so even if a theme/OEM
  // forces edge-to-edge the header stays clear.
  private fun applyStatusBarInset(webView: WebView) {
    ViewCompat.setOnApplyWindowInsetsListener(webView) { view, insets ->
      val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
      val parent = view.parent as? View
      if (parent != null && parent.paddingTop < top) {
        parent.setPadding(parent.paddingLeft, top,
          parent.paddingRight, parent.paddingBottom)
      }
      val lp = view.layoutParams
      if (lp is ViewGroup.MarginLayoutParams && lp.topMargin < top) {
        // Only margin-shift when the parent did not already pad
        // (avoid double offset): parent padding above handles
        // the normal case, margin is the fallback.
        if (parent == null) {
          lp.topMargin = top
          view.layoutParams = lp
        }
      }
      insets
    }
    ViewCompat.requestApplyInsets(webView)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    // No enableEdgeToEdge(): keep content below the status bar.
    super.onCreate(savedInstanceState)
    // Install the native splash synchronously, still inside
    // onCreate and therefore before the first frame is drawn.
    // Apps/icons preload in the WebView underneath it; JS calls
    // CloneBridge.startupSplashDone() when preload finishes.
    // A recreated activity (saved state) skips the splash.
    if (savedInstanceState == null) installNativeSplash()
    else splashDismissed = true
    // Fallback only: onWebViewCreate normally attached already.
    attachBridgeWhenReady(0)
  }

  private fun installNativeSplash() {
    if (splashOverlay != null) return
    val decor = window.decorView as? ViewGroup ?: return
    val overlay = FrameLayout(this)
    // Transparent splash over a translucent window: the launcher
    // stays visible behind the big logo, like the opening in the
    // user's video. No fullscreen backdrop, no loading text.
    overlay.setBackgroundColor(android.graphics.Color.TRANSPARENT)
    overlay.isClickable = true
    overlay.isFocusable = true
    val view = NativeSplashView(this)
    overlay.addView(view, FrameLayout.LayoutParams(
      FrameLayout.LayoutParams.MATCH_PARENT,
      FrameLayout.LayoutParams.MATCH_PARENT))
    decor.addView(overlay, ViewGroup.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.MATCH_PARENT))
    splashOverlay = overlay
    splashView = view
    // Safety cap only for a truly stuck bridge: preload of all
    // apps/icons normally finishes long before this, and Home
    // must not show before it does.
    overlay.postDelayed({ dismissNativeSplash(force = true) }, 120000)
  }

  /**
   * Called from JS (via CloneBridge) once startup preload ends.
   * The splash loop (jump in / hold / jump out / hold, 2.1 s) first
   * moves to the whole logo from wherever it is -- at most 800 ms,
   * never stopping separated -- then fades into Home. The 120 s
   * safety cap passes force=true and dismisses immediately without
   * waiting for the move, cancelling any scheduled dismiss.
   */
  @JvmOverloads
  fun dismissNativeSplash(force: Boolean = false) {
    if (splashDismissed) return
    if (!force && splashDismissScheduled) return
    val overlay = splashOverlay
    if (overlay == null) {
      splashDismissed = true
      splashWebView?.visibility = View.VISIBLE
      return
    }
    if (!force) {
      val wait = splashView?.beginFinish() ?: 0L
      if (wait > 0) {
        splashDismissScheduled = true
        val generation = ++splashDismissGeneration
        overlay.postDelayed({
          if (generation == splashDismissGeneration) {
            splashDismissScheduled = false
            dismissNativeSplash(force = true)
          }
        }, wait)
        return
      }
    } else {
      // Invalidate any pending scheduled dismiss.
      splashDismissGeneration++
      splashDismissScheduled = false
    }
    splashDismissed = true
    splashWebView?.visibility = View.VISIBLE
    findWebView(window.decorView)?.visibility = View.VISIBLE
    splashView?.stop()
    overlay.animate().alpha(0f).setDuration(150).withEndAction {
      (overlay.parent as? ViewGroup)?.removeView(overlay)
      if (splashOverlay === overlay) {
        splashOverlay = null
        splashView = null
      }
    }.start()
  }

  private fun attachBridgeWhenReady(attempt: Int) {
    val webView = findWebView(window.decorView)
    if (webView != null) {
      splashWebView = webView
      if (!splashDismissed && splashOverlay != null) {
        webView.visibility = View.INVISIBLE
      }
      disableZoom(webView)
      applyStatusBarInset(webView)
      ensureBridge().attach(webView)
    } else if (attempt < 20) {
      window.decorView.postDelayed({ attachBridgeWhenReady(attempt + 1) }, 250)
    }
  }

  private fun findWebView(view: View): WebView? {
    if (view is WebView) return view
    if (view is ViewGroup) {
      for (i in 0 until view.childCount) {
        val found = findWebView(view.getChildAt(i))
        if (found != null) return found
      }
    }
    return null
  }

  @Deprecated("Deprecated in Java")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    // Activity recreation: ensure the bridge exists before
    // forwarding known picker codes, so a result delivered to a
    // recreated activity is never lost to super.
    if (requestCode in 7101..7112) {
      if (ensureBridge().onActivityResult(requestCode, resultCode, data)) return
    } else {
      val b = bridge
      if (b != null && b.onActivityResult(requestCode, resultCode, data)) return
    }
    super.onActivityResult(requestCode, resultCode, data)
  }
}
