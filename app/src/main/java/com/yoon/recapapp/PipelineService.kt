package com.yoon.recapapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * Runs the whole pipeline in a foreground service so a long job survives
 * switching apps / screen off. One clip at a time, everything resumable:
 * finished scripts and audio pieces are reused, never re-requested.
 */
@UnstableApi
class PipelineService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY
        if (action == ACTION_CANCEL) {
            job?.cancel()
            VideoEngine.cancelActive()
            PipelineState.log("ရပ်လိုက်ပါပြီ — ပြီးထားတဲ့ အပိုင်းတွေ သိမ်းထားပါတယ်၊ resume နဲ့ ဆက်လုပ်လို့ရပါတယ်")
            stopSelf()
            return START_NOT_STICKY
        }
        if (PipelineState.running) {
            PipelineState.log("အလုပ်တစ်ခု လုပ်နေဆဲပါ — ပြီးမှ နောက်တစ်ခု စပါ")
            return START_NOT_STICKY
        }
        val videoUri = intent.getStringExtra(EXTRA_VIDEO_URI)?.let { Uri.parse(it) }
        if (videoUri == null) { stopSelf(); return START_NOT_STICKY }

        startForegroundWithNotification("စတင်နေပါတယ်…")
        acquireWakeLock()
        PipelineState.running = true
        PipelineState.outputPath = null
        PipelineState.outputUri = null

        job = scope.launch {
            try {
                when (action) {
                    ACTION_SCRIPT -> { scriptStep(videoUri); done("Script ပြီးပါပြီ — စစ်ပြီး ပြင်လို့ရပါတယ်") }
                    ACTION_TTS -> { ttsStep(videoUri); done("အသံထုတ်ပြီးပါပြီ") }
                    ACTION_RENDER -> { renderStep(videoUri); done("Video ပြီးပါပြီ") }
                    ACTION_ALL -> {
                        scriptStep(videoUri)
                        ttsStep(videoUri)
                        renderStep(videoUri)
                        done("အစအဆုံး ပြီးပါပြီ")
                    }
                }
            } catch (e: CancellationException) {
                PipelineState.setStatus("ရပ်ထားပါတယ်", 0)
            } catch (e: Exception) {
                PipelineState.log("❌ ${e.message}")
                PipelineState.setStatus("မှားသွားပါတယ် — log ကြည့်ပါ", 0)
                notify("မှားသွားပါတယ်", e.message ?: "")
            } finally {
                PipelineState.running = false
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun done(msg: String) {
        PipelineState.setStatus(msg, 100)
        PipelineState.log("✅ $msg")
        notify("Recap App", msg)
    }

    // ---------- shared preparation ----------
    private class Prepared(
        val info: VideoInfo,
        val store: ProjectStore,
        val clips: List<Pair<Long, Long>>,
    )

    private fun prepare(videoUri: Uri): Prepared {
        val info = probeVideo(this, videoUri)
        if (info.durationMs <= 0) throw IllegalStateException("Video အရှည် ဖတ်မရပါ — တခြား video စမ်းပါ")
        val clipMs = Settings.clipMinutes(this) * 60_000L
        val clips = mutableListOf<Pair<Long, Long>>()
        var start = 0L
        while (start < info.durationMs) {
            val end = minOf(start + clipMs, info.durationMs)
            // Avoid a tiny final clip: merge it into the previous one.
            if (info.durationMs - end in 1..45_000 && clips.isNotEmpty()) {
                clips[clips.lastIndex] = clips.last().first to info.durationMs
                break
            }
            clips.add(start to end)
            start = end
        }
        return Prepared(info, ProjectStore(this, info), clips)
    }

    // ---------- step 1: read ALL clips first, then write the script ----------
    private suspend fun scriptStep(videoUri: Uri) {
        val apiKey = Settings.apiKey(this)
        if (apiKey.isBlank()) throw IllegalStateException("Gemini API key အရင် ထည့်ပါ")
        val p = prepare(videoUri)
        val gemini = GeminiClient(apiKey, Settings.model(this))
        val mode = Settings.scriptMode(this)
        // Switching script mode invalidates saved analysis/script for this video.
        val modeFile = java.io.File(p.store.dir, "script_mode.txt")
        val savedMode = modeFile.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull()
        val resume = Settings.resume(this) && (savedMode == null || savedMode == mode)
        if (!resume && savedMode != null && savedMode != mode)
            PipelineState.log("Script ပုံစံ ပြောင်းထားလို့ အရင်မှတ်ထားတာတွေ မသုံးဘဲ အသစ်လုပ်မယ်")
        modeFile.writeText(mode.toString())
        PipelineState.log("Video: ${p.info.summary().replace("\n", " • ")}")
        PipelineState.log("Clip ${p.clips.size} ပိုင်း (${Settings.clipMinutes(this)} မိနစ်စီ)")

        // ----- Phase 1: upload + read every clip, collect scene notes -----
        PipelineState.log(if (mode == 1) "Script ပုံစံ: Original အတိအကျ (စကားပြော ဘာသာပြန်)"
                          else "Script ပုံစံ: Recap (တစ်ကားလုံး ကြည့်ပြီး ဇာတ်ကြောင်းပြော)")
        PipelineState.log("အဆင့် ၁: clip အားလုံး Gemini တင်ပြီး ဖတ်မယ် (script မရေးသေးပါ)")
        val analyses = mutableListOf<ClipAnalysis>()
        p.clips.forEachIndexed { i, (startMs, endMs) ->
            val baseProgress = i * 50 / p.clips.size
            val savedAnalysis = if (resume) AnalysisStore.load(p.store, i) else null
            val savedSegments = if (resume) SyncStore.load(p.store, i) else null
            when {
                savedAnalysis != null -> {
                    PipelineState.log("အပိုင်း ${i + 1}/${p.clips.size}: ဖတ်ပြီးသား — ကျော်သွားတယ်")
                    analyses.add(savedAnalysis)
                }
                savedSegments != null -> {
                    // Script already exists from an earlier run; reuse it as notes.
                    val summary = p.store.summaryFile(i).takeIf { it.exists() }?.readText() ?: ""
                    analyses.add(ClipAnalysis(summary, savedSegments))
                }
                else -> {
                    PipelineState.setStatus(
                        "အဆင့် ၁ — အပိုင်း ${i + 1}/${p.clips.size}: clip အသေးလေး လုပ်နေတယ် (360p)",
                        baseProgress)
                    val clipFile = p.store.clipFile(i)
                    VideoEngine.makeGeminiClip(this, videoUri, startMs, endMs, p.info.shortSide, clipFile) { pct ->
                        PipelineState.setStatus(
                            "အဆင့် ၁ — အပိုင်း ${i + 1}/${p.clips.size}: clip လုပ်နေတယ် $pct%",
                            baseProgress + pct * 50 / p.clips.size / 3)
                    }
                    PipelineState.log("အပိုင်း ${i + 1}: clip ${fmtSize(clipFile.length())} — Gemini တင်နေတယ်")
                    var uploaded: GeminiClient.Uploaded? = null
                    try {
                        PipelineState.setStatus(
                            "အဆင့် ၁ — အပိုင်း ${i + 1}/${p.clips.size}: Gemini upload + ဖတ်နေတယ်",
                            baseProgress + 25 / p.clips.size)
                        uploaded = gemini.uploadVideo(clipFile, "recap_clip_${i + 1}.mp4")
                        val reply = gemini.generateFromVideo(
                            uploaded, analysisPrompt(i, p.clips.size, startMs, endMs, mode))
                        val (scenes, summary) = parseGeminiSegments(reply, i, startMs, endMs)
                        if (scenes.isEmpty()) throw IllegalStateException("အပိုင်း ${i + 1} ဖတ်တာ အလွတ် ပြန်လာပါတယ်")
                        val analysis = ClipAnalysis(summary, scenes)
                        AnalysisStore.save(p.store, i, analysis)
                        p.store.summaryFile(i).writeText(summary)
                        analyses.add(analysis)
                        PipelineState.log("အပိုင်း ${i + 1}: မြင်ကွင်း ${scenes.size} ခု မှတ်ပြီးပြီ")
                    } finally {
                        clipFile.delete()
                        uploaded?.let { gemini.deleteFile(it.name) }
                    }
                    if (i < p.clips.lastIndex) delay(3000)
                }
            }
            PipelineState.setStatus("အဆင့် ၁ — အပိုင်း ${i + 1}/${p.clips.size} ပြီးပြီ",
                (i + 1) * 50 / p.clips.size)
        }

        // ----- Phase 2: whole story known — now write the script -----
        val outline = analyses.mapIndexed { i, a ->
            val (s, e) = p.clips[i]
            "အပိုင်း ${i + 1} (${fmtDuration(s)}-${fmtDuration(e)}): ${a.summary.ifBlank { a.scenes.joinToString(" ") { it.script }.take(300) }}"
        }.joinToString("\n")
        PipelineState.log("အဆင့် ၂: ဇာတ်လမ်းတစ်ပုဒ်လုံး သိပြီးပြီ — script ရေးမယ်")

        var previousTail = ""
        val allSegments = mutableListOf<List<SyncSegment>>()
        p.clips.forEachIndexed { i, (startMs, endMs) ->
            val baseProgress = 50 + i * 50 / p.clips.size
            val existing = if (resume) SyncStore.load(p.store, i) else null
            if (existing != null) {
                PipelineState.log("အပိုင်း ${i + 1}/${p.clips.size}: script ရှိပြီးသား — ကျော်သွားတယ်")
                previousTail = existing.lastOrNull()?.script?.takeLast(300) ?: previousTail
                allSegments.add(existing)
                return@forEachIndexed
            }
            PipelineState.setStatus("အဆင့် ၂ — အပိုင်း ${i + 1}/${p.clips.size}: script ရေးနေတယ်", baseProgress)
            val scenesText = analyses[i].scenes.joinToString("\n") { s ->
                "[${(s.startMs - startMs) / 1000}-${(s.endMs - startMs) / 1000}s] ${s.script}"
            }
            val reply = gemini.generateText(
                scriptPrompt(i, p.clips.size, outline, scenesText, previousTail, mode))
            val (segments, _) = parseGeminiSegments(reply, i, startMs, endMs)
            if (segments.isEmpty()) throw IllegalStateException("အပိုင်း ${i + 1} script အလွတ် ပြန်လာပါတယ်")
            SyncStore.save(p.store, i, segments)
            previousTail = segments.last().script.takeLast(300)
            allSegments.add(segments)
            PipelineState.log(
                "အပိုင်း ${i + 1}: မြင်ကွင်း ${segments.size} ခု၊ script စာလုံး " +
                "${segments.sumOf { it.script.length }} လုံး")
            PipelineState.setStatus("အဆင့် ၂ — အပိုင်း ${i + 1}/${p.clips.size} ပြီးပြီ",
                50 + (i + 1) * 50 / p.clips.size)
            if (i < p.clips.lastIndex) delay(3000)
        }

        p.store.combinedScript().writeText(SyncStore.editorText(allSegments))
        PipelineState.scriptDirty = true
        PipelineState.log("Script အားလုံး သိမ်းပြီးပြီ: ${p.store.combinedScript().name}")
    }

    // ---------- step 2: Edge TTS per sync segment ----------
    private suspend fun ttsStep(videoUri: Uri) {
        val p = prepare(videoUri)
        val allSegments = loadAllSegments(p)
        val flat = allSegments.flatten()
        val voice = Settings.voice(this)
        val rate = Settings.rate(this)
        val pitch = Settings.pitch(this)
        val resume = Settings.resume(this)
        PipelineState.log("အသံ: $voice, speed ${if (rate >= 0) "+" else ""}$rate%, pitch ${if (pitch >= 0) "+" else ""}${pitch}Hz")
        PipelineState.log("မြင်ကွင်း ${flat.size} ခု အသံထုတ်မယ်")

        flat.forEachIndexed { idx, segment ->
            val audio = segment.audioFile(p.store)
            val pct = idx * 100 / flat.size
            if (resume && audio.exists() && mediaDurationMs(audio) > 0) {
                PipelineState.setStatus("အသံ ${idx + 1}/${flat.size}: ရှိပြီးသား ကျော်သွားတယ်", pct)
                return@forEachIndexed
            }
            PipelineState.setStatus(
                "အသံ ${idx + 1}/${flat.size} (အပိုင်း ${segment.clipIndex + 1}-${segment.indexInClip + 1})", pct)
            EdgeTts.synthesize(segment.script, voice, rate, pitch, audio)
            val audioMs = mediaDurationMs(audio)
            val ratio = segment.durationMs.toFloat() / audioMs.coerceAtLeast(1)
            PipelineState.log(
                "  ${segment.clipIndex + 1}-${segment.indexInClip + 1}: ရုပ် ${segment.durationMs / 1000}s / " +
                "အသံ ${audioMs / 1000}s → ရုပ် speed x${"%.2f".format(ratio)}")
        }
    }

    // ---------- step 3: render, picture fitted to voice per scene ----------
    private suspend fun renderStep(videoUri: Uri) {
        val p = prepare(videoUri)
        val allSegments = loadAllSegments(p)
        val pieces = allSegments.flatten().map { segment ->
            val audio = segment.audioFile(p.store)
            if (!audio.exists()) throw IllegalStateException(
                "အပိုင်း ${segment.clipIndex + 1}-${segment.indexInClip + 1} အသံ မရှိသေးပါ — အသံအရင် ထုတ်ပါ")
            VideoEngine.RenderPiece(segment, audio, mediaDurationMs(audio))
        }
        val bad = pieces.filter { it.speed < 0.5f || it.speed > 1.5f }
        if (bad.isNotEmpty()) {
            PipelineState.log("⚠️ မြင်ကွင်း ${bad.size} ခုမှာ script အရှည် မြင်ကွင်းနဲ့ သိပ်မကိုက်ပါ " +
                "(ရုပ် speed ${bad.joinToString { "x%.2f".format(it.speed) }}) — script ပြင်ရင် ပိုကောင်းမယ်")
        }
        val resolution = Settings.resolution(this)
        val outDir = File(getExternalFilesDir(null) ?: filesDir, "output").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val outFile = File(outDir, "recap_${resolution}p_$stamp.mp4")
        PipelineState.setStatus("${resolution}p render လုပ်နေတယ် (hardware encoder)", 0)
        PipelineState.log("Render: ${pieces.size} မြင်ကွင်း၊ ရုပ်ကို အသံနဲ့ တစ်ခုချင်း ညှိမယ်")

        val overlay = OverlayOptions(
            blurEnabled = Settings.blurEnabled(this),
            blurTop = Settings.blurTop(this),
            blurHeight = Settings.blurHeight(this),
            subtitleEnabled = Settings.subtitleEnabled(this),
            subtitleY = Settings.subtitleY(this),
            subtitleSize = Settings.subtitleSize(this),
            cues = buildSubtitleCues(pieces.map { it.segment to it.audioMs }),
        )
        if (overlay.blurEnabled) PipelineState.log(
            "Blur: အပေါ်က ${(overlay.blurTop * 100).toInt()}% နေရာ၊ အမြင့် ${(overlay.blurHeight * 100).toInt()}%")
        if (overlay.subtitleEnabled) PipelineState.log(
            "မြန်မာစာတန်းထိုး: cue ${overlay.cues.size} ခု၊ နေရာ ${(overlay.subtitleY * 100).toInt()}%")
        val actualShort = VideoEngine.renderFinal(
            this, videoUri, pieces, resolution, p.info.shortSide, outFile, overlay) { pct ->
            PipelineState.setStatus("Render $pct%", pct)
            notify("Recap render လုပ်နေပါတယ်", "$pct%")
        }
        if (actualShort < resolution) {
            PipelineState.log("မှတ်ချက်: မူရင်း video က ${p.info.shortSide}p ပဲမို့ ${actualShort}p နဲ့ ထုတ်လိုက်တယ် (upscale လုပ်ရင် စက်လေးပြီး မကြည်ပါ)")
        }
        PipelineState.outputPath = outFile.absolutePath
        PipelineState.outputUri = copyToMovies(outFile)?.toString()
        PipelineState.log("Video: ${outFile.name} (${fmtSize(outFile.length())}, ${fmtDuration(mediaDurationMs(outFile))})")
        PipelineState.log("Gallery > Movies/RecapApp ထဲမှာ ရှိပါတယ်")
    }

    private fun loadAllSegments(p: Prepared): List<List<SyncSegment>> {
        return p.clips.indices.map { i ->
            SyncStore.load(p.store, i)
                ?: throw IllegalStateException("အပိုင်း ${i + 1} script မရှိသေးပါ — script အရင် ထုတ်ပါ")
        }
    }

    private fun copyToMovies(file: File): Uri? {
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/RecapApp")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out, 256 * 1024) }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            uri
        }.getOrNull()
    }

    // ---------- foreground / notification / wakelock ----------
    private fun startForegroundWithNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Recap အလုပ်", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = buildNotification("Recap App", text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(openIntent)
            .setOngoing(PipelineState.running)
            .build()
    }

    private fun notify(title: String, text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification(title, text))
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RecapApp:pipeline")
            .apply { acquire(3 * 60 * 60 * 1000L) }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        const val ACTION_SCRIPT = "com.yoon.recapapp.SCRIPT"
        const val ACTION_TTS = "com.yoon.recapapp.TTS"
        const val ACTION_RENDER = "com.yoon.recapapp.RENDER"
        const val ACTION_ALL = "com.yoon.recapapp.ALL"
        const val ACTION_CANCEL = "com.yoon.recapapp.CANCEL"
        const val EXTRA_VIDEO_URI = "video_uri"
        private const val CHANNEL = "recap_pipeline"
        private const val NOTIF_ID = 1001

        fun start(context: Context, action: String, videoUri: Uri) {
            val intent = Intent(context, PipelineService::class.java)
                .setAction(action).putExtra(EXTRA_VIDEO_URI, videoUri.toString())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else context.startService(intent)
        }

        fun cancel(context: Context) {
            context.startService(Intent(context, PipelineService::class.java)
                .setAction(ACTION_CANCEL))
        }
    }
}
