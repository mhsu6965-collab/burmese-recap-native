package com.yoon.recapapp

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * A sync segment = one scene-sized piece of picture + the narration for it.
 * Gemini returns these with timestamps, TTS is generated per segment, and at
 * render time each video piece is speed-fitted to its own audio piece.
 * That is what keeps picture and voice matched scene by scene, instead of
 * only matching the total length.
 */
data class SyncSegment(
    val clipIndex: Int,
    val indexInClip: Int,
    val startMs: Long,   // global time in source video
    val endMs: Long,
    var script: String,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(1)
    fun audioFile(store: ProjectStore) =
        File(store.dir, "audio_%02d_%02d.mp3".format(clipIndex, indexInClip))
}

object SyncStore {
    fun file(store: ProjectStore, clipIndex: Int) =
        File(store.dir, "segments_%02d.json".format(clipIndex))

    fun save(store: ProjectStore, clipIndex: Int, segments: List<SyncSegment>) {
        val arr = JSONArray()
        segments.forEach { s ->
            arr.put(JSONObject()
                .put("startMs", s.startMs).put("endMs", s.endMs).put("script", s.script))
        }
        file(store, clipIndex).writeText(arr.toString())
    }

    fun load(store: ProjectStore, clipIndex: Int): List<SyncSegment>? {
        val f = file(store, clipIndex)
        if (!f.exists() || f.length() == 0L) return null
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                SyncSegment(clipIndex, i, o.getLong("startMs"), o.getLong("endMs"),
                    o.getString("script"))
            }.filter { it.script.isNotBlank() }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** Editor text: one marker line per sync segment, with its scene time. */
    fun editorText(allClips: List<List<SyncSegment>>): String =
        allClips.flatten().joinToString("\n\n") { s ->
            "[[အပိုင်း ${s.clipIndex + 1}-${s.indexInClip + 1} | " +
                "${fmtDuration(s.startMs)}-${fmtDuration(s.endMs)}]]\n${s.script.trim()}"
        }

    /** Parse edited text back, keeping the stored timestamps by order. */
    fun applyEditedText(allClips: List<List<SyncSegment>>, text: String): Boolean {
        val flat = allClips.flatten()
        val regex = Regex("""(?m)^\[\[အပိုင်း\s*\d+-\d+\s*\|[^\]]*\]\]\s*$""")
        if (!regex.containsMatchIn(text)) return false
        val parts = text.split(regex).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size != flat.size) return false
        flat.forEachIndexed { i, s -> s.script = parts[i] }
        return true
    }
}

/**
 * Parse Gemini's reply into sync segments.
 * Expected: a JSON array [{"start":0,"end":35,"script":"..."}, ...] where
 * start/end are seconds relative to the clip, followed by ===SUMMARY===.
 * Falls back to splitting plain text into ~30s pieces if JSON is missing.
 */
fun parseGeminiSegments(
    reply: String,
    clipIndex: Int,
    clipStartMs: Long,
    clipEndMs: Long,
): Pair<List<SyncSegment>, String> {
    val summarySplit = reply.split("===SUMMARY===", limit = 2)
    val body = summarySplit[0].trim()
    val summary = summarySplit.getOrNull(1)?.trim() ?: ""

    val jsonText = body
        .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        .let { t ->
            val a = t.indexOf('['); val b = t.lastIndexOf(']')
            if (a >= 0 && b > a) t.substring(a, b + 1) else t
        }

    val parsed = runCatching {
        val arr = JSONArray(jsonText)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val script = o.optString("script").trim()
            if (script.isBlank()) return@mapNotNull null
            val startSec = o.optDouble("start", -1.0)
            val endSec = o.optDouble("end", -1.0)
            if (startSec < 0 || endSec <= startSec) return@mapNotNull null
            Triple(startSec, endSec, script)
        }
    }.getOrNull()

    val clipDurMs = clipEndMs - clipStartMs
    val segments: List<SyncSegment> = if (!parsed.isNullOrEmpty()) {
        // Clean up: sort, clamp into the clip, remove overlaps/gaps so the
        // pieces tile the clip exactly with no missing picture.
        val sorted = parsed.sortedBy { it.first }
        val out = mutableListOf<SyncSegment>()
        var cursorMs = clipStartMs
        sorted.forEachIndexed { i, (sSec, eSec, script) ->
            val rawStart = clipStartMs + (sSec * 1000).toLong()
            val rawEnd = clipStartMs + (eSec * 1000).toLong()
            if (cursorMs >= clipEndMs - 250) return@forEachIndexed
            if (i > 0 && rawStart >= clipEndMs - 250) return@forEachIndexed
            val start = if (i == 0) clipStartMs
                        else maxOf(cursorMs, minOf(rawStart, clipEndMs - 500))
            val desiredEnd = if (i == sorted.lastIndex) clipEndMs else rawEnd
            val end = minOf(clipEndMs, maxOf(start + 250, desiredEnd))
            if (end > start) {
                out.add(SyncSegment(clipIndex, out.size, start, end, script))
                cursorMs = end
            }
        }
        // Stretch the last piece to the clip end so no picture is missing.
        if (out.isNotEmpty() && out.last().endMs < clipEndMs) {
            out[out.lastIndex] = out.last().copy(endMs = clipEndMs)
        }
        if (out.isEmpty()) fallbackSegments(body, clipIndex, clipStartMs, clipEndMs) else out
    } else {
        fallbackSegments(body, clipIndex, clipStartMs, clipEndMs)
    }
    return segments to summary
}

/** Plain-text fallback: split sentences into pieces of ~30 seconds of picture. */
private fun fallbackSegments(
    text: String, clipIndex: Int, clipStartMs: Long, clipEndMs: Long,
): List<SyncSegment> {
    val clean = text.replace(Regex("""^```.*$""", RegexOption.MULTILINE), "").trim()
    val sentences = clean.split(Regex("""(?<=[။!?…])\s+"""))
        .map { it.trim() }.filter { it.isNotEmpty() }
    if (sentences.isEmpty()) return emptyList()
    val pieceCount = ((clipEndMs - clipStartMs) / 30_000L).toInt().coerceIn(1, sentences.size)
    val perPiece = (sentences.size + pieceCount - 1) / pieceCount
    val groups = sentences.chunked(perPiece)
    val totalChars = groups.sumOf { g -> g.sumOf { it.length } }.coerceAtLeast(1)
    val clipDur = clipEndMs - clipStartMs
    var cursor = clipStartMs
    return groups.mapIndexed { i, g ->
        val script = g.joinToString(" ")
        val share = g.sumOf { it.length }.toDouble() / totalChars
        val end = if (i == groups.lastIndex) clipEndMs
                  else (cursor + (clipDur * share).toLong()).coerceAtMost(clipEndMs - 500)
        SyncSegment(clipIndex, i, cursor, end, script).also { cursor = end }
    }
}


/** Phase 1 result for one clip: scene descriptions + short summary. */
data class ClipAnalysis(
    val summary: String,
    val scenes: List<SyncSegment>, // script field holds the scene description
)

object AnalysisStore {
    fun file(store: ProjectStore, clipIndex: Int) =
        File(store.dir, "analysis_%02d.json".format(clipIndex))

    fun save(store: ProjectStore, clipIndex: Int, analysis: ClipAnalysis) {
        val arr = JSONArray()
        analysis.scenes.forEach { s ->
            arr.put(JSONObject()
                .put("startMs", s.startMs).put("endMs", s.endMs).put("desc", s.script))
        }
        file(store, clipIndex).writeText(
            JSONObject().put("summary", analysis.summary).put("scenes", arr).toString())
    }

    fun load(store: ProjectStore, clipIndex: Int): ClipAnalysis? {
        val f = file(store, clipIndex)
        if (!f.exists() || f.length() == 0L) return null
        return runCatching {
            val root = JSONObject(f.readText())
            val arr = root.getJSONArray("scenes")
            val scenes = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                SyncSegment(clipIndex, i, o.getLong("startMs"), o.getLong("endMs"),
                    o.getString("desc"))
            }.filter { it.script.isNotBlank() }
            ClipAnalysis(root.optString("summary"), scenes)
        }.getOrNull()?.takeIf { it.scenes.isNotEmpty() }
    }
}
