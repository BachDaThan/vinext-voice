package com.vinext.voice

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.graphics.Color
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** The voices the filter lets through; a row costs three setText calls. */
class VoiceListAdapter(private val onTap: (VoiceCard) -> Unit) :
    RecyclerView.Adapter<VoiceListAdapter.Row>() {

    var cards: List<VoiceCard> = emptyList()
        private set
    private var playing: String? = null

    fun show(cards: List<VoiceCard>) {
        this.cards = cards
        // Every row may have moved, and only the visible ten are bound again.
        notifyDataSetChanged()
    }

    /** Mark the voice that is speaking, or none. */
    fun mark(id: String?) {
        val changed = setOf(playing, id)
        playing = id
        cards.forEachIndexed { i, card -> if (card.id in changed) notifyItemChanged(i) }
    }

    override fun getItemCount(): Int = cards.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row =
        Row(LayoutInflater.from(parent.context).inflate(R.layout.row_voice, parent, false))

    override fun onBindViewHolder(holder: Row, position: Int) {
        val card = cards[position]
        holder.name.text = card.title
        holder.details.text = card.details
        holder.play.setText(if (card.id == playing) R.string.voice_stop else R.string.voice_play)
        holder.avatar.text = card.avatarLetter
        holder.avatar.background.mutate().setTint(
            android.graphics.Color.HSVToColor(floatArrayOf(card.avatarHue, 0.55f, 0.62f)),
        )
        holder.engineBadge.text = card.engineLabel
        val pack = card.packLabel
        holder.packBadge.text = pack
        holder.packBadge.visibility = if (pack == null) android.view.View.GONE else android.view.View.VISIBLE
    }

    inner class Row(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.tvVoiceName)
        val details: TextView = view.findViewById(R.id.tvVoiceDetails)
        val play: TextView = view.findViewById(R.id.tvVoicePlay)
        val avatar: TextView = view.findViewById(R.id.tvVoiceAvatar)
        val engineBadge: TextView = view.findViewById(R.id.tvVoiceEngineBadge)
        val packBadge: TextView = view.findViewById(R.id.tvVoicePackBadge)

        init {
            // One listener per row, looked up at the time of the tap.
            view.setOnClickListener { cards.getOrNull(bindingAdapterPosition)?.let(onTap) }
        }
    }
}
