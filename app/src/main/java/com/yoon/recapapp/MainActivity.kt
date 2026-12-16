package com.yoon.recapapp

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.view.ViewOutlineProvider
import android.graphics.Outline
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.VideoView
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
    private lateinit var scriptModeSpinner: Spinner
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
    private lateinit var videoView: VideoView
    private lateinit var previewFrame: FrameLayout
    private lateinit var previewOverlay: PreviewOverlayView
    private lateinit var previewSeek: SeekBar
    private lateinit var playButton: Button
    private lateinit var blurCheck: CheckBox
    private lateinit var blurTopSeek: SeekBar
    private lateinit var blurHeightSeek: SeekBar
    private lateinit var blurLabel: TextView
    private lateinit var subCheck: CheckBox
    private lateinit var subYSeek: SeekBar
    private lateinit var subSizeSeek: SeekBar
    private lateinit var subLabel: TextView
    private val previewHandler = Handler(Looper.getMainLooper())

    private val clipOptions = listOf(1, 2, 3)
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
        previewHandler.removeCallbacksAndMessages(null)
        runCatching { videoView.stopPlayback() }
        PipelineState.removeListener(stateListener)
        saveSettings()
        super.onDestroy()
    }

    // ---------------- UI construction ----------------
    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(24))
            setBackgroundColor(Color.rgb(238, 243, 241))
        }
        var currentCard: LinearLayout? = null
        fun add(v: View, topMargin: Int = 8) {
            val parent = currentCard ?: root
            parent.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                .apply { this.topMargin = dp(topMargin) })
        }
        fun card(title: String) {
            val layout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(Color.WHITE, 18f, Color.rgb(220, 230, 226))
                setPadding(dp(16), dp(14), dp(16), dp(16))
                elevation = dp(2).toFloat()
            }
            root.addView(layout, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                .apply { topMargin = dp(14) })
            currentCard = layout
            val titleView = TextView(this).apply {
                text = title; textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.rgb(11, 61, 52))
            }
            layout.addView(titleView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        fun label(text: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
            this.text = text; textSize = size
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(38, 50, 47))
        }
        fun button(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text; isAllCaps = false; textSize = 15f
            background = rounded(Color.rgb(226, 239, 235), 14f)
            setTextColor(Color.rgb(11, 61, 52))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            stateListAnimator = null
            setOnClickListener { onClick() }
        }
        fun primaryButton(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text; isAllCaps = false; textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(14, 124, 102), Color.rgb(11, 85, 72))
            ).apply { cornerRadius = dp(14).toFloat() }
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(13), dp(12), dp(13))
            stateListAnimator = null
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

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(14, 124, 102), Color.rgb(8, 47, 40))
            ).apply { cornerRadius = dp(20).toFloat() }
            setPadding(dp(20), dp(20), dp(20), dp(20))
            elevation = dp(3).toFloat()
        }
        header.addView(TextView(this).apply {
            text = "🎬 Recap App"; textSize = 26f
            setTypeface(typeface, Typeface.BOLD); setTextColor(Color.WHITE)
        })
        header.addView(TextView(this).apply {
            text = "Video → မြင်ကွင်းအချိန်တွဲ script → Edge TTS → ရုပ်+အသံ ကိုက်အောင် ပေါင်းထုတ်"
            textSize = 13f; setTextColor(Color.rgb(200, 232, 222))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        root.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        card("၁။ Video")
        add(primaryButton("📁  Video ရွေးမယ်") { pickVideo() }, 12)
        videoInfoText = label("Video မရွေးရသေးပါ", 14f)
        add(videoInfoText, 4)

        // ---- Preview with draggable blur band + subtitle position ----
        add(label("Preview — BLUR နဲ့ စာတန်းကို လက်နဲ့ ဆွဲရွှေ့လို့ရတယ်", 14f, bold = true), 14)
        previewFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
                }
            }
            clipToOutline = true
        }
        videoView = VideoView(this)
        previewOverlay = PreviewOverlayView(this)
        previewFrame.addView(videoView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            .apply { gravity = Gravity.CENTER })
        previewFrame.addView(previewOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        (currentCard ?: root).addView(previewFrame,
            LinearLayout.LayoutParams(MATCH_PARENT, dp(240)).apply { topMargin = dp(4) })
        previewOverlay.onMoved = { blurTop, subY ->
            blurTopSeek.progress = (blurTop * 100).toInt()
            subYSeek.progress = (subY * 100).toInt()
            updateOverlayLabels()
            saveSettings()
        }
        previewSeek = SeekBar(this).apply { max = 1000 }
        previewSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && videoView.duration > 0) {
                    videoView.seekTo(videoView.duration * progress / 1000)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        playButton = button("▶ Preview ဖွင့်") { togglePreview() }
        add(row(playButton, previewSeek), 4)

        card("၂။ Blur + မြန်မာစာတန်းထိုး")
        blurCheck = CheckBox(this).apply { text = "Blur ဖုံးမယ်"; isChecked = true; setTextColor(Color.rgb(38,50,47)) }
        subCheck = CheckBox(this).apply { text = "စာတန်းထိုး ထည့်မယ်"; isChecked = true; setTextColor(Color.rgb(38,50,47)) }
        add(row(blurCheck, subCheck), 8)
        blurLabel = label("", 13f)
        blurTopSeek = SeekBar(this).apply { max = 95 }
        blurHeightSeek = SeekBar(this).apply { max = 30 }
        add(blurLabel, 6); add(blurTopSeek, 0); add(blurHeightSeek, 0)
        subLabel = label("", 13f)
        subYSeek = SeekBar(this).apply { max = 100 }
        subSizeSeek = SeekBar(this).apply { max = 20 }
        add(subLabel, 6); add(subYSeek, 0); add(subSizeSeek, 0)
        val overlayListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                syncOverlayFromControls(); updateOverlayLabels()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) { saveSettings() }
        }
        listOf(blurTopSeek, blurHeightSeek, subYSeek, subSizeSeek)
            .forEach { it.setOnSeekBarChangeListener(overlayListener) }
        blurCheck.setOnCheckedChangeListener { _, _ -> syncOverlayFromControls(); saveSettings() }
        subCheck.setOnCheckedChangeListener { _, _ -> syncOverlayFromControls(); saveSettings() }

        add(button("↺ Blur / စာတန်းနေရာ reset") {
            blurTopSeek.progress = 80; blurHeightSeek.progress = 12
            subYSeek.progress = 86; subSizeSeek.progress = 8
            syncOverlayFromControls(); updateOverlayLabels(); saveSettings()
        }, 10)
        card("၃။ ဆက်တင်")
        add(label("Script ပုံစံ", 14f, bold = true), 12)
        scriptModeSpinner = spinner(listOf(
            "Recap — တစ်ကားလုံး ကြည့်ပြီး ဇာတ်ကြောင်းပြော",
            "Original အတိအကျ — စကားပြော ဘာသာပြန် (dubbing)"))
        add(scriptModeSpinner, 6)
        add(label("Gemini API key (ဖုန်းထဲမှာပဲ သိမ်းတယ်)", 14f, bold = true), 14)
        apiKeyInput = EditText(this).apply {
            hint = "AIza…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            background = rounded(Color.rgb(244, 248, 246), 12f, Color.rgb(210, 224, 218))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setTextColor(Color.rgb(38, 50, 47))
            setHintTextColor(Color.rgb(140, 155, 150))
        }
        add(apiKeyInput, 2)
        add(label("Model (quota ထိရင် flash-lite ပြောင်းသုံးလို့ရ)", 14f, bold = true))
        modelInput = EditText(this).apply {
            setSingleLine(true)
            background = rounded(Color.rgb(244, 248, 246), 12f, Color.rgb(210, 224, 218))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setTextColor(Color.rgb(38, 50, 47))
            setHintTextColor(Color.rgb(140, 155, 150))
        }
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

        resumeCheck = CheckBox(this).apply { setTextColor(Color.rgb(38,50,47))
            text = "Resume — ပြီးထားတဲ့ အပိုင်းတွေ ကျော်သွားမယ် (limit သက်သာ)"
            isChecked = true
        }
        add(resumeCheck, 10)

        card("၄။ လုပ်မယ်")
        add(primaryButton("▶  အစအဆုံး တစ်ခါတည်း လုပ်မယ်") { startPipeline(PipelineService.ACTION_ALL) }, 12)
        add(row(
            button("1) Script ထုတ်") { startPipeline(PipelineService.ACTION_SCRIPT) },
            button("2) အသံထုတ်") { saveScriptEdits(showToast = false); startPipeline(PipelineService.ACTION_TTS) },
        ), 6)
        add(row(
            button("3) Video ပေါင်း") { startPipeline(PipelineService.ACTION_RENDER) },
            button("🔊 အသံစမ်း") { testVoice() },
        ), 6)
        add(button("⏹ ရပ်") { PipelineService.cancel(this) }, 6)

        statusText = label("အဆင်သင့်", 15f, bold = true).apply {
            setTextColor(Color.rgb(14, 124, 102))
        }
        add(statusText, 16)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
            progressTintList = ColorStateList.valueOf(Color.rgb(14, 124, 102))
            progressBackgroundTintList = ColorStateList.valueOf(Color.rgb(220, 230, 226))
        }
        add(progressBar, 4)

        card("၅။ Script ပြင်မယ်")
        add(label("မြင်ကွင်းအလိုက် — ပြင်ပြီးရင် သိမ်းပါ", 13f), 6)
        scriptEditor = EditText(this).apply {
            hint = "Script ထုတ်ပြီးရင် ဒီမှာ ပေါ်လာမယ်။ [[အပိုင်း …]] marker လိုင်းတွေကို မဖျက်ပါနဲ့။"
            gravity = Gravity.TOP
            minLines = 10
            textSize = 14f
            background = rounded(Color.rgb(250, 251, 248), 12f, Color.rgb(220, 230, 226))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setTextColor(Color.rgb(38, 50, 47))
            setHintTextColor(Color.rgb(140, 155, 150))
        }
        add(scriptEditor, 2)
        add(row(
            button("💾 Script သိမ်း") { saveScriptEdits(showToast = true) },
            button("↻ Script ပြန်ဖတ်") { loadScriptIntoEditor() },
        ), 6)

        openButton = button("🎞 ထုတ်ပြီးတဲ့ Video ဖွင့်") { openOutput() }
        openButton.visibility = View.GONE
        add(openButton, 10)

        card("Log")
        logText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextColor(Color.rgb(200, 230, 201))
            background = rounded(Color.rgb(16, 32, 28), 12f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minLines = 4
        }
        add(logText, 2)

        return ScrollView(this).apply { addView(root) }
    }

    private fun spinner(items: List<String>): Spinner = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity,
            android.R.layout.simple_spinner_dropdown_item, items)
        background = rounded(Color.rgb(244, 248, 246), 12f, Color.rgb(210, 224, 218))
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun rounded(color: Int, radiusDp: Float, strokeColor: Int? = null) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------------- settings ----------------
    private fun tintControls() {
        val teal = ColorStateList.valueOf(Color.rgb(14, 124, 102))
        listOf(speedSeek, pitchSeek, blurTopSeek, blurHeightSeek, subYSeek, subSizeSeek, previewSeek)
            .forEach { it.progressTintList = teal; it.thumbTintList = teal }
        listOf(blurCheck, subCheck, resumeCheck).forEach { it.buttonTintList = teal }
    }

    private fun restoreSettings() {
        tintControls()
        apiKeyInput.setText(Settings.apiKey(this))
        modelInput.setText(Settings.model(this))
        clipSpinner.setSelection(clipOptions.indexOf(Settings.clipMinutes(this)).coerceAtLeast(0))
        scriptModeSpinner.setSelection(Settings.scriptMode(this).coerceIn(0, 1))
        resSpinner.setSelection(resOptions.indexOf(Settings.resolution(this)).coerceAtLeast(0))
        voiceSpinner.setSelection(
            voiceOptions.indexOfFirst { it.second == Settings.voice(this) }.coerceAtLeast(0))
        speedSeek.progress = Settings.rate(this) + 50
        pitchSeek.progress = Settings.pitch(this) + 50
        resumeCheck.isChecked = Settings.resume(this)
        blurCheck.isChecked = Settings.blurEnabled(this)
        blurTopSeek.progress = (Settings.blurTop(this) * 100).toInt()
        blurHeightSeek.progress = (Settings.blurHeight(this) * 100).toInt()
        subCheck.isChecked = Settings.subtitleEnabled(this)
        subYSeek.progress = (Settings.subtitleY(this) * 100).toInt()
        subSizeSeek.progress = (Settings.subtitleSize(this) - 12).coerceIn(0, 20)
        syncOverlayFromControls()
        updateOverlayLabels()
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
        Settings.saveScriptMode(this, scriptModeSpinner.selectedItemPosition)
        Settings.saveOverlay(
            this,
            blurOn = blurCheck.isChecked,
            blurTop = blurTopSeek.progress / 100f,
            blurH = blurHeightSeek.progress.coerceAtLeast(3) / 100f,
            subOn = subCheck.isChecked,
            subY = subYSeek.progress / 100f,
            subSize = subSizeSeek.progress + 12,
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
        videoInfo?.let { info ->
            if (info.height > 0) {
                val aspect = info.width.toFloat() / info.height
                previewOverlay.videoAspect = aspect
                // Keep the original ratio: size the preview frame to the video.
                val frameWidth = resources.displayMetrics.widthPixels - dp(60)
                val frameHeight = (frameWidth / aspect).toInt().coerceIn(dp(180), dp(480))
                previewFrame.layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, frameHeight)
                    .apply { topMargin = dp(4) }
                previewFrame.requestLayout()
            }
            previewOverlay.invalidate()
        }
        runCatching {
            videoView.setVideoURI(uri)
            videoView.setOnPreparedListener { mp ->
                mp.isLooping = true
                videoView.seekTo(1000)
                startPreviewTicker()
            }
        }
        saveSettings()
        loadScriptIntoEditor()
    }

    private fun syncOverlayFromControls() {
        previewOverlay.blurEnabled = blurCheck.isChecked
        previewOverlay.blurTop = blurTopSeek.progress / 100f
        previewOverlay.blurHeight = blurHeightSeek.progress.coerceAtLeast(3) / 100f
        previewOverlay.subtitleEnabled = subCheck.isChecked
        previewOverlay.subtitleY = subYSeek.progress / 100f
        previewOverlay.subtitleSize = subSizeSeek.progress + 12
        previewOverlay.invalidate()
    }

    private fun updateOverlayLabels() {
        blurLabel.text = "Blur နေရာ: အပေါ်က ${blurTopSeek.progress}%  •  အမြင့်: ${blurHeightSeek.progress.coerceAtLeast(3)}%"
        subLabel.text = "စာတန်းနေရာ: အပေါ်က ${subYSeek.progress}%  •  စာလုံးအရွယ်: ${subSizeSeek.progress + 12}"
    }

    private fun togglePreview() {
        if (videoUri == null) { toast("Video အရင် ရွေးပါ"); return }
        if (videoView.isPlaying) {
            videoView.pause(); playButton.text = "▶ Preview ဖွင့်"
        } else {
            videoView.start(); playButton.text = "⏸ ရပ်"
            startPreviewTicker()
        }
    }

    private fun startPreviewTicker() {
        previewHandler.removeCallbacksAndMessages(null)
        previewHandler.post(object : Runnable {
            override fun run() {
                if (videoView.duration > 0) {
                    previewSeek.progress = videoView.currentPosition * 1000 / videoView.duration
                }
                if (videoView.isPlaying) previewHandler.postDelayed(this, 500)
            }
        })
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
        if (videoView.isPlaying) { videoView.pause(); playButton.text = "▶ Preview ဖွင့်" }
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
        // Don't show/edit a script made with a different clip length —
        // its scene times would not match the current setting.
        val savedConfig = store.readClipConfig()
        if (savedConfig == null || savedConfig.first != Settings.clipMinutes(this))
            return emptyList()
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
