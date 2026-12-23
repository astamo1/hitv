package com.hitv

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

internal fun MainAPI.parseCards(doc: Document): List<SearchResponse> {
    val out = ArrayList<SearchResponse>()
    val seen = HashSet<String>()
    for (a in doc.select("a[href*='/title/']")) {
        val href = a.attr("href").substringBefore("?").trimEnd('/')
        if (!Regex("^/title/(movie|tv|anime)/.+").containsMatchIn(href)) continue
        if (!seen.add(href)) continue

        val img = a.selectFirst("img")
        val title = cleanTitle(
            a.selectFirst("h2, h3, h4, .title")?.text()
                ?: img?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: slugToTitle(href.substringAfterLast("/"))
        )
        if (title.isBlank()) continue

        val url = BASE_URL + href.removePrefix("/")
        val item = if (href.contains("/title/movie/")) {
            newMovieSearchResponse(title, url, TvType.Movie)
        } else {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries)
        }
        item.posterUrl = img?.let { bestImageUrl(it) }
        out.add(item)
    }
    return out
}

internal fun bestImageUrl(img: Element): String? {
    for (attr in listOf("src", "data-src", "data-lazy-src", "data-original")) {
        val v = img.attr(attr).trim()
        if (v.isNotBlank() && !v.startsWith("data:")) {
            return when {
                v.startsWith("//") -> "https:$v"
                v.startsWith("http") -> v
                v.startsWith("/") -> BASE_URL.trimEnd('/') + v
                else -> v
            }
        }
    }
    return null
}

internal fun cleanTitle(raw: String): String {
    return raw.replace(Regex("\\s*poster\\b", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s*###\\s*"), " ")
        .trim()
}

internal fun slugToTitle(slug: String): String {
    return slug.replace(Regex("-(19|20)\\d{2}$"), "")
        .split("-")
        .filter { it.isNotBlank() }
        .joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) }
}
