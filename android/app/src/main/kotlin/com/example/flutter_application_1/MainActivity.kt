package com.example.flutter_application_1

import android.content.Context
import android.content.Intent
import android.content.ContentValues
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import android.media.audiofx.BassBoost
import android.media.audiofx.EnvironmentalReverb
import android.media.audiofx.Equalizer
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.CookieManager
import com.ryanheise.audioservice.AudioServiceActivity
import com.ryanheise.just_audio.MusicoOfflineAudioExporter
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import com.antonkarpenko.ffmpegkit.FFmpegKit
import com.antonkarpenko.ffmpegkit.ReturnCode
import java.io.File
import java.io.FileInputStream
import java.util.Locale

class MainActivity : AudioServiceActivity() {
    private var bassBoost: BassBoost? = null
    private var equalizer: Equalizer? = null
    private var environmentalReverb: EnvironmentalReverb? = null
    private var activeSessionId: Int = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private var webPlayerEventSink: EventChannel.EventSink? = null
    private var braveWebPlayer: BraveWebPlayer? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        EventChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            "musico/web_player_events"
        ).setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                webPlayerEventSink = events
            }
            override fun onCancel(arguments: Any?) {
                webPlayerEventSink = null
            }
        })

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            "musico/web_player"
        ).setMethodCallHandler { call, result ->
            val player = braveWebPlayer ?: BraveWebPlayer(this) { event ->
                webPlayerEventSink?.success(event)
            }.also { braveWebPlayer = it }

            when (call.method) {
                "load" -> {
                    val videoId = call.argument<String>("videoId") ?: ""
                    val initialPositionMs = (call.argument<Number>("initialPositionMs") ?: 0).toLong()
                    val bass = (call.argument<Number>("bass") ?: 0.0).toDouble()
                    val reverb = (call.argument<Number>("reverb") ?: 0.0).toDouble()
                    val speed = (call.argument<Number>("speed") ?: 1.0).toDouble()
                    val pitch = (call.argument<Number>("pitch") ?: 1.0).toDouble()
                    val pitchEnabled = call.argument<Boolean>("pitchEnabled") ?: false
                    val eightD = (call.argument<Number>("eightD") ?: 0.0).toDouble()
                    val eightDSpeed = (call.argument<Number>("eightDSpeed") ?: 1.0).toDouble()
                    val eightDSpace = (call.argument<Number>("eightDSpace") ?: 0.75).toDouble()
                    val volume = (call.argument<Number>("volume") ?: 1.0).toDouble()
                    player.load(videoId, initialPositionMs, bass, reverb, speed, pitch, pitchEnabled, eightD, eightDSpeed, eightDSpace, volume)
                    result.success(true)
                }
                "play" -> {
                    player.play()
                    result.success(true)
                }
                "pause" -> {
                    player.pause()
                    result.success(true)
                }
                "stop" -> {
                    player.stop()
                    result.success(true)
                }
                "seek" -> {
                    val posMs = (call.argument<Number>("positionMs") ?: 0).toLong()
                    player.seekTo(posMs)
                    result.success(true)
                }
                "setVolume" -> {
                    val vol = (call.argument<Number>("volume") ?: 1.0).toDouble()
                    player.setVolume(vol)
                    result.success(true)
                }
                "setEffects" -> {
                    val bass = (call.argument<Number>("bass") ?: 0.0).toDouble()
                    val reverb = (call.argument<Number>("reverb") ?: 0.0).toDouble()
                    val speed = (call.argument<Number>("speed") ?: 1.0).toDouble()
                    val pitch = (call.argument<Number>("pitch") ?: 1.0).toDouble()
                    val pitchEnabled = call.argument<Boolean>("pitchEnabled") ?: false
                    val eightD = (call.argument<Number>("eightD") ?: 0.0).toDouble()
                    val eightDSpeed = (call.argument<Number>("eightDSpeed") ?: 1.0).toDouble()
                    val eightDSpace = (call.argument<Number>("eightDSpace") ?: 0.75).toDouble()
                    player.setEffects(bass, reverb, speed, pitch, pitchEnabled, eightD, eightDSpeed, eightDSpace)
                    result.success(true)
                }
                "extractAudioStream" -> {
                    val videoId = call.argument<String>("videoId") ?: ""
                    val forceRefresh = call.argument<Boolean>("forceRefresh") ?: false
                    player.extractAudioStream(videoId, forceRefresh) { streamInfo ->
                        result.success(streamInfo)
                    }
                }
                "dispose" -> {
                    braveWebPlayer?.dispose()
                    braveWebPlayer = null
                    result.success(true)
                }
                else -> result.notImplemented()
            }
        }

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            "musico/audio_effects"
        ).setMethodCallHandler { call, result ->
            when (call.method) {
                "setAudioEffects" -> {
                    val sessionId = call.argument<Int>("sessionId") ?: 0
                    val bass = call.argument<Double>("bass") ?: 0.0
                    val reverb = call.argument<Double>("reverb") ?: 0.0
                    val eightD = call.argument<Double>("eightD") ?: 0.0
                    val eightDSpeed = call.argument<Double>("eightDSpeed") ?: 1.0
                    val eightDSpace = call.argument<Double>("eightDSpace") ?: 0.75
                    val forceRecreate = call.argument<Boolean>("forceRecreate") ?: false
                    val playing = call.argument<Boolean>("playing") ?: true
                    result.success(applyEffects(sessionId, bass, reverb, eightD, eightDSpeed, eightDSpace, forceRecreate, playing))
                }
                "releaseAudioEffects" -> {
                    releaseEffects()
                    result.success(true)
                }
                else -> result.notImplemented()
            }
        }

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            "musico/device_files"
        ).setMethodCallHandler { call, result ->
            when (call.method) {
                "saveToDownloads" -> {
                    val sourcePath = call.argument<String>("sourcePath") ?: ""
                    val displayName = call.argument<String>("displayName") ?: "musico_audio.m4a"
                    val mimeType = call.argument<String>("mimeType") ?: "audio/mp4"
                    val applyEffects = call.argument<Boolean>("applyEffects") ?: false
                    val bass = call.argument<Double>("bass") ?: 0.0
                    val reverb = call.argument<Double>("reverb") ?: 0.0
                    val speed = call.argument<Double>("speed") ?: 1.0
                    val pitch = call.argument<Double>("pitch") ?: 1.0
                    val eightD = call.argument<Double>("eightD") ?: 0.0
                    val eightDSpeed = call.argument<Double>("eightDSpeed") ?: 1.0
                    val eightDSpace = call.argument<Double>("eightDSpace") ?: 0.75
                    Thread {
                        runCatching {
                            saveToDownloads(sourcePath, displayName, mimeType, applyEffects, bass, reverb, speed, pitch, eightD, eightDSpeed, eightDSpace)
                        }.onSuccess { saved ->
                            mainHandler.post { result.success(saved) }
                        }.onFailure { error ->
                            Log.e("MusicoFiles", "saveToDownloads failed", error)
                            mainHandler.post { result.error("SAVE_FAILED", error.message, null) }
                        }
                    }.start()
                }
                "isNetworkAvailable" -> {
                    result.success(isNetworkAvailable())
                }
                "remuxToM4a" -> {
                    val sourcePath = call.argument<String>("sourcePath") ?: ""
                    Thread {
                        runCatching {
                            remuxToM4a(sourcePath)
                        }.onSuccess { remuxed ->
                            mainHandler.post { result.success(remuxed) }
                        }.onFailure { error ->
                            Log.w("MusicoFiles", "remuxToM4a failed, keeping source: ${error.message}")
                            mainHandler.post { result.success(sourcePath) }
                        }
                    }.start()
                }
                "openUrl" -> {
                    val url = call.argument<String>("url") ?: ""
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(intent)
                    }.onSuccess {
                        result.success(true)
                    }.onFailure { error ->
                        result.error("OPEN_URL_FAILED", error.message, null)
                    }
                }
                "shareText" -> {
                    val text = call.argument<String>("text") ?: ""
                    runCatching {
                        shareText(text)
                    }.onSuccess {
                        result.success(true)
                    }.onFailure { error ->
                        result.error("SHARE_FAILED", error.message, null)
                    }
                }
                else -> result.notImplemented()
            }
        }

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            "musico/cookies"
        ).setMethodCallHandler { call, result ->
            when (call.method) {
                "getCookies" -> {
                    val url = call.argument<String>("url") ?: "https://music.youtube.com"
                    val cookieManager = CookieManager.getInstance()
                    val cookies = cookieManager.getCookie(url)
                    result.success(cookies)
                }
                else -> result.notImplemented()
            }
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            val hasTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            hasTransport && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            val info = cm.activeNetworkInfo
            @Suppress("DEPRECATION")
            info != null && info.isConnected
        }
    }

    private fun applyEffects(
        sessionId: Int,
        bass: Double,
        reverb: Double,
        eightD: Double = 0.0,
        eightDSpeed: Double = 1.0,
        eightDSpace: Double = 0.75,
        forceRecreate: Boolean = false,
        playing: Boolean = true
    ): Map<String, Any> {
        if (sessionId <= 0) return mapOf("success" to false)

        val normalizedBass = bass.coerceIn(0.0, 1.0)
        val normalizedReverb = reverb.coerceIn(0.0, 1.0)
        val normalizedEightD = eightD.coerceIn(0.0, 1.0)
        val safeEightDSpeed = eightDSpeed.coerceIn(0.5, 2.0)
        val normalizedSpace = eightDSpace.coerceIn(0.0, 1.0)

        if (normalizedBass > 0.001 || normalizedReverb > 0.001 || normalizedEightD > 0.001) {
            disableJustAudioOffloadForSession(sessionId)
        }

        if (forceRecreate || sessionId != activeSessionId) {
            releaseEffects()
            activeSessionId = sessionId
        }

        val softwareApplied = setJustAudioSoftwareEffects(
            sessionId,
            normalizedBass.toFloat(),
            normalizedReverb.toFloat(),
            normalizedEightD.toFloat(),
            safeEightDSpeed.toFloat(),
            normalizedSpace.toFloat()
        )

        return mapOf(
            "bass" to (softwareApplied && normalizedBass > 0.001),
            "reverb" to (softwareApplied && normalizedReverb > 0.001),
            "eightD" to (softwareApplied && normalizedEightD > 0.001),
            "software" to softwareApplied,
            "sessionId" to sessionId
        )
    }

    private fun resetEqualizerBands(eq: Equalizer) {
        for (band in 0 until eq.numberOfBands.toInt()) {
            eq.setBandLevel(band.toShort(), 0)
        }
    }

    private fun bassGainDb(bass: Double): Double {
        return Math.pow(bass.coerceIn(0.0, 1.0), 1.18) * 10.5
    }

    private fun bassBoostStrength(bass: Double): Int {
        return Math.round(Math.pow(bass.coerceIn(0.0, 1.0), 1.35) * 720.0)
            .toInt()
            .coerceIn(0, 720)
    }

    private fun bassBandWeight(centerHz: Double): Double {
        return when {
            centerHz <= 90.0 -> 1.0
            centerHz <= 160.0 -> 0.78
            centerHz <= 280.0 -> 0.46
            centerHz <= 420.0 -> 0.18
            else -> 0.0
        }
    }

    private fun configureEnvironmentalReverb(effect: EnvironmentalReverb, amount: Double) {
        val wet = Math.pow(amount.coerceIn(0.0, 1.0), 1.12)
        effect.setRoomLevel(lerpShort(-5200, -2100, wet))
        effect.setRoomHFLevel(lerpShort(-5000, -1800, wet))
        effect.setDecayTime(lerpInt(850, 4600, wet))
        effect.setDecayHFRatio(lerpShort(520, 840, wet))
        effect.setReflectionsLevel(lerpShort(-6500, -2800, wet))
        effect.setReflectionsDelay(lerpInt(12, 60, wet))
        effect.setReverbLevel(lerpShort(-5400, -650, wet))
        effect.setReverbDelay(lerpInt(36, 115, wet))
        effect.setDiffusion(lerpShort(560, 1000, wet))
        effect.setDensity(lerpShort(640, 1000, wet))
    }

    private fun reverbSendLevel(reverb: Double): Float {
        val wet = Math.pow(reverb.coerceIn(0.0, 1.0), 1.18)
        return (0.06 + wet * 0.94).coerceIn(0.0, 1.0).toFloat()
    }

    private fun lerpInt(start: Int, end: Int, amount: Double): Int {
        return Math.round(start + (end - start) * amount).toInt()
    }

    private fun lerpShort(start: Int, end: Int, amount: Double): Short {
        return lerpInt(start, end, amount).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }

    private fun setJustAudioAuxEffect(sessionId: Int, effectId: Int, sendLevel: Float): Boolean {
        return runCatching {
            val cls = Class.forName("com.ryanheise.just_audio.AudioPlayer")
            val m = cls.getMethod("setAuxEffectForSession", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Float::class.javaPrimitiveType)
            m.invoke(null, sessionId, effectId, sendLevel) as? Boolean ?: false
        }.getOrElse { false }
    }

    private fun clearJustAudioAuxEffect(sessionId: Int): Boolean {
        return runCatching {
            val cls = Class.forName("com.ryanheise.just_audio.AudioPlayer")
            val m = cls.getMethod("clearAuxEffectForSession", Int::class.javaPrimitiveType)
            m.invoke(null, sessionId) as? Boolean ?: false
        }.getOrDefault(false)
    }

    private fun setJustAudioSoftwareEffects(
        sessionId: Int,
        bass: Float,
        reverb: Float,
        eightD: Float = 0f,
        eightDSpeed: Float = 1.0f,
        eightDSpace: Float = 0.75f
    ): Boolean {
        return runCatching {
            val cls = Class.forName("com.ryanheise.just_audio.AudioPlayer")
            val m = cls.getMethod(
                "setSoftwareEffectsForSession",
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType
            )
            m.invoke(null, sessionId, bass, reverb, eightD, eightDSpeed, eightDSpace) as? Boolean ?: false
        }.getOrDefault(false)
    }

    private fun disableJustAudioOffloadForSession(sessionId: Int): Boolean {
        return runCatching {
            val cls = Class.forName("com.ryanheise.just_audio.AudioPlayer")
            val m = cls.getMethod("disableAudioOffloadForSession", Int::class.javaPrimitiveType)
            m.invoke(null, sessionId) as? Boolean ?: false
        }.getOrDefault(false)
    }

    private fun saveToDownloads(
        sourcePath: String,
        displayName: String,
        mimeType: String,
        applyEffects: Boolean = false,
        bass: Double = 0.0,
        reverb: Double = 0.0,
        speed: Double = 1.0,
        pitch: Double = 1.0,
        eightD: Double = 0.0,
        eightDSpeed: Double = 1.0,
        eightDSpace: Double = 0.75
    ): String {
        val source = File(sourcePath)
        require(source.exists()) { "Source file does not exist" }

        val normalizedBass = bass.coerceIn(0.0, 1.0)
        val normalizedReverb = reverb.coerceIn(0.0, 1.0)
        val safeSpeed = speed.coerceIn(0.5, 2.0)
        val safePitch = pitch.coerceIn(0.5, 2.0)
        val normalizedEightD = eightD.coerceIn(0.0, 1.0)
        val safeEightDSpeed = eightDSpeed.coerceIn(0.5, 2.0)
        val normalizedSpace = eightDSpace.coerceIn(0.0, 1.0)
        val hasAnyEffect = normalizedBass > 0.001 ||
            normalizedReverb > 0.001 ||
            normalizedEightD > 0.001 ||
            kotlin.math.abs(safeSpeed - 1.0) > 0.001 ||
            kotlin.math.abs(safePitch - 1.0) > 0.001

        var tempProcessedOutput: File? = null
        try {
            val processedEffects = applyEffects && hasAnyEffect
            val fileToSave: File = if (processedEffects) {
                val output = File(cacheDir, "proc_${System.currentTimeMillis()}.m4a")
                tempProcessedOutput = output
                val fastExportOk = runCatching {
                    MusicoOfflineAudioExporter.exportWithEffects(
                        source.absolutePath,
                        output.absolutePath,
                        normalizedBass.toFloat(),
                        normalizedReverb.toFloat(),
                        safeSpeed.toFloat(),
                        safePitch.toFloat(),
                        normalizedEightD.toFloat(),
                        safeEightDSpeed.toFloat(),
                        normalizedSpace.toFloat()
                    )
                    output.exists() && output.length() > 1024
                }.onFailure { err ->
                    Log.w("MusicoEffects", "Fast native export failed, falling back to FFmpeg: ${err.message}")
                    runCatching { output.delete() }
                }.getOrDefault(false)

                if (fastExportOk) {
                    output
                } else {
                    exportWithFfmpegFallback(
                        source, output, normalizedBass, normalizedReverb, safeSpeed, safePitch, normalizedEightD, safeEightDSpeed, normalizedSpace
                    )
                }
            } else {
                source
            }

            val finalDisplayName = if (processedEffects) {
                val dot = displayName.lastIndexOf('.')
                val base = if (dot > 0) displayName.substring(0, dot) else displayName
                "$base.m4a"
            } else {
                displayName
            }
            val finalMimeType = if (processedEffects) "audio/mp4" else mimeType

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = applicationContext.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, finalDisplayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, finalMimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Musico")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Insert failed")
                resolver.openOutputStream(uri)?.use { out -> FileInputStream(fileToSave).use { inp -> inp.copyTo(out) } }
                values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return uri.toString()
            }
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Musico")
            if (!dir.exists()) dir.mkdirs()
            val target = File(dir, finalDisplayName)
            fileToSave.copyTo(target, overwrite = true)
            return target.absolutePath
        } finally {
            tempProcessedOutput?.let { runCatching { if (it.exists()) it.delete() } }
        }
    }

    private fun exportWithFfmpegFallback(
        source: File,
        output: File,
        bass: Double,
        reverb: Double,
        speed: Double,
        pitch: Double,
        eightD: Double = 0.0,
        eightDSpeed: Double = 1.0,
        eightDSpace: Double = 0.75
    ): File {
        val filters = mutableListOf<String>()
        filters.add("aresample=44100")
        val effBass = (bass + (if (eightD > 0.001) eightDSpace * 0.14 else 0.0)).coerceIn(0.0, 1.0)
        if (effBass > 0.001) {
            val gainDb = 20.0 * kotlin.math.log10(1.0 + (Math.exp(1.4 * effBass) - 1.0) * 0.65)
            filters.add("lowshelf=f=120:t=q:w=0.707:g=${ff(gainDb)}")
        }
        if (eightD > 0.001) {
            val widen = (1.0 + 0.68 * eightD).coerceIn(1.0, 2.0)
            filters.add("extrastereo=m=${ff(widen)}")
            val hz = (0.12 * eightDSpeed).coerceIn(0.05, 1.0)
            val amt = (0.36 * eightD).coerceIn(0.05, 0.50)
            filters.add("apulsator=mode=sine:hz=${ff(hz)}:amount=${ff(amt)}:width=1.0:offset_l=0:offset_r=0.5")
        }
        val effectiveReverb = kotlin.math.max(reverb, if (eightD > 0.001) eightDSpace * 0.42 else 0.0)
        if (effectiveReverb > 0.001) {
            val dry = (1.0 - effectiveReverb * 0.18).coerceIn(0.5, 1.0)
            val wetScale = effectiveReverb * 0.44
            filters.add(
                "aecho=0.82:${ff(dry)}:" +
                    "19|43|89|149:" +
                    "${ff(wetScale * 0.36)}|" +
                    "${ff(wetScale * 0.28)}|" +
                    "${ff(wetScale * 0.20)}|" +
                    ff(wetScale * 0.14)
            )
        }
        if (kotlin.math.abs(pitch - 1.0) > 0.001) {
            filters.add("asetrate=44100*${ff(pitch)}")
            filters.add("aresample=44100")
        }
        val tempo = speed / pitch
        if (kotlin.math.abs(tempo - 1.0) > 0.001) {
            filters.addAll(atempoFilters(tempo))
        }
        filters.add("alimiter=limit=0.96")
        val f = filters.joinToString(",")
        val cmd = "-vn -i \"${source.absolutePath}\" -af \"$f\" -c:a aac -b:a 192k \"${output.absolutePath}\" -y"
        val session = FFmpegKit.execute(cmd)
        if (ReturnCode.isSuccess(session.returnCode) && output.exists() && output.length() > 0) {
            return output
        }
        throw IllegalStateException("FFmpeg effects export failed: ${session.returnCode} ${session.failStackTrace ?: ""}")
    }

    private fun remuxToM4a(sourcePath: String): String {
        val src = File(sourcePath)
        require(src.exists() && src.length() > 1024) { "Invalid source file" }
        val dot = sourcePath.lastIndexOf('.')
        val base = if (dot > 0) sourcePath.substring(0, dot) else sourcePath
        val out = File("$base.m4a")
        if (out.absolutePath == src.absolutePath) return out.absolutePath
        if (out.exists()) out.delete()
        val cmd = "-i \"${src.absolutePath}\" -vn -c:a copy -movflags +faststart \"${out.absolutePath}\" -y"
        val session = FFmpegKit.execute(cmd)
        if (ReturnCode.isSuccess(session.returnCode) && out.exists() && out.length() > 1024) {
            runCatching { src.delete() }
            return out.absolutePath
        }
        runCatching { if (out.exists()) out.delete() }
        return sourcePath
    }

    private fun shareText(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }
        startActivity(Intent.createChooser(intent, "Share song"))
    }

    private fun atempoFilters(value: Double): List<String> {
        val filters = mutableListOf<String>()
        var tempo = value.coerceIn(0.25, 4.0)
        while (tempo < 0.5) {
            filters.add("atempo=0.5")
            tempo /= 0.5
        }
        while (tempo > 2.0) {
            filters.add("atempo=2.0")
            tempo /= 2.0
        }
        filters.add("atempo=${ff(tempo)}")
        return filters
    }

    private fun ff(value: Double): String {
        return String.format(Locale.US, "%.4f", value)
    }

    private fun releaseEffects() {
        if (activeSessionId > 0) {
            runCatching { clearJustAudioAuxEffect(activeSessionId) }
        }
        runCatching { bassBoost?.release() }; runCatching { environmentalReverb?.release() }; runCatching { equalizer?.release() }
        bassBoost = null; environmentalReverb = null; equalizer = null; activeSessionId = 0
    }

    override fun onPause() {
        super.onPause()
        braveWebPlayer?.keepAliveOnLifecycle()
    }

    override fun onResume() {
        super.onResume()
        braveWebPlayer?.keepAliveOnLifecycle()
    }

    override fun onDestroy() {
        braveWebPlayer?.dispose()
        braveWebPlayer = null
        releaseEffects()
        super.onDestroy()
    }
}
