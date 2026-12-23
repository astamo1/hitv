package com.hitv

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class HiTVProvider : MainAPI() {
    override var mainUrl = "https://hitvweb.org/"
    override var name = "HiTV"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "en"
    override val hasMainPage = true

    // hitvweb.org is behind Cloudflare. CloudflareKiller solves the challenge
    // in a WebView and reuses the cookies for later requests.
    private val cf = CloudflareKiller()

    override val mainPage = mainPageOf(
        "k-drama" to "K-Drama",
        "movie" to "Movies",
        "western-tv" to "Western TV",
        "anime" to "Anime",
        "trending" to "Trending"
    )

    private suspend fun getDoc(url: String): Document {
        return app.get(url, interceptor = cf, referer = mainUrl).document
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = mainUrl + request.data + if (page > 1) "?page=$page" else ""
        val doc = getDoc(url)
        val items = parseCards(doc)
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = getDoc("${mainUrl}search?q=${query.replace(" ", "+")}")
        return parseCards(doc)
    }

    // ---------- list pages ----------

    private fun parseCards(doc: Document): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        for (a in doc.select("a[href*='/title/']")) {
            val href = a.attr("href").substringBefore("?").trimEnd('/')
            if (!Regex("^/title/(movie|tv)/.+").containsMatchIn(href)) continue
            if (!seen.add(href)) continue

            val img = a.selectFirst("img")
            val title = cleanTitle(
                a.selectFirst("h2, h3, h4, .title")?.text()
                    ?: img?.attr("alt")?.takeIf { it.isNotBlank() }
                    ?: slugToTitle(href.substringAfterLast("/"))
            )
            if (title.isBlank()) continue

            val poster = img?.let { bestImageUrl(it) }
            val url = mainUrl + href.removePrefix("/")
            val isTv = href.contains("/title/tv/")
            val item = if (isTv) {
                newTvSeriesSearchResponse(title, url, TvType.TvSeries)
            } else {
                newMovieSearchResponse(title, url, TvType.Movie)
            }
            item.posterUrl = poster
            out.add(item)
        }
        return out
    }

    private fun bestImageUrl(img: Element): String? {
        for (attr in listOf("src", "data-src", "data-lazy-src", "data-original")) {
            val v = img.attr(attr).trim()
            if (v.isNotBlank() && !v.startsWith("data:")) {
                return when {
                    v.startsWith("//") -> "https:$v"
                    v.startsWith("http") -> v
                    v.startsWith("/") -> mainUrl.trimEnd('/') + v
                    else -> v
                }
            }
        }
        return null
    }

    private fun cleanTitle(raw: String): String {
        // Card text is often "Title 2026 · South Korea Drama" or "Title poster".
        return raw.replace(Regex("\\s*poster\\b", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*###\\s*"), " ")
            .trim()
    }

    private fun slugToTitle(slug: String): String {
        return slug.replace(Regex("-(19|20)\\d{2}$"), "")
            .split("-")
            .filter { it.isNotBlank() }
            .joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) }
    }

    // ---------- details ----------

    override suspend fun load(url: String): LoadResponse? {
        val doc = getDoc(url)
        val name = doc.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { slugToTitle(url.substringAfterLast("/")) }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("img[src*=poster], img[alt*=poster], article img, main img")?.let { bestImageUrl(it) }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")
        val pageText = doc.body()?.text().orEmpty()
        val year = Regex("\\b(19|20)\\d{2}\\b").find(pageText)?.value?.toIntOrNull()
        val tags = doc.select("a[href*='/genre/']").map { it.text().trim() }.filter { it.isNotBlank() }.distinct().take(10)

        val isTv = url.contains("/title/tv/") || url.contains("/title/anime/")

        if (!isTv) {
            val watchUrl = mainUrl + "watch/movie/" + url.substringAfterLast("/")
            val res = newMovieLoadResponse(name, url, TvType.Movie, watchUrl)
            res.posterUrl = poster
            res.plot = plot
            res.year = year
            res.tags = tags
            return res
        }

        val slug = url.substringAfter("/title/").substringAfter("/").substringBefore("?").trimEnd('/')
        val expectedEpisodeCount = extractEpisodeCount(pageText)
        val episodes = loadEpisodes(slug, poster, expectedEpisodeCount)

        val res = newTvSeriesLoadResponse(name, url, TvType.TvSeries, episodes)
        res.posterUrl = poster
        res.plot = plot
        res.year = year
        res.tags = tags
        return res
    }

    private fun extractEpisodeCount(text: String): Int? {
        return Regex("""\b(\d{1,3})\s+episodes?\b""", RegexOption.IGNORE_CASE)
            .find(text)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.takeIf { it in 1..500 }
    }

    private suspend fun loadEpisodes(slug: String, poster: String?, expectedCount: Int?): List<Episode> {
        val seasons = findSeasons(slug)
        val episodes = ArrayList<Episode>()

        for (season in seasons) {
            val doc = runCatching { getDoc("${mainUrl}series/$slug/season/$season") }.getOrNull() ?: continue
            val rows = ArrayList<Triple<Int, String, String>>()
            val seen = HashSet<Int>()
            for (a in doc.select("a[href*='/episode/']")) {
                val href = a.attr("href").substringBefore("?").trimEnd('/')
                if (!Regex("/season/\\d+/episode/\\d+$").containsMatchIn(href)) continue
                val num = href.substringAfterLast("/").toIntOrNull() ?: continue
                if (!seen.add(num)) continue
                val rawName = a.selectFirst("h2, h3, h4, strong, .title")?.text()?.trim().orEmpty().ifBlank { a.text().trim() }
                val epName = rawName.replace(Regex("^0*$num\\s*"), "").ifBlank { "Episode $num" }
                rows.add(Triple(num, epName, href))
            }
            rows.sortBy { it.first }
            for ((num, epName, href) in rows) {
                val watchUrl = "${mainUrl}watch/tv/$slug?episode=$num" + if (season > 1) "&season=$season" else ""
                val ep = newEpisode(watchUrl)
                ep.name = epName
                ep.season = season
                ep.episode = num
                ep.posterUrl = poster
                ep.data = watchUrl
                episodes.add(ep)
            }
        }
        if (episodes.isNotEmpty() || expectedCount == null) return episodes

        // HiTV's current title page exposes the episode count, while its old
        // /series/{slug}/season/{n} page route may return 404. Build the
        // standard watch URLs so CloudStream can still display those episodes.
        return (1..expectedCount).map { num ->
            val watchUrl = "${mainUrl}watch/tv/$slug?episode=$num"
            val episode = newEpisode(watchUrl)
            episode.name = "Episode $num"
            episode.season = 1
            episode.episode = num
            episode.posterUrl = poster
            episode.data = watchUrl
            episode
        }
    }

    private suspend fun findSeasons(slug: String): List<Int> {
        val found = LinkedHashSet<Int>()
        found.add(1)
        // The title page (and the season page) can list season links.
        for (page in listOf("${mainUrl}title/tv/$slug", "${mainUrl}title/anime/$slug")) {
            val doc = runCatching { getDoc(page) }.getOrNull() ?: continue
            for (a in doc.select("a[href*='/series/$slug/season/']")) {
                val seg = a.attr("href").substringBefore("?").trimEnd('/').substringAfterLast("/")
                seg.toIntOrNull()?.let { found.add(it) }
            }
            if (found.size > 1) break
        }
        return found.sorted()
    }

    // ---------- playback ----------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val res = runCatching { app.get(data, interceptor = cf, referer = mainUrl) }.getOrNull() ?: return false
        val html = res.text
        val doc = res.document
        val mediaUrls = LinkedHashSet<String>()
        val embedUrls = LinkedHashSet<String>()

        fun addUrl(rawIn: String?) {
            var raw = rawIn?.trim()?.replace("\\/", "/")?.replace("&amp;", "&") ?: return
            if (raw.startsWith("//")) raw = "https:$raw"
            if (!raw.startsWith("http") && !raw.startsWith("/")) return
            if (raw.startsWith("/")) {
                raw = mainUrl.trimEnd('/') + raw
            }
            val lower = raw.lowercase()
            when {
                lower.contains(".m3u8") -> mediaUrls.add(raw)
                Regex("\\.(mp4|webm|mkv)(\\?|$)").containsMatchIn(lower) -> mediaUrls.add(raw)
                else -> if (!lower.contains("hitvweb.org") && !lower.contains("google") &&
                    !lower.contains("cloudflare") && !lower.contains("gstatic") && !lower.contains("doubleclick")
                ) embedUrls.add(raw)
            }
        }

        // Direct tags
        doc.select("video[src], video source[src], audio[src]").forEach { addUrl(it.attr("abs:src").ifBlank { it.attr("src") }) }
        doc.select("video source[data-src], video[data-src]").forEach { addUrl(it.attr("data-src")) }
        doc.select("iframe[src], iframe[data-src], embed[src], object[data]").forEach {
            addUrl(it.attr("abs:src").ifBlank { it.attr("abs:data") }.ifBlank { it.attr("src") }.ifBlank { it.attr("data") })
        }
        doc.select("[data-file], [data-url], [data-video], [data-source], [data-stream]").forEach { el ->
            for (attr in listOf("data-file", "data-url", "data-video", "data-source", "data-stream")) {
                addUrl(el.attr(attr))
            }
        }

        // URLs inside inline scripts and JSON blobs
        val scriptText = doc.select("script").joinToString("\n") { it.data() } + "\n" + html
        Regex("""https?:\\?/\\?/[^"'\s<>\\]+?\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?""").findAll(scriptText).forEach {
            addUrl(it.value)
        }
        Regex("""["'](?:file|src|url|source|stream|video|link)["']\s*:\s*["']([^"']+)["']""").findAll(scriptText).forEach {
            addUrl(it.groupValues[1])
        }

        var any = false

        for (u in mediaUrls) {
            val type = if (u.lowercase().contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(newExtractorLink(source = name, name = name, url = u, type = type) {
                this.referer = mainUrl
                this.quality = getQualityFromName(u)
            })
            any = true
        }

        for (u in embedUrls) {
            val ok = runCatching {
                loadExtractor(u, mainUrl, subtitleCallback, callback)
            }.isSuccess
            if (ok) any = true
        }

        return any
    }
}
