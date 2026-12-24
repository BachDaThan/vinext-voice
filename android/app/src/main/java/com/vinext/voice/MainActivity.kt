package com.vinext.voice

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.vinext.voice.DeviceState.Companion.PREFS_NAME
import com.vinext.voice.DeviceState.Companion.PREF_MODE
import java.util.concurrent.Executors

/**
 * Control panel for the engine:
 *  - 1-tap jump to the system TTS settings (with the 2-step hint),
 *  - "Nghe thử": speaks the text with the chosen voice, through the same
 *    [SpeechEngine] the system service uses,
 *  - gear switch (auto / quality / fast) persisted for the service,
 *  - downloads: the three engines and the voice packs.
 *
 * Framework-only (Activity, no androidx) to keep the default APK free of
 * UI dependencies.
 */
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var engine: SpeechEngine
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var tvModeStatus: TextView
    private lateinit var tvTryResult: TextView
    private lateinit var etTryText: EditText
    private lateinit var btnTry: Button
    private lateinit var spVoice: Spinner
    private lateinit var llModels: LinearLayout

    private var shownVoices: List<SpeechVoice> = emptyList()

    @Volatile
    private var stopped = false
    private var speaking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        engine = SpeechEngine.get(this)

        tvModeStatus = findViewById(R.id.tvModeStatus)
        tvTryResult = findViewById(R.id.tvTryResult)
        etTryText = findViewById(R.id.etTryText)
        btnTry = findViewById(R.id.btnTry)
        spVoice = findViewById(R.id.spVoice)
        llModels = findViewById(R.id.llModels)

        findViewById<Button>(R.id.btnOpenTtsSettings).setOnClickListener {
            openSystemTtsSettings()
        }
        btnTry.setOnClickListener { if (speaking) stopped = true else speak() }

        setupModeSwitch()
        buildModelRows()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshTick)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshTick)
        super.onPause()
    }

    override fun onDestroy() {
        stopped = true
        executor.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------ TTS settings

    private fun openSystemTtsSettings() {
        try {
            // No public Settings constant exists for this screen.
            startActivity(Intent("com.android.settings.TTS_SETTINGS"))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "Mở Cài đặt → Ngôn ngữ & đầu vào → Chuyển đổi văn bản thành giọng nói",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    // ----------------------------------------------------- gear switch

    private fun setupModeSwitch() {
        val group = findViewById<RadioGroup>(R.id.rgMode)
        val saved = EngineMode.fromPref(prefs.getString(PREF_MODE, null))
        when (saved) {
            EngineMode.AUTO -> group.check(R.id.modeAuto)
            EngineMode.FORCE_TURBO -> group.check(R.id.modeTurbo)
            EngineMode.FORCE_NANO -> group.check(R.id.modeNano)
        }
        group.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.modeTurbo -> EngineMode.FORCE_TURBO
                R.id.modeNano -> EngineMode.FORCE_NANO
                else -> EngineMode.AUTO
            }
            prefs.edit().putString(PREF_MODE, mode.prefKey).apply()
            refreshModeStatus()
        }
    }

    private fun refreshModeStatus() {
        val device = DeviceState(this)
        val lines = arrayListOf(
            getString(
                when {
                    device.mode == EngineMode.FORCE_TURBO -> R.string.mode_status_quality
                    device.mode == EngineMode.FORCE_NANO -> R.string.mode_status_fast
                    !device.strong -> R.string.mode_status_auto_weak
                    device.tier == BatteryPolicy.Tier.NANO -> R.string.mode_status_auto_saving
                    else -> R.string.mode_status_auto
                },
            ),
        )
        val wanted =
            if (device.tier == BatteryPolicy.Tier.TURBO) EngineCatalog.TURBO else EngineCatalog.NANO
        if (engine.canSpeak(engine.defaultVoice) && !engine.ready(wanted)) {
            lines += getString(
                if (wanted == EngineCatalog.TURBO) R.string.mode_needs_turbo else R.string.mode_needs_nano,
            )
        }
        tvModeStatus.text = lines.joinToString("\n")
    }

    // ------------------------------------------------------------ try it

    private fun speak() {
        val text = etTryText.text.toString()
        if (text.isBlank()) {
            tvTryResult.setText(R.string.try_empty)
            return
        }
        val voice = shownVoices.getOrNull(spVoice.selectedItemPosition) ?: engine.defaultVoice
        val device = DeviceState(this)
        stopped = false
        speaking = true
        btnTry.setText(R.string.try_stop)
        tvTryResult.setText(R.string.try_running)
        executor.execute {
            val sink = AudioTrackSink { stopped }
            val message = try {
                val outcome = engine.speak(
                    text, voice, sink,
                    tier = device.tier,
                    adaptive = device.mode == EngineMode.AUTO,
                    stopped = { stopped },
                )
                sink.finish()
                when (outcome) {
                    SpeechEngine.Outcome.MODEL_MISSING -> getString(R.string.try_no_model)
                    else -> ""
                }
            } catch (t: Throwable) {
                stopped = true
                sink.finish()
                getString(R.string.try_failed, t.message ?: t.javaClass.simpleName)
            }
            runOnUiThread {
                speaking = false
                btnTry.setText(R.string.try_button)
                tvTryResult.text = message
            }
        }
    }

    private fun refreshVoices() {
        // Only what can speak now; everything before the first download.
        val all = engine.voices()
        val voices = all.filter(engine::canSpeak).ifEmpty { all }
        if (voices.map { it.id } == shownVoices.map { it.id }) return
        val selected = shownVoices.getOrNull(spVoice.selectedItemPosition)?.id
            ?: engine.defaultVoice.id
        shownVoices = voices
        spVoice.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, voices.map(::label),
        )
        spVoice.setSelection(voices.indexOfFirst { it.id == selected }.coerceAtLeast(0))
    }

    private fun label(voice: SpeechVoice): String {
        val e = voice.entry
        val engineName = when (e.engine) {
            EngineCatalog.TURBO -> "Turbo"
            EngineCatalog.NANO -> "Nano"
            else -> e.lang
        }
        return "${e.name} ($engineName) · ${e.description.ifEmpty { e.style.orEmpty() }}"
    }

    // --------------------------------------------------------- downloads

    private class Row(val id: String, val state: TextView, val action: Button)

    private val rows = ArrayList<Row>()

    private fun buildModelRows() {
        for (id in EngineCatalog.ENGINES) {
            addRow(
                id,
                getString(
                    when (id) {
                        EngineCatalog.NANO -> R.string.model_nano
                        EngineCatalog.TURBO -> R.string.model_turbo
                        else -> R.string.model_kokoro
                    },
                ),
            )
        }
        for (id in EngineCatalog.PACKS.keys) {
            val name = id.removePrefix("pack_")
            addRow(id, getString(if (id == "pack_intl") R.string.model_pack_intl else R.string.model_pack_fmt, name))
        }
    }

    private fun addRow(id: String, title: String) {
        val state = TextView(this).apply { textSize = 12f }
        val action = Button(this)
        val row = Row(id, state, action)
        action.setOnClickListener { onModelAction(row) }
        rows += row
        llModels.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 12, 0, 12)
                addView(TextView(context).apply { text = title; textSize = 14f })
                addView(state)
                addView(action)
            },
        )
    }

    /** Downloads run in [SpeechEngine] and outlive this screen: poll them. */
    private val refreshTick = object : Runnable {
        override fun run() {
            rows.forEach(::refreshRow)
            refreshVoices()
            refreshModeStatus()
            handler.postDelayed(this, 500)
        }
    }

    private fun refreshRow(row: Row) {
        val st = engine.store.state(row.id)
        val downloading = engine.downloading(row.id)
        row.state.text = when {
            downloading -> {
                val (done, total) = engine.store.progress(row.id)
                getString(
                    R.string.state_downloading_fmt,
                    EngineCatalog.formatSize(done), EngineCatalog.formatSize(total),
                )
            }
            st == ModelStore.State.DELETING -> getString(R.string.state_deleting)
            st == ModelStore.State.NOT_DOWNLOADED ->
                engine.downloadError(row.id)?.let { getString(R.string.state_failed_fmt, it) }
                    ?: getString(R.string.state_not_downloaded)
            else -> getString(
                if (st == ModelStore.State.IN_USE) R.string.state_in_use_fmt
                else R.string.state_ready_fmt,
                EngineCatalog.formatSize(engine.store.sizeBytes(row.id)),
            )
        }
        row.action.setText(
            if (st == ModelStore.State.NOT_DOWNLOADED || downloading) R.string.action_download
            else R.string.action_delete,
        )
        row.action.isEnabled = !downloading && st != ModelStore.State.DELETING
    }

    private fun onModelAction(row: Row) {
        if (engine.store.state(row.id) == ModelStore.State.NOT_DOWNLOADED) {
            engine.download(row.id)
        } else {
            // Waits for a session that is speaking (ModelStore contract).
            Thread { engine.store.delete(row.id) }.start()
        }
        refreshRow(row)
    }
}
