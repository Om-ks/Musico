package com.example.flutter_application_1

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Custom WebView that reports VISIBLE window state even when backgrounded or
 * screen-locked so Chromium continues uninterrupted audio playback.
 */
class BackgroundMediaWebView(context: Context) : WebView(context) {
    @Volatile
    var keepAliveInBackground: Boolean = true

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (keepAliveInBackground && visibility != View.VISIBLE) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }
}

/**
 * Brave-style hidden Chromium YouTube player using genuine native Android UA
 * (preventing BotGuard PO-token 0:59 cutoffs), ad-blocking, off-thread
 * AudioWorklet/WebAudio DSP (Bass, Reverb, Speed, Pitch), and progressive
 * MediaSource-free audio/MP4 stream extraction for offline downloads.
 */
class BraveWebPlayer(
    private val context: Context,
    private val onEvent: (Map<String, Any?>) -> Unit,
) {
    companion object {
        private const val TAG = "MusicoBravePlayer"
        private const val WORKLET_PATH = "/__musico_pitch_worklet.js"

        private val AD_HOST_OR_PATH_MARKERS = listOf(
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "google-analytics.com",
            "adservice.google.",
            "/pagead/",
            "/api/stats/ads",
            "/ptracking",
            "ad_break",
            "pagead2.",
            "innovid.com",
            "moatads.com",
        )

        private const val WORKLET_PROCESSOR_JS = """
class MusicoPitchProcessor extends AudioWorkletProcessor {
  static get parameterDescriptors() {
    return [{ name: 'ratio', defaultValue: 1.0, minValue: 0.25, maxValue: 4.0 }];
  }
  constructor() {
    super();
    this.len = 16384;
    this.grain = 4096;
    this.rL = new Float32Array(this.len);
    this.rR = new Float32Array(this.len);
    this.w = 0;
    this.ph = 0;
  }
  process(inputs, outputs, parameters) {
    var inp = inputs[0];
    var out = outputs[0];
    if (!inp || !inp.length || !out || !out.length) return true;
    var inL = inp[0];
    var inR = inp[1] || inp[0];
    var outL = out[0];
    var outR = out[1] || out[0];
    if (!inL) return true;
    var ratioArr = parameters.ratio;
    var ratio = (ratioArr && ratioArr.length) ? ratioArr[0] : 1.0;
    if (Math.abs(ratio - 1.0) <= 0.015) {
      outL.set(inL);
      if (outR !== outL) outR.set(inR);
      return true;
    }
    var delta = (1.0 - ratio) / this.grain;
    var twoPi = 6.283185307179586;
    for (var i = 0; i < inL.length; i++) {
      this.rL[this.w] = inL[i];
      this.rR[this.w] = inR[i];
      var p1 = this.ph;
      var p2 = p1 + 0.5;
      if (p2 >= 1.0) p2 -= 1.0;
      var o1 = p1 * this.grain;
      var o2 = p2 * this.grain;
      var f1 = Math.floor(o1);
      var frac1 = o1 - f1;
      var f2 = Math.floor(o2);
      var frac2 = o2 - f2;
      var i1a = (this.w - f1 + this.len) % this.len;
      var i1b = (i1a - 1 + this.len) % this.len;
      var i2a = (this.w - f2 + this.len) % this.len;
      var i2b = (i2a - 1 + this.len) % this.len;
      var s1L = this.rL[i1a] * (1.0 - frac1) + this.rL[i1b] * frac1;
      var s1R = this.rR[i1a] * (1.0 - frac1) + this.rR[i1b] * frac1;
      var s2L = this.rL[i2a] * (1.0 - frac2) + this.rL[i2b] * frac2;
      var s2R = this.rR[i2a] * (1.0 - frac2) + this.rR[i2b] * frac2;
      var w1 = 0.5 * (1.0 - Math.cos(twoPi * p1));
      var w2 = 0.5 * (1.0 - Math.cos(twoPi * p2));
      outL[i] = s1L * w1 + s2L * w2;
      outR[i] = s1R * w1 + s2R * w2;
      this.w = (this.w + 1) % this.len;
      this.ph += delta;
      if (this.ph >= 1.0) {
        this.ph -= Math.floor(this.ph);
      } else if (this.ph < 0.0) {
        this.ph += 1.0;
      }
    }
    return true;
  }
}
registerProcessor('musico-pitch', MusicoPitchProcessor);
        """

        private const val DOC_START_VISIBILITY_JS = """
(function() {
  try {
    Object.defineProperty(document, 'hidden', { configurable: true, get: function() { return false; } });
    Object.defineProperty(document, 'webkitHidden', { configurable: true, get: function() { return false; } });
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: function() { return 'visible'; } });
    Object.defineProperty(document, 'webkitVisibilityState', { configurable: true, get: function() { return 'visible'; } });
    var blockVis = function(e) { e.stopImmediatePropagation(); };
    window.addEventListener('visibilitychange', blockVis, true);
    document.addEventListener('visibilitychange', blockVis, true);
    window.addEventListener('pagehide', blockVis, true);
    var injectLiteCss = function() {
      if (document.getElementById('__musico_lite_css')) return;
      var style = document.createElement('style');
      style.id = '__musico_lite_css';
      style.textContent = '*,*::before,*::after{animation:none!important;transition:none!important;}video{width:1px!important;height:1px!important;}';
      (document.head || document.documentElement).appendChild(style);
    };
    if (document.head || document.documentElement) injectLiteCss();
    else document.addEventListener('DOMContentLoaded', injectLiteCss, { once: true });
  } catch (_) {}
})();
        """

        private const val DOC_START_EXTRACTOR_JS = """
(function() {
  try {
    Object.defineProperty(document, 'hidden', { configurable: true, get: function() { return false; } });
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: function() { return 'visible'; } });
    // Force YouTube mobile player to decrypt progressive MP4/AAC (itag=18) instead of SABR UMP MSE.
    Object.defineProperty(window, 'MediaSource', { configurable: true, get: function() { return undefined; } });
    Object.defineProperty(window, 'ManagedMediaSource', { configurable: true, get: function() { return undefined; } });
    if (window.WebKitMediaSource) {
      Object.defineProperty(window, 'WebKitMediaSource', { configurable: true, get: function() { return undefined; } });
    }
  } catch (_) {}
})();
        """
    }

    private data class CapturedAudioStream(
        val url: String,
        val mimeType: String,
        val contentLength: Long,
        val userAgent: String,
        val cookies: String,
        val capturedAtMs: Long,
    ) {
        fun toMap(): Map<String, Any?> = mapOf(
            "url" to url,
            "mimeType" to mimeType,
            "contentLength" to contentLength,
            "userAgent" to userAgent,
            "cookies" to cookies,
            "referer" to "https://m.youtube.com/",
            "origin" to "https://m.youtube.com",
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: BackgroundMediaWebView? = null
    private var extractorWebView: BackgroundMediaWebView? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var nativeUserAgent: String = ""
    private val capturedStreams = ConcurrentHashMap<String, CapturedAudioStream>()
    @Volatile
    private var activeSongId: String = ""
    @Volatile
    private var extractingSongId: String = ""
    private var pendingExtractCallback: ((Map<String, Any?>?) -> Unit)? = null
    private var pendingExtractTimeout: Runnable? = null
    private var targetInitialSeekMs: Long = 0L
    @Volatile
    private var desiredPlaying: Boolean = true
    private var bass: Double = 0.0
    private var reverb: Double = 0.0
    private var speed: Double = 1.0
    private var pitch: Double = 1.0
    private var pitchEnabled: Boolean = false
    private var eightD: Double = 0.0
    private var eightDSpeed: Double = 1.0
    private var eightDSpace: Double = 0.75
    private var volume: Double = 1.0
    private var disposed: Boolean = false

    val isActivelyPlaying: Boolean
        get() = !disposed && activeSongId.isNotEmpty() && desiredPlaying

    private fun acquireWakeLock() {
        runCatching {
            val wl = wakeLock ?: run {
                val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Musico:BraveWebAudio")?.apply {
                    setReferenceCounted(false)
                }.also { wakeLock = it }
            }
            if (wl != null && !wl.isHeld) {
                wl.acquire(4 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    fun keepAliveOnLifecycle() {
        if (!isActivelyPlaying) return
        mainHandler.post {
            webView?.let { v ->
                v.keepAliveInBackground = true
                v.onResume()
                v.resumeTimers()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(): BackgroundMediaWebView {
        webView?.let { return it }

        val view = BackgroundMediaWebView(context.applicationContext).apply {
            // Attach 1x1 behind Flutter UI without translucent alpha layer so Flutter touches never stall Chromium.
            layoutParams = FrameLayout.LayoutParams(1, 1)
            translationX = -10000f
            alpha = 1.0f
            visibility = View.VISIBLE
            setWillNotDraw(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadsImagesAutomatically = false
                blockNetworkImage = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            nativeUserAgent = settings.userAgentString

            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(this, true)

            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        this,
                        DOC_START_VISIBILITY_JS,
                        setOf("*"),
                    )
                }
            }

            addJavascriptInterface(JsBridge(), "MusicoBridge")

            webChromeClient = object : WebChromeClient() {}
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url
                    val rawUrl = uri?.toString() ?: ""
                    val lowerUrl = rawUrl.lowercase(Locale.US)
                    if (lowerUrl.contains(WORKLET_PATH)) {
                        return jsResponse(WORKLET_PROCESSOR_JS)
                    }
                    if (lowerUrl.contains("/get_midroll_info")) {
                        return jsonResponse("{}")
                    }
                    if (isAdOrTrackerUrl(lowerUrl)) {
                        return emptyResponse()
                    }
                    val songId = activeSongId
                    if (songId.isNotEmpty()) {
                        maybeCaptureDirectStream(songId, rawUrl, lowerUrl, uri, fromExtractor = false)
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageStarted(
                    view: WebView?,
                    url: String?,
                    favicon: android.graphics.Bitmap?
                ) {
                    super.onPageStarted(view, url, favicon)
                    view?.evaluateJavascript(DOC_START_VISIBILITY_JS, null)
                    injectControllerScript(view)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    injectControllerScript(view)
                    syncConfigToJs(view)
                }
            }
        }

        runCatching {
            val activity = context as? android.app.Activity
            val root = activity?.window?.decorView as? ViewGroup
            root?.addView(view, 0)
        }

        webView = view
        return view
    }

    private fun isAdOrTrackerUrl(lowerUrl: String): Boolean {
        if (lowerUrl.isEmpty()) return false
        for (marker in AD_HOST_OR_PATH_MARKERS) {
            if (lowerUrl.contains(marker)) return true
        }
        if (lowerUrl.contains("googlevideo.com/videoplayback") &&
            (lowerUrl.contains("&oad=") || lowerUrl.contains("&ctier=l"))) {
            return true
        }
        return false
    }

    private fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    private fun jsonResponse(body: String): WebResourceResponse =
        WebResourceResponse("application/json", "utf-8", ByteArrayInputStream(body.toByteArray()))

    private fun jsResponse(body: String): WebResourceResponse =
        WebResourceResponse("application/javascript", "utf-8", ByteArrayInputStream(body.toByteArray()))

    private fun stripRangeParams(rawUrl: String): String {
        val qIdx = rawUrl.indexOf('?')
        if (qIdx < 0) return rawUrl
        val base = rawUrl.substring(0, qIdx)
        val query = rawUrl.substring(qIdx + 1)
        val kept = query.split('&').filter { part ->
            val eq = part.indexOf('=')
            val key = if (eq >= 0) part.substring(0, eq) else part
            key != "range" && key != "rn" && key != "rbuf"
        }
        return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
    }

    private fun maybeCaptureDirectStream(
        songId: String,
        rawUrl: String,
        lowerUrl: String,
        uri: Uri?,
        fromExtractor: Boolean,
    ): CapturedAudioStream? {
        if (!lowerUrl.contains("googlevideo.com/videoplayback")) return null
        // Skip SABR/UMP streaming endpoints because plain HTTP GET cannot read SABR protobuf frames.
        if (lowerUrl.contains("sabr=1") || lowerUrl.contains("ump=1") || isAdOrTrackerUrl(lowerUrl)) {
            return null
        }

        val mime = uri?.getQueryParameter("mime")?.lowercase(Locale.US) ?: ""
        val itag = uri?.getQueryParameter("itag") ?: ""
        val isAudio = mime.startsWith("audio/") ||
            lowerUrl.contains("mime=audio%2f") ||
            lowerUrl.contains("mime=audio/")
        val isProgressiveMp4 = itag == "18" || lowerUrl.contains("itag=18")
        if (!isAudio && !isProgressiveMp4) return null

        val cleanedUrl = if (isProgressiveMp4) stripRangeParams(rawUrl) else stripRangeParams(rawUrl)
        val clen = uri?.getQueryParameter("clen")?.toLongOrNull() ?: 0L
        val cookies = runCatching {
            CookieManager.getInstance().getCookie("https://m.youtube.com") ?: ""
        }.getOrDefault("")
        val ua = nativeUserAgent.ifEmpty {
            runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault("")
        }
        val resolvedMime = when {
            isProgressiveMp4 -> "video/mp4"
            mime.isNotEmpty() -> mime
            else -> "audio/mp4"
        }

        val stream = CapturedAudioStream(
            url = cleanedUrl,
            mimeType = resolvedMime,
            contentLength = clen,
            userAgent = ua,
            cookies = cookies,
            capturedAtMs = System.currentTimeMillis(),
        )

        val existing = capturedStreams[songId]
        val isAudioOnlyMp4 = isAudio && (resolvedMime.contains("mp4") || resolvedMime.contains("m4a"))
        val existingIsPreferred = existing?.let {
            it.mimeType.contains("audio/mp4") || it.mimeType.contains("video/mp4")
        } ?: false
        val expired = existing == null ||
            (System.currentTimeMillis() - existing.capturedAtMs) > 15 * 60 * 1000L
        if (expired || (!existingIsPreferred && (isAudioOnlyMp4 || isProgressiveMp4))) {
            capturedStreams[songId] = stream
        }

        if (fromExtractor && extractingSongId == songId) {
            val chosen = capturedStreams[songId] ?: stream
            completeExtraction(songId, chosen.toMap())
        }
        return stream
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureExtractorWebView(): BackgroundMediaWebView {
        extractorWebView?.let { return it }

        val view = BackgroundMediaWebView(context.applicationContext).apply {
            layoutParams = FrameLayout.LayoutParams(1, 1)
            translationX = -10000f
            alpha = 1.0f
            visibility = View.VISIBLE
            setWillNotDraw(true)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadsImagesAutomatically = false
                blockNetworkImage = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            if (nativeUserAgent.isEmpty()) {
                nativeUserAgent = settings.userAgentString
            }

            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(this, true)

            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        this,
                        DOC_START_EXTRACTOR_JS,
                        setOf("*"),
                    )
                }
            }

            addJavascriptInterface(ExtractorBridge(), "MusicoExtractor")

            webChromeClient = object : WebChromeClient() {}
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url
                    val rawUrl = uri?.toString() ?: ""
                    val lowerUrl = rawUrl.lowercase(Locale.US)
                    if (lowerUrl.contains("/get_midroll_info")) {
                        return jsonResponse("{}")
                    }
                    if (isAdOrTrackerUrl(lowerUrl)) {
                        return emptyResponse()
                    }
                    val targetId = extractingSongId
                    if (targetId.isNotEmpty()) {
                        maybeCaptureDirectStream(
                            songId = targetId,
                            rawUrl = rawUrl,
                            lowerUrl = lowerUrl,
                            uri = uri,
                            fromExtractor = true,
                        )
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageStarted(
                    view: WebView?,
                    url: String?,
                    favicon: android.graphics.Bitmap?
                ) {
                    super.onPageStarted(view, url, favicon)
                    view?.evaluateJavascript(DOC_START_EXTRACTOR_JS, null)
                    injectSilentExtractorScript(view)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    injectSilentExtractorScript(view)
                }
            }
        }

        runCatching {
            val activity = context as? android.app.Activity
            val root = activity?.window?.decorView as? ViewGroup
            root?.addView(view, 0)
        }

        extractorWebView = view
        return view
    }

    inner class ExtractorBridge {
        @JavascriptInterface
        fun onDirectUrl(songIdUrl: String?) {
            val raw = songIdUrl ?: return
            val targetId = extractingSongId
            if (disposed || targetId.isEmpty() || !raw.contains("googlevideo.com")) return
            val uri = runCatching { Uri.parse(raw) }.getOrNull()
            val delayMs = if (raw.lowercase(Locale.US).contains("pot=")) 0L else 350L
            mainHandler.postDelayed({
                if (disposed || extractingSongId != targetId) return@postDelayed
                maybeCaptureDirectStream(
                    songId = targetId,
                    rawUrl = raw,
                    lowerUrl = raw.lowercase(Locale.US),
                    uri = uri,
                    fromExtractor = true,
                )
            }, delayMs)
        }
    }

    private fun injectSilentExtractorScript(view: WebView?) {
        val script = """
            (function() {
              try {
                Object.defineProperty(window, 'MediaSource', { configurable: true, get: function() { return undefined; } });
                Object.defineProperty(window, 'ManagedMediaSource', { configurable: true, get: function() { return undefined; } });
              } catch (_) {}
              var poll = function() {
                try {
                  var dismiss = document.querySelector('ytm-mealbar-promo-renderer button, .ytp-large-play-button');
                  if (dismiss) dismiss.click();
                  var list = document.querySelectorAll('video, audio');
                  for (var i = 0; i < list.length; i++) {
                    var el = list[i];
                    el.muted = true;
                    el.volume = 0;
                    var src = el.currentSrc || el.src || '';
                    if (src && src.indexOf('https://') === 0 && src.indexOf('googlevideo.com') >= 0) {
                      window.MusicoExtractor && window.MusicoExtractor.onDirectUrl(src);
                    }
                    if (el.paused) {
                      el.play().catch(function(){});
                    }
                  }
                } catch (_) {}
              };
              poll();
              if (!window.__musicoExtractTimer) {
                window.__musicoExtractTimer = setInterval(poll, 180);
              }
            })();
        """.trimIndent()
        view?.evaluateJavascript(script, null)
    }

    private fun resolveAlrIfNeeded(result: Map<String, Any?>): Map<String, Any?> {
        var currentUrl = result["url"] as? String ?: return result
        if (!currentUrl.contains("alr=yes", ignoreCase = true)) return result
        val ua = result["userAgent"] as? String ?: ""
        val cookies = result["cookies"] as? String ?: ""
        val referer = result["referer"] as? String ?: "https://m.youtube.com/"
        val origin = result["origin"] as? String ?: "https://m.youtube.com"

        for (hop in 0 until 2) {
            val nextUrl = runCatching {
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                    if (ua.isNotEmpty()) setRequestProperty("User-Agent", ua)
                    setRequestProperty("Referer", referer)
                    setRequestProperty("Origin", origin)
                    if (cookies.isNotEmpty()) setRequestProperty("Cookie", cookies)
                    setRequestProperty("Range", "bytes=0-127")
                }
                val code = conn.responseCode
                val ctype = (conn.contentType ?: "").lowercase(Locale.US)
                val body = if (code in 200..299 && (ctype.contains("text") || conn.contentLength in 1..2048)) {
                    conn.inputStream.bufferedReader().use { it.readText() }.trim()
                } else {
                    ""
                }
                conn.disconnect()
                if (body.startsWith("https://")) body else null
            }.getOrNull() ?: break
            currentUrl = nextUrl
        }

        if (currentUrl == result["url"]) return result
        return result.toMutableMap().apply { put("url", currentUrl) }
    }

    private fun completeExtraction(songId: String, result: Map<String, Any?>?) {
        mainHandler.post {
            if (extractingSongId != songId && result != null) return@post
            pendingExtractTimeout?.let { mainHandler.removeCallbacks(it) }
            pendingExtractTimeout = null
            extractingSongId = ""
            val cb = pendingExtractCallback
            pendingExtractCallback = null
            extractorWebView?.let { v ->
                runCatching { v.stopLoading() }
                runCatching { v.loadUrl("about:blank") }
            }
            if (cb == null) return@post
            if (result == null) {
                cb.invoke(null)
                return@post
            }
            val rawUrl = result["url"] as? String ?: ""
            if (rawUrl.contains("alr=yes", ignoreCase = true)) {
                Thread {
                    val resolved = resolveAlrIfNeeded(result)
                    mainHandler.post { cb.invoke(resolved) }
                }.start()
            } else {
                cb.invoke(result)
            }
        }
    }

    fun extractAudioStream(
        videoId: String,
        forceRefresh: Boolean = false,
        callback: (Map<String, Any?>?) -> Unit,
    ) {
        mainHandler.post {
            if (disposed || videoId.isBlank()) {
                callback(null)
                return@post
            }

            if (forceRefresh) {
                capturedStreams.remove(videoId)
            }

            val cached = capturedStreams[videoId]
            if (cached != null &&
                (System.currentTimeMillis() - cached.capturedAtMs) < 30 * 60 * 1000L
            ) {
                callback(cached.toMap())
                return@post
            }

            pendingExtractTimeout?.let { mainHandler.removeCallbacks(it) }
            pendingExtractTimeout = null
            pendingExtractCallback?.invoke(null)

            extractingSongId = videoId
            pendingExtractCallback = callback

            val timeoutRunnable = Runnable {
                Log.w(TAG, "Timed out extracting audio URL for $videoId")
                completeExtraction(videoId, capturedStreams[videoId]?.toMap())
            }
            pendingExtractTimeout = timeoutRunnable
            mainHandler.postDelayed(timeoutRunnable, 18000L)

            val view = ensureExtractorWebView()
            view.keepAliveInBackground = true
            view.onResume()
            view.resumeTimers()
            view.loadUrl("https://m.youtube.com/watch?v=$videoId")
        }
    }

    fun load(
        videoId: String,
        initialPositionMs: Long,
        bass: Double,
        reverb: Double,
        speed: Double,
        pitch: Double,
        pitchEnabled: Boolean,
        eightD: Double = 0.0,
        eightDSpeed: Double = 1.0,
        eightDSpace: Double = 0.75,
        volume: Double = 1.0,
    ) {
        mainHandler.post {
            if (disposed) return@post
            activeSongId = videoId
            targetInitialSeekMs = initialPositionMs.coerceAtLeast(0L)
            desiredPlaying = true
            acquireWakeLock()
            this.bass = bass.coerceIn(0.0, 1.0)
            this.reverb = reverb.coerceIn(0.0, 1.0)
            this.speed = speed.coerceIn(0.5, 2.0)
            this.pitch = pitch.coerceIn(0.5, 2.0)
            this.pitchEnabled = pitchEnabled
            this.eightD = eightD.coerceIn(0.0, 1.0)
            this.eightDSpeed = eightDSpeed.coerceIn(0.5, 2.0)
            this.eightDSpace = eightDSpace.coerceIn(0.0, 1.0)
            this.volume = volume.coerceIn(0.0, 1.0)

            val view = ensureWebView()
            view.keepAliveInBackground = true
            view.onResume()
            view.resumeTimers()

            val watchUrl = "https://m.youtube.com/watch?v=$videoId"
            view.loadUrl(watchUrl)
        }
    }

    fun play() {
        mainHandler.post {
            desiredPlaying = true
            acquireWakeLock()
            val view = webView ?: return@post
            view.keepAliveInBackground = true
            view.onResume()
            view.resumeTimers()
            view.evaluateJavascript(
                "window.__musico && window.__musico.play();",
                null
            )
        }
    }

    fun pause() {
        mainHandler.post {
            desiredPlaying = false
            releaseWakeLock()
            webView?.evaluateJavascript(
                "window.__musico && window.__musico.pause();",
                null
            )
        }
    }

    fun stop() {
        mainHandler.post {
            desiredPlaying = false
            activeSongId = ""
            releaseWakeLock()
            webView?.let { v ->
                v.evaluateJavascript("window.__musico && window.__musico.stop();", null)
                v.loadUrl("about:blank")
            }
        }
    }

    fun seekTo(positionMs: Long) {
        mainHandler.post {
            val sec = (positionMs.coerceAtLeast(0L) / 1000.0)
            webView?.evaluateJavascript(
                "window.__musico && window.__musico.seek($sec);",
                null
            )
        }
    }

    fun setVolume(volume: Double) {
        mainHandler.post {
            this.volume = volume.coerceIn(0.0, 1.0)
            webView?.evaluateJavascript(
                "window.__musico && window.__musico.setVolume(${this.volume});",
                null
            )
        }
    }

    fun setEffects(
        bass: Double,
        reverb: Double,
        speed: Double,
        pitch: Double,
        pitchEnabled: Boolean,
        eightD: Double = 0.0,
        eightDSpeed: Double = 1.0,
        eightDSpace: Double = 0.75,
    ) {
        mainHandler.post {
            this.bass = bass.coerceIn(0.0, 1.0)
            this.reverb = reverb.coerceIn(0.0, 1.0)
            this.speed = speed.coerceIn(0.5, 2.0)
            this.pitch = pitch.coerceIn(0.5, 2.0)
            this.pitchEnabled = pitchEnabled
            this.eightD = eightD.coerceIn(0.0, 1.0)
            this.eightDSpeed = eightDSpeed.coerceIn(0.5, 2.0)
            this.eightDSpace = eightDSpace.coerceIn(0.0, 1.0)
            syncConfigToJs(webView)
        }
    }

    fun dispose() {
        mainHandler.post {
            disposed = true
            activeSongId = ""
            extractingSongId = ""
            releaseWakeLock()
            pendingExtractTimeout?.let { mainHandler.removeCallbacks(it) }
            pendingExtractTimeout = null
            pendingExtractCallback?.invoke(null)
            pendingExtractCallback = null
            capturedStreams.clear()
            webView?.let { v ->
                runCatching { (v.parent as? ViewGroup)?.removeView(v) }
                runCatching { v.stopLoading() }
                runCatching { v.destroy() }
            }
            webView = null
            extractorWebView?.let { v ->
                runCatching { (v.parent as? ViewGroup)?.removeView(v) }
                runCatching { v.stopLoading() }
                runCatching { v.destroy() }
            }
            extractorWebView = null
        }
    }

    private fun syncConfigToJs(view: WebView?) {
        if (view == null || activeSongId.isEmpty()) return
        val js = String.format(
            Locale.US,
            "window.__musico && window.__musico.configure(%s, %.4f, %.4f, %.4f, %.4f, %s, %d, %s, %.4f, %.4f, %.4f, %.4f);",
            quoteJs(activeSongId),
            bass,
            reverb,
            speed,
            pitch,
            if (pitchEnabled) "true" else "false",
            targetInitialSeekMs,
            if (desiredPlaying) "true" else "false",
            volume,
            eightD,
            eightDSpeed,
            eightDSpace
        )
        view.evaluateJavascript(js, null)
    }

    private fun quoteJs(value: String): String {
        val escaped = value.replace("\\", "\\\\").replace("'", "\\'")
        return "'$escaped'"
    }

    private fun injectControllerScript(view: WebView?) {
        if (view == null || activeSongId.isEmpty()) return
        val script = buildControllerJs(
            songId = activeSongId,
            bass = bass,
            reverb = reverb,
            speed = speed,
            pitch = pitch,
            pitchEnabled = pitchEnabled,
            initialSeekMs = targetInitialSeekMs,
            desiredPlaying = desiredPlaying,
            volume = volume,
            eightD = eightD,
            eightDSpeed = eightDSpeed,
            eightDSpace = eightDSpace,
        )
        view.evaluateJavascript(script, null)
    }

    inner class JsBridge {
        @JavascriptInterface
        fun postState(
            songId: String,
            playing: Boolean,
            loading: Boolean,
            positionMs: Long,
            durationMs: Long,
            ended: Boolean,
            error: String?
        ) {
            if (disposed || songId != activeSongId || songId.isEmpty()) return
            mainHandler.post {
                if (disposed || songId != activeSongId) return@post
                onEvent(
                    mapOf(
                        "songId" to songId,
                        "playing" to playing,
                        "loading" to loading,
                        "positionMs" to positionMs,
                        "durationMs" to durationMs,
                        "ended" to ended,
                        "error" to error,
                    )
                )
            }
        }
    }

    private fun buildControllerJs(
        songId: String,
        bass: Double,
        reverb: Double,
        speed: Double,
        pitch: Double,
        pitchEnabled: Boolean,
        initialSeekMs: Long,
        desiredPlaying: Boolean,
        volume: Double,
        eightD: Double,
        eightDSpeed: Double,
        eightDSpace: Double,
    ): String {
        val initConfig = String.format(
            Locale.US,
            "{songId:%s,bass:%.4f,reverb:%.4f,speed:%.4f,pitch:%.4f,pitchEnabled:%s,initialSeekMs:%d,desiredPlaying:%s,volume:%.4f,eightD:%.4f,eightDSpeed:%.4f,eightDSpace:%.4f}",
            quoteJs(songId),
            bass,
            reverb,
            speed,
            pitch,
            if (pitchEnabled) "true" else "false",
            initialSeekMs,
            if (desiredPlaying) "true" else "false",
            volume,
            eightD,
            eightDSpeed,
            eightDSpace,
        )
        return """
(function() {
  var cfg = $initConfig;
  if (window.__musicoInstalled) {
    window.__musico.configure(cfg.songId, cfg.bass, cfg.reverb, cfg.speed, cfg.pitch, cfg.pitchEnabled, cfg.initialSeekMs, cfg.desiredPlaying, cfg.volume, cfg.eightD, cfg.eightDSpeed, cfg.eightDSpace);
    return;
  }
  window.__musicoInstalled = true;

  // Strip ad fields from YouTube JSON payloads (Brave/uBlock style)
  function stripAds(obj) {
    try {
      if (obj && typeof obj === 'object') {
        if ('adPlacements' in obj) obj.adPlacements = [];
        if ('playerAds' in obj) obj.playerAds = [];
        if ('adSlots' in obj) obj.adSlots = [];
      }
    } catch (_) {}
    return obj;
  }
  try {
    var origParse = JSON.parse;
    JSON.parse = function(text, reviver) {
      return stripAds(origParse.call(this, text, reviver));
    };
  } catch (_) {}

  var state = {
    songId: cfg.songId,
    bass: cfg.bass,
    reverb: cfg.reverb,
    speed: cfg.speed,
    pitch: cfg.pitch,
    pitchEnabled: cfg.pitchEnabled,
    eightD: cfg.eightD || 0.0,
    eightDSpeed: cfg.eightDSpeed || 1.0,
    eightDSpace: (typeof cfg.eightDSpace === 'number') ? cfg.eightDSpace : 0.75,
    initialSeekMs: cfg.initialSeekMs,
    seekApplied: false,
    desiredPlaying: cfg.desiredPlaying,
    volume: cfg.volume,
    endedSent: false,
    lastReportAt: 0,
    lastSignature: '',
    lastAppliedKey: ''
  };

  var dsp = {
    ctx: null,
    attachedEl: null,
    source: null,
    lowShelf: null,
    headShadow: null,
    delayL: null,
    delayR: null,
    haasOutGain: null,
    panner: null,
    mainLfo: null,
    subLfo: null,
    elevLfo: null,
    panDepth: null,
    panSubDepth: null,
    itdDepthL: null,
    itdDepthR: null,
    shadowDepth: null,
    dryGain: null,
    wetGain: null,
    convolver: null,
    compressor: null,
    masterGain: null,
    pitchNode: null,
    pitchRouted: false,
    workletLoading: false,
    workletReady: false
  };

  function needsWebAudioEffects() {
    var pitchActive = state.pitchEnabled && Math.abs(state.pitch - 1.0) > 0.015;
    return state.bass > 0.001 || state.reverb > 0.001 || state.eightD > 0.001 || pitchActive;
  }

  function createWarmHallImpulse(ctx) {
    var rate = ctx.sampleRate || 44100;
    var length = Math.floor(rate * 1.15);
    var preDelaySamples = Math.floor(rate * 0.018);
    var buffer = ctx.createBuffer(2, length, rate);
    for (var ch = 0; ch < 2; ch++) {
      var data = buffer.getChannelData(ch);
      var lp = 0;
      for (var i = 0; i < length; i++) {
        if (i < preDelaySamples) {
          data[i] = 0;
          continue;
        }
        var t = (i - preDelaySamples) / (length - preDelaySamples);
        var decay = Math.pow(1.0 - t, 2.3);
        var white = Math.random() * 2.0 - 1.0;
        lp = lp * 0.55 + white * 0.45;
        data[i] = lp * decay;
      }
    }
    return buffer;
  }

  function routeGraph() {
    if (!dsp.lowShelf || !dsp.headShadow) return;
    try { dsp.lowShelf.disconnect(); } catch (_) {}
    if (dsp.pitchNode) {
      try { dsp.pitchNode.disconnect(); } catch (_) {}
    }
    var wantPitch = state.pitchEnabled && Math.abs(state.pitch - 1.0) > 0.015 && dsp.pitchNode;
    if (wantPitch) {
      dsp.lowShelf.connect(dsp.pitchNode);
      dsp.pitchNode.connect(dsp.headShadow);
      dsp.pitchRouted = true;
    } else {
      dsp.lowShelf.connect(dsp.headShadow);
      dsp.pitchRouted = false;
    }
  }

  function ensurePitchWorklet() {
    if (!dsp.ctx || dsp.workletReady || dsp.workletLoading || !dsp.ctx.audioWorklet) return;
    dsp.workletLoading = true;
    dsp.ctx.audioWorklet.addModule('https://m.youtube.com$WORKLET_PATH').then(function() {
      dsp.workletReady = true;
      dsp.workletLoading = false;
      dsp.pitchNode = new AudioWorkletNode(dsp.ctx, 'musico-pitch');
      var ratioParam = dsp.pitchNode.parameters && dsp.pitchNode.parameters.get('ratio');
      if (ratioParam) {
        ratioParam.value = state.pitchEnabled ? state.pitch : 1.0;
      }
      routeGraph();
    }).catch(function() {
      dsp.workletLoading = false;
    });
  }

  function ensureDsp(el) {
    if (!el) return;
    // Do not route audio through WebAudio unless Bass, Reverb, or Pitch is turned on.
    if (!dsp.source && !needsWebAudioEffects()) return;
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return;
      if (!dsp.ctx) {
        try {
          dsp.ctx = new AC({ latencyHint: 'playback' });
        } catch (_) {
          dsp.ctx = new AC();
        }
      }
      if (dsp.ctx.state === 'suspended') {
        dsp.ctx.resume().catch(function(){});
      }
      if (dsp.attachedEl === el && dsp.source) {
        if (state.pitchEnabled && Math.abs(state.pitch - 1.0) > 0.015) {
          ensurePitchWorklet();
        }
        return;
      }
      dsp.attachedEl = el;
      dsp.source = dsp.ctx.createMediaElementSource(el);
      dsp.lowShelf = dsp.ctx.createBiquadFilter();
      dsp.lowShelf.type = 'lowshelf';
      dsp.lowShelf.frequency.value = 130;
      dsp.lowShelf.Q.value = 0.75;

      // 16D multi-orbit binaural stage: dual-LFO Lissajous pan + ITD + head shadow + 9ms Haas reflection
      dsp.headShadow = dsp.ctx.createBiquadFilter();
      dsp.headShadow.type = 'lowpass';
      dsp.headShadow.frequency.value = 20000;
      dsp.headShadow.Q.value = 0.65;

      var splitter = dsp.ctx.createChannelSplitter(2);
      var merger = dsp.ctx.createChannelMerger(2);
      dsp.delayL = dsp.ctx.createDelay(0.05);
      dsp.delayR = dsp.ctx.createDelay(0.05);
      dsp.delayL.delayTime.value = 0.0;
      dsp.delayR.delayTime.value = 0.0;

      var haasL = dsp.ctx.createDelay(0.05);
      var haasR = dsp.ctx.createDelay(0.05);
      haasL.delayTime.value = 0.009;
      haasR.delayTime.value = 0.009;
      var haasMerge = dsp.ctx.createChannelMerger(2);
      dsp.haasOutGain = dsp.ctx.createGain();
      dsp.haasOutGain.gain.value = 0.0;

      dsp.panner = dsp.ctx.createStereoPanner ? dsp.ctx.createStereoPanner() : null;
      var postSpatial = dsp.panner || dsp.ctx.createGain();

      dsp.convolver = dsp.ctx.createConvolver();
      dsp.convolver.buffer = createWarmHallImpulse(dsp.ctx);
      dsp.reverbHp = dsp.ctx.createBiquadFilter();
      dsp.reverbHp.type = 'highpass';
      dsp.reverbHp.frequency.value = 200;
      dsp.reverbHp.Q.value = 0.7;

      dsp.dryGain = dsp.ctx.createGain();
      dsp.wetGain = dsp.ctx.createGain();
      dsp.compressor = dsp.ctx.createDynamicsCompressor();
      dsp.compressor.threshold.value = -14;
      dsp.compressor.knee.value = 12;
      dsp.compressor.ratio.value = 4;
      dsp.compressor.attack.value = 0.004;
      dsp.compressor.release.value = 0.14;
      dsp.masterGain = dsp.ctx.createGain();

      dsp.source.connect(dsp.lowShelf);
      routeGraph();
      dsp.headShadow.connect(splitter);
      splitter.connect(dsp.delayL, 0);
      splitter.connect(dsp.delayR, 1);
      dsp.delayL.connect(merger, 0, 0);
      dsp.delayR.connect(merger, 0, 1);
      dsp.delayL.connect(haasL);
      dsp.delayR.connect(haasR);
      haasR.connect(haasMerge, 0, 0);
      haasL.connect(haasMerge, 0, 1);
      haasMerge.connect(dsp.haasOutGain);
      merger.connect(postSpatial);
      dsp.haasOutGain.connect(postSpatial);
      postSpatial.connect(dsp.dryGain);
      postSpatial.connect(dsp.reverbHp);
      dsp.reverbHp.connect(dsp.convolver);
      dsp.convolver.connect(dsp.wetGain);
      dsp.dryGain.connect(dsp.compressor);
      dsp.wetGain.connect(dsp.compressor);
      dsp.compressor.connect(dsp.masterGain);
      dsp.masterGain.connect(dsp.ctx.destination);

      dsp.mainLfo = dsp.ctx.createOscillator();
      dsp.mainLfo.type = 'sine';
      dsp.mainLfo.frequency.value = 0.14;
      dsp.subLfo = dsp.ctx.createOscillator();
      dsp.subLfo.type = 'sine';
      dsp.subLfo.frequency.value = 0.07;
      dsp.elevLfo = dsp.ctx.createOscillator();
      dsp.elevLfo.type = 'sine';
      dsp.elevLfo.frequency.value = 0.052;
      dsp.panDepth = dsp.ctx.createGain();
      dsp.panDepth.gain.value = 0.0;
      dsp.panSubDepth = dsp.ctx.createGain();
      dsp.panSubDepth.gain.value = 0.0;
      dsp.itdDepthL = dsp.ctx.createGain();
      dsp.itdDepthL.gain.value = 0.0;
      dsp.itdDepthR = dsp.ctx.createGain();
      dsp.itdDepthR.gain.value = 0.0;
      dsp.shadowDepth = dsp.ctx.createGain();
      dsp.shadowDepth.gain.value = 0.0;
      dsp.mainLfo.connect(dsp.panDepth);
      dsp.subLfo.connect(dsp.panSubDepth);
      if (dsp.panner) {
        dsp.panDepth.connect(dsp.panner.pan);
        dsp.panSubDepth.connect(dsp.panner.pan);
      }
      dsp.mainLfo.connect(dsp.itdDepthL);
      dsp.mainLfo.connect(dsp.itdDepthR);
      dsp.itdDepthL.connect(dsp.delayL.delayTime);
      dsp.itdDepthR.connect(dsp.delayR.delayTime);
      dsp.elevLfo.connect(dsp.shadowDepth);
      dsp.shadowDepth.connect(dsp.headShadow.frequency);
      dsp.mainLfo.start();
      dsp.subLfo.start();
      dsp.elevLfo.start();

      state.lastAppliedKey = '';
      if (state.pitchEnabled && Math.abs(state.pitch - 1.0) > 0.015) {
        ensurePitchWorklet();
      }
      applyDspParams(el, true);
    } catch (_) {}
  }

  function applyDspParams(el, forceApply) {
    try {
      var key = [
        state.speed,
        state.pitch,
        state.pitchEnabled ? 1 : 0,
        state.bass,
        state.reverb,
        state.eightD,
        state.eightDSpeed,
        state.eightDSpace,
        state.volume,
        dsp.source ? 1 : 0,
        dsp.pitchNode ? 1 : 0
      ].join('|');
      if (!forceApply && state.lastAppliedKey === key) return;
      state.lastAppliedKey = key;

      if (el) {
        if (Math.abs((el.playbackRate || 1.0) - state.speed) > 0.001) {
          el.playbackRate = state.speed;
        }
        if (el.preservesPitch !== state.pitchEnabled) {
          el.preservesPitch = state.pitchEnabled;
          el.mozPreservesPitch = state.pitchEnabled;
          el.webkitPreservesPitch = state.pitchEnabled;
        }
        var targetVol = dsp.masterGain ? 1.0 : state.volume;
        if (Math.abs((el.volume || 1.0) - targetVol) > 0.005) {
          el.volume = targetVol;
        }
      }

      if (dsp.lowShelf) {
        var e = Math.max(0, Math.min(1, state.eightD || 0));
        var sp = e > 0.001 ? Math.max(0, Math.min(1, state.eightDSpace || 0)) : 0;
        var b = Math.min(1.0, (state.bass || 0) + sp * 0.14);
        var gainDb = b > 0.001 ? (b * 15.0) : 0.0;
        dsp.lowShelf.gain.value = gainDb;
      }
      if (dsp.ctx && dsp.mainLfo && dsp.subLfo && dsp.elevLfo) {
        var now = dsp.ctx.currentTime;
        var e = Math.max(0, Math.min(1, state.eightD || 0));
        var eSpd = Math.max(0.5, Math.min(2.0, state.eightDSpeed || 1.0));
        var sp = e > 0.001 ? Math.max(0, Math.min(1, state.eightDSpace || 0)) : 0;
        var baseHz = 0.12 * eSpd;
        dsp.mainLfo.frequency.setTargetAtTime(baseHz, now, 0.05);
        dsp.subLfo.frequency.setTargetAtTime(baseHz * 0.5, now, 0.05);
        dsp.elevLfo.frequency.setTargetAtTime(baseHz * 0.37, now, 0.05);
        if (e > 0.001) {
          dsp.panDepth.gain.setTargetAtTime(0.30 * e, now, 0.05);
          dsp.panSubDepth.gain.setTargetAtTime(0.08 * e, now, 0.05);
          dsp.delayL.delayTime.setTargetAtTime(0.00038, now, 0.04);
          dsp.delayR.delayTime.setTargetAtTime(0.00038, now, 0.04);
          dsp.itdDepthL.gain.setTargetAtTime(0.00036 * e, now, 0.04);
          dsp.itdDepthR.gain.setTargetAtTime(-0.00036 * e, now, 0.04);
          dsp.headShadow.frequency.setTargetAtTime(5200 - 1500 * e, now, 0.06);
          dsp.shadowDepth.gain.setTargetAtTime(2000 * e, now, 0.06);
          dsp.haasOutGain.gain.setTargetAtTime((0.12 + 0.22 * sp) * e, now, 0.05);
        } else {
          dsp.panDepth.gain.setTargetAtTime(0.0, now, 0.05);
          dsp.panSubDepth.gain.setTargetAtTime(0.0, now, 0.05);
          dsp.delayL.delayTime.setTargetAtTime(0.0, now, 0.04);
          dsp.delayR.delayTime.setTargetAtTime(0.0, now, 0.04);
          dsp.itdDepthL.gain.setTargetAtTime(0.0, now, 0.04);
          dsp.itdDepthR.gain.setTargetAtTime(0.0, now, 0.04);
          dsp.headShadow.frequency.setTargetAtTime(20000, now, 0.06);
          dsp.shadowDepth.gain.setTargetAtTime(0.0, now, 0.06);
          dsp.haasOutGain.gain.setTargetAtTime(0.0, now, 0.05);
        }
      }
      if (dsp.dryGain && dsp.wetGain) {
        var e2 = Math.max(0, Math.min(1, state.eightD || 0));
        var sp2 = e2 > 0.001 ? Math.max(0, Math.min(1, state.eightDSpace || 0)) : 0;
        var r = Math.max(state.reverb, sp2 * 0.42);
        dsp.dryGain.gain.value = r > 0.001 ? Math.max(0.60, 1.0 - r * 0.18) : 1.0;
        dsp.wetGain.gain.value = r > 0.001 ? (r * 0.88) : 0.0;
      }
      var wantPitch = state.pitchEnabled && Math.abs(state.pitch - 1.0) > 0.015;
      if (wantPitch) {
        ensurePitchWorklet();
      }
      if (dsp.pitchNode) {
        var ratioParam = dsp.pitchNode.parameters && dsp.pitchNode.parameters.get('ratio');
        if (ratioParam) {
          ratioParam.value = wantPitch ? state.pitch : 1.0;
        }
        if (!!wantPitch !== !!dsp.pitchRouted) {
          routeGraph();
        }
      }
      if (dsp.masterGain) {
        dsp.masterGain.gain.value = state.volume;
      }
    } catch (_) {}
  }

  function findMedia() {
    var v = document.querySelector('video');
    if (v) return v;
    return document.querySelector('audio');
  }

  function dismissPromptsAndAds(el) {
    try {
      var skipBtn = document.querySelector('.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern');
      if (skipBtn) skipBtn.click();
      var promo = document.querySelector('ytm-mealbar-promo-renderer button');
      if (promo) promo.click();
      var playerWrap = document.querySelector('.html5-video-player');
      var isAd = playerWrap && (playerWrap.classList.contains('ad-showing') || playerWrap.classList.contains('ad-interrupting'));
      if (isAd && el) {
        el.muted = true;
        if (isFinite(el.duration) && el.duration > 0 && el.duration < 120) {
          el.currentTime = el.duration;
        }
        return true;
      }
      if (el && el.muted) el.muted = false;
    } catch (_) {}
    return false;
  }

  function report(force) {
    var el = findMedia();
    var now = Date.now();
    var isAd = dismissPromptsAndAds(el);
    if (isAd) return;

    var playing = false;
    var loading = true;
    var posMs = 0;
    var durMs = 0;
    var ended = false;
    var errText = null;

    if (el) {
      if (needsWebAudioEffects()) {
        ensureDsp(el);
      }
      applyDspParams(el, false);

      var ready = el.readyState || 0;
      var rawDur = (isFinite(el.duration) && el.duration > 0) ? el.duration : 0;
      var rawPos = (isFinite(el.currentTime) && el.currentTime > 0) ? el.currentTime : 0;

      if (!state.seekApplied && state.initialSeekMs > 1500 && rawDur > 0 && ready >= 1) {
        state.seekApplied = true;
        try {
          el.currentTime = Math.min(rawDur - 0.5, state.initialSeekMs / 1000.0);
        } catch (_) {}
      }

      if (state.desiredPlaying && el.paused && !el.ended && ready >= 1) {
        el.play().catch(function(){});
      }

      posMs = Math.round(rawPos * 1000);
      durMs = Math.round(rawDur * 1000);
      var shouldBePlaying = state.desiredPlaying && !el.ended;
      playing = shouldBePlaying
          ? (!el.paused || ready < 2 || el.seeking)
          : (!el.paused && !el.ended && ready >= 2);
      loading = (ready < 2 || el.seeking) && !el.ended;
      if (el.ended && !state.endedSent && durMs > 0) {
        state.endedSent = true;
        ended = true;
      }
      if (el.error) {
        errText = 'MEDIA_ERR_' + el.error.code;
      }
    }

    var sig = playing + '|' + loading + '|' + durMs + '|' + ended + '|' + (errText || '');
    if (force || sig !== state.lastSignature || (playing && now - state.lastReportAt >= 750) || ended || errText) {
      state.lastSignature = sig;
      state.lastReportAt = now;
      try {
        window.MusicoBridge.postState(state.songId, playing, loading, posMs, durMs, ended, errText);
      } catch (_) {}
    }
  }

  window.__musico = {
    configure: function(songId, bass, reverb, speed, pitch, pitchEnabled, initialSeekMs, desiredPlaying, volume, eightD, eightDSpeed, eightDSpace) {
      var changedSong = state.songId !== songId;
      state.songId = songId;
      state.bass = bass;
      state.reverb = reverb;
      state.speed = speed;
      state.pitch = pitch;
      state.pitchEnabled = pitchEnabled;
      state.eightD = (typeof eightD === 'number') ? eightD : state.eightD;
      state.eightDSpeed = (typeof eightDSpeed === 'number') ? eightDSpeed : state.eightDSpeed;
      state.eightDSpace = (typeof eightDSpace === 'number') ? eightDSpace : state.eightDSpace;
      state.volume = volume;
      if (changedSong) {
        state.initialSeekMs = initialSeekMs;
        state.seekApplied = false;
        state.endedSent = false;
      }
      state.desiredPlaying = desiredPlaying;
      var el = findMedia();
      if (el && needsWebAudioEffects()) {
        ensureDsp(el);
      }
      applyDspParams(el, true);
    },
    play: function() {
      state.desiredPlaying = true;
      state.endedSent = false;
      var el = findMedia();
      if (el) {
        if (needsWebAudioEffects()) ensureDsp(el);
        if (dsp.ctx && dsp.ctx.state === 'suspended') dsp.ctx.resume().catch(function(){});
        el.play().catch(function(){});
      }
      report(true);
    },
    pause: function() {
      state.desiredPlaying = false;
      var el = findMedia();
      if (el) el.pause();
      report(true);
    },
    stop: function() {
      state.desiredPlaying = false;
      state.songId = '';
      var el = findMedia();
      if (el) {
        el.pause();
        try { el.removeAttribute('src'); el.load(); } catch (_) {}
      }
    },
    seek: function(seconds) {
      state.endedSent = false;
      var el = findMedia();
      if (el && isFinite(seconds)) {
        try { el.currentTime = Math.max(0, seconds); } catch (_) {}
        report(true);
      }
    },
    setVolume: function(vol) {
      state.volume = vol;
      applyDspParams(findMedia(), true);
    }
  };

  setInterval(function() { report(false); }, 450);
})();
        """.trimIndent()
    }
}
