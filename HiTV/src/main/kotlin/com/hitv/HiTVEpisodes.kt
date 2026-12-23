package com.hitv

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.newEpisode
import org.jsoup.Jsoup

// Season and episode numbers found in a link.
internal fun episodeFromHref(href: String): Pair<Int, Int>? {
    Regex("/season/(\\d+)/episode/(\\d+)").find(href)?.let { m ->
        val season = m.groupValues[1].toIntOrNull()
        val ep = m.groupValues[2].toIntOrNull()
        if (season != null && ep != null) return season to ep
    }
    Regex("/episode/(\\d+)").find(href)?.let { m ->
        val ep = m.groupValues[1].toIntOrNull() ?: return@let
        val season = Regex("/season/(\\d+)").find(href)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        return season to ep
    }
    Regex("[?&]episode=(\\d+)").find(href)?.let { m ->
        val ep = m.groupValues[1].toIntOrNull() ?: return@let
        val season = Regex("[?&]season=(\\d+)").find(href)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        return season to ep
    }
    return null
}

internal fun watchUrlFor(slug: String, season: Int, num: Int): String =
    "${BASE_URL}watch/tv/$slug?episode=$num" + if (season > 1) "&season=$season" else ""

internal fun MainAPI.fallbackEpisodes(slug: String, poster: String?): List<Episode> {
    val url = watchUrlFor(slug, 1, 1)
    val ep = newEpisode(url)
    ep.name = "Episode 1"
    ep.season = 1
    ep.episode = 1
    ep.posterUrl = poster
    ep.data = url
    return listOf(ep)
}

private fun MainAPI.addEpisode(
    into: MutableMap<String, Episode>,
    slug: String,
    season: Int,
    num: Int,
    rawName: String,
    poster: String?
) {
    if (num <= 0 || num > 1000) return
    val key = "$season-$num"
    if (into.containsKey(key)) return
    val epName = rawName.replace(Regex("^0*$num\\s*"), "").trim().ifBlank { "Episode $num" }
    val url = watchUrlFor(slug, season, num)
    val ep = newEpisode(url)
    ep.name = epName
    ep.season = season
    ep.episode = num
    ep.posterUrl = poster
    ep.data = url
    into[key] = ep
}

private suspend fun findSeasons(
    slug: String,
    titleUrl: String,
    fetch: suspend (String) -> String?
): List<Int> {
    val found = LinkedHashSet<Int>()
    found.add(1)
    for (page in listOf(titleUrl, "${BASE_URL}title/tv/$slug", "${BASE_URL}title/anime/$slug")) {
        val html = fetch(page) ?: continue
        val doc = Jsoup.parse(html, BASE_URL)
        for (a in doc.select("a[href*='/series/$slug/season/']")) {
            val seg = a.attr("href").substringBefore("?").trimEnd('/').substringAfterLast("/")
            seg.toIntOrNull()?.let { found.add(it) }
        }
        if (found.size > 1) break
    }
    return found.sorted()
}

internal suspend fun MainAPI.loadEpisodes(
    slug: String,
    titleUrl: String,
    poster: String?,
    fetch: suspend (String) -> String?
): List<Episode> {
    val found = LinkedHashMap<String, Episode>()
    var totalHint = 0

    val pages = LinkedHashSet<String>()
    pages.add(titleUrl)
    pages.add("${BASE_URL}watch/tv/$slug")
    for (s in findSeasons(slug, titleUrl, fetch)) {
        pages.add("${BASE_URL}series/$slug/season/$s")
        if (s > 1) pages.add("${BASE_URL}watch/tv/$slug?season=$s")
    }

    for (page in pages) {
        val html = fetch(page) ?: continue
        val doc = Jsoup.parse(html, BASE_URL)
        val text = doc.body()?.text().orEmpty()

        Regex("(\\d+)\\s+total", RegexOption.IGNORE_CASE).find(text)?.let {
            totalHint = maxOf(totalHint, it.groupValues[1].toIntOrNull() ?: 0)
        }
        Regex("(\\d+)\\s+episodes?\\b", RegexOption.IGNORE_CASE).find(text)?.let {
            totalHint = maxOf(totalHint, it.groupValues[1].toIntOrNull() ?: 0)
        }
        for (m in Regex("(\\d{1,4})\\s*[\\u2013-]\\s*(\\d{1,4})").findAll(text)) {
            val from = m.groupValues[1].toIntOrNull() ?: continue
            val to = m.groupValues[2].toIntOrNull() ?: continue
            if (from in 1..2000 && to in 1..2000 && to > from) totalHint = maxOf(totalHint, to)
        }
        val keys = "totalEpisodes|episodeCount|total_episodes|episodes_count|episodesTotal|lastEpisode|maxEpisode|episode_total"
        for (m in Regex("\"?(?:$keys)\"?\\s*[:=]\\s*(\\d+)", RegexOption.IGNORE_CASE).findAll(html)) {
            val n = m.groupValues[1].toIntOrNull() ?: continue
            if (n in 1..2000) totalHint = maxOf(totalHint, n)
        }

        for (a in doc.select("a[href]")) {
            val href = a.attr("href").trim()
            val clean = href.substringBefore("?").trimEnd('/')
            if (!clean.contains(slug) && !clean.contains("/episode/")) continue
            val pair = episodeFromHref(href) ?: continue
            addEpisode(found, slug, pair.first, pair.second, a.text().trim(), poster)
        }

        for (el in doc.select("[data-episode], [data-ep], button, a")) {
            val raw = el.attr("data-episode").ifBlank { el.attr("data-ep") }
            val label = el.text().trim()
            val num = raw.toIntOrNull()
                ?: Regex("^\\s*EP\\s*0*(\\d+)\\s*$", RegexOption.IGNORE_CASE)
                    .find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            addEpisode(found, slug, 1, num, label, poster)
        }
    }

    if (found.isEmpty() && totalHint > 0) {
        for (n in 1..totalHint.coerceAtMost(500)) addEpisode(found, slug, 1, n, "Episode $n", poster)
    }

    return found.values.sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))
}
