package com.mlbd.tv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.mlbd.tv.R
import com.mlbd.tv.data.Category
import com.mlbd.tv.data.MediaCard
import com.mlbd.tv.data.Rail
import com.mlbd.tv.data.StreamOption

/** Poster card (grid + rails). Coil load is auto-cancelled on rebind/recycle. */
class CardsAdapter(
    private var cards: List<MediaCard>,
    private val onClick: (MediaCard) -> Unit
) : RecyclerView.Adapter<CardsAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val poster: android.widget.ImageView = v.findViewById(R.id.poster)
        val title: TextView = v.findViewById(R.id.cardTitle)
        val meta: TextView = v.findViewById(R.id.cardMeta)
        val rating: TextView = v.findViewById(R.id.badgeRating)
        val quality: TextView = v.findViewById(R.id.badgeQuality)
        val type: TextView = v.findViewById(R.id.badgeType)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(
        LayoutInflater.from(parent.context).inflate(R.layout.item_card, parent, false)
    )

    override fun getItemCount() = cards.size

    override fun onBindViewHolder(h: VH, pos: Int) {
        bindView(h.itemView, cards[pos])
        h.itemView.setOnClickListener { onClick(cards[pos]) }
    }

    fun replace(newCards: List<MediaCard>) {
        cards = newCards
        notifyDataSetChanged()
    }

    companion object {
        /** Shared bind logic, reused by grid rows and rails. All badges null-safe. */
        fun bindView(v: View, c: MediaCard) {
            val title: TextView = v.findViewById(R.id.cardTitle)
            val meta: TextView = v.findViewById(R.id.cardMeta)
            val rating: TextView = v.findViewById(R.id.badgeRating)
            val quality: TextView = v.findViewById(R.id.badgeQuality)
            val type: TextView = v.findViewById(R.id.badgeType)
            val poster: android.widget.ImageView = v.findViewById(R.id.poster)

            title.text = c.title
            rating.text = c.rating?.let { "⭐$it" } ?: ""
            rating.visibility = if (c.rating != null) View.VISIBLE else View.GONE
            quality.text = c.quality ?: ""
            quality.visibility = if (c.quality != null) View.VISIBLE else View.GONE
            type.text = c.type ?: ""
            type.visibility = if (c.type != null) View.VISIBLE else View.GONE
            val metaParts = listOfNotNull(c.language, c.epInfo, c.uploadTime)
            meta.text = metaParts.joinToString(" · ")
            meta.visibility = if (metaParts.isEmpty()) View.GONE else View.VISIBLE
            poster.load(c.poster) {
                crossfade(true)
                size(260, 352)  // bound decode size: prevents OOM on 1GB devices
            }
        }
    }
}

/** Home rail row: section title + horizontal strip of cards. */
class RailsAdapter(
    private val rails: List<Rail>,
    private val onCard: (MediaCard) -> Unit,
    private val onShowAll: (Rail) -> Unit
) : RecyclerView.Adapter<RailsAdapter.RailVH>() {

    class RailVH(v: View) : RecyclerView.ViewHolder(v) {
        val title: TextView = v.findViewById(R.id.railTitle)
        val list: RecyclerView = v.findViewById(R.id.railList)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = RailVH(
        LayoutInflater.from(parent.context).inflate(R.layout.item_rail, parent, false)
    )

    override fun getItemCount() = rails.size

    override fun onBindViewHolder(h: RailVH, pos: Int) {
        val rail = rails[pos]
        h.title.text = rail.title
        // Rail titles double as "Show All" when the rail has a target page.
        if (rail.showAllHref != null) {
            h.title.isFocusable = true
            h.title.setOnClickListener { onShowAll(rail) }
        } else {
            h.title.isFocusable = false
            h.title.setOnClickListener(null)
        }
        h.list.layoutManager = LinearLayoutManager(h.list.context, LinearLayoutManager.HORIZONTAL, false)
        h.list.adapter = CardsAdapter(rail.cards, onCard)
    }
}

/** Category pill. */
class PillsAdapter(
    private val cats: List<Category>,
    private val onClick: (Category) -> Unit
) : RecyclerView.Adapter<PillsAdapter.PVH>() {

    class PVH(v: View) : RecyclerView.ViewHolder(v) {
        val text: TextView = v.findViewById(R.id.pillText)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = PVH(
        LayoutInflater.from(parent.context).inflate(R.layout.item_pill, parent, false)
    )

    override fun getItemCount() = cats.size

    override fun onBindViewHolder(h: PVH, pos: Int) {
        h.text.text = cats[pos].label
        h.itemView.setOnClickListener { onClick(cats[pos]) }
    }
}

/** Stream row on the detail screen. */
class StreamsAdapter(
    private val streams: List<StreamOption>,
    private val allowDisabledClick: Boolean = false,
    private val onClick: (StreamOption) -> Unit
) : RecyclerView.Adapter<StreamsAdapter.SVH>() {

    class SVH(v: View) : RecyclerView.ViewHolder(v) {
        val label: TextView = v.findViewById(R.id.streamLabel)
        val kind: TextView = v.findViewById(R.id.streamKind)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = SVH(
        LayoutInflater.from(parent.context).inflate(R.layout.item_stream, parent, false)
    )

    override fun getItemCount() = streams.size

    override fun onBindViewHolder(h: SVH, pos: Int) {
        val s = streams[pos]
        h.label.text = s.label
        h.kind.text = when {
            s.hlsUrl != null && s.mp4Url != null -> "HLS+MP4"
            s.hlsUrl != null -> "HLS"
            s.mp4Url != null -> "MP4"
            else -> "WEB"
        }
        val playable = s.hlsUrl != null || s.mp4Url != null
        h.itemView.setOnClickListener { if (playable || allowDisabledClick) onClick(s) }
        h.itemView.isEnabled = playable || allowDisabledClick
    }
}

/**
 * In-player episode drawer row (v1.1.12, D-pad navigable).
 * Shows the ordered episode list (EP 1 … EP 118+ / NEW); the ACTIVE episode
 * is highlighted in cyan with a ▶ marker, meta line carries quality variants
 * and audio-language tags (e.g. "1080p · Bangla Dubbed · CC").
 */
class EpisodeDrawerAdapter(
    private val onClick: (Int) -> Unit
) : RecyclerView.Adapter<EpisodeDrawerAdapter.EVH>() {

    private var episodes: List<com.mlbd.tv.data.EpisodeInfo> = emptyList()
    private var activeIndex = -1

    fun update(list: List<com.mlbd.tv.data.EpisodeInfo>, active: Int) {
        episodes = list
        activeIndex = active
        notifyDataSetChanged()
    }

    class EVH(v: View) : RecyclerView.ViewHolder(v) {
        val label: TextView = v.findViewById(R.id.epLabel)
        val meta: TextView = v.findViewById(R.id.epMeta)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = EVH(
        LayoutInflater.from(parent.context).inflate(R.layout.item_episode, parent, false)
    )

    override fun getItemCount() = episodes.size

    override fun onBindViewHolder(h: EVH, pos: Int) {
        val ep = episodes[pos]
        val isCurrent = pos == activeIndex
        h.label.text = (if (isCurrent) "▶ " else "") + ep.displayLabel()
        h.label.setTextColor(if (isCurrent) 0xFF37D9EE.toInt() else 0xFFEAF2FA.toInt())
        val parts = ArrayList<String>()
        val q = ep.qualityTags.filter { it.isNotBlank() && it != "Auto" }
        if (q.isNotEmpty()) parts.add(q.joinToString("/"))
        ep.audioTag?.let { parts.add(it) }
        if (ep.subtitles.isNotEmpty()) parts.add("CC")
        h.meta.text = parts.joinToString(" · ")
        h.meta.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
        h.itemView.setOnClickListener { onClick(pos) }
    }
}

/** Detail meta badges row (simple wrapped chips as a single text line per row). */
class MetaAdapter(private val items: List<String>) : RecyclerView.Adapter<MetaAdapter.MVH>() {
    class MVH(v: View) : RecyclerView.ViewHolder(v) {
        val text: TextView = v.findViewById(android.R.id.text1)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = MVH(
        LayoutInflater.from(parent.context).inflate(android.R.layout.simple_list_item_1, parent, false)
    )

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: MVH, pos: Int) {
        h.text.text = items[pos]
        h.text.setTextColor(0xFF8FA0B8.toInt())
    }
}
