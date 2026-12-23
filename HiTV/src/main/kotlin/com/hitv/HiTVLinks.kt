package com.hitv

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink

// Clicks the play button of the players that need one.
private val CLICK_PLAY_SCRIPT = """
    (function() {
        try {
            ['.jw-icon-display','.play-button','.btn-play','.vjs-big-play-button',
             '.pd-play','[class*=play]','[id*=play]'].forEach(function(s){
                document.querySelectorAll(s).forEach(function(e){
                    try { e.click(); } catch (_) {}
                });
            });
            document.querySelectorAll('video').forEach(function(v){
                try { v.muted = true; v.play(); } catch (_) {}
            });
        } catch (_) {}
    })();
""".trimIndent()

private val MEDIA_REGEX = Regex("""\.m3u8|\.mp4""")

// Hosts that are never a video player.
private val SKIP_HOSTS = listOf(
    "google", "gstatic", "cloudflare", "doubleclick", "googletagmanager",
    "google-analytics", "facebook", "yandex", "clarity.ms", "jquery",
    "bootstrap", "fontawesome"
)

private fun isSkipped(url: String): Boolean {
    val lower = url.lowercase()
    return SKIP_HOSTS.any { lower.contains(it) }
}

/**
 * Reads the links of one episode page.
 *
 * 1. The page HTML is parsed first, because it is fast.
 * 2. When the HTML holds no media link, the page is opened in a hidden
 *    WebView and the player request (.m3u8 or .mp4) is caught. Many players
 *    build their stream URL in JavaScript, so this step is required.
 * 3. Embedded player pages found in the HTML are tried the same way.
 */
internal suspend fun MainAPI.collectLinks(
    data: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val res = runCatching { app.get(data, interceptor = CloudflareInterceptor, referer = mainUrl) }.getOrNull()
    val html = res?.text.orEmpty()
    val doc = res?.document

    val mediaUrls = LinkedHashSet<String>()
    val embedUrls = LinkedHashSet<String>()

    fun addUrl(rawIn: String?) {
        var raw = rawIn?.trim()?.replace("\\/", "/")?.replace("&amp;", "&") ?: return
        if (raw.startsWith("//")) raw = "https:$raw"
        if (!raw.startsWith("http") && !raw.startsWith("/")) return
        if (raw.startsWith("/")) raw = mainUrl.trimEnd('/') + raw
        if (isSkipped(raw)) return
        val lower = raw.lowercase()
        when {
            lower.contains(".m3u8") -> mediaUrls.add(raw)
            Regex("""\.(mp4|webm|mkv)(\?|$)""").containsMatchIn(lower) -> mediaUrls.add(raw)
            else -> if (!lower.contains("hitvweb.org")) embedUrls.add(raw)
        }
    }

    doc?.select("video[src], video source[src], audio[src]")?.forEach {
        addUrl(it.attr("abs:src").ifBlank { it.attr("src") })
    }
    doc?.select("video source[data-src], video[data-src]")?.forEach { addUrl(it.attr("data-src")) }
    doc?.select("iframe[src], iframe[data-src], embed[src], object[data]")?.forEach {
        addUrl(
            it.attr("abs:src")
                .ifBlank { it.attr("abs:data") }
                .ifBlank { it.attr("src") }
                .ifBlank { it.attr("data") }
        )
    }
    doc?.select("[data-file], [data-url], [data-video], [data-source], [data-stream]")?.forEach { el ->
        for (attr in listOf("data-file", "data-url", "data-video", "data-source", "data-stream")) {
            addUrl(el.attr(attr))
        }
    }

    // Stream URLs inside inline scripts and JSON blobs.
    val scriptText = doc?.select("script")?.joinToString("\n") { it.data() }.orEmpty() + "\n" + html
    Regex("""https?:\\?/\\?/[^"'\s<>\\]+?\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?""")
        .findAll(scriptText)
        .forEach { addUrl(it.value.replace("\\/", "/")) }
    Regex("""["'](?:file|src|url|source|stream|video|link)["']\s*:\s*["']([^"']+)["']""")
        .findAll(scriptText)
        .forEach { addUrl(it.groupValues[1]) }

    var any = emitMedia(mediaUrls, callback)
    for (u in embedUrls.take(6)) {
        if (runCatching { loadExtractor(u, mainUrl, subtitleCallback, callback) }.getOrDefault(false)) any = true
    }
    if (any) return true

    // Nothing in the HTML, so run the real player in a hidden browser.
    val players = LinkedHashSet<String>()
    players.add(data)
    // The site names the episode number in different ways.
    if (data.contains("episode=")) {
        players.add(data.replace("episode=", "ep="))
    }
    // Episode 1 plays on the plain page, with no query.
    if (data.contains("episode=1") && !data.contains("season=")) {
        players.add(data.substringBefore("?"))
    }
    embedUrls.take(2).forEach { players.add(it) }
    for (player in players) {
        if (catchWithWebView(player, data, callback)) {
            any = true
            break
        }
    }
    return any
}

internal suspend fun MainAPI.emitMedia(urls: Set<String>, callback: (ExtractorLink) -> Unit): Boolean {
    var any = false
    for (u in urls) {
        val type = if (u.lowercase().contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        callback(newExtractorLink(source = name, name = name, url = u, type = type) {
            this.referer = mainUrl
            this.quality = getQualityFromName(u)
        })
        any = true
    }
    return any
}

/** Opens [playerUrl] in a hidden WebView and catches the stream request. */
private suspend fun MainAPI.catchWithWebView(
    playerUrl: String,
    referer: String,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val request = runCatching {
        WebViewResolver(
            interceptUrl = MEDIA_REGEX,
            userAgent = null,
            useOkhttp = false,
            script = CLICK_PLAY_SCRIPT,
            timeout = 40_000L
        ).resolveUsingWebView(playerUrl, referer = referer).first
    }.getOrNull() ?: return false

    val url = request.url.toString()
    if (url.isBlank() || isSkipped(url)) return false
    if (url.contains(".m3u8", ignoreCase = true)) {
        val links = runCatching {
            M3u8Helper.generateM3u8(name, url, referer = referer)
        }.getOrDefault(emptyList())
        if (links.isNotEmpty()) {
            links.forEach(callback)
            return true
        }
        return emitMedia(setOf(url), callback)
    }
    if (url.contains(".mp4", ignoreCase = true)) return emitMedia(setOf(url), callback)
    return false
}

// One Cloudflare solver for the whole plugin.
internal val CloudflareInterceptor = com.lagradost.cloudstream3.network.CloudflareKiller()
