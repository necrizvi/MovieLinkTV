package com.mlbd.tv.ui

import android.view.KeyEvent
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

/**
 * D-pad OK / ENTER hardening for every selectable row in the app.
 *
 * Android TV remotes send KEYCODE_DPAD_CENTER (or KEYCODE_ENTER); the
 * framework performs a click on ACTION_UP for focused clickable views, but
 * the built-in path can be swallowed by recycled-row state, repeated key
 * codes or flaky firmware. This listener handles BOTH codes explicitly:
 * ACTION_DOWN shows the pressed state, ACTION_UP fires exactly ONE click
 * (the event is consumed so the built-in path cannot double-fire).
 *
 * [enabled] mirrors the row's selectable state — disabled rows swallow the
 * press without acting (and are skipped by focus search).
 */
internal fun dpadOkClick(v: View, enabled: Boolean, action: () -> Unit) {
    v.setOnKeyListener { view, keyCode, event ->
        val okKey = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
        when {
            okKey && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 -> {
                if (enabled) view.isPressed = true
                true
            }
            okKey && event.action == KeyEvent.ACTION_UP -> {
                val wasPressed = view.isPressed
                view.isPressed = false
                if (enabled && wasPressed) action()
                true
            }
            else -> false
        }
    }
}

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
        h.itemView.isFocusable = true
        h.itemView.isClickable = true
        dpadOkClick(h.itemView, true) { onClick(cards[pos]) }   // OK plays the title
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
        if (rail.showAllHref != null) {
            h.title.isClickable = true
            dpadOkClick(h.title, true) { onShowAll(rail) }   // OK opens "Show All"
        } else {
            h.title.setOnKeyListener(null)
        }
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
        h.itemView.isFocusable = true
        h.itemView.isClickable = true
        dpadOkClick(h.itemView, true) { onClick(cats[pos]) }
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
        // v1.2.0 kind badges: online rows show their transport (+ "·DL" when a
        // decoded download fallback exists); download-source-only rows show
        // the spec's "DL STREAM" marker.
        h.kind.text = when {
            s.isDlSource -> "DL STREAM"
            s.hlsUrl != null && s.mp4Url != null ->
                if (s.dlResolutions.isNotEmpty()) "HLS+MP4·DL" else "HLS+MP4"
            s.hlsUrl != null -> "HLS"
            s.mp4Url != null -> "MP4"
            s.downloadUrl != null -> "DL"     // download-source row, resolved on OK
            else -> "WEB"
        }
        // Download-source rows (v1.1.15) are selectable: the URL is a decoded
        // gateway link that DetailActivity resolves to a direct video on OK.
        val playable = s.hlsUrl != null || s.mp4Url != null || s.downloadUrl != null
        val selectable = playable || allowDisabledClick
        h.itemView.setOnClickListener { if (selectable) onClick(s) }
        // Disabled rows are skipped by D-pad focus search — a URL-less row
        // must never become a dead focus target that swallows OK.
        h.itemView.isEnabled = selectable
        h.itemView.isFocusable = selectable
        h.itemView.isClickable = selectable
        if (selectable) dpadOkClick(h.itemView, true) { onClick(s) }
        else h.itemView.setOnKeyListener(null)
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
