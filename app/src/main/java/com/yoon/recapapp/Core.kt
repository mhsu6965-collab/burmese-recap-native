package com.yoon.recapapp

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/** Shared live state between PipelineService (background) and MainActivity (UI). */
object PipelineState {
    @Volatile var running: Boolean = false
    @Volatile var status: String = "အဆင်သင့်"
    @Volatile var progress: Int = 0 // 0..100, -1 = indeterminate
    @Volatile var outputPath: String? = null
    @Volatile var outputUri: String? = null
    @Volatile var scriptDirty: Boolean = false

    private val logs = ArrayDeque<String>()
    private val listeners = mutableSetOf<() -> Unit>()

    fun addListener(l: () -> Unit) { synchronized(listeners) { listeners.add(l) } }
    fun removeListener(l: () -> Unit) { synchronized(listeners) { listeners.remove(l) } }

    private fun notifyAllListeners() {
        val copy = synchronized(listeners) { listeners.toList() }
        copy.forEach { runCatching { it() } }
    }

    fun setStatus(s: String, p: Int = progress) {
        status = s; progress = p; notifyAllListeners()
    }

    fun log(msg: String) {
        synchronized(logs) {
            logs.addLast(msg)
            while (logs.size > 300) logs.removeFirst()
        }
        notifyAllListeners()
    }

    fun logText(): String = synchronized(logs) { logs.joinToString("\n") }
    fun clearLog() { synchronized(logs) { logs.clear() }; notifyAllListeners() }
}

data class VideoInfo(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
) {
    val shortSide: Int get() = minOf(width, height).takeIf { it > 0 } ?: 720
    fun summary(): String =
        "$name\n${fmtDuration(durationMs)} • ${width}x$height • ${fmtSize(sizeBytes)}"
}

fun fmtDuration(ms: Long): String {
    val s = ms / 1000
    return String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
}

fun fmtSize(bytes: Long): String = when {
    bytes <= 0 -> "?"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
    else -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
}

fun probeVideo(context: Context, uri: Uri): VideoInfo {
    var name = "video.mp4"
    var size = 0L
    context.contentResolver.query(uri, null, null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val si = c.getColumnIndex(OpenableColumns.SIZE)
            if (ni >= 0) c.getString(ni)?.let { name = it }
            if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
        }
    }
    var duration = 0L; var w = 0; var h = 0
    val r = MediaMetadataRetriever()
    try {
        r.setDataSource(context, uri)
        duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
    } finally { runCatching { r.release() } }
    return VideoInfo(uri, name, size, duration, w, h)
}

fun mediaDurationMs(file: File): Long {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(file.absolutePath)
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
    } catch (e: Exception) { 0L } finally { runCatching { r.release() } }
}

/**
 * One project folder per source video, so finished clips/scripts/audio are
 * reused on resume instead of calling Gemini / Edge TTS again.
 * Android/data/com.yoon.recapapp/files/projects/<hash>/
 */
class ProjectStore(context: Context, info: VideoInfo) {
    val dir: File
    init {
        val key = "${info.name}|${info.sizeBytes}|${info.durationMs}"
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        dir = File(base, "projects/$hash").apply { mkdirs() }
        File(dir, "source.txt").writeText("${info.name}\n${info.durationMs}\n")
    }

    fun scriptFile(i: Int) = File(dir, "script_%02d.txt".format(i))
    fun summaryFile(i: Int) = File(dir, "summary_%02d.txt".format(i))
    fun audioFile(i: Int) = File(dir, "audio_%02d.mp3".format(i))
    fun clipFile(i: Int) = File(dir, "gemini_clip_%02d.mp4".format(i))
    fun combinedScript() = File(dir, "script_full.txt")

    /**
     * Which clip length + script mode the saved analysis/segments/audio in
     * this folder belong to. Saved pieces are indexed by clip number, so
     * reusing them after the clip length changes would silently mismatch
     * picture and voice. Returns (clipMinutes, scriptMode) or null.
     */
    fun readClipConfig(): Pair<Int, Int>? {
        val f = File(dir, "clip_config.txt")
        if (!f.exists()) return null
        val parts = f.readText().trim().split("|")
        val clipMin = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val mode = parts.getOrNull(1)?.toIntOrNull() ?: return null
        return clipMin to mode
    }

    fun writeClipConfig(clipMinutes: Int, scriptMode: Int) {
        File(dir, "clip_config.txt").writeText("$clipMinutes|$scriptMode")
    }

    private val clipDataPattern = Regex(
        """(analysis|segments|summary)_\d+\.(json|txt)|audio_\d+_\d+\.(mp3|txt)|script_full\.txt|script_mode\.txt""")

    fun hasClipData(): Boolean =
        dir.listFiles()?.any { it.name.matches(clipDataPattern) } == true

    /** Delete saved analysis/script/audio so a fresh run cannot reuse stale pieces. */
    fun clearClipData() {
        dir.listFiles()?.forEach { f ->
            if (f.name.matches(clipDataPattern)) f.delete()
        }
    }

    companion object {
        const val MARKER_PREFIX = "[[အပိုင်း "
        fun combinedText(segments: List<String>): String =
            segments.mapIndexed { i, s -> "$MARKER_PREFIX${i + 1}]]\n${s.trim()}" }
                .joinToString("\n\n")

        /** Split the edited combined script back into per-clip segments. */
        fun splitCombined(text: String, expected: Int): List<String>? {
            val regex = Regex("""(?m)^\[\[အပိုင်း\s*\d+\]\]\s*$""")
            if (!regex.containsMatchIn(text)) return null
            val parts = text.split(regex).map { it.trim() }.filter { it.isNotEmpty() }
            return if (parts.size == expected) parts else null
        }
    }
}

object Settings {
    private const val PREF = "recap_settings"
    fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun apiKey(c: Context) = prefs(c).getString("gemini_key", "") ?: ""
    fun model(c: Context): String {
        val saved = prefs(c).getString("model", null)
        // gemini-2.5-flash was retired for new users (HTTP 404) — migrate.
        return if (saved.isNullOrBlank() || saved == "gemini-2.5-flash" ||
            saved == "gemini-2.5-flash-lite") "gemini-3.5-flash-lite" else saved
    }
    fun clipMinutes(c: Context) = prefs(c).getInt("clip_min_v2", 1).coerceIn(1, 3)
    fun resolution(c: Context) = prefs(c).getInt("resolution", 720)
    fun voice(c: Context) = prefs(c).getString("voice", "my-MM-ThihaNeural") ?: "my-MM-ThihaNeural"
    fun rate(c: Context) = prefs(c).getInt("rate", 0)       // percent -50..+50
    fun pitch(c: Context) = prefs(c).getInt("pitch", 0)     // Hz -50..+50
    fun resume(c: Context) = prefs(c).getBoolean("resume", true)
    /** 0 = recap (watch whole film, narrate), 1 = original-exact dialogue translation. */
    fun scriptMode(c: Context) = prefs(c).getInt("script_mode", 0)
    fun saveScriptMode(c: Context, mode: Int) =
        prefs(c).edit().putInt("script_mode", mode).apply()

    // Blur band + subtitle placement (fractions of frame height, from preview)
    fun blurEnabled(c: Context) = prefs(c).getBoolean("blur_on", true)
    fun blurTop(c: Context) = prefs(c).getFloat("blur_top", 0.80f)
    fun blurHeight(c: Context) = prefs(c).getFloat("blur_h", 0.12f)
    fun subtitleEnabled(c: Context) = prefs(c).getBoolean("sub_on", true)
    fun subtitleY(c: Context) = prefs(c).getFloat("sub_y", 0.86f)
    fun subtitleSize(c: Context) = prefs(c).getInt("sub_size", 20)

    fun saveOverlay(c: Context, blurOn: Boolean, blurTop: Float, blurH: Float,
                    subOn: Boolean, subY: Float, subSize: Int) {
        prefs(c).edit()
            .putBoolean("blur_on", blurOn).putFloat("blur_top", blurTop)
            .putFloat("blur_h", blurH)
            .putBoolean("sub_on", subOn).putFloat("sub_y", subY)
            .putInt("sub_size", subSize)
            .apply()
    }
    fun lastVideoUri(c: Context) = prefs(c).getString("last_video", null)

    fun save(c: Context, key: String, model: String, clipMin: Int, res: Int,
             voice: String, rate: Int, pitch: Int, resume: Boolean, videoUri: String?) {
        prefs(c).edit()
            .putString("gemini_key", key.trim())
            .putString("model", model.trim().ifBlank { "gemini-3.5-flash-lite" })
            .putInt("clip_min_v2", clipMin).putInt("resolution", res)
            .putString("voice", voice).putInt("rate", rate).putInt("pitch", pitch)
            .putBoolean("resume", resume)
            .putString("last_video", videoUri)
            .apply()
    }
}
