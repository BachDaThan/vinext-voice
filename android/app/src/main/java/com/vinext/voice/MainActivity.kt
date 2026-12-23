package com.vinext.voice

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.os.BatteryManager
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors

/**
 * Control panel for the engine:
 *  - 1-tap jump to the system TTS settings (with the 2-step hint),
 *  - "Nghe thử" preset box — runs the REAL pipeline (route -> pronounce ->
 *    chunk -> code-switch -> G2P) and reports the plan; audio playback
 *    follows with the ONNX synthesizer (phase 3.2), which this screen
 *    states honestly instead of pretending to speak,
 *  - gear switch (Auto / Force Turbo / Force Nano) persisted for the
 *    service, with the live BatteryPolicy reason,
 *  - ModelStore rows: real sizes from the HF tree API, real download to
 *    filesDir, delete with the safe in-use semantics.
 *
 * Framework-only (Activity, no androidx) to keep the default APK free of
 * UI dependencies.
 */
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var store: ModelStore
    private lateinit var registry: VoiceRegistry
    private val executor = Executors.newFixedThreadPool(2)

    private lateinit var tvModeStatus: TextView
    private lateinit var tvTryResult: TextView
    private lateinit var etTryText: EditText
    private lateinit var llModels: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        store = ModelStore(File(filesDir, "models"))
        registry = VoiceRegistry.fromAssets(this)

        findViewById<Button>(R.id.btnOpenTtsSettings).setOnClickListener {
            openSystemTtsSettings()
        }
        findViewById<Button>(R.id.btnTry).setOnClickListener { runTryPipeline() }

        tvModeStatus = findViewById(R.id.tvModeStatus)
        tvTryResult = findViewById(R.id.tvTryResult)
        etTryText = findViewById(R.id.etTryText)
        llModels = findViewById(R.id.llModels)

        setupModeSwitch()
        refreshModeStatus()
        buildModelRows()
    }

    override fun onResume() {
        super.onResume()
        refreshModeStatus()
        refreshModelStates()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------ TTS settings

    private fun openSystemTtsSettings() {
        try {
            startActivity(Intent(Settings.ACTION_TTS_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            try {
                startActivity(Intent("com.android.settings.TTS_SETTINGS"))
            } catch (e2: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "Mở Cài đặt → Ngôn ngữ & đầu vào → Chuyển đổi văn bản thành giọng nói",
                    Toast.LENGTH_LONG,
                ).show()
            }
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

    private fun currentMode(): EngineMode =
        EngineMode.fromPref(prefs.getString(PREF_MODE, null))

    private fun batteryPct(): Int? {
        val bm = getSystemService(BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        return if (pct in 0..100) pct else null
    }

    private fun powerSaveOn(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        return pm?.isPowerSaveMode == true
    }

    private fun refreshModeStatus() {
        val mode = currentMode()
        val pct = batteryPct()
        tvModeStatus.text = getString(
            R.string.mode_status_fmt,
            BatteryPolicy.reason(mode, pct, powerSaveOn()),
        )
    }

    // --------------------------------------------------- try-it pipeline

    private fun runTryPipeline() {
        val text = etTryText.text.toString()
        if (text.isBlank()) {
            tvTryResult.text = getString(R.string.try_empty)
            return
        }
        tvTryResult.text = getString(R.string.try_running)
        executor.execute {
            val result = try {
                buildPipelineReport(text)
            } catch (t: Throwable) {
                getString(R.string.try_failed, t.message ?: t.javaClass.simpleName)
            }
            runOnUiThread { tvTryResult.text = result }
        }
    }

    private fun buildPipelineReport(text: String): String {
        val preset = when (findViewById<RadioGroup>(R.id.rgPresets).checkedRadioButtonId) {
            R.id.presetStory -> "story"
            R.id.presetMulti -> "multi"
            else -> "anime"
        }
        val expanded = Pronunciation.fromAssets(this).expand(text)
        val chunks = Chunker.chunkText(expanded)
        val segments = LanguageSegmenter.split(expanded)
        val g2p = SyllableTableG2p.fromAssets(this)

        // Route one voice per segment language (auto code-switch).
        val picks = segments.mapNotNull { span ->
            val lang = if (preset == "multi") span.lang else "vi"
            try {
                lang to Router.pickVoice(registry.jsonForRouting(), lang).getString("id")
            } catch (_: LookupError) {
                lang to "(không có giọng)"
            }
        }.distinct()

        // Phoneme estimate for the vi segments (G2P is live in this build).
        var phonemeChars = 0
        for (span in segments) {
            if (span.lang == "vi") phonemeChars += g2p.convert(span.text).length
        }

        val mode = currentMode()
        val tier = BatteryPolicy.choose(mode, batteryPct(), powerSaveOn())
        return getString(
            R.string.try_report,
            picks.joinToString(", ") { (l, v) -> "$l→$v" },
            segments.size,
            chunks.size,
            phonemeChars,
            tier.name,
        )
    }

    // ----------------------------------------------------- model store

    private fun buildModelRows() {
        llModels.removeAllViews()
        for ((engineId, repoId) in EngineCatalog.REPOS) {
            llModels.addView(buildRow(engineId, repoId))
        }
        for (packId in EngineCatalog.PACKS.keys) {
            llModels.addView(buildRow(packId, "voices/packs", "MIT"))
        }
        for (pending in EngineCatalog.PENDING) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 12, 0, 12)
            }
            row.addView(TextView(this).apply {
                text = getString(R.string.model_pending_fmt, pending.engineId, pending.note)
                textSize = 12f
            })
            llModels.addView(row)
        }
    }

    private fun buildRow(engineId: String, repoId: String): View {
        val license = registry.enginesLicense(engineId) ?: "Apache-2.0"
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 12, 0, 12)
        }
        val title = TextView(this).apply {
            text = getString(R.string.model_row_fmt, engineId, license, repoId)
            textSize = 14f
        }
        val state = TextView(this).apply {
            tag = "state_$engineId"
            textSize = 12f
        }
        val progress = TextView(this).apply {
            tag = "progress_$engineId"
            textSize = 11f
        }
        val action = Button(this).apply {
            tag = "action_$engineId"
            setOnClickListener { onModelAction(engineId, repoId, license, this) }
        }
        row.addView(title)
        row.addView(state)
        row.addView(progress)
        row.addView(action)
        row.tag = "row_$engineId"
        refreshRow(engineId, action, state)
        return row
    }

    private fun stateText(state: ModelStore.State): String = when (state) {
        ModelStore.State.NOT_DOWNLOADED -> getString(R.string.state_not_downloaded)
        ModelStore.State.DOWNLOADING -> getString(R.string.state_downloading)
        ModelStore.State.READY -> getString(R.string.state_ready)
        ModelStore.State.IN_USE -> getString(R.string.state_in_use)
        ModelStore.State.DELETING -> getString(R.string.state_deleting)
    }

    private fun refreshRow(engineId: String, action: Button, state: TextView) {
        val st = store.state(engineId)
        state.text = getString(
            R.string.state_fmt,
            stateText(st),
            EngineCatalog.formatSize(store.sizeBytes(engineId)),
        )
        action.text = when (st) {
            ModelStore.State.NOT_DOWNLOADED -> getString(R.string.action_download)
            ModelStore.State.DOWNLOADING -> getString(R.string.state_downloading)
            else -> getString(R.string.action_delete)
        }
        action.isEnabled = st != ModelStore.State.DOWNLOADING
    }

    private fun refreshModelStates() {
        for (i in 0 until llModels.childCount) {
            val row = llModels.getChildAt(i) as? LinearLayout ?: continue
            val tag = row.tag as? String ?: continue
            val engineId = tag.removePrefix("row_")
            val action = row.findViewWithTag<Button>("action_$engineId") ?: continue
            val state = row.findViewWithTag<TextView>("state_$engineId") ?: continue
            refreshRow(engineId, action, state)
        }
    }

    private fun onModelAction(
        engineId: String,
        repoId: String,
        license: String,
        action: Button,
    ) {
        val st = store.state(engineId)
        if (st == ModelStore.State.NOT_DOWNLOADED) {
            action.isEnabled = false
            action.text = getString(R.string.state_downloading)
            executor.execute {
                try {
                    val spec = if (EngineCatalog.PACKS.containsKey(engineId)) {
                        EngineCatalog.packSpec(engineId)
                    } else {
                        EngineCatalog.toSpec(engineId, license, repoId)
                    }
                    store.register(spec)
                    store.download(engineId) { done, total ->
                        runOnUiThread {
                            findViewWithTag<TextView>("progress_$engineId")?.text =
                                "${EngineCatalog.formatSize(done)} / " +
                                EngineCatalog.formatSize(total)
                        }
                    }
                    runOnUiThread {
                        Toast.makeText(
                            this, "$engineId: ${getString(R.string.state_ready)}",
                            Toast.LENGTH_SHORT,
                        ).show()
                        refreshModelStates()
                    }
                } catch (t: Throwable) {
                    runOnUiThread {
                        Toast.makeText(this, t.message ?: "download failed",
                            Toast.LENGTH_LONG).show()
                        refreshModelStates()
                    }
                }
            }
        } else {
            action.isEnabled = false
            executor.execute {
                // Safe delete: waits for in-use sessions (ModelStore contract)
                val wiped = store.delete(engineId)
                runOnUiThread {
                    Toast.makeText(
                        this,
                        if (wiped) "$engineId: đã xóa"
                        else "$engineId: đang phát — sẽ xóa khi ngừng",
                        Toast.LENGTH_LONG,
                    ).show()
                    refreshModelStates()
                }
            }
        }
    }

    companion object {
        const val PREFS_NAME = "vinext_voice"
        const val PREF_MODE = "mode"
    }
}
