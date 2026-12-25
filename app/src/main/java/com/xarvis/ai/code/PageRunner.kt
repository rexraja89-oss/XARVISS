package com.xarvis.ai.code

import android.annotation.SuppressLint
import android.app.Activity
import android.view.ViewGroup
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs a page XARVIS Code wrote before it's published: in a browser hidden behind the screen, it loads it, presses its
 * buttons, and says what went wrong ([PageWork.problems]). The page gets no files, no phone functions, and can't leave.
 */
object PageRunner {
    suspend fun check(activity: Activity, html: String): List<String> = run(activity, html).problems

    /** [picture]: how the page looked after its buttons were pressed (JPEG), null when it couldn't be drawn. */
    class Seen(val problems: List<String>, val picture: ByteArray?)

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun run(activity: Activity, html: String): Seen = withContext(Dispatchers.Main) {
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return@withContext Seen(emptyList(), null)
        val web = runCatching { WebView(activity) }.getOrNull() ?: return@withContext Seen(emptyList(), null)
        try {
            val loaded = CompletableDeferred<Unit>()
            web.settings.javaScriptEnabled = true
            web.settings.domStorageEnabled = true
            web.settings.allowFileAccess = false
            web.settings.allowContentAccess = false
            web.settings.mediaPlaybackRequiresUserGesture = true
            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) { loaded.complete(Unit) }
                @Deprecated("Deprecated in Java")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true
                // A page that kills the browser must not take XARVIS with it.
                override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean { loaded.complete(Unit); return true }
            }
            web.webChromeClient = object : WebChromeClient() {
                override fun onJsAlert(v: WebView?, u: String?, m: String?, r: JsResult): Boolean { r.confirm(); return true }
                override fun onJsConfirm(v: WebView?, u: String?, m: String?, r: JsResult): Boolean { r.confirm(); return true }
                override fun onJsPrompt(v: WebView?, u: String?, m: String?, d: String?, r: JsPromptResult): Boolean { r.confirm(d.orEmpty()); return true }
            }
            // Behind everything: it's drawn (so animations run) but XARVIS's own screen covers it.
            root.addView(web, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            web.loadDataWithBaseURL("https://page.invalid/", PageWork.watched(html), "text/html", "utf-8", null)
            withTimeoutOrNull(12_000) { loaded.await() }
            delay(1_800)
            ask(web, PageWork.TRY)
            delay(3_200)
            val look = ask(web, PageWork.LOOK)
            Seen(PageWork.problems(look).map { PageWork.line(html, it) }, if (look == null || ask(web, PageWork.FREEZE) != "0") null else { delay(500); picture(web) })
        } finally {
            runCatching { root.removeView(web); web.stopLoading(); web.destroy() }
        }
    }

    private fun picture(web: WebView): ByteArray? = runCatching {
        if (web.width <= 0 || web.height <= 0) return null
        val scale = minOf(1f, 540f / web.width)
        val shot = android.graphics.Bitmap.createBitmap((web.width * scale).toInt(), (web.height * scale).toInt(), android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(shot)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.scale(scale, scale)
        canvas.translate(-web.scrollX.toFloat(), -web.scrollY.toFloat())
        web.draw(canvas)
        java.io.ByteArrayOutputStream().also { shot.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it); shot.recycle() }.toByteArray()
    }.getOrNull()

    /** Runs [js] in the page; its text answer, or null when the page doesn't answer within 6 s. */
    private suspend fun ask(web: WebView, js: String): String? {
        val got = CompletableDeferred<String?>()
        web.evaluateJavascript(js) { got.complete(it) }
        val raw = withTimeoutOrNull(6_000) { got.await() } ?: return null
        // The answer comes as a JSON string literal.
        return runCatching { org.json.JSONArray("[$raw]").get(0).toString() }.getOrNull()
    }
}
