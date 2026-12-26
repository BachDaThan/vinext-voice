package com.vinext.voice

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import com.vinext.voice.DeviceState.Companion.PREFS_NAME
import com.vinext.voice.DeviceState.Companion.PREF_MODE
import com.vinext.voice.VoiceFilter.Chip
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Control panel for the engine, in two pages:
 *  - the voices: search, quick filters, a tap speaks the text with a voice
 *    through the same [SpeechEngine] the system service uses;
 *  - the setup: system TTS settings, permission to read in the background,
 *    gear switch (auto / quality / fast), downloads of engines and packs.
 *
 * Whatever reads files or asks other processes runs in [background] and comes
 * back as a [Snapshot], so that typing and scrolling never wait for it. The
 * filter itself runs on the UI thread: it takes less than a millisecond.
 *
 * RecyclerView is the only UI library; a ListView cannot tell one changed row
 * from a changed list.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var engine: SpeechEngine
    private val player = Executors.newSingleThreadExecutor()
    private val background = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var tvModeStatus: TextView
    private lateinit var tvTryResult: TextView
    private lateinit var tvFound: TextView
    private lateinit var tvBackground: TextView
    private lateinit var etTryText: EditText
    private lateinit var etSearch: EditText
    private lateinit var btnBackground: Button
    private lateinit var tvBackgroundOff: TextView
    private lateinit var btnFilter: Button
    private lateinit var btnAllPacks: Button
    private lateinit var rgTab: RadioGroup
    private lateinit var rvVoices: RecyclerView

    // Mini player (preview): waveform from real PCM peaks + real TTFA badge.
    private lateinit var miniPlayer: View
    private lateinit var miniPlayerTitle: TextView
    private lateinit var miniPlayerTtfa: TextView
    private lateinit var waveformView: WaveformView
    private val amplitudeBuckets = AmplitudeBuckets()
    private var currentCard: VoiceCard? = null

    // Setup toggles: auto-casting + anime tone-color reference clip.
    private lateinit var chkAutoCast: CheckBox
    private lateinit var chkToneColor: CheckBox
    private lateinit var tvToneClipStatus: TextView

    private val adapter = VoiceListAdapter(::onVoiceTap)
    private var cards: List<VoiceCard> = emptyList()
    private var filter = VoiceFilter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        engine = SpeechEngine.get(this)

        tvModeStatus = findViewById(R.id.tvModeStatus)
        tvTryResult = findViewById(R.id.tvTryResult)
        tvFound = findViewById(R.id.tvFound)
        tvBackground = findViewById(R.id.tvBackground)
        etTryText = findViewById(R.id.etTryText)
        etSearch = findViewById(R.id.etSearch)
        btnBackground = findViewById(R.id.btnBackground)
        tvBackgroundOff = findViewById(R.id.tvBackgroundOff)
        btnFilter = findViewById(R.id.btnFilter)
        btnAllPacks = findViewById(R.id.btnAllPacks)
        rgTab = findViewById(R.id.rgTab)
        rvVoices = findViewById(R.id.rvVoices)
        miniPlayer = findViewById(R.id.miniPlayer)
        miniPlayerTitle = findViewById(R.id.miniPlayerTitle)
        miniPlayerTtfa = findViewById(R.id.miniPlayerTtfa)
        waveformView = findViewById(R.id.waveformView)
        chkAutoCast = findViewById(R.id.chkAutoCast)
        chkToneColor = findViewById(R.id.chkToneColor)
        tvToneClipStatus = findViewById(R.id.tvToneClipStatus)
        findViewById<Button>(R.id.btnMiniStop).setOnClickListener {
            currentCard?.let(::onVoiceTap) // second tap on the playing voice stops it
        }

        savedInstanceState?.let(::restoreFilter)
        // Nothing can speak yet: begin with the downloads.
        if (savedInstanceState == null && EngineCatalog.ENGINES.none(engine::ready)) {
            rgTab.check(R.id.tabSetup)
        }
        rgTab.setOnCheckedChangeListener { _, _ -> showPage() }
        showPage()

        findViewById<Button>(R.id.btnOpenTtsSettings).setOnClickListener { openSystemTtsSettings() }
        btnBackground.setOnClickListener { allowBackground() }
        tvBackgroundOff.setOnClickListener { allowBackground() }
        setupVoiceList()
        setupModeSwitch()
        setupQuickModes()
        setupCastToggles()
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
        playback?.cancel()
        val retention = synchronized(previewLock) {
            val old = previewRetention
            previewRetention = null
            old
        }
        retention?.close()
        player.shutdown()
        background.shutdown()
        super.onDestroy()
    }

    private fun showPage() {
        val setup = rgTab.checkedRadioButtonId == R.id.tabSetup
        findViewById<View>(R.id.pageSetup).visibility = if (setup) View.VISIBLE else View.GONE
        findViewById<View>(R.id.pageVoices).visibility = if (setup) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------ system screens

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

    /** First the notification question (Android 13), then the battery one. */
    private fun allowBackground() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } else {
            askBatteryExemption()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        // Reading works without the notification too: go on either way.
        if (requestCode == REQUEST_NOTIFICATIONS) askBatteryExemption()
    }

    private fun askBatteryExemption() {
        if (Build.VERSION.SDK_INT < 23) return
        val ask = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        try {
            startActivity(if (ignoresBatteryLimits()) Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) else ask)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "Mở Cài đặt → Pin → ViNext Voice → Không hạn chế", Toast.LENGTH_LONG).show()
        }
    }

    /** Before Android 6 there is nothing to be exempted from. */
    private fun ignoresBatteryLimits(): Boolean = Build.VERSION.SDK_INT < 23 ||
        (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    // ----------------------------------------------------- gear switch

    private var syncingModes = false

    private fun setupModeId(mode: EngineMode): Int = when (mode) {
        EngineMode.AUTO -> R.id.modeAuto
        EngineMode.FORCE_VIZIPVOICE -> R.id.modeQuality
        EngineMode.FORCE_PIPER -> R.id.modeFast
        EngineMode.BATTERY_SAVER -> R.id.modeBatterySaver
    }

    private fun quickModeId(mode: EngineMode): Int? = when (mode) {
        EngineMode.AUTO -> R.id.quickBalanced
        EngineMode.FORCE_PIPER -> R.id.quickHighSpeed
        EngineMode.BATTERY_SAVER -> R.id.quickBatterySaver
        // Quality remains available on Setup; do not mislabel it as Balanced.
        EngineMode.FORCE_VIZIPVOICE -> null
    }

    private fun syncModeViews(mode: EngineMode) {
        syncingModes = true
        try {
            findViewById<RadioGroup>(R.id.rgMode).let { group ->
                group.check(setupModeId(mode))
            }
            findViewById<RadioGroup>(R.id.rgQuickMode).let { group ->
                val id = quickModeId(mode)
                if (id == null) group.clearCheck() else group.check(id)
            }
        } finally {
            syncingModes = false
        }
    }

    private fun selectMode(mode: EngineMode) {
        if (syncingModes) return
        prefs.edit().putString(PREF_MODE, mode.prefKey).apply()
        syncModeViews(mode)
        refresh()
    }

    private fun setupModeSwitch() {
        val group = findViewById<RadioGroup>(R.id.rgMode)
        syncModeViews(EngineMode.fromPref(prefs.getString(PREF_MODE, null)))
        group.setOnCheckedChangeListener { _, checkedId ->
            if (syncingModes) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                R.id.modeQuality -> EngineMode.FORCE_VIZIPVOICE
                R.id.modeFast -> EngineMode.FORCE_PIPER
                R.id.modeBatterySaver -> EngineMode.BATTERY_SAVER
                else -> EngineMode.AUTO
            }
            selectMode(mode)
        }
    }

    private fun setupQuickModes() {
        findViewById<RadioGroup>(R.id.rgQuickMode).setOnCheckedChangeListener { _, checkedId ->
            if (syncingModes) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                R.id.quickHighSpeed -> EngineMode.FORCE_PIPER
                R.id.quickBatterySaver -> EngineMode.BATTERY_SAVER
                else -> EngineMode.AUTO
            }
            selectMode(mode)
        }
    }

    private fun modeStatus(): String {
        val device = DeviceState(this)
        val lines = arrayListOf(
            getString(
                when {
                    device.mode == EngineMode.FORCE_VIZIPVOICE -> R.string.mode_status_quality
                    device.mode == EngineMode.FORCE_PIPER -> R.string.mode_status_fast
                    device.mode == EngineMode.BATTERY_SAVER -> R.string.mode_status_battery_saver
                    !device.strong -> R.string.mode_status_auto_weak
                    device.hot -> R.string.mode_status_auto_hot
                    device.tier == BatteryPolicy.Tier.PIPER -> R.string.mode_status_auto_saving
                    else -> R.string.mode_status_auto
                },
            ),
        )
        val wanted =
            if (device.tier == BatteryPolicy.Tier.VIZIPVOICE) EngineCatalog.VIZIPVOICE else EngineCatalog.PIPER
        if (engine.canSpeak(engine.defaultVoice) && !engine.ready(wanted)) {
            lines += getString(
                if (wanted == EngineCatalog.VIZIPVOICE) R.string.mode_needs_vizipvoice else R.string.mode_needs_piper,
            )
        }
        return lines.joinToString("\n")
    }

    // -------------------------------------------------------- voice list

    private fun setupVoiceList() {
        rvVoices.layoutManager = LinearLayoutManager(this)
        rvVoices.setHasFixedSize(true)
        rvVoices.itemAnimator = null
        rvVoices.adapter = adapter

        btnFilter.setOnClickListener { openFilterSheet() }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = setFilter(filter.copy(query = s?.toString().orEmpty()))
        })
        showFilter()
    }

    /** All filters live in a bottom sheet now (Hạng mục 2). */
    private fun openFilterSheet() {
        val sheet = VoiceFilterSheet()
        sheet.initialFilter = filter
        sheet.cardsProvider = { cards }
        sheet.packTitleProvider = { packId ->
            engine.registry.packs.firstOrNull { it.id == packId }?.title
        }
        sheet.onFilterChanged = { setFilter(it) }
        sheet.show(supportFragmentManager, "voice-filter")
    }

    private fun setFilter(new: VoiceFilter) {
        if (new == filter) return
        filter = new
        showFilter()
        rvVoices.scrollToPosition(0)
    }

    private fun showFilter() {
        val active = filter.activeCount()
        btnFilter.text = if (active > 0) getString(R.string.filter_button_fmt, active) else getString(R.string.filter_button)
        val found = filter.apply(cards)
        adapter.show(found)
        tvFound.text =
            if (found.isEmpty() && cards.isNotEmpty()) getString(R.string.voices_none)
            else getString(R.string.voices_found_fmt, found.size, cards.size)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArray(STATE_CHIPS, filter.chips.map { it.name }.toTypedArray())
        outState.putStringArray(STATE_FILTER, arrayOf(filter.region, filter.style, filter.pack))
    }

    /** The search text comes back with its EditText. */
    private fun restoreFilter(state: Bundle) {
        val names = state.getStringArray(STATE_CHIPS).orEmpty()
        val (region, style, pack) = state.getStringArray(STATE_FILTER) ?: arrayOf<String?>(null, null, null)
        filter = VoiceFilter("", Chip.values().filterTo(LinkedHashSet()) { it.name in names }, region, style, pack)
    }

    // ------------------------------------------------------------ try it

    /** One tap on a voice. Each has its own flag: a new one must not revive the old. */
    private class Playback(val voice: String) {
        val stopped = AtomicBoolean(false)

        @Volatile
        var sink: AudioTrackSink? = null

        fun cancel() {
            stopped.set(true)
            sink?.cancel()
        }
    }

    @Volatile
    private var playback: Playback? = null
    private val previewLock = Any()
    private var previewRetention: AutoCloseable? = null

    @Volatile
    private var ttfaMeasuring = false

    /** ~10 fps waveform refresh while a preview plays; self-terminating. */
    private val waveformTick = object : Runnable {
        override fun run() {
            if (playback == null) return
            waveformView.setLevels(amplitudeBuckets)
            handler.postDelayed(this, 100)
        }
    }

    private fun showMiniPlayer(card: VoiceCard) {
        miniPlayerTitle.text = card.title
        miniPlayerTtfa.visibility = View.GONE
        amplitudeBuckets.reset()
        waveformView.clear()
        miniPlayer.visibility = View.VISIBLE
        miniPlayer.post {
            val slide = miniPlayer.height.toFloat()
            miniPlayer.translationY = slide
            miniPlayer.animate().translationY(0f).setDuration(180).start()
        }
        handler.removeCallbacks(waveformTick)
        handler.post(waveformTick)
    }

    private fun hideMiniPlayer() {
        handler.removeCallbacks(waveformTick)
        if (miniPlayer.visibility != View.VISIBLE) return
        miniPlayer.animate().translationY(miniPlayer.height.toFloat()).setDuration(150)
            .withEndAction {
                miniPlayer.visibility = View.GONE
                miniPlayer.translationY = 0f
            }.start()
    }

    private fun onVoiceTap(card: VoiceCard) {
        val before = playback
        before?.cancel()
        if (before?.voice == card.id) {
            hideMiniPlayer()
            return // the second tap stops
        }

        val run = Playback(card.id)
        val previousRetention = synchronized(previewLock) {
            playback = run
            val old = previewRetention
            previewRetention = null
            old
        }
        previousRetention?.close()
        ttfaMeasuring = true
        currentCard = card
        adapter.mark(card.id)
        tvTryResult.setText(R.string.try_running)
        showMiniPlayer(card)
        val text = etTryText.text.toString().ifBlank { sample(card) }
        player.execute {
            val message = if (run.stopped.get()) "" else speak(card.voice, text, run)
            runOnUiThread {
                if (playback !== run) return@runOnUiThread
                playback = null
                ttfaMeasuring = false
                adapter.mark(null)
                tvTryResult.text = message
                hideMiniPlayer()
            }
        }
    }

    /** Retain the post-fallback engine only while this preview is current.
     *  Lease creation stays inside the lock so a stale callback cannot
     *  overwrite a newer preview's owner before it is rejected. */
    private fun retainPreview(run: Playback, engineId: String) {
        var previous: AutoCloseable? = null
        var accepted = false
        synchronized(previewLock) {
            if (playback === run && !run.stopped.get()) {
                val next = engine.retainPreview(engineId)
                previous = previewRetention
                previewRetention = next
                accepted = true
            }
        }
        if (accepted) previous?.close()
    }

    /** Runs on [player]; returns what to tell the user. */
    private fun speak(voice: SpeechVoice, text: String, run: Playback): String {
        val device = DeviceState(this)
        val sink = AudioTrackSink(
            run.stopped::get,
            audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager,
            lowLatencyAllowed = device.strong && !device.powerSave && !device.hot,
            lowLatencyFeature = packageManager.hasSystemFeature(PackageManager.FEATURE_AUDIO_LOW_LATENCY),
        )
        sink.levels = amplitudeBuckets
        run.sink = sink
        return try {
            val outcome = engine.speak(
                text, voice, sink,
                tier = device.tier,
                adaptive = device.mode.adaptive,
                onEngineSelected = { engineId -> retainPreview(run, engineId) },
                stopped = run.stopped::get,
                autoCast = device.autoCast,
                toneColorRefPcm = device.toneColorRefPcm16(engine.baseSampleRate(voice.engine)),
            )
            sink.finish()
            if (outcome == SpeechEngine.Outcome.MODEL_MISSING) getString(R.string.try_no_model) else ""
        } catch (t: Throwable) {
            run.cancel()
            sink.finish()
            getString(R.string.try_failed, t.message ?: t.javaClass.simpleName)
        } finally {
            run.sink = null
        }
    }

    private fun sample(card: VoiceCard): String = when (card.voice.entry.lang.substringBefore('-')) {
        "vi" -> "Xin chào, tôi là ${card.title}. Đêm nay trăng sáng, để tôi kể bạn nghe một câu chuyện."
        "en" -> "Hello there. It is a quiet night, so let me tell you a story."
        "ja" -> "こんばんは。静かな夜ですね。一つ、お話をしましょう。"
        "zh" -> "你好。今晚月色很美，我来给你讲一个故事。"
        "es" -> "Hola. Es una noche tranquila, así que te contaré una historia."
        "fr" -> "Bonsoir. La nuit est calme, je vais vous raconter une histoire."
        "it" -> "Buonasera. È una notte tranquilla, ti racconto una storia."
        "pt" -> "Olá. A noite está calma, vou contar uma história para você."
        else -> "नमस्ते। आज की रात शांत है, मैं आपको एक कहानी सुनाता हूँ।"
    }

    // ------------------------------------------------- auto-cast / tone-color

    private val toneClipPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) copyToneClip(uri)
    }

    private fun setupCastToggles() {
        val device = DeviceState(this)
        chkAutoCast.isChecked = device.autoCast
        chkAutoCast.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(DeviceState.PREF_AUTOCAST, checked).apply()
        }
        chkToneColor.isChecked = device.toneColor
        chkToneColor.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(DeviceState.PREF_TONE_COLOR, checked).apply()
        }
        findViewById<Button>(R.id.btnToneClip).setOnClickListener {
            toneClipPicker.launch("audio/*")
        }
        refreshToneClipStatus()
    }

    private fun refreshToneClipStatus() {
        val ref = File(filesDir, DeviceState.TONE_REF_NAME)
        if (!ref.isFile) {
            tvToneClipStatus.setText(R.string.tone_missing)
            return
        }
        // Decode off the UI thread to report the real validated duration.
        background.execute {
            val status = try {
                getString(R.string.tone_ready_fmt, AnimeToneColor.loadWav(ref, 24_000).seconds)
            } catch (t: Throwable) {
                "Clip lỗi: ${t.message ?: t.javaClass.simpleName}"
            }
            runOnUiThread { tvToneClipStatus.text = status }
        }
    }

    /** Copy the picked clip to filesDir, validate as WAV, then atomically keep it. */
    private fun copyToneClip(uri: Uri) {
        background.execute {
            val tmp = File(filesDir, DeviceState.TONE_REF_NAME + ".tmp")
            val dest = File(filesDir, DeviceState.TONE_REF_NAME)
            var status: String = getString(R.string.tone_missing)
            try {
                val input = contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("không mở được clip")
                input.use { stream -> tmp.outputStream().use { stream.copyTo(it) } }
                val clip = AnimeToneColor.loadWav(tmp, 24_000) // validates WAV + 3-8s
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                status = getString(R.string.tone_ready_fmt, clip.seconds)
            } catch (t: Throwable) {
                tmp.delete()
                status = "Clip lỗi: ${t.message ?: t.javaClass.simpleName}"
            }
            runOnUiThread { tvToneClipStatus.text = status }
        }
    }

    // --------------------------------------------------------- downloads

    private enum class Action(val text: Int) {
        DOWNLOAD(R.string.action_download),
        UPDATE(R.string.action_update),
        CANCEL(R.string.action_cancel),
        DELETE(R.string.action_delete),
    }

    private class Row(val id: String, val pack: RegistryPack?, val state: TextView, val button: Button) {
        var action = Action.DOWNLOAD
    }

    private val rows = ArrayList<Row>()

    private fun buildModelRows() {
        val models = findViewById<LinearLayout>(R.id.llModels)
        for (id in EngineCatalog.ENGINES) {
            val title = when (id) {
                EngineCatalog.PIPER -> R.string.model_piper
                EngineCatalog.VIZIPVOICE -> R.string.model_vizipvoice
                else -> R.string.model_kokoro
            }
            addRow(models, id, null, getString(title))
        }
        val packs = engine.registry.packs
        findViewById<TextView>(R.id.tvPacks).text =
            getString(R.string.packs_title, packs.size, packs.sumOf { it.count })
        val list = findViewById<LinearLayout>(R.id.llPacks)
        for (pack in packs) {
            val title = if (pack.genre == "intl") R.string.model_pack_intl_fmt else R.string.model_pack_fmt
            addRow(list, pack.id, pack, getString(title, pack.title, pack.count))
        }
        btnAllPacks.setOnClickListener {
            rows.filter { it.pack != null && (it.action == Action.DOWNLOAD || it.action == Action.UPDATE) }
                .forEach { engine.enqueueDownload(this@MainActivity, it.id) }
            refresh()
        }
    }

    private fun addRow(parent: LinearLayout, id: String, pack: RegistryPack?, title: String) {
        val row = Row(id, pack, TextView(this).apply { textSize = 12f }, Button(this))
        row.button.setText(row.action.text)
        row.button.setOnClickListener {
            when (row.action) {
                // Explicit tap only -> durable WorkManager download (Range resume).
                Action.DOWNLOAD, Action.UPDATE -> engine.enqueueDownload(this@MainActivity, id)
                // Cancels the work and, via ModelStore, waits for a speaking session.
                Action.CANCEL, Action.DELETE -> engine.cancelEnqueuedDownload(this@MainActivity, id)
            }
            refresh()
        }
        rows += row
        parent.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 12, 0, 12)
                addView(TextView(context).apply { text = title; textSize = 14f })
                addView(row.state)
                addView(row.button)
            },
        )
    }

    // ----------------------------------------------------------- refresh

    private class RowState(val text: String, val action: Action, val enabled: Boolean)

    /** What the screen shows, collected outside the UI thread. */
    private class Snapshot(
        val version: Long,
        val cards: List<VoiceCard>?, // null: as before
        val rows: List<RowState>,
        val mode: String,
        val batteryFree: Boolean,
        val ttfa: Long?,
        val measuringTtfa: Boolean,
    )

    private var shownVersion = -1L
    private var refreshing = false

    /** Downloads run in [SpeechEngine] and outlive this screen: poll them. */
    private val refreshTick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 500)
        }
    }

    private fun refresh() {
        if (refreshing || background.isShutdown) return
        refreshing = true
        val shown = shownVersion
        background.execute {
            val snapshot = snapshot(shown)
            runOnUiThread {
                refreshing = false
                if (!isDestroyed) show(snapshot)
            }
        }
    }

    private fun snapshot(shown: Long): Snapshot {
        val version = engine.store.version // before the voices, so a change is seen next time
        val cards = if (version == shown) {
            null
        } else {
            engine.voices().map { VoiceCard(it, engine.packOf(it)) }.sortedBy { it.foreign } // Vietnamese first
        }
        return Snapshot(
            version, cards, rows.map(::rowState), modeStatus(), ignoresBatteryLimits(),
            engine.lastTtfaMillis(), ttfaMeasuring,
        )
    }

    private fun rowState(row: Row): RowState {
        val state = engine.store.state(row.id)
        val size = { EngineCatalog.formatSize(engine.store.sizeBytes(row.id)) }
        return when {
            state == ModelStore.State.DELETING ->
                RowState(getString(R.string.state_deleting), Action.DELETE, enabled = false)
            engine.downloading(row.id) -> {
                val (done, total) = engine.store.progress(row.id)
                // "? / ?" told the user nothing; show what has arrived until
                // the size is known.
                val text = if (total > 0) {
                    getString(
                        R.string.state_downloading_fmt,
                        EngineCatalog.formatSize(done), EngineCatalog.formatSize(total),
                    )
                } else {
                    getString(R.string.state_downloading_unknown_fmt, EngineCatalog.formatSize(done))
                }
                RowState(text, Action.CANCEL, enabled = true)
            }
            state == ModelStore.State.IN_USE ->
                RowState(getString(R.string.state_in_use_fmt, size()), Action.DELETE, enabled = true)
            state != ModelStore.State.READY -> {
                val error = engine.downloadError(row.id)
                val text = if (error == null) getString(R.string.state_not_downloaded) else getString(R.string.state_failed_fmt, error)
                RowState(text, Action.DOWNLOAD, enabled = true)
            }
            row.pack != null && engine.outdated(row.pack) ->
                RowState(getString(R.string.state_outdated), Action.UPDATE, enabled = true)
            else -> RowState(getString(R.string.state_ready_fmt, size()), Action.DELETE, enabled = true)
        }
    }

    /** Only touches what changed: a setText lays the whole page out again. */
    private fun show(s: Snapshot) {
        for ((row, state) in rows.zip(s.rows)) {
            setText(row.state, state.text)
            setText(row.button, getString(state.action.text))
            row.action = state.action
            row.button.isEnabled = state.enabled
        }
        btnAllPacks.isEnabled =
            rows.any { it.pack != null && (it.action == Action.DOWNLOAD || it.action == Action.UPDATE) }
        setText(tvModeStatus, s.mode)
        // TTFA badge exists only with a real measurement (or while measuring);
        // never a fabricated number.
        when {
            s.ttfa != null -> {
                miniPlayerTtfa.visibility = View.VISIBLE
                setText(miniPlayerTtfa, getString(R.string.ttfa_fmt, s.ttfa))
            }
            s.measuringTtfa -> {
                miniPlayerTtfa.visibility = View.VISIBLE
                setText(miniPlayerTtfa, getString(R.string.ttfa_measuring))
            }
            else -> miniPlayerTtfa.visibility = View.GONE
        }
        btnBackground.isEnabled = !s.batteryFree
        setText(tvBackground, getString(if (s.batteryFree) R.string.background_allowed else R.string.background_hint))
        if (s.cards != null) {
            shownVersion = s.version
            cards = s.cards
            showFilter()
        }
        // Without it, Android 12+ refuses the foreground service: ReadingState.
        val warn = !s.batteryFree && Build.VERSION.SDK_INT >= 31 && cards.isNotEmpty()
        tvBackgroundOff.visibility = if (warn) View.VISIBLE else View.GONE
    }

    private fun setText(view: TextView, text: String) {
        if (view.text.toString() != text) view.text = text
    }

    private companion object {
        const val REQUEST_NOTIFICATIONS = 1
        const val STATE_CHIPS = "chips"
        const val STATE_FILTER = "filter"

    }
}
