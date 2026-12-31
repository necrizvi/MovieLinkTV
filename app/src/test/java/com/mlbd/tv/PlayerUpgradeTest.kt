package com.mlbd.tv

import com.mlbd.tv.data.MlbdApp
import com.mlbd.tv.data.Net
import com.mlbd.tv.data.Playlist
import com.mlbd.tv.data.PlaylistData
import com.mlbd.tv.data.StreamOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v1.1.12 player-upgrade regressions.
 *
 * Covers the ordered episode playlist extracted from the /p/<token> page's
 * window.__PD2 (labels, numbers, quality variants, audio-language tags,
 * subtitle tracks), the DetailActivity → PlayerActivity JSON wire format,
 * the stream-row → playlist-index mapping, the auto-next sequencing helper
 * and the media header contract shared with the OkHttp datasource.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21], application = MlbdApp::class)
class PlayerUpgradeTest {

    private fun pd2Page(episodesJson: String,
                        master: String = "https://cdn.mlbd-hls.net/series/master.m3u8?token=t1") =
        "<html><body><script>window.__PD2 = {\"master\":\"$master\",\"episodes\":$episodesJson};</script></body></html>"

    // ---- __PD2 parsing -----------------------------------------------------

    @Test
    fun `__PD2 episodes parse in order with labels numbers quality audio and subs`() {
        val episodes = """[
            {"label":"EP 44","number":44,"season":1,"master":"https://cdn/h44.m3u8","mp4":"https://cdn/h44.mp4","audio":"Bangla Dubbed","subs":[{"url":"https://cdn/h44.vtt","label":"English","lang":"en"}]},
            {"label":"EP 45","number":45,"season":1,"master":"https://cdn/h45.m3u8","mp4":"https://cdn/h45.mp4","mp4_720":"https://cdn/h45_720.mp4","audio":"Bangla Dubbed"},
            {"label":"NEW","number":46,"season":1,"master":"https://cdn/h46.m3u8"}
        ]"""
        val pl = Playlist.parse(pd2Page(episodes))

        assertEquals(3, pl.episodes.size)
        assertEquals("https://cdn.mlbd-hls.net/series/master.m3u8?token=t1", pl.masterUrl)

        val ep44 = pl.episodes[0]
        assertEquals("EP 44", ep44.displayLabel())
        assertEquals(44, ep44.number)
        assertEquals("Bangla Dubbed", ep44.audioTag)
        assertEquals(1, ep44.subtitles.size)
        assertEquals("https://cdn/h44.vtt", ep44.subtitles[0].url)
        assertEquals("English", ep44.subtitles[0].label)
        assertEquals("en", ep44.subtitles[0].language)
        assertTrue(ep44.playable)

        val ep45 = pl.episodes[1]
        assertEquals(2, ep45.variants.size)                 // Auto + 720p rendition
        assertEquals("720p", ep45.variants[1].quality)
        assertNull(ep45.variants[1].hlsUrl)
        assertEquals("https://cdn/h45_720.mp4", ep45.variants[1].mp4Url)

        val newest = pl.episodes[2]
        assertEquals("NEW", newest.displayLabel())          // passes through
        assertEquals(46, newest.number)
        assertNull(newest.audioTag)                          // degrades to null
        assertTrue(newest.subtitles.isEmpty())
    }

    @Test
    fun `episode range labels keep their first number and normalize`() {
        assertEquals(1, Playlist.episodeNumberOf("EP 1-2"))
        assertEquals(45, Playlist.episodeNumberOf("Ep 45"))
        assertNull(Playlist.episodeNumberOf("NEW"))
        assertEquals("EP 45", Playlist.normalizeLabel("Ep 45"))
        assertEquals("EP 1-2", Playlist.normalizeLabel("EP 1-2"))
        assertEquals("EP 1", Playlist.normalizeLabel(""))
    }

    @Test
    fun `malformed __PD2 degrades to an empty playlist`() {
        assertTrue(Playlist.parse("<html><script>window.__PD2 = {broken</script>").episodes.isEmpty())
        assertTrue(Playlist.parse("<html>no data here</html>").episodes.isEmpty())
        assertTrue(Playlist.parse("Just a moment...").episodes.isEmpty())
    }

    // ---- JSON wire format ----------------------------------------------------

    @Test
    fun `playlist JSON round trip preserves order variants subs and active index`() {
        val episodes = """[
            {"label":"EP 1","number":1,"season":1,"master":"https://cdn/e1.m3u8","mp4":"https://cdn/e1.mp4"},
            {"label":"EP 2","number":2,"season":1,"master":"https://cdn/e2.m3u8","mp4":"https://cdn/e2.mp4","audio":"Hindi","subs":[{"url":"https://cdn/e2.srt","label":"Bangla","lang":"bn"}]}
        ]"""
        val pl = Playlist.parse(pd2Page(episodes))
        val json = Playlist.toJson(pl, 1)
        val (back, idx) = Playlist.fromJson(json)

        assertEquals(1, idx)
        assertEquals(pl.episodes.size, back.episodes.size)
        assertEquals("EP 1", back.episodes[0].displayLabel())
        assertEquals("https://cdn/e1.m3u8", back.episodes[0].hlsUrl)
        assertEquals("https://cdn/e1.mp4", back.episodes[0].mp4Url)
        assertEquals("Hindi", back.episodes[1].audioTag)
        assertEquals(1, back.episodes[1].subtitles.size)
        assertEquals("https://cdn/e2.srt", back.episodes[1].subtitles[0].url)
        assertEquals("bn", back.episodes[1].subtitles[0].language)
    }

    @Test
    fun `playlist JSON is tolerant of garbage`() {
        val (empty, idx) = Playlist.fromJson("not json at all")
        assertTrue(empty.episodes.isEmpty())
        assertEquals(0, idx)
        assertEquals(0, Playlist.fromJson(null).second)
        assertEquals(0, Playlist.fromJson("").second)
    }

    // ---- index mapping + auto-next -------------------------------------------

    @Test
    fun `detail stream rows map onto playlist episodes with master row 0`() {
        val eps = listOf(
            com.mlbd.tv.data.EpisodeInfo("EP 1", 1, 1, null,
                listOf(com.mlbd.tv.data.EpisodeVariant("https://cdn/e1.m3u8", null, "Auto", null)), emptyList()),
            com.mlbd.tv.data.EpisodeInfo("EP 2", 2, 1, null,
                listOf(com.mlbd.tv.data.EpisodeVariant("https://cdn/e2.m3u8", "https://cdn/e2.mp4", "Auto", null)), emptyList())
        )
        val pl = PlaylistData(eps, masterUrl = "https://cdn/master.m3u8")

        // Row 0 = page master → episode 0 with preferMaster.
        assertEquals(0 to true, Playlist.activeIndexFor(0, pl))
        // Row 1 → episode 0; Row 2 → episode 1.
        assertEquals(0 to false, Playlist.activeIndexFor(1, pl))
        assertEquals(1 to false, Playlist.activeIndexFor(2, pl))

        // Detail rows: master first, then one row per episode in order.
        val rows = pl.toStreamOptions()
        assertEquals(3, rows.size)
        assertEquals("Auto Quality (HLS)", rows[0].label)
        assertEquals("EP 1", rows[1].label)
        assertEquals("EP 2", rows[2].label)
    }

    @Test
    fun `legacy stream options map 1 to 1 without a master row`() {
        val pl = Playlist.fromStreams(listOf(
            StreamOption("Auto Quality (HLS)", "https://cdn/master.m3u8", null),
            StreamOption("Ep 1", "https://cdn/e1.m3u8", "https://cdn/e1.mp4"),
            StreamOption("Ep 2", "https://cdn/e2.m3u8", null)
        ))
        assertEquals(3, pl.episodes.size)
        assertNull(pl.masterUrl)
        assertEquals(2 to false, Playlist.activeIndexFor(2, pl))
        assertEquals(0 to false, Playlist.activeIndexFor(0, pl))
    }

    @Test
    fun `auto next stops after the last episode`() {
        assertEquals(1, Playlist.nextIndex(3, 0))
        assertEquals(2, Playlist.nextIndex(3, 1))
        assertEquals(-1, Playlist.nextIndex(3, 2))   // last episode → no auto-next
        assertEquals(-1, Playlist.nextIndex(1, 0))   // single (movie) → no auto-next
    }

    @Test
    fun `single fallback playlist plays without a drawer`() {
        val pl = Playlist.single("Movie", "https://cdn/movie.m3u8", "https://cdn/movie.mp4")
        assertEquals(1, pl.episodes.size)
        assertEquals("Movie", pl.episodes[0].displayLabel())
        assertTrue(pl.episodes[0].playable)
        assertEquals(-1, Playlist.nextIndex(pl.episodes.size, 0))
    }

    // ---- media header contract -------------------------------------------------

    @Test
    fun `media headers carry UA Referer and Origin for every segment request`() {
        Net.activeBase = "https://v9.movielinkbd.com/"
        val headers = Net.mediaHeaders("/series/example")
        assertEquals(Net.UA, headers["User-Agent"])
        assertEquals("https://v9.movielinkbd.com/series/example", headers["Referer"])
        assertEquals("https://v9.movielinkbd.com", headers["Origin"])

        // No active base (offline resolve): UA still present, no crash.
        Net.activeBase = null
        val bare = Net.mediaHeaders(null)
        assertNotNull(bare["User-Agent"])
        assertNull(bare["Referer"])
        assertNull(bare["Origin"])
    }

    @Test
    fun `quality variant labels stay distinct for the pill`() {
        val v1 = com.mlbd.tv.data.EpisodeVariant("https://cdn/a.m3u8", null, "Auto", "Bangla Dubbed")
        val v2 = com.mlbd.tv.data.EpisodeVariant(null, "https://cdn/b.mp4", "720p", "Bangla Dubbed")
        val ep = com.mlbd.tv.data.EpisodeInfo("EP 5", 5, 1, null, listOf(v1, v2), emptyList())
        assertEquals(listOf("Auto", "720p"), ep.qualityTags)
        assertEquals("Bangla Dubbed", ep.audioTag)
        assertEquals("https://cdn/a.m3u8", ep.hlsUrl)
        assertEquals("https://cdn/b.mp4", ep.mp4Url)
        assertTrue(ep.playable)
        assertFalse(com.mlbd.tv.data.EpisodeInfo("EP 6", 6, 1, null, emptyList(), emptyList()).playable)
    }
}
