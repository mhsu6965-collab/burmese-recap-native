package com.yoon.recapapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.opengl.GLES20
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.CanvasOverlay
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

/** User-adjustable blur band + Burmese subtitle placement (fractions of frame height). */
data class OverlayOptions(
    val blurEnabled: Boolean = true,
    val blurTop: Float = 0.80f,       // 0 = top of frame, 1 = bottom
    val blurHeight: Float = 0.12f,
    val subtitleEnabled: Boolean = true,
    val subtitleY: Float = 0.86f,     // centre of the subtitle block
    val subtitleSize: Int = 20,       // relative size, scaled to output height
    val cues: List<SubtitleCue> = emptyList(),
)

data class SubtitleCue(val startMs: Long, val endMs: Long, val text: String)

/**
 * Split each segment's script into short subtitle cues, timed in proportion
 * to their length inside that segment's narration. Output timeline = sum of
 * narration pieces, which is exactly how the render is assembled.
 */
fun buildSubtitleCues(pieces: List<Pair<SyncSegment, Long>>): List<SubtitleCue> {
    val cues = mutableListOf<SubtitleCue>()
    var cursorMs = 0L
    for ((segment, audioMs) in pieces) {
        val chunks = EdgeTts.splitText(segment.script.replace(Regex("""\s+"""), " ").trim(), 72)
        val totalChars = chunks.sumOf { it.length }.coerceAtLeast(1)
        var segCursor = cursorMs
        chunks.forEachIndexed { i, chunk ->
            val end = if (i == chunks.lastIndex) cursorMs + audioMs
                      else segCursor + audioMs * chunk.length / totalChars
            if (end > segCursor) cues.add(SubtitleCue(segCursor, end, chunk))
            segCursor = end
        }
        cursorMs += audioMs
    }
    return cues
}

/**
 * Real blur over a horizontal band (where the original subtitles sit),
 * done in a fragment shader on the GPU — cheap, no CPU cost.
 * The band position/height come from the preview the user dragged.
 */
@UnstableApi
class RegionBlurEffect(
    private val topFraction: Float,
    private val heightFraction: Float,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        RegionBlurShaderProgram(useHdr, topFraction, heightFraction)
}

@UnstableApi
private class RegionBlurShaderProgram(
    useHdr: Boolean,
    private val topFraction: Float,
    private val heightFraction: Float,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {

    private val glProgram: GlProgram
    private var inputWidth = 1
    private var inputHeight = 1

    init {
        try {
            glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        this.inputWidth = inputWidth
        this.inputHeight = inputHeight
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, /* texUnitIndex= */ 0)
            // Texture v=0 is the bottom of the frame, v=1 the top.
            val bottom = topFraction + heightFraction
            glProgram.setFloatUniform("uBlurTopV", 1f - topFraction)
            glProgram.setFloatUniform("uBlurBottomV", 1f - bottom)
            glProgram.setFloatsUniform("uTexelSize",
                floatArrayOf(1f / inputWidth, 1f / inputHeight))
            glProgram.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), 2)
            glProgram.setBufferAttribute("aTexSamplingCoord", GlUtil.getTextureCoordinateBounds(), 2)
            glProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
    }

    override fun release() {
        super.release()
        try { glProgram.delete() } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            attribute vec2 aTexSamplingCoord;
            varying vec2 vTexSamplingCoord;
            void main() {
              gl_Position = aFramePosition;
              vTexSamplingCoord = aTexSamplingCoord;
            }
        """
        // Box blur with a wide radius inside the band, feathered edges so
        // there is no hard line. Outside the band the frame is untouched.
        private const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform float uBlurTopV;
            uniform float uBlurBottomV;
            uniform vec2 uTexelSize;
            varying vec2 vTexSamplingCoord;
            void main() {
              vec2 uv = vTexSamplingCoord;
              float feather = 0.012;
              float inside = smoothstep(uBlurBottomV - feather, uBlurBottomV + feather, uv.y)
                           * (1.0 - smoothstep(uBlurTopV - feather, uBlurTopV + feather, uv.y));
              if (inside <= 0.001) {
                gl_FragColor = texture2D(uTexSampler, uv);
                return;
              }
              vec3 sum = vec3(0.0);
              float count = 0.0;
              for (int x = -4; x <= 4; x++) {
                for (int y = -4; y <= 4; y++) {
                  vec2 offset = vec2(float(x) * 3.0, float(y) * 3.0) * uTexelSize;
                  sum += texture2D(uTexSampler, uv + offset).rgb;
                  count += 1.0;
                }
              }
              vec3 blurred = sum / count;
              // Slight darkening helps the Burmese subtitle read on top.
              blurred *= 0.82;
              vec3 original = texture2D(uTexSampler, uv).rgb;
              gl_FragColor = vec4(mix(original, blurred, inside), 1.0);
            }
        """
    }
}

/**
 * Burmese subtitles drawn on a full-frame canvas at the exact Y position
 * chosen in the preview. Text is white with a dark outline + soft background
 * so it stays readable over any scene.
 */
@UnstableApi
class SubtitleOverlay(
    private val cues: List<SubtitleCue>,
    private val centreYFraction: Float,
    private val relativeSize: Int,
) : CanvasOverlay(/* useInputFrameSize= */ true) {

    private var lastCueIndex = -1
    private var cachedLayout: StaticLayout? = null
    private var cachedWidth = 0

    override fun onDraw(canvas: Canvas, presentationTimeUs: Long) {
        if (cues.isEmpty()) return
        val timeMs = presentationTimeUs / 1000
        val index = cues.indexOfFirst { timeMs in it.startMs until it.endMs }
        if (index < 0) { lastCueIndex = -1; return }

        val width = canvas.width
        val height = canvas.height
        if (index != lastCueIndex || width != cachedWidth) {
            lastCueIndex = index
            cachedWidth = width
            // relativeSize 20 ≈ 3.7% of frame height at 720p.
            val textSizePx = height * relativeSize / 540f
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = textSizePx
                isFakeBoldText = true
                setShadowLayer(textSizePx * 0.14f, 0f, textSizePx * 0.05f, Color.BLACK)
            }
            cachedLayout = StaticLayout.Builder
                .obtain(cues[index].text, 0, cues[index].text.length, paint,
                    (width * 0.92f).toInt())
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.12f)
                .build()
        }
        val layout = cachedLayout ?: return
        val blockHeight = layout.height.toFloat()
        val top = (height * centreYFraction - blockHeight / 2f)
            .coerceIn(0f, (height - blockHeight).coerceAtLeast(0f))
        val left = (width - layout.width) / 2f

        val padX = width * 0.02f
        val padY = height * 0.008f
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 0, 0, 0)
        }
        canvas.drawRoundRect(
            RectF(left - padX, top - padY, left + layout.width + padX, top + blockHeight + padY),
            height * 0.012f, height * 0.012f, bgPaint)

        canvas.save()
        canvas.translate(left, top)
        layout.draw(canvas)
        canvas.restore()
    }
}
