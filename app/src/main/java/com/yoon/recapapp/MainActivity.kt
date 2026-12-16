package com.yoon.recapapp

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Single-screen UI built with plain Views (no Compose/AppCompat = small APK).
 * Flow: video ရွေး -> script -> (ပြင်) -> အသံ -> video ပေါင်း, or အစအဆုံး တစ်ခါတည်း.
 */
@UnstableApi
class MainActivity : Activity() {

    private var videoUri: Uri? = null
    private var videoInfo: VideoInfo? = null

    private lateinit var videoInfoText: TextView
    private lateinit var apiKeyInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var clipSpinner: Spinner
    private lateinit var resSpinner: Spinner
    private lateinit var voiceSpinner: Spinner
    private lateinit var speedSeek: SeekBar
    private lateinit var speedLabel: TextView
    private lateinit var pitchSeek: SeekBar
    private lateinit var pitchLabel: TextView
    private lateinit var resumeCheck: CheckBox
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var scriptEditor: EditText
    private lateinit var logText: TextView
    private lateinit var openButton: Button

    private val clipOptions = listOf(3, 5, 8)
    private val resOptions = listOf(720, 1080)
    private val voiceOptions = listOf(
        "Thiha (အမျိုးသား)" to "my-MM-ThihaNeural",
        "Nilar (အမျိုးသမီး)" to "my-MM-NilarNeural",
    )

    private val stateListener: () -> Unit = { runOnUiThread { refreshState() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContentView(buildUi())
        restoreSettings()
        Settings.lastVideoUri(this)?.let { saved ->
            runCatching { setVideo(Uri.parse(saved), persist = false) }
        }
        PipelineState.addListener(stateListener)
        refreshState()
    }

    override fun onDestroy() {
        PipelineState.removeListener(stateListener)
        saveSettings()
        super.onDestroy()
    }

    // ---------------- UI construction ----------------
    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        fun add(v: View, topMargin: Int = 8) {
            root.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                .apply { this.topMargin = dp(topMargin) })
        }
        fun label(text: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
            this.text = text; textSize = size
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(20, 20, 20))
        }
        fun button(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text; isAllCaps = false; textSize = 15f
            setOnClickListener { onClick() }
        }
        fun row(vararg views: View): LinearLayout {
            val layout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            views.forEach { v ->
                layout.addView(v, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(6) })
            }
            return layout
        }

        add(label("🎬 Recap App", 24f, bold = true), 0)
        add(label("Video → Gemini script (မြင်ကွင်းအချိန်တွဲ) → Edge TTS → ရုပ်+အသံ ကိုက်အောင် ပေါင်းထုတ်", 13f), 2)

        add(button("📁 Video ရွေးမယ်") { pickVideo() }, 16)
        videoInfoText = label("Video မရွေးရသေးပါ", 14f)
        add(videoInfoText, 4)

        add(label("Gemini API key (ဖုန်းထဲမှာပဲ သိမ်းတယ်)", 14f, bold = true), 16)
        apiKeyInput = EditText(this).apply {
            hint = "AIza…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        add(apiKeyInput, 2)
        add(label("Model (quota ထိရင် flash-lite ပြောင်းသုံးလို့ရ)", 14f, bold = true))
        modelInput = EditText(this).apply { setSingleLine(true) }
        add(modelInput, 2)

        clipSpinner = spinner(clipOptions.map { "Clip $it မိနစ်" })
        resSpinner = spinner(resOptions.map { "Output ${it}p" })
        voiceSpinner = spinner(voiceOptions.map { it.first })
        add(row(clipSpinner, resSpinner), 12)
        add(voiceSpinner, 6)

        speedLabel = label("", 14f)
        speedSeek = SeekBar(this).apply { max = 100; progress = 50 }
        add(speedLabel, 12); add(speedSeek, 0)
        pitchLabel = label("", 14f)
        pitchSeek = SeekBar(this).apply { max = 100; progress = 50 }
        add(pitchLabel, 8); add(pitchSeek, 0)
        val seekListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) = updateSeekLabels()
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }
        speedSeek.setOnSeekBarChangeListener(seekListener)
        pitchSeek.setOnSeekBarChangeListener(seekListener)

        resumeCheck = CheckBox(this).apply {
            text = "Resume — ပြီးထားတဲ့ အပိုင်းတွေ ကျော်သွားမယ် (limit သက်သာ)"
            isChecked = true
        }
        add(resumeCheck, 10)

        add(button("▶ အစအဆုံး တစ်ခါတည်း လုပ်မယ်") { startPipeline(PipelineService.ACTION_ALL) }, 16)
        add(row(
            button("1) Script ထုတ်") { startPipeline(PipelineService.ACTION_SCRIPT) },
            button("2) အသံထုတ်") { saveScriptEdits(showToast = false); startPipeline(PipelineService.ACTION_TTS) },
        ), 6)
        add(row(
            button("3) Video ပေါင်း") { startPipeline(PipelineService.ACTION_RENDER) },
            button("🔊 အသံစမ်း") { testVoice() },
        ), 6)
        add(button("⏹ ရပ်") { PipelineService.cancel(this) }, 6)

        statusText = label("အဆင်သင့်", 15f, bold = true)
        add(statusText, 16)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
        }
        add(progressBar, 4)

        add(label("Script (မြင်ကွင်းအလိုက် — ပြင်ပြီးရင် သိမ်းပါ)", 14f, bold = true), 16)
        scriptEditor = EditText(this).apply {
            hint = "Script ထုတ်ပြီးရင် ဒီမှာ ပေါ်လာမယ်။ [[အပိုင်း …]] marker လိုင်းတွေကို မဖျက်ပါနဲ့။"
            gravity = Gravity.TOP
            minLines = 10
            textSize = 14f
        }
        add(scriptEditor, 2)
        add(row(
            button("💾 Script သိမ်း") { saveScriptEdits(showToast = true) },
            button("↻ Script ပြန်ဖတ်") { loadScriptIntoEditor() },
        ), 6)

        openButton = button("🎞 ထုတ်ပြီးတဲ့ Video ဖွင့်") { openOutput() }
        openButton.visibility = View.GONE
        add(openButton, 10)

        add(label("Log", 14f, bold = true), 16)
        logText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        add(logText, 2)

        return ScrollView(this).apply { addView(root) }
    }

    private fun spinner(items: List<String>): Spinner = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity,
            android.R.layout.simple_spinner_dropdown_item, items)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------------- settings ----------------
    private fun restoreSettings() {
        apiKeyInput.setText(Settings.apiKey(this))
        modelInput.setText(Settings.model(this))
        clipSpinner.setSelection(clipOptions.indexOf(Settings.clipMinutes(this)).coerceAtLeast(0))
        resSpinner.setSelection(resOptions.indexOf(Settings.resolution(this)).coerceAtLeast(0))
        voiceSpinner.setSelection(
            voiceOptions.indexOfFirst { it.second == Settings.voice(this) }.coerceAtLeast(0))
        speedSeek.progress = Settings.rate(this) + 50
        pitchSeek.progress = Settings.pitch(this) + 50
        resumeCheck.isChecked = Settings.resume(this)
        updateSeekLabels()
    }

    private fun updateSeekLabels() {
        val rate = speedSeek.progress - 50
        val pitch = pitchSeek.progress - 50
        speedLabel.text = "အသံ speed: ${if (rate >= 0) "+" else ""}$rate%"
        pitchLabel.text = "အသံ pitch: ${if (pitch >= 0) "+" else ""}${pitch}Hz"
    }

    private fun saveSettings() {
        Settings.save(
            this,
            key = apiKeyInput.text.toString(),
            model = modelInput.text.toString(),
            clipMin = clipOptions[clipSpinner.selectedItemPosition],
            res = resOptions[resSpinner.selectedItemPosition],
            voice = voiceOptions[voiceSpinner.selectedItemPosition].second,
            rate = speedSeek.progress - 50,
            pitch = pitchSeek.progress - 50,
            resume = resumeCheck.isChecked,
            videoUri = videoUri?.toString(),
        )
    }

    // ---------------- actions ----------------
    private fun pickVideo() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_VIDEO)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VIDEO && resultCode == RESULT_OK) {
            data?.data?.let { setVideo(it, persist = true) }
        }
    }

    private fun setVideo(uri: Uri, persist: Boolean) {
        if (persist) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        videoUri = uri
        videoInfo = runCatching { probeVideo(this, uri) }.getOrNull()
        videoInfoText.text = videoInfo?.summary() ?: "Video ဖတ်မရပါ"
        saveSettings()
        loadScriptIntoEditor()
    }

    private fun startPipeline(action: String) {
        val uri = videoUri
        if (uri == null) { toast("Video အရင် ရွေးပါ"); return }
        if (PipelineState.running) { toast("အလုပ် လုပ်နေဆဲပါ"); return }
        saveSettings()
        if (action != PipelineService.ACTION_RENDER && Settings.apiKey(this).isBlank() &&
            action != PipelineService.ACTION_TTS) {
            toast("Gemini API key အရင် ထည့်ပါ"); return
        }
        PipelineState.clearLog()
        PipelineService.start(this, action, uri)
    }

    private fun testVoice() {
        saveSettings()
        toast("အသံစမ်းနေတယ်…")
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val out = File(cacheDir, "voice_test.mp3")
                EdgeTts.synthesize(
                    "မင်္ဂလာပါ။ ဒါက recap အသံ စမ်းသပ်ချက်ပါ။ ဇာတ်လမ်းကို အခုပဲ စတင်လိုက်ကြရအောင်။",
                    Settings.voice(this@MainActivity),
                    Settings.rate(this@MainActivity),
                    Settings.pitch(this@MainActivity),
                    out,
                )
                withContext(Dispatchers.Main) {
                    MediaPlayer().apply {
                        setDataSource(out.absolutePath)
                        setOnCompletionListener { it.release() }
                        prepare(); start()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { toast("အသံစမ်း မရပါ: ${e.message}") }
            }
        }
    }

    // ---------------- script editor ----------------
    private fun currentStore(): ProjectStore? =
        videoInfo?.let { ProjectStore(this, it) }

    private fun scanSegments(store: ProjectStore): List<List<SyncSegment>> {
        val files = store.dir.listFiles { f -> f.name.matches(Regex("""segments_\d+\.json""")) }
            ?.sortedBy { it.name } ?: return emptyList()
        return files.mapNotNull { f ->
            val idx = f.name.removePrefix("segments_").removeSuffix(".json").toIntOrNull()
            idx?.let { SyncStore.load(store, it) }
        }
    }

    private fun loadScriptIntoEditor() {
        val store = currentStore() ?: return
        val segments = scanSegments(store)
        if (segments.isNotEmpty()) {
            scriptEditor.setText(SyncStore.editorText(segments))
        }
    }

    private fun saveScriptEdits(showToast: Boolean) {
        val store = currentStore() ?: return
        val segments = scanSegments(store)
        if (segments.isEmpty()) {
            if (showToast) toast("သိမ်းဖို့ script မရှိသေးပါ")
            return
        }
        val ok = SyncStore.applyEditedText(segments, scriptEditor.text.toString())
        if (!ok) {
            if (showToast) toast("Marker လိုင်း အရေအတွက် မကိုက်ပါ — [[အပိုင်း …]] လိုင်းတွေ မဖျက်ပါနဲ့")
            return
        }
        segments.forEachIndexed { i, segs -> SyncStore.save(store, i, segs) }
        store.combinedScript().writeText(scriptEditor.text.toString())
        if (showToast) toast("Script သိမ်းပြီးပါပြီ")
    }

    // ---------------- state / output ----------------
    private fun refreshState() {
        statusText.text = PipelineState.status
        val p = PipelineState.progress
        progressBar.isIndeterminate = p < 0
        if (p >= 0) progressBar.progress = p
        logText.text = PipelineState.logText()
        openButton.visibility =
            if (PipelineState.outputUri != null || PipelineState.outputPath != null)
                View.VISIBLE else View.GONE
        if (PipelineState.scriptDirty && !PipelineState.running) {
            PipelineState.scriptDirty = false
            loadScriptIntoEditor()
        }
    }

    private fun openOutput() {
        val uri = PipelineState.outputUri?.let { Uri.parse(it) }
            ?: PipelineState.outputPath?.let { Uri.fromFile(File(it)) }
            ?: return
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        }.onFailure { toast("Video ဖွင့်မရပါ — Gallery > Movies/RecapApp မှာ ကြည့်ပါ") }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object { private const val REQ_VIDEO = 42 }
}
