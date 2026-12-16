package com.yoon.recapapp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Gemini via REST (no heavy SDK).
 * Video clips go through the Files API (resumable upload, streamed from disk,
 * never loaded into RAM), then generateContent references the file URI.
 * 429/503 are retried with backoff so a free-tier limit pauses instead of failing.
 */
class GeminiClient(private val apiKey: String, private val model: String) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .build()

    private val base = "https://generativelanguage.googleapis.com"

    data class Uploaded(val name: String, val uri: String)

    suspend fun uploadVideo(file: File, displayName: String): Uploaded =
        withContext(Dispatchers.IO) {
            // 1) Start resumable session
            val meta = JSONObject().put("file", JSONObject().put("display_name", displayName))
            val startReq = Request.Builder()
                .url("$base/upload/v1beta/files")
                .header("x-goog-api-key", apiKey)
                .header("X-Goog-Upload-Protocol", "resumable")
                .header("X-Goog-Upload-Command", "start")
                .header("X-Goog-Upload-Header-Content-Length", file.length().toString())
                .header("X-Goog-Upload-Header-Content-Type", "video/mp4")
                .post(meta.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val uploadUrl = executeWithRetry(startReq) { resp ->
                resp.header("x-goog-upload-url")
                    ?: throw IOException("Gemini upload URL မရပါ (HTTP ${resp.code})")
            }

            // 2) Upload bytes, streamed
            val body = object : RequestBody() {
                override fun contentType() = "video/mp4".toMediaType()
                override fun contentLength() = file.length()
                override fun writeTo(sink: BufferedSink) {
                    file.source().use { sink.writeAll(it) }
                }
            }
            val upReq = Request.Builder()
                .url(uploadUrl)
                .header("X-Goog-Upload-Offset", "0")
                .header("X-Goog-Upload-Command", "upload, finalize")
                .post(body)
                .build()
            val json = executeWithRetry(upReq) { resp ->
                val text = resp.body?.string() ?: ""
                if (!resp.isSuccessful) throw HttpError(resp.code, text)
                JSONObject(text).getJSONObject("file")
            }
            val uploaded = Uploaded(json.getString("name"), json.getString("uri"))

            // 3) Wait until ACTIVE
            var waited = 0
            while (true) {
                coroutineContext.ensureActive()
                val state = fileState(uploaded.name)
                if (state == "ACTIVE") break
                if (state == "FAILED") throw IOException("Gemini ဘက်မှာ video processing ကျရှုံးပါတယ်")
                if (waited > 300) throw IOException("Gemini processing ကြာလွန်းပါတယ် (5 မိနစ်ကျော်)")
                delay(3000); waited += 3
            }
            uploaded
        }

    private suspend fun fileState(name: String): String {
        val req = Request.Builder().url("$base/v1beta/$name")
            .header("x-goog-api-key", apiKey).get().build()
        return executeWithRetry(req) { resp ->
            val text = resp.body?.string() ?: ""
            if (!resp.isSuccessful) throw HttpError(resp.code, text)
            JSONObject(text).optString("state", "PROCESSING")
        }
    }

    suspend fun generateFromVideo(uploaded: Uploaded, prompt: String): String =
        generate(JSONArray()
            .put(JSONObject().put("file_data", JSONObject()
                .put("mime_type", "video/mp4").put("file_uri", uploaded.uri)))
            .put(JSONObject().put("text", prompt)))

    /** Text-only request (phase 2: script writing from the full outline). */
    suspend fun generateText(prompt: String): String =
        generate(JSONArray().put(JSONObject().put("text", prompt)))

    private suspend fun generate(parts: JSONArray): String =
        withContext(Dispatchers.IO) {
            val payload = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                .put("generationConfig", JSONObject()
                    .put("temperature", 0.7)
                    .put("maxOutputTokens", 8192))
            val req = Request.Builder()
                .url("$base/v1beta/models/$model:generateContent")
                .header("x-goog-api-key", apiKey)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            executeWithRetry(req) { resp ->
                val text = resp.body?.string() ?: ""
                if (!resp.isSuccessful) throw HttpError(resp.code, text)
                val root = JSONObject(text)
                val candidates = root.optJSONArray("candidates")
                    ?: throw IOException("Gemini အဖြေမပါပါ: ${text.take(300)}")
                if (candidates.length() == 0) throw IOException("Gemini အဖြေအလွတ်ပါ")
                val outParts = candidates.getJSONObject(0)
                    .optJSONObject("content")?.optJSONArray("parts")
                    ?: throw IOException("Gemini အဖြေပုံစံ မမှန်ပါ")
                buildString {
                    for (i in 0 until outParts.length()) {
                        append(outParts.getJSONObject(i).optString("text"))
                    }
                }.trim().ifBlank { throw IOException("Gemini script အလွတ်ပြန်လာပါတယ်") }
            }
        }

    suspend fun deleteFile(name: String) {
        runCatching {
            withContext(Dispatchers.IO) {
                val req = Request.Builder().url("$base/v1beta/$name")
                    .header("x-goog-api-key", apiKey).delete().build()
                http.newCall(req).execute().close()
            }
        }
    }

    class HttpError(val code: Int, body: String) :
        IOException("HTTP $code: ${body.take(400)}")

    /** Retries 429 (quota) and 5xx with growing waits; other errors fail fast. */
    private suspend fun <T> executeWithRetry(
        request: Request,
        block: (okhttp3.Response) -> T,
    ): T {
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            try {
                return http.newCall(request).execute().use(block)
            } catch (e: HttpError) {
                attempt++
                val retryable = e.code == 429 || e.code in 500..599
                if (!retryable || attempt > 4) throw friendly(e)
                val waitSec = when (attempt) { 1 -> 20; 2 -> 45; 3 -> 90; else -> 150 }
                PipelineState.log(
                    if (e.code == 429) "Gemini limit ထိနေပါတယ် — ${waitSec}s စောင့်ပြီး ပြန်ကြိုးစားမယ် ($attempt/4)"
                    else "Gemini server error ${e.code} — ${waitSec}s စောင့်မယ် ($attempt/4)"
                )
                delay(waitSec * 1000L)
            } catch (e: IOException) {
                attempt++
                if (attempt > 3) throw e
                PipelineState.log("Network ပြတ်သွားပါတယ် — 10s စောင့်ပြီး ပြန်ကြိုးစားမယ် ($attempt/3)")
                delay(10_000)
            }
        }
    }

    private fun friendly(e: HttpError): IOException = when (e.code) {
        400 -> IOException("Gemini request မှားနေပါတယ် (model နာမည် စစ်ပါ: $model)\n${e.message}")
        401, 403 -> IOException("Gemini API key မမှန်ပါ / ခွင့်ပြုချက်မရှိပါ\n${e.message}")
        404 -> IOException("Model '$model' မတွေ့ပါ — model နာမည် ပြင်ထည့်ပါ\n${e.message}")
        429 -> IOException("Gemini quota ကုန်သွားပါပြီ — ခဏနေမှ ပြန်လုပ်ပါ၊ ပြီးထားတဲ့ clip တွေကို resume နဲ့ ကျော်သွားပါမယ်")
        else -> e
    }
}

/**
 * Prompt for one clip. The key part for picture/voice sync: Gemini must split
 * the clip into scene-sized segments with timestamps, and size each segment's
 * script to that scene's duration, so narration describes what is on screen
 * at that moment.
 */
fun recapPrompt(
    partIndex: Int,
    partCount: Int,
    startMs: Long,
    endMs: Long,
    previousSummary: String,
): String {
    val clipSeconds = ((endMs - startMs) / 1000).toInt()
    val continuity = if (previousSummary.isBlank())
        "ဒါက ဇာတ်လမ်းရဲ့ အစပိုင်းပါ။ ဇာတ်လမ်းအစကနေ စပြောပါ။"
    else
        "အရင်အပိုင်းအကျဉ်းချုပ်နဲ့ ဇာတ်ကောင်နာမည်များ:\n$previousSummary\nအဲဒီနာမည်တွေအတိုင်း ဆက်သုံးပြီး ဇာတ်လမ်း ဆက်ပြောပါ။ အရင်အပိုင်းကို ပြန်မပြောပါနဲ့။"
    return """
မင်းက မြန်မာ movie recap narrator ပါ။ ဒီ video clip က ${fmtDuration(startMs)} - ${fmtDuration(endMs)} (အပိုင်း ${partIndex + 1}/$partCount၊ စုစုပေါင်း $clipSeconds စက္ကန့်) ပါ။

$continuity

အရေးကြီးဆုံး — ရုပ်နဲ့အသံ ကိုက်ဖို့:
- Clip ကို မြင်ကွင်းအလိုက် အပိုင်းငယ်တွေ ခွဲပါ။ တစ်ပိုင်းကို ၁၅-၄၅ စက္ကန့် ထားပါ
- အပိုင်းငယ်တိုင်းမှာ အဲဒီအချိန်မှာ မျက်နှာပြင်ပေါ် တကယ်ဖြစ်နေတာကိုပဲ ပြောပါ။ နောက်မြင်ကွင်းက အဖြစ်ကို ကြိုမပြောပါနဲ့၊ အရင်မြင်ကွင်းကို နောက်ကျမှ မပြောပါနဲ့
- Script အရှည်ကို မြင်ကွင်းအရှည်နဲ့ ကိုက်အောင် ရေးပါ: ၁ စက္ကန့်ကို စာလုံး ၈-၉ လုံးနှုန်း (ဥပမာ ၃၀ စက္ကန့် မြင်ကွင်း = စာလုံး ၂၄၀-၂၇၀ လုံး)
- အပိုင်းငယ်တွေ အချိန်အဆက်မပြတ် ဖြစ်ရမယ်: ပထမအပိုင်း start=0၊ နောက်ဆုံးအပိုင်း end=$clipSeconds၊ ကြားမှာ ကွက်လပ်မရှိစေနဲ့

ရေးနည်း:
- တတိယပုဂ္ဂိုလ် ဇာတ်ကြောင်းပြောပုံစံ၊ စာပေဆန်တဲ့ အတိတ်ကာလ (…ခဲ့ပါတယ်)
- စကားပြောတွေကို သွယ်ဝိုက်ပြီး ပြောပါ (…လို့ ပြောခဲ့ပါတယ်)
- အပိုင်းငယ်တွေ ဆက်ဖတ်ရင် ဇာတ်လမ်းတစ်ပုဒ်လို ချောမွေ့ရမယ် (အဲဒီအချိန်မှာပဲ / ဒါပေမဲ့ စသည် သုံးပါ)
- Clip ထဲမှာ တကယ်ဖြစ်တာပဲ ရေးပါ၊ မထွင်ပါနဲ့
- "clip" "video" "စာတန်း" "camera" မသုံးပါနဲ့

အဖြေပုံစံ — ဒီ JSON array အတိုင်းပဲ ပြန်ပါ၊ တခြားစာ မထည့်ပါနဲ့:
[{"start":0,"end":32,"script":"..."},{"start":32,"end":65,"script":"..."}]
start/end က clip အစကနေ စက္ကန့်နဲ့ ရေတွက်ထားတာ ဖြစ်ရမယ်။

JSON ပြီးရင် နောက်ဆုံးမှာ ဒီအတိုင်း ခွဲရေးပါ:
===SUMMARY===
နောက်အပိုင်းဆက်ဖို့ အကျဉ်းချုပ် ၃-၅ ကြောင်း + ဇာတ်ကောင်နာမည်စာရင်း
""".trimIndent()
}


/**
 * Phase 1 prompt: watch the clip and report what happens, scene by scene.
 * No narration yet — every clip is read first so the script (phase 2) is
 * written knowing the whole story.
 */
fun analysisPrompt(partIndex: Int, partCount: Int, startMs: Long, endMs: Long, mode: Int = 0): String {
    val clipSeconds = ((endMs - startMs) / 1000).toInt()
    if (mode == 1) return """
ဒီ video clip ထဲက စကားပြောတွေကို အတိအကျ မှတ်တမ်းတင်ပါ။ ဒါက ${fmtDuration(startMs)} - ${fmtDuration(endMs)} (အပိုင်း ${partIndex + 1}/$partCount၊ စုစုပေါင်း $clipSeconds စက္ကန့်) ပါ။ ဘာသာမပြန်ပါနဲ့ဦး — မူရင်းစကားအတိုင်း မှတ်ပါ။

- စကားတစ်ကြောင်းချင်းစီကို သီးခြားအပိုင်းတစ်ခုအဖြစ် ခွဲပါ။ ပြောတဲ့အချိန် start/end အတိအကျ ထည့်ပါ
- script နေရာမှာ "ပြောသူနာမည်: မူရင်းစကား" ပုံစံ ရေးပါ။ နာမည်မသိရင် အသွင်အပြင် (ဥပမာ အမျိုးသမီး၊ အဘိုး) သုံးပါ
- စကားမပြောတဲ့ မြင်ကွင်းရှည်တွေမှာ ဘာဖြစ်နေလဲ အတိုချုံး မှတ်ပါ (ဥပမာ [သူ လမ်းလျှောက်သွားသည်])
- ကြားဖူးသမျှ စကားတိုင်း ပါရမယ်၊ တစ်ခုမှ မကျန်စေနဲ့၊ မထွင်ပါနဲ့

အဖြေပုံစံ — ဒီ JSON array အတိုင်းပဲ ပြန်ပါ:
[{"start":2,"end":6,"script":"အမေ: မူရင်းစကား..."},{"start":7,"end":11,"script":"သား: ..."}]
start/end က clip အစကနေ စက္ကန့်နဲ့ ရေတွက်ထားတာ ဖြစ်ရမယ်။

JSON ပြီးရင် နောက်ဆုံးမှာ ဒီအတိုင်း ခွဲရေးပါ:
===SUMMARY===
ဒီအပိုင်း အကျဉ်းချုပ် ၂-၃ ကြောင်း + ဇာတ်ကောင်နာမည်စာရင်း (မူရင်းနာမည် = မြန်မာအသံထွက်)
""".trimIndent()
    return """
ဒီ video clip ကို သေချာကြည့်ပြီး ဖြစ်ပျက်တာတွေကို မှတ်တမ်းတင်ပါ။ ဒါက ${fmtDuration(startMs)} - ${fmtDuration(endMs)} (အပိုင်း ${partIndex + 1}/$partCount၊ စုစုပေါင်း $clipSeconds စက္ကန့်) ပါ။ Script မရေးပါနဲ့ဦး — အချက်အလက်ပဲ စုပါ။

- Clip ကို မြင်ကွင်းအလိုက် အပိုင်းငယ်တွေ ခွဲပါ။ တစ်ပိုင်းကို ၁၀-၃၀ စက္ကန့် ထားပါ
- အပိုင်းငယ်တိုင်းမှာ: ဘယ်သူတွေ ပါလဲ (နာမည်သိရင် နာမည်၊ မသိရင် အသွင်အပြင်)၊ ဘာလုပ်နေလဲ၊ ဘာစကားပြောလဲ (အဓိပ္ပာယ်)၊ ခံစားချက်နဲ့ အရေးကြီးအသေးစိတ်တွေကို မြန်မာလို အသေးစိတ် ရေးပါ
- အပိုင်းငယ်တွေ အချိန်အဆက်မပြတ် ဖြစ်ရမယ်: ပထမအပိုင်း start=0၊ နောက်ဆုံးအပိုင်း end=$clipSeconds
- Clip ထဲမှာ တကယ်ဖြစ်တာပဲ ရေးပါ၊ မထွင်ပါနဲ့

အဖြေပုံစံ — ဒီ JSON array အတိုင်းပဲ ပြန်ပါ:
[{"start":0,"end":20,"script":"မြင်ကွင်း အသေးစိတ်..."},{"start":20,"end":45,"script":"..."}]
start/end က clip အစကနေ စက္ကန့်နဲ့ ရေတွက်ထားတာ ဖြစ်ရမယ်။

JSON ပြီးရင် နောက်ဆုံးမှာ ဒီအတိုင်း ခွဲရေးပါ:
===SUMMARY===
ဒီအပိုင်း အကျဉ်းချုပ် ၂-၃ ကြောင်း + ဇာတ်ကောင်နာမည်စာရင်း
""".trimIndent()
}

/**
 * Phase 2 prompt: all clips have been read, so write this clip's narration
 * with the full story outline in view — names and plot stay consistent.
 */
fun scriptPrompt(
    partIndex: Int,
    partCount: Int,
    outline: String,
    scenesText: String,
    previousTail: String,
    mode: Int = 0,
): String {
    if (mode == 1) return """
မင်းက မြန်မာ dubbing ဘာသာပြန်သူပါ။ ဇာတ်လမ်းတစ်ပုဒ်လုံးကို ဖတ်ပြီးပါပြီ — အောက်က အကျဉ်းချုပ်က ဇာတ်လမ်းအစအဆုံးပါ။ အခု အပိုင်း ${partIndex + 1}/$partCount ရဲ့ မူရင်းစကားပြောတွေကို မြန်မာလို အတိအကျ ဘာသာပြန်ပါ။

ဇာတ်လမ်းတစ်ပုဒ်လုံး အကျဉ်းချုပ်:
$outline

ဒီအပိုင်းရဲ့ မူရင်းစကားပြောများ (အချိန်က ဒီအပိုင်းအစကနေ စက္ကန့်):
$scenesText

စည်းကမ်း:
- စကားတစ်ကြောင်းချင်းကို တစ်ပိုင်းစီ ပြန်ပါ။ အပိုင်းအရေအတွက်နဲ့ start/end ကို အပေါ်က အတိုင်း အတိအကျ ထိန်းပါ
- အဓိပ္ပာယ် အတိအကျ ပြန်ပါ။ ဇာတ်ကြောင်းပြော မထည့်ပါနဲ့၊ အပိုစကား မထည့်ပါနဲ့၊ မချန်ပါနဲ့
- ပြောနေကျမြန်မာစကားပြောပုံစံနဲ့ ပြန်ပါ (စာပေဆန်ဆန် မဟုတ်ပါ) — အသံသွင်းရင် နှုတ်ခမ်းလှုပ်နဲ့ ကိုက်အောင် အရှည်ကို မူရင်းစကားအရှည်နဲ့ နီးစပ်အောင် ထားပါ
- ဇာတ်ကောင်နာမည်တွေကို အကျဉ်းချုပ်ထဲက မြန်မာအသံထွက်အတိုင်း တသမတ်တည်း သုံးပါ
- [ကွင်းစကွင်းပိတ်] နဲ့ မှတ်ထားတဲ့ မြင်ကွင်းမှတ်စုတွေကို script ထဲ မထည့်ပါနဲ့ — အဲဒီအပိုင်းမှာ script ကို အလွတ်နီးပါး (နေရာလွတ်) ထားပါ
- script ထဲမှာ ပြောသူနာမည် မထည့်ပါနဲ့၊ စကားပဲ ထည့်ပါ

အဖြေပုံစံ — ဒီ JSON array အတိုင်းပဲ ပြန်ပါ၊ တခြားစာ မထည့်ပါနဲ့:
[{"start":2,"end":6,"script":"မြန်မာစကား..."},{"start":7,"end":11,"script":"..."}]
""".trimIndent()
    val continuity = if (previousTail.isBlank())
        "ဒါက ဇာတ်လမ်းရဲ့ အစပိုင်းပါ။ ဇာတ်လမ်းအစကနေ စပြောပါ။"
    else
        "အရင်အပိုင်း script အဆုံး:\n$previousTail\nအဲဒီကနေ ချောမွေ့အောင် ဆက်ရေးပါ၊ ပြန်မပြောပါနဲ့။"
    return """
မင်းက မြန်မာ movie recap narrator ပါ။ ဇာတ်လမ်းတစ်ပုဒ်လုံးကို ဖတ်ပြီးပါပြီ — အောက်က အကျဉ်းချုပ်က ဇာတ်လမ်းအစအဆုံးပါ။ အခု အပိုင်း ${partIndex + 1}/$partCount အတွက် script ရေးပါ။

ဇာတ်လမ်းတစ်ပုဒ်လုံး အကျဉ်းချုပ်:
$outline

$continuity

ဒီအပိုင်းရဲ့ မြင်ကွင်းအသေးစိတ် (အချိန်က ဒီအပိုင်းအစကနေ စက္ကန့်):
$scenesText

အရေးကြီးဆုံး — ရုပ်နဲ့အသံ ကိုက်ဖို့:
- မြင်ကွင်းတိုင်းအတွက် script တစ်ပိုင်းစီ ရေးပါ။ start/end ကို အပေါ်က မြင်ကွင်းအချိန်အတိုင်း အတိအကျ သုံးပါ
- အပိုင်းငယ်တိုင်းမှာ အဲဒီအချိန်မှာ မျက်နှာပြင်ပေါ် တကယ်ဖြစ်နေတာကိုပဲ ပြောပါ။ နောက်ပိုင်း ဇာတ်သိမ်းကို ကြိုမဖော်ပါနဲ့
- Script အရှည်ကို မြင်ကွင်းအရှည်နဲ့ ကိုက်အောင် ရေးပါ: ၁ စက္ကန့်ကို စာလုံး ၈-၉ လုံးနှုန်း (ဥပမာ ၂၀ စက္ကန့် မြင်ကွင်း = စာလုံး ၁၆၀-၁၈၀ လုံး)
- ဇာတ်ကောင်နာမည်တွေကို အကျဉ်းချုပ်ထဲကအတိုင်း တသမတ်တည်း သုံးပါ

ရေးနည်း:
- တတိယပုဂ္ဂိုလ် ဇာတ်ကြောင်းပြောပုံစံ၊ စာပေဆန်တဲ့ အတိတ်ကာလ (…ခဲ့ပါတယ်)
- စကားပြောတွေကို သွယ်ဝိုက်ပြီး ပြောပါ (…လို့ ပြောခဲ့ပါတယ်)
- အပိုင်းငယ်တွေ ဆက်ဖတ်ရင် ဇာတ်လမ်းတစ်ပုဒ်လို ချောမွေ့ရမယ် (အဲဒီအချိန်မှာပဲ / ဒါပေမဲ့ စသည် သုံးပါ)
- "clip" "video" "စာတန်း" "camera" မသုံးပါနဲ့

အဖြေပုံစံ — ဒီ JSON array အတိုင်းပဲ ပြန်ပါ၊ တခြားစာ မထည့်ပါနဲ့:
[{"start":0,"end":20,"script":"..."},{"start":20,"end":45,"script":"..."}]
""".trimIndent()
}
