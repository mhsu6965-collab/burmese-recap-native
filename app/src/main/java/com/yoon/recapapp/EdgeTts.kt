package com.yoon.recapapp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.coroutineContext

/**
 * Microsoft Edge read-aloud TTS (the same endpoint the edge-tts Python tool
 * uses), implemented natively over WebSocket. No API key needed.
 * Voices: my-MM-ThihaNeural (male), my-MM-NilarNeural (female).
 */
object EdgeTts {
    private const val TRUSTED_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val CHROMIUM_VERSION = "143.0.3650.75"

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // websocket: handled by withTimeout
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    /** Synthesize [text] into [outFile] (mp3). ratePercent/pitchHz: -50..+50. */
    suspend fun synthesize(
        text: String,
        voice: String,
        ratePercent: Int,
        pitchHz: Int,
        outFile: File,
        onChunk: (Int, Int) -> Unit = { _, _ -> },
    ) {
        val chunks = splitText(cleanText(text), maxChars = 900)
        require(chunks.isNotEmpty()) { "အသံထုတ်ဖို့ စာမရှိပါ" }
        val tmp = File(outFile.parentFile, outFile.name + ".part")
        tmp.delete()
        withContext(Dispatchers.IO) {
            FileOutputStream(tmp).use { out ->
                chunks.forEachIndexed { i, chunk ->
                    coroutineContext.ensureActive()
                    onChunk(i + 1, chunks.size)
                    val audio = synthesizeChunkWithRetry(chunk, voice, ratePercent, pitchHz)
                    out.write(audio)
                    if (i < chunks.lastIndex) delay(250)
                }
            }
        }
        if (tmp.length() == 0L) { tmp.delete(); throw IOException("Edge TTS အသံမရပါ") }
        tmp.renameTo(outFile)
    }

    private suspend fun synthesizeChunkWithRetry(
        text: String, voice: String, rate: Int, pitch: Int,
    ): ByteArray {
        var last: Exception? = null
        repeat(3) { attempt ->
            try {
                return withTimeout(90_000) { synthesizeChunk(text, voice, rate, pitch) }
            } catch (e: Exception) {
                last = e
                if (attempt < 2) delay(3000L * (attempt + 1))
            }
        }
        throw IOException("Edge TTS မအောင်မြင်ပါ: ${last?.message}", last)
    }

    private suspend fun synthesizeChunk(
        text: String, voice: String, rate: Int, pitch: Int,
    ): ByteArray = suspendCancellableCoroutine { cont ->
        val connectionId = UUID.randomUUID().toString().replace("-", "")
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_TOKEN&ConnectionId=$connectionId" +
            "&Sec-MS-GEC=${secMsGec()}&Sec-MS-GEC-Version=1-$CHROMIUM_VERSION"
        val request = Request.Builder().url(url)
            .header("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("Accept-Encoding", "gzip, deflate, br")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()

        val audio = java.io.ByteArrayOutputStream()
        var finished = false
        fun finish(error: Throwable?) {
            if (finished) return
            finished = true
            if (error != null) cont.resumeWithException(error)
            else if (audio.size() == 0) cont.resumeWithException(IOException("အသံအလွတ် ပြန်လာပါတယ်"))
            else cont.resume(audio.toByteArray())
        }

        val ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val ts = timestamp()
                webSocket.send(
                    "X-Timestamp:$ts\r\nContent-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    """{"context":{"synthesis":{"audio":{"metadataoptions":""" +
                    """{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},""" +
                    """"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                )
                val requestId = UUID.randomUUID().toString().replace("-", "")
                val rateStr = if (rate >= 0) "+$rate%" else "$rate%"
                val pitchStr = if (pitch >= 0) "+${pitch}Hz" else "${pitch}Hz"
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' " +
                    "xml:lang='my-MM'><voice name='$voice'>" +
                    "<prosody pitch='$pitchStr' rate='$rateStr' volume='+0%'>" +
                    escapeXml(text) + "</prosody></voice></speak>"
                webSocket.send(
                    "X-RequestId:$requestId\r\nContent-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${ts}Z\r\nPath:ssml\r\n\r\n$ssml"
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    webSocket.close(1000, null)
                    finish(null)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Frame: 2-byte big-endian header length, header, then mp3 bytes.
                val data = bytes.toByteArray()
                if (data.size < 2) return
                val headerLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                if (data.size <= 2 + headerLen) return
                val header = String(data, 2, headerLen, Charsets.UTF_8)
                if (header.contains("Path:audio")) {
                    audio.write(data, 2 + headerLen, data.size - 2 - headerLen)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                finish(IOException(
                    if (code == 403) "Edge TTS 403 — token သက်တမ်းကုန်တာ ဖြစ်နိုင်ပါတယ်၊ app update လိုနိုင်ပါတယ်"
                    else "Edge TTS connection ကျပါတယ်: ${t.message}"))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish(null)
            }
        })
        cont.invokeOnCancellation { runCatching { ws.cancel() } }
    }

    /** Sec-MS-GEC token: SHA-256 of 5-minute-rounded Windows ticks + trusted token. */
    private fun secMsGec(): String {
        var ticks = System.currentTimeMillis() / 1000.0 + 11644473600.0
        ticks -= ticks % 300
        ticks *= 1e7
        val payload = String.format(Locale.US, "%.0f", ticks) + TRUSTED_TOKEN
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.US_ASCII))
        return digest.joinToString("") { "%02X".format(it) }
    }

    private fun timestamp(): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT'Z (zzzz)", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun cleanText(s: String): String = s
        .replace(Regex("""\[\[အပိုင်း[^\]]*\]\]"""), " ")
        .replace(Regex("""[#*_`>]+"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

    /** Split on Burmese sentence ends first, then hard-split long pieces. */
    fun splitText(text: String, maxChars: Int): List<String> {
        if (text.length <= maxChars) return listOf(text)
        val sentences = text.split(Regex("""(?<=[။!?…])\s+"""))
        val out = mutableListOf<String>()
        var current = StringBuilder()
        fun flush() {
            if (current.isNotBlank()) { out.add(current.toString().trim()); current = StringBuilder() }
        }
        for (sentence in sentences) {
            var rest = sentence.trim()
            while (rest.length > maxChars) {
                flush()
                var cut = rest.lastIndexOf(' ', maxChars)
                if (cut < maxChars / 2) cut = maxChars
                out.add(rest.substring(0, cut).trim())
                rest = rest.substring(cut).trim()
            }
            if (current.length + rest.length + 1 > maxChars) flush()
            if (current.isNotEmpty()) current.append(' ')
            current.append(rest)
        }
        flush()
        return out.filter { it.isNotBlank() }
    }
}
