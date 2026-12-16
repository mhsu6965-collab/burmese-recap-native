package com.yoon.recapapp

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * All video work goes through Media3 Transformer = phone hardware encoder
 * (MediaCodec) + GPU scaling. No FFmpeg, no software encoding, so the phone
 * stays cool and the APK stays small.
 */
@UnstableApi
object VideoEngine {

    /**
     * Make the small clip that is sent to Gemini: 360p, 15fps, low bitrate.
     * A 5-minute clip is roughly 15-20 MB instead of hundreds of MB, which is
     * what keeps uploads fast and Gemini quota low.
     */
    suspend fun makeGeminiClip(
        context: Context,
        source: Uri,
        startMs: Long,
        endMs: Long,
        sourceShortSide: Int,
        outFile: File,
        onProgress: (Int) -> Unit,
    ) {
        val targetShort = minOf(360, sourceShortSide).let { if (it % 2 == 1) it - 1 else it }
        val mediaItem = MediaItem.Builder()
            .setUri(source)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    .setEndPositionMs(endMs)
                    .build()
            ).build()
        val edited = EditedMediaItem.Builder(mediaItem)
            .setFrameRate(15)
            .setEffects(Effects(emptyList(), listOf(Presentation.createForShortSide(targetShort))))
            .build()
        val composition = Composition.Builder(
            EditedMediaItemSequence.withAudioAndVideoFrom(listOf(edited))
        ).build()
        runTransformer(context, composition, outFile, videoBitrate = 450_000,
            audioBitrate = 64_000, onProgress)
    }

    data class RenderPiece(
        val segment: SyncSegment,
        val audioFile: File,
        val audioMs: Long,
    ) {
        /** >1 = picture faster, <1 = picture slower. */
        val speed: Float get() =
            (segment.durationMs.toFloat() / audioMs.coerceAtLeast(1)).coerceIn(0.35f, 2.5f)
    }

    /**
     * Final render with scene-level sync: each piece of picture is speed-fitted
     * to its own narration piece, so voice and picture stay matched throughout.
     * Original audio is removed; only the narration plays.
     */
    suspend fun renderFinal(
        context: Context,
        source: Uri,
        pieces: List<RenderPiece>,
        resolution: Int,          // 720 or 1080 (short side)
        sourceShortSide: Int,
        outFile: File,
        overlay: OverlayOptions = OverlayOptions(),
        onProgress: (Int) -> Unit,
    ): Int {
        require(pieces.isNotEmpty()) { "Render လုပ်ဖို့ အပိုင်းမရှိပါ" }
        // Never upscale: a 480p source rendered at "1080" only wastes battery.
        val targetShort = minOf(resolution, sourceShortSide)
            .let { if (it % 2 == 1) it - 1 else it }.coerceAtLeast(144)

        val videoItems = pieces.map { piece ->
            val mediaItem = MediaItem.Builder()
                .setUri(source)
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(piece.segment.startMs)
                        .setEndPositionMs(piece.segment.endMs)
                        .build()
                ).build()
            val speed = piece.speed
            EditedMediaItem.Builder(mediaItem)
                .setRemoveAudio(true)
                .setFrameRate(30)
                .setSpeed(object : SpeedProvider {
                    override fun getSpeed(timeUs: Long): Float = speed
                    override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
                })
                .setEffects(Effects(emptyList(),
                    listOf(Presentation.createForShortSide(targetShort))))
                .build()
        }
        val audioItems = pieces.map { piece ->
            EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(piece.audioFile))).build()
        }
        // Composition-level effects run on the output timeline:
        // blur band first (covers original subtitles), then Burmese subtitles on top.
        val compositionEffects = mutableListOf<androidx.media3.common.Effect>()
        if (overlay.blurEnabled) {
            compositionEffects.add(RegionBlurEffect(overlay.blurTop, overlay.blurHeight))
        }
        if (overlay.subtitleEnabled && overlay.cues.isNotEmpty()) {
            compositionEffects.add(androidx.media3.effect.OverlayEffect(
                listOf(SubtitleOverlay(overlay.cues, overlay.subtitleY, overlay.subtitleSize))))
        }
        val compositionBuilder = Composition.Builder(
            EditedMediaItemSequence.withVideoFrom(videoItems),
            EditedMediaItemSequence.withAudioFrom(audioItems),
        )
        if (compositionEffects.isNotEmpty()) {
            compositionBuilder.setEffects(Effects(emptyList(), compositionEffects))
        }
        val composition = compositionBuilder.build()

        val videoBitrate = if (targetShort >= 1080) 5_000_000 else 2_500_000
        runTransformer(context, composition, outFile, videoBitrate,
            audioBitrate = 128_000, onProgress)
        return targetShort
    }

    @Volatile private var activeTransformer: Transformer? = null

    fun cancelActive() {
        val t = activeTransformer ?: return
        // Transformer must be touched from its own (main) thread.
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { t.cancel() }
        }
    }

    private suspend fun runTransformer(
        context: Context,
        composition: Composition,
        outFile: File,
        videoBitrate: Int,
        audioBitrate: Int,
        onProgress: (Int) -> Unit,
    ) {
        outFile.parentFile?.mkdirs()
        if (outFile.exists()) outFile.delete()
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { cont ->
                val transformer = Transformer.Builder(context)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(
                        DefaultEncoderFactory.Builder(context)
                            .setRequestedVideoEncoderSettings(
                                VideoEncoderSettings.Builder().setBitrate(videoBitrate).build())
                            .setRequestedAudioEncoderSettings(
                                AudioEncoderSettings.Builder().setBitrate(audioBitrate).build())
                            .build()
                    )
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, result: ExportResult) {
                            activeTransformer = null
                            if (cont.isActive) cont.resume(Unit)
                        }
                        override fun onError(
                            composition: Composition,
                            result: ExportResult,
                            exception: ExportException,
                        ) {
                            activeTransformer = null
                            if (cont.isActive) cont.resumeWithException(
                                IOException("Video ထုတ်တာ ကျရှုံးပါတယ်: ${exception.message}", exception))
                        }
                    })
                    .build()
                activeTransformer = transformer
                cont.invokeOnCancellation {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        runCatching { transformer.cancel() }
                    }
                }
                transformer.start(composition, outFile.absolutePath)

                // Poll progress on the main thread until done.
                val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Main)
                scope.launch {
                    val holder = ProgressHolder()
                    while (cont.isActive) {
                        val state = runCatching { transformer.getProgress(holder) }.getOrNull()
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            onProgress(holder.progress.coerceIn(0, 100))
                        }
                        delay(500)
                    }
                }
            }
        }
        if (!outFile.exists() || outFile.length() == 0L) {
            throw IOException("Video ဖိုင် မထွက်လာပါ")
        }
    }
}
