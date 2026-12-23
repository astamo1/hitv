package com.hitv

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

const val BASE_URL = "https://hitvweb.org/"

class HiTVProvider : MainAPI() {
    override var mainUrl = BASE_URL
    override var name = "HiTV"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)
    override var lang = "en"
    override val hasMainPage = true

    // Video links are caught in a hidden WebView.
    override val usesWebView = true
    override val loadLinksTimeoutMs: Long? = 150_000L

    internal suspend fun fetchPage(url: String): String? =
        runCatching { app.get(url, interceptor = CloudflareInterceptor, referer = mainUrl).text }.getOrNull()

    private suspend fun getDoc(url: String): Document? =
        fetchPage(url)?.let { Jsoup.parse(it, mainUrl) }

    override val mainPage = mainPageOf(
        "k-drama" to "K-Drama",
        "movie" to "Movies",
        "western-tv" to "Western TV",
        "anime" to "Anime",
        "trending" to "Trending"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = mainUrl + request.data + if (page > 1) "?page=$page" else ""
        val items = getDoc(url)?.let { parseCards(it) } ?: emptyList()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = getDoc("${mainUrl}search?q=${query.replace(" ", "+")}") ?: return emptyList()
        return parseCards(doc)
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = getDoc(url) ?: return null
        val name = doc.selectFirst("h1")?.text()?.trim().orEmpty()
            .ifBlank { slugToTitle(url.substringAfterLast("/")) }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("img[src*=poster], img[alt*=poster], article img, main img")?.let { bestImageUrl(it) }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")
        val pageText = doc.body()?.text().orEmpty()
        val year = Regex("\\b(19|20)\\d{2}\\b").find(pageText)?.value?.toIntOrNull()
        val tags = doc.select("a[href*='/genre/']").map { it.text().trim() }
            .filter { it.isNotBlank() }.distinct().take(10)

        if (url.contains("/title/movie/")) {
            val watchUrl = mainUrl + "watch/movie/" + url.substringAfterLast("/")
            val res = newMovieLoadResponse(name, url, TvType.Movie, watchUrl)
            res.posterUrl = poster
            res.plot = plot
            res.year = year
            res.tags = tags
            return res
        }

        val slug = url.substringAfter("/title/").substringAfter("/").substringBefore("?").trimEnd('/')
        val episodes = loadEpisodes(slug, url, poster) { p -> fetchPage(p) }
            .ifEmpty { fallbackEpisodes(slug, poster) }

        val res = newTvSeriesLoadResponse(name, url, TvType.TvSeries, episodes)
        res.posterUrl = poster
        res.plot = plot
        res.year = year
        res.tags = tags
        res.episodes = episodes
        return res
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = collectLinks(data, subtitleCallback, callback)
}
