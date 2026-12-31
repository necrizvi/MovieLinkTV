package com.mlbd.tv.ui

import android.app.AlertDialog
import android.content.Intent
import java.io.File
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.GridView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mlbd.tv.R
import com.mlbd.tv.data.Category
import com.mlbd.tv.data.MediaCard
import com.mlbd.tv.data.Net
import com.mlbd.tv.data.NetGuard
import com.mlbd.tv.data.Rail
import com.mlbd.tv.data.Resolver
import com.mlbd.tv.data.Scraper
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup

/**
 * Home + catalog + search screens.
 *
 * One GridLayoutManager(5) RecyclerView renders everything:
 *  - home mode:   section-title rows + rail rows (each rail is a horizontal RV)
 *  - catalog mode: title + poster grid (span 1) + pagination row (span 5)
 *
 * D-pad safety: every focusable element is a real, visible item in a row;
 * there are no invisible/overlay focusables, so focus search cannot get
 * trapped. If content is empty, focus returns to the top bar.
 *
 * Offline resilience: every load (home, category, search, page jump) is
 * bounded by the shared 20s budget. While waiting or failing, a non-crashing
 * status line shows "No internet connection — waiting to reconnect…"; the
 * NetGuard watcher auto-reloads the current page the instant connectivity
 * returns, and after 20s the status becomes a D-pad focusable Retry.
 */
class MainActivity : AppCompatActivity() {

    private sealed class Row {
        data class Title(val text: String) : Row()
        data class RailRow(val rail: Rail) : Row()
        data class CardRow(val card: MediaCard) : Row()
        object Pagination : Row()
    }

    private lateinit var contentList: RecyclerView
    private lateinit var pillsRow: RecyclerView
    private lateinit var statusText: TextView
    private lateinit var searchBox: EditText

    private var base: String? = null
    var serverState: com.mlbd.tv.data.ServerState? = null   // read by ServerDialog

    private val rows = ArrayList<Row>()
    private lateinit var contentAdapter: ContentAdapter

    // catalog state
    private var catalogTitle: String = ""
    private var cards: ArrayList<MediaCard> = ArrayList()
    // Exact pagination state ("Page X of Y"); null while the first load runs.
    private var pageInfo: com.mlbd.tv.data.PageInfo? = null
    private var catalogPath: String? = null      // base path of the active catalog
    private var loading = false

    private var homeRows: List<Row>? = null       // remembered home screen
    private var homePills: List<Category>? = null

    // ---- offline / bounded-timeout layer ------------------------------------
    // One 20s budget per loading state; on expiry the spinner becomes a
    // D-pad focusable Retry. While waiting, a reconnect flips straight back
    // into an automatic reload of whatever was being loaded.
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var retryAction: (() -> Unit)? = null
    private var watcher: NetGuard.Watcher? = null
    private val waitingUpgrade = Runnable {
        // The 20s budget expired while waiting: park the user on a retry.
        showStatusError("Connection timed out — Press OK to Retry")
    }

    /**
     * Non-crashing waiting state: shows the reason, arms the shared 20s
     * timeout, and stores the action to (re)run — automatically on
     * connectivity restore, or manually via the focusable Retry.
     */
    private fun showWaiting(text: String, retry: () -> Unit) {
        retryAction = retry
        statusText.text = text
        statusText.visibility = View.VISIBLE
        statusText.isFocusable = false
        statusText.isClickable = false
        statusText.setOnClickListener(null)
        uiHandler.removeCallbacks(waitingUpgrade)
        uiHandler.postDelayed(waitingUpgrade, NetGuard.LOADING_TIMEOUT_MS)
    }

    /**
     * Terminal failure state: the status line becomes a D-pad focusable
     * "Retry" button. No dialog, no crash — the app stays interactive.
     */
    private fun showStatusError(text: String) {
        uiHandler.removeCallbacks(waitingUpgrade)
        statusText.text = text
        statusText.visibility = View.VISIBLE
        statusText.isFocusable = true
        statusText.isClickable = true
        statusText.setOnClickListener { retryAction?.invoke() ?: fullReload() }
        statusText.requestFocus()
    }

    private companion object {
        const val T_TITLE = 0
        const val T_RAIL = 1
        const val T_CARD = 2
        const val T_PAGE = 3
    }

    private inner class ContentAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemViewType(pos: Int) = when (rows[pos]) {
            is Row.Title -> T_TITLE
            is Row.RailRow -> T_RAIL
            is Row.CardRow -> T_CARD
            Row.Pagination -> T_PAGE
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return when (viewType) {
                T_TITLE -> TitleVH(inf.inflate(R.layout.item_pill, parent, false).apply {
                    findViewById<TextView>(R.id.pillText).apply {
                        textSize = 16f
                        // ContextCompat: Activity.getColor() requires API 23; minSdk is 21.
                        setTextColor(androidx.core.content.ContextCompat.getColor(context, R.color.accent_cyan))
                        isFocusable = false
                    }
                })
                T_RAIL -> RailVH(inf.inflate(R.layout.item_rail, parent, false))
                T_CARD -> CardVH(inf.inflate(R.layout.item_card, parent, false))
                else -> PageVH(inf.inflate(R.layout.item_pagination, parent, false))
            }
        }

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, pos: Int) {
            when (val r = rows[pos]) {
                is Row.Title -> (holder as TitleVH).bind(r)
                is Row.RailRow -> (holder as RailVH).bind(r.rail)
                is Row.CardRow -> (holder as CardVH).bind(r.card)
                Row.Pagination -> (holder as PageVH).bind()
            }
        }
    }

    private inner class TitleVH(v: View) : RecyclerView.ViewHolder(v) {
        val text: TextView = v.findViewById(R.id.pillText)
        fun bind(r: Row.Title) {
            text.text = r.text
            text.isFocusable = false
            text.setOnClickListener(null)
        }
    }

    private inner class RailVH(v: View) : RecyclerView.ViewHolder(v) {
        val title: TextView = v.findViewById(R.id.railTitle)
        val list: RecyclerView = v.findViewById(R.id.railList)
        fun bind(rail: Rail) {
            title.text = rail.title
            val showAll = rail.showAllHref
            if (showAll != null) {
                title.isFocusable = true
                title.setOnClickListener { openCatalog("Show All — ${rail.title}", showAll) }
            } else {
                title.isFocusable = false
                title.setOnClickListener(null)
            }
            list.layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            list.adapter = CardsAdapter(rail.cards, ::openDetail)
        }
    }

    private inner class CardVH(val v: View) : RecyclerView.ViewHolder(v) {
        fun bind(card: MediaCard) {
            CardsAdapter.bindView(v, card)
            v.setOnClickListener { openDetail(card) }
            dpadOkClick(v, true) { openDetail(card) }   // OK opens the title
        }
    }

    private inner class PageVH(val v: View) : RecyclerView.ViewHolder(v) {
        val btnPrev: View = v.findViewById(R.id.btnPrev)
        val btnNext: View = v.findViewById(R.id.btnNext)
        val label: TextView = v.findViewById(R.id.pageLabel)
        val pillRow: LinearLayout = v.findViewById(R.id.pillRow)

        fun bind() {
            val pi = pageInfo
            val inCatalog = catalogPath != null
            if (!inCatalog) {
                label.text = "End of results"
                label.isClickable = false
                pillRow.removeAllViews()
                btnPrev.visibility = View.GONE
                btnNext.visibility = View.GONE
                return
            }
            btnPrev.visibility = View.VISIBLE
            btnNext.visibility = View.VISIBLE

            // Exact page numbers everywhere — the old incremental-loading label is gone.
            label.text = if (pi == null) "Loading…"
                else "Page ${pi.currentPage} of ${pi.totalPages}"
            label.isFocusable = true
            label.isFocusableInTouchMode = true
            label.isClickable = true
            label.setOnClickListener { showPagePicker() }

            // PREV dimmed + disabled on page 1; NEXT dimmed + disabled on the last page.
            val canPrev = pi != null && pi.currentPage > 1
            btnPrev.isEnabled = canPrev
            btnPrev.alpha = if (canPrev) 1f else 0.35f
            btnPrev.setOnClickListener { if (canPrev) jumpToPage(pi!!.currentPage - 1) }

            val canNext = pi != null && (pi.currentPage < pi.totalPages || pi.nextHref != null)
            btnNext.isEnabled = canNext
            btnNext.alpha = if (canNext) 1f else 0.35f
            btnNext.setOnClickListener { if (canNext) jumpToPage(pi!!.currentPage + 1) }

            renderPills(pillRow, pi)
        }

        /** Windowed numbered pills: 1, last, and the pages around the current. */
        private fun renderPills(row: LinearLayout, pi: com.mlbd.tv.data.PageInfo?) {
            row.removeAllViews()
            if (pi == null || pi.totalPages <= 1) return
            val pad = (resources.displayMetrics.density * 10).toInt()
            fun pillButton(text: String, page: Int?, current: Boolean): TextView =
                TextView(v.context).apply {
                    this.text = text
                    textSize = 14f
                    setTextColor(if (current) 0xFF04140A.toInt() else 0xFFE5E7EB.toInt())
                    setBackgroundColor(if (current) 0xFF1CC88A.toInt() else 0xFF3A3F44.toInt())
                    setPadding(pad, pad / 2, pad, pad / 2)
                    if (page != null) {
                        isFocusable = true
                        isFocusableInTouchMode = true
                        setOnClickListener { jumpToPage(page) }
                        dpadOkClick(this, true) { jumpToPage(page) }
                    } else {
                        isFocusable = false   // the "…" separator is never focusable
                    }
                }
            val cur = pi.currentPage
            val last = pi.totalPages
            val window = ((cur - 2).coerceAtLeast(2)..(cur + 2).coerceAtMost(last - 1)).toSet()
            val shown = (setOf(1) + window + setOf(last)).toSortedSet()
            var prev = 0
            for (n in shown) {
                if (prev != 0 && n - prev > 1) row.addView(pillButton("…", null, false))
                row.addView(pillButton(n.toString(), n, n == cur))
                prev = n
            }
        }
    }

    /** D-pad numeric page-picker: OK on "Page X of Y" jumps straight to any page. */
    private fun showPagePicker() {
        val pi = pageInfo ?: return
        val total = pi.totalPages
        val grid = GridView(this).apply {
            numColumns = 6
            adapter = object : BaseAdapter() {
                override fun getCount() = total
                override fun getItem(pos: Int) = pos + 1
                override fun getItemId(pos: Int) = pos.toLong()
                override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
                    val tv = (convertView as? TextView) ?: TextView(context).apply {
                        gravity = android.view.Gravity.CENTER
                        textSize = 15f
                        setPadding(24, 24, 24, 24)
                    }
                    val n = pos + 1
                    tv.text = n.toString()
                    val isCur = n == pi.currentPage
                    tv.setTextColor(if (isCur) 0xFF04140A.toInt() else 0xFFE5E7EB.toInt())
                    tv.setBackgroundColor(if (isCur) 0xFF1CC88A.toInt() else 0xFF232833.toInt())
                    return tv
                }
            }
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Jump to page (1–$total)")
            .setView(grid)
            .setNegativeButton("Cancel", null)
            .show()
        grid.setOnItemClickListener { _, _, pos, _ ->
            dialog.dismiss()
            jumpToPage(pos + 1)
        }
        // D-pad: start focus on the current page number.
        grid.post { grid.setSelection(pi.currentPage - 1) }
    }

    /** Rebuild the active catalog at page [n], preserving title/category/search. */
    private fun jumpToPage(n: Int) {
        val path = catalogPath ?: return
        loadCatalogPage(Scraper.pageUrl(path, n), n)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        showPendingCrashIfAny()

        contentList = findViewById(R.id.contentList)
        pillsRow = findViewById(R.id.pillsRow)
        statusText = findViewById(R.id.statusText)
        searchBox = findViewById(R.id.searchBox)

        val glm = GridLayoutManager(this, 5)
        glm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(pos: Int) = when (rows[pos]) {
                is Row.CardRow -> 1
                else -> 5
            }
        }
        contentList.layoutManager = glm
        contentList.setItemViewCacheSize(2)
        contentList.itemAnimator = null            // save CPU/RAM on low-end boxes
        contentAdapter = ContentAdapter()
        contentList.adapter = contentAdapter

        pillsRow.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        pillsRow.itemAnimator = null

        findViewById<View>(R.id.btnServer).setOnClickListener { ServerDialog.show(this) { fullReload() } }
        findViewById<View>(R.id.btnSearch).setOnClickListener { doSearch() }

        // Top-left brand = HOME: focusable + OK resets to the default rails
        // (clears the active category / search filter, back to page 1).
        val brand = findViewById<TextView>(R.id.brand)
        brand.isFocusable = true
        brand.isClickable = true
        brand.setOnClickListener { goHome() }
        dpadOkClick(brand, true) { goHome() }
        searchBox.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) { doSearch(); true } else false
        }

        statusText.setOnClickListener { retryAction?.invoke() ?: fullReload() }
        statusText.isFocusable = false

        // Network watcher: as soon as connectivity returns while a load is
        // pending/failed, the CURRENT page/category/detail reloads itself.
        watcher = NetGuard.Watcher(this,
            onRestored = {
                val act = retryAction
                if (act != null) act() else if (loading) Unit else if (rows.isEmpty()) fullReload()
            },
            onLost = { if (loading) showWaiting("No internet connection — waiting to reconnect…") { retryAction?.invoke() ?: fullReload(force = false) } }
        ).also { it.start() }

        fullReload()
    }

    private fun doSearch() {
        val q = Scraper.sanitizeQuery(searchBox.text?.toString() ?: "")
        if (q.isEmpty()) {
            Toast.makeText(this, "Search accepts English characters only", Toast.LENGTH_SHORT).show()
            return
        }
        if (base == null) return
        // Relative path: catalogPage resolves it against the CURRENT mirror.
        val path = "/search?q=" + Uri.encode(q)
        searchBox.clearFocus()
        openCatalog("Search: $q", path)
    }

    private fun openDetail(card: MediaCard) {
        startActivity(Intent(this, DetailActivity::class.java)
            .putExtra(DetailActivity.EXTRA_URL, card.href)
            .putExtra(DetailActivity.EXTRA_TITLE, card.title)
            .putExtra(DetailActivity.EXTRA_POSTER, card.poster))
    }

    /**
     * D-pad focus target after every content load: the FIRST focusable item
     * of the content list (rail card / grid card / pagination). Focusing the
     * search EditText instead would pop the on-screen keyboard on the first
     * OK press — never what a TV user wants.
     */
    private fun focusFirstContent() {
        contentList.post {
            if (isFinishing || isDestroyed) return@post
            for (i in 0 until contentList.childCount) {
                val target = firstFocusableIn(contentList.getChildAt(i))
                if (target != null) {
                    target.requestFocus()
                    return@post
                }
            }
            contentList.requestFocus()
        }
    }

    /** Deepest-first focusable+enabled descendant (cards over containers). */
    private fun firstFocusableIn(v: View?): View? {
        if (v == null || v.visibility != View.VISIBLE) return null
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                firstFocusableIn(v.getChildAt(i))?.let { return it }
            }
        }
        return if (v.isFocusable && v.isEnabled) v else null
    }

    private fun openCatalog(title: String, url: String) {
        catalogTitle = title
        catalogPath = url           // category / search path — kept for page jumps
        cards.clear()
        pageInfo = null
        rebuildCatalogRows()
        loadCatalogPage(url, 1, firstLoad = true)
    }

    private fun rebuildCatalogRows() {
        rows.clear()
        rows.add(Row.Title(catalogTitle))
        rows.addAll(cards.map { Row.CardRow(it) })
        rows.add(Row.Pagination)
        contentAdapter.notifyDataSetChanged()
        contentList.scrollToPosition(0)
    }

    /**
     * Load exactly one catalog page (paged mode: the grid shows page N's
     * cards; pills/label/PREV-NEXT navigate). [urlForPage] already carries
     * the /page/N or ?page=N segment; the PageInfo response drives the UI.
     */
    private fun loadCatalogPage(urlForPage: String, page: Int, firstLoad: Boolean = false) {
        val b = base ?: return
        if (loading) return
        loading = true
        showWaiting(if (firstLoad) "Loading $catalogTitle…" else "Loading page $page…") {
            loading = false
            loadCatalogPage(urlForPage, page, firstLoad)
        }
        lifecycleScope.launch {
            // Bounded like every other loading state: 20s, never an endless
            // spinner. Scraper.catalogPage itself never throws (null-safe).
            val result = try {
                withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) { Scraper.catalogPage(b, urlForPage) }
            } catch (_: Exception) { null }
            if (!isFinishing && !isDestroyed) {
                loading = false
                uiHandler.removeCallbacks(waitingUpgrade)
                if (result == null) {
                    if (cards.isEmpty()) {
                        if (!NetGuard.isOnline(applicationContext)) {
                            showWaiting("No internet connection — waiting to reconnect…") {
                                loadCatalogPage(urlForPage, page, firstLoad)
                            }
                        } else {
                            showStatusError("Connection timed out — Press OK to Retry")
                            Toast.makeText(this@MainActivity, "Could not load page", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(this@MainActivity, "Could not load page", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                cards.clear()
                cards.addAll(result.cards)
                pageInfo = result.pageInfo
                rebuildCatalogRows()
                if (result.cards.isEmpty()) {
                    showStatus("No results on page $page")
                }
            }
        }
    }

    private fun goHome() {
        val home = homeRows
        if (home != null) {
            rows.clear(); rows.addAll(home); contentAdapter.notifyDataSetChanged()
            catalogTitle = ""; cards.clear(); pageInfo = null; catalogPath = null
            retryAction = null
            uiHandler.removeCallbacks(waitingUpgrade)
            hideStatus()
            contentList.scrollToPosition(0)
            focusFirstContent()
        } else {
            fullReload()
        }
    }

    private fun showStatus(text: String) {
        statusText.text = text
        statusText.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        statusText.visibility = View.GONE
        statusText.isFocusable = false
    }

    /** Parse the home page into rails/pills/rows. Null-safe against bad markup. */
    private fun parseHome(html: String, base: String): Triple<List<Rail>, List<Category>, List<Row>> {
        val doc = Jsoup.parse(html, base)
        val rails = try { Scraper.parseRails(doc, base) } catch (_: Exception) { emptyList() }
        val pills = try { Scraper.parseCategories(doc, base) } catch (_: Exception) { emptyList() }
        val home = ArrayList<Row>()
        if (rails.isEmpty()) {
            // Home page without rails: fall back to the front-page grid.
            val cards = try {
                Scraper.parseCards(doc, base).ifEmpty { Scraper.parseHubCards(doc, base) }
            } catch (_: Exception) { emptyList() }
            home.add(Row.Title("Home"))
            home.addAll(cards.map { Row.CardRow(it) })
        } else {
            rails.forEach { home.add(Row.RailRow(it)) }
        }
        return Triple(rails, pills, home)
    }

    /** Full pipeline: resolve server → load home (rails + pills). Never crashes. */
    fun fullReload(force: Boolean = false) {
        loading = true
        showWaiting("Resolving active server (hub → dynamic apex → mirrors)…") {
            loading = false
            fullReload(force)
        }
        lifecycleScope.launch {
            try {
                val st = withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) {
                    Resolver.resolve(applicationContext, force = force)
                }
                if (st == null || !NetGuard.isOnline(applicationContext)) {
                    loading = false
                    // Offline (or resolver hung): waiting overlay, auto-reload
                    // on reconnect, manual Retry after the 20s budget.
                    showWaiting("No internet connection — waiting to reconnect…") {
                        fullReload(force)
                    }
                    return@launch
                }
                base = st.activeBase
                serverState = st

                // Smart fetch: silent mirror re-resolution + retry on failure,
                // and one extra recovery pass when the home page renders empty
                // (rotated domain / expired session) — all inside the same
                // 20s budget so startup never hangs.
                var html = withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) {
                    Net.getHtmlSmart(st.activeBase)
                }
                var parsed = html?.let { parseHome(it, st.activeBase) }
                if (parsed == null || parsed.third.isEmpty()) {
                    val host = try { java.net.URL(st.activeBase).host } catch (_: Exception) { null }
                    Net.recoverCycle(host, "home page empty or unreachable")
                    html = withTimeoutOrNull(NetGuard.LOADING_TIMEOUT_MS) {
                        Net.getHtmlSmart(st.activeBase)
                    }
                    parsed = html?.let { parseHome(it, st.activeBase) }
                }
                if (html == null || parsed == null) {
                    loading = false
                    if (!NetGuard.isOnline(applicationContext)) {
                        showWaiting("No internet connection — waiting to reconnect…") { fullReload(force) }
                    } else {
                        showStatusError("Connection timed out — Press OK to Retry (or use Server/Domain to pick a mirror)")
                    }
                    return@launch
                }

                val (rails, pills, home) = parsed
                homeRows = home
                rows.clear(); rows.addAll(home)
                contentAdapter.notifyDataSetChanged()
                pillsRow.adapter = PillsAdapter(pills) { c ->
                    // The Home pill (blank href or "/") must RESET to the
                    // default rails — pressing OK on it never does nothing.
                    if (c.label.equals("Home", ignoreCase = true) || c.href == "/") goHome()
                    else if (c.href.isNotBlank()) openCatalog(c.label, c.href)
                    else goHome()
                }
                retryAction = null
                uiHandler.removeCallbacks(waitingUpgrade)
                hideStatus()
                loading = false
                focusFirstContent()
            } catch (e: Exception) {
                // Startup must never crash: route ANY throwable (offline,
                // timeout, parse bomb) into the retryable waiting state.
                loading = false
                if (Net.isTransientNetworkError(e) || !NetGuard.isOnline(applicationContext)) {
                    showWaiting("No internet connection — waiting to reconnect…") { fullReload(force) }
                } else {
                    showStatusError("Connection timed out — Press OK to Retry (${e.message ?: e.javaClass.simpleName})")
                }
            }
        }
    }

    override fun onBackPressed() {
        if (catalogTitle.isNotBlank() && homeRows != null) goHome() else super.onBackPressed()
    }

    override fun onDestroy() {
        super.onDestroy()
        watcher?.stop()
        watcher = null
        uiHandler.removeCallbacksAndMessages(null)
    }

    /**
     * Crash reports often cannot render while the process is dying; a
     * pending-crash marker makes the report visible on the next launch.
     */
    private fun showPendingCrashIfAny() {
        try {
            val f = File(cacheDir, "crash_pending")
            if (f.exists()) {
                val trace = f.readText()
                f.delete()
                if (trace.isNotBlank()) {
                    CrashActivity.start(this, trace)
                }
            }
        } catch (_: Throwable) {
        }
    }
}
