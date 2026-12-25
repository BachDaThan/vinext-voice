package com.vinext.voice

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.vinext.voice.VoiceFilter.Chip

/**
 * All voice filters in one bottom sheet (Hạng mục 2): quick chips, region,
 * style and pack live here behind the Filter button (with an active-count
 * badge) instead of permanently occupying the voices page.
 *
 * Changes apply live through [onFilterChanged] (MainActivity.setFilter owns
 * the canonical filter); [initialFilter] seeds the working copy, the search
 * query is preserved untouched.
 */
class VoiceFilterSheet : BottomSheetDialogFragment() {

    var initialFilter: VoiceFilter = VoiceFilter()
    var cardsProvider: () -> List<VoiceCard> = { emptyList() }
    var packTitleProvider: (String?) -> String? = { null }
    var onFilterChanged: ((VoiceFilter) -> Unit)? = null

    private var working: VoiceFilter = VoiceFilter()
    private val chipViews = LinkedHashMap<Chip?, CheckBox>()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.sheet_voice_filter, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        working = initialFilter

        val row = view.findViewById<LinearLayout>(R.id.sheetChips)
        for ((chip, textRes) in CHIPS) {
            val box = layoutInflater.inflate(R.layout.chip, row, false) as CheckBox
            box.setText(textRes)
            box.setOnCheckedChangeListener { _, _ ->
                working = if (chip == null) {
                    working.copy(chips = emptySet())
                } else {
                    working.toggle(chip)
                }
                applyWorking()
            }
            chipViews[chip] = box
            row.addView(box)
        }

        view.findViewById<Button>(R.id.sheetBtnRegion).setOnClickListener {
            choose(R.string.filter_region, VoiceCard.REGIONS.toList()) { value ->
                working = working.copy(region = value)
                applyWorking()
            }
        }
        view.findViewById<Button>(R.id.sheetBtnStyle).setOnClickListener {
            val styles = working.copy(style = null).apply(cardsProvider()).mapNotNull { it.style }.distinct().sorted()
            choose(R.string.filter_style, styles.map { it to it }) { value ->
                working = working.copy(style = value)
                applyWorking()
            }
        }
        view.findViewById<Button>(R.id.sheetBtnPack).setOnClickListener {
            val packs = cardsProvider().mapNotNull { it.pack }.distinct()
            choose(R.string.filter_pack, packs.map { it.id to it.title }) { value ->
                working = working.copy(pack = value)
                applyWorking()
            }
        }
        view.findViewById<Button>(R.id.sheetBtnReset).setOnClickListener {
            working = working.copy(chips = emptySet(), region = null, style = null, pack = null)
            applyWorking()
        }
        view.findViewById<Button>(R.id.sheetBtnDone).setOnClickListener { dismiss() }
        syncViews()
    }

    private fun applyWorking() {
        syncViews()
        onFilterChanged?.invoke(working)
    }

    private fun syncViews() {
        for ((chip, box) in chipViews) {
            val checked = if (chip == null) working.chips.isEmpty() else chip in working.chips
            if (box.isChecked != checked) {
                // Listener fires on setChecked too; it re-applies the same
                // working filter, which MainActivity dedupes by equality.
                box.isChecked = checked
            }
        }
        view?.findViewById<Button>(R.id.sheetBtnRegion)?.text =
            VoiceCard.REGIONS[working.region] ?: getString(R.string.filter_region)
        view?.findViewById<Button>(R.id.sheetBtnStyle)?.text =
            working.style ?: getString(R.string.filter_style)
        view?.findViewById<Button>(R.id.sheetBtnPack)?.text =
            packTitleProvider(working.pack) ?: getString(R.string.filter_pack)
    }

    /** One of [options] (value to text), or null for all. Mirrors MainActivity.choose. */
    private fun choose(title: Int, options: List<Pair<String, String>>, chosen: (String?) -> Unit) {
        val texts = listOf(getString(R.string.filter_any)) + options.map { it.second }
        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setItems(texts.toTypedArray()) { _, i -> chosen(options.getOrNull(i - 1)?.first) }
            .show()
    }

    companion object {
        private val CHIPS: List<Pair<Chip?, Int>> = listOf(
            null to R.string.chip_all,
            Chip.MALE to R.string.chip_male,
            Chip.FEMALE to R.string.chip_female,
            Chip.ANIME to R.string.chip_anime,
            Chip.XIANXIA to R.string.chip_xianxia,
            Chip.SYSTEM to R.string.chip_system,
            Chip.MONSTER to R.string.chip_monster,
            Chip.FOREIGN to R.string.chip_foreign,
        )
    }
}
