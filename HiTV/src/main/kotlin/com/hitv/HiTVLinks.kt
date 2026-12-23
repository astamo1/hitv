package com.hitv

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink

// hitvweb.org is behind Cloudflare. One shared solver is used for all requests.
internal val CloudflareInterceptor = CloudflareKiller()

internal suspend fun MainAPI.collectLinks(
    data: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val res = runCatching { app.get(data, interceptor = CloudflareInterceptor, referer = mainUrl) }.getOrNull()
        ?: return false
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

    doc.select("video[src], video source[src], audio[src]").forEach {
        addUrl(it.attr("abs:src").ifBlank { it.attr("src") })
    }
    doc.select("video source[data-src], video[data-src]").forEach { addUrl(it.attr("data-src")) }
    doc.select("iframe[src], iframe[data-src], embed[src], object[data]").forEach {
        addUrl(
            it.attr("abs:src")
                .ifBlank { it.attr("abs:data") }
                .ifBlank { it.attr("src") }
                .ifBlank { it.attr("data") }
        )
    }
    doc.select("[data-file], [data-url], [data-video], [data-source], [data-stream]").forEach { el ->
        for (attr in listOf("data-file", "data-url", "data-video", "data-source", "data-stream")) {
            addUrl(el.attr(attr))
        }
    }

    // Stream URLs inside inline scripts and JSON blobs.
    val scriptText = doc.select("script").joinToString("\n") { it.data() } + "\n" + html
    Regex("""https?:\\?/\\?/[^"'\s<>\\]+?\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?""")
        .findAll(scriptText)
        .forEach { addUrl(it.value.replace("\\/", "/")) }
    Regex("""["'](?:file|src|url|source|stream|video|link)["']\s*:\s*["']([^"']+)["']""")
        .findAll(scriptText)
        .forEach { addUrl(it.groupValues[1]) }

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
        val ok = runCatching { loadExtractor(u, mainUrl, subtitleCallback, callback) }.isSuccess
        if (ok) any = true
    }
    return any
}
