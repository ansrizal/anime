package com.mirainime

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.NiceResponse
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

class MirainimeProvider : MainAPI() {
    override var mainUrl = "https://mirainime.com"
    override var name = "Mirainime"
    override var lang = "id"
    override val hasQuickSearch = true
    override val hasMainPage = true
    override val hasDownloadSupport = true

    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    override val mainPage = mainPageOf(
        "$mainUrl/ongoing/episodes?page=" to "Anime Ongoing",
        "$mainUrl/search/load-more?genre=&status=&type=&season=&year=&sort=title&page=" to "Daftar Anime",
        "$mainUrl/search/load-more?genre=&status=complete&type=&season=&year=&sort=popularity&page=" to "Anime Complete"
    )

    private val jsonMapper = jacksonObjectMapper()

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val desktopHeaders = mapOf(
        "User-Agent" to userAgent,
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl
    )

    private fun String.encodeUri(): String = URLEncoder.encode(this, "UTF-8")

    private fun getProperAnimeLink(uri: String): String {
        return if (uri.contains("/episode/")) {
            val base = uri.substringBefore("/episode/")
            if (base.startsWith("http")) base else fixUrl(base)
        } else {
            fixUrl(uri)
        }
    }

    private fun extractPlayerOptionsJson(html: String): String? {
        val marker = Regex("window\\.b2PlayerOptions\\s*=\\s*").find(html) ?: return null
        var i = marker.range.last + 1
        while (i < html.length && html[i] != '{') i++
        if (i >= html.length) return null
        val start = i
        var depth = 0
        var inString = false
        var escaped = false
        while (i < html.length) {
            val c = html[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return html.substring(start, i + 1)
                    }
                }
            }
            i++
        }
        return null
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = request.data + page
        val res = app.get(
            url,
            headers = desktopHeaders + mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "Accept" to "application/json, text/html, */*"
            )
        )
        val body = res.text.trim()

        var hasNext = true
        val html = if (body.startsWith("{") || body.startsWith("[")) {
            try {
                val node = jsonMapper.readTree(body)
                val nextNode = node.get("next_page") ?: node.get("has_more") ?: node.get("hasMore")
                if (nextNode != null) hasNext = !(nextNode.isNull || nextNode.asText() == "false" || nextNode.asText() == "0")
                node.get("html")?.asText()
                    ?: node.get("data")?.get("html")?.asText()
                    ?: ""
            } catch (e: Exception) {
                ""
            }
        } else body

        val document = org.jsoup.Jsoup.parse(html, mainUrl)
        val searchResults = mutableListOf<SearchResponse>()

        document.select(".ctx-card").forEach { card ->
            card.toSearchResult()?.let { searchResults.add(it) }
        }

        if (searchResults.isEmpty()) {
            document.select("a[href*=\"/anime/\"]").forEach { link ->
                val href = link.attr("href")
                if (href.endsWith("/download")) return@forEach
                val img = link.selectFirst("img") ?: link.parent()?.selectFirst("img")
                val title = img?.attr("alt")?.ifBlank { null }
                    ?: link.selectFirst("h3, h2, p")?.text()?.ifBlank { null }
                    ?: link.text().ifBlank { null }
                    ?: return@forEach
                val poster = img?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                    ?: img?.attr("data-src")
                val epNum = Regex("/episode/(\\d+)").find(href)?.groupValues?.get(1)?.toIntOrNull()

                searchResults.add(
                    newAnimeSearchResponse(title.trim(), getProperAnimeLink(href), TvType.Anime) {
                        this.posterUrl = fixUrlNull(poster)
                        if (epNum != null) addSub(epNum)
                    }
                )
            }
        }

        return newHomePageResponse(
            HomePageList(request.name, searchResults.distinctBy { it.url }),
            hasNext = hasNext && searchResults.isNotEmpty()
        )
    }

    private fun Element.toSearchResult(): AnimeSearchResponse? {
        val linkElem = this.selectFirst("a[href*=\"/anime/\"]") ?: return null
        val href = getProperAnimeLink(linkElem.attr("href"))
        val title = this.selectFirst("h3 a, h3, h2, .sidebar-ep-title")?.text()?.ifBlank { null }
            ?: linkElem.attr("title").ifBlank { null }
            ?: this.selectFirst("img")?.attr("alt")?.ifBlank { null }
            ?: return null

        val img = this.selectFirst("img")
        val posterUrl = img?.attr("src")?.takeIf { it.isNotBlank() && !it.contains("data:image") }
            ?: img?.attr("data-src")
            ?: img?.attr("data-lazy-src")

        val fullText = this.text()
        val epMatch = Regex("(?i)(?:EP|Episode)\\s*(\\d+)").find(fullText)
        val epNum = epMatch?.groupValues?.get(1)?.toIntOrNull()

        return newAnimeSearchResponse(title.trim(), href, TvType.Anime) {
            this.posterUrl = fixUrlNull(posterUrl)
            if (epNum != null) {
                this.addSub(epNum)
            }
        }
    }

    data class LiveSearchResult(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("year") val year: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("episode_url") val episodeUrl: String? = null,
        @JsonProperty("episode_label") val episodeLabel: String? = null
    )

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val url = "$mainUrl/search/live?q=${query.encodeUri()}"
        return try {
            val responseText = app.get(url, headers = desktopHeaders).text
            val items: List<LiveSearchResult> = jsonMapper.readValue(responseText)
            items.mapNotNull { item ->
                val title = item.title ?: return@mapNotNull null
                val itemUrl = item.url ?: item.episodeUrl ?: return@mapNotNull null
                val cleanUrl = getProperAnimeLink(itemUrl)
                val epNum = item.episodeLabel?.let { Regex("(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                newAnimeSearchResponse(title, cleanUrl, TvType.Anime) {
                    this.posterUrl = fixUrlNull(item.poster)
                    if (epNum != null) {
                        this.addSub(epNum)
                    }
                }
            }
        } catch (e: Exception) {
            search(query)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/anime-list?q=${query.encodeUri()}"
        val document = app.get(url, headers = desktopHeaders).document
        val searchResults = mutableListOf<SearchResponse>()

        document.select(".ctx-card").forEach { card ->
            card.toSearchResult()?.let { searchResults.add(it) }
        }

        if (searchResults.isEmpty()) {
            document.select("a[href*=\"/anime/\"]").forEach { link ->
                val href = link.attr("href")
                val title = link.text().ifBlank { link.select("img").attr("alt") }
                val poster = link.select("img").attr("src")
                if (title.isNotBlank() && href.contains("/anime/")) {
                    searchResults.add(
                        newAnimeSearchResponse(title.trim(), getProperAnimeLink(href), TvType.Anime) {
                            this.posterUrl = fixUrlNull(poster)
                        }
                    )
                }
            }
        }

        return searchResults.distinctBy { it.url }
    }

    data class B2Episode(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("episode_number") val episodeNumber: Int? = null,
        @JsonProperty("title") val title: String? = null
    )

    data class B2PlayerOptions(
        @JsonProperty("episodeId") val episodeId: Any? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("currentEp") val currentEp: Int? = null,
        @JsonProperty("episodes") val episodes: List<B2Episode>? = null
    )

    override suspend fun load(url: String): LoadResponse {
        val animeUrl = getProperAnimeLink(url)
        val document = app.get(animeUrl, headers = desktopHeaders).document
        val docHtml = document.html()
        val docText = document.text()

        val title = document.selectFirst("h2, h1, meta[property=\"og:title\"]")?.run {
            if (tagName() == "meta") attr("content") else text()
        }?.replace(Regex("(?i)Nonton|Sub Indo|Streaming|Download|Gratis|Mirainime"), "")?.trim() ?: "Anime"

        val posterUrl = document.selectFirst("meta[property=\"og:image\"]")?.attr("content")
            ?: document.selectFirst(".poster-skeleton + img, img[alt*=\"poster\" i], img[src*=\"storage\"]")?.attr("src")

        val synopsis = document.selectFirst("div[itemprop=\"description\"], meta[name=\"description\"]")?.run {
            if (tagName() == "meta") attr("content") else text()
        }

        val genres = document.select("a[href*=\"/genre/\"]").map { it.text() }.distinct()

        val status = when {
            docText.contains("Ongoing", true) -> ShowStatus.Ongoing
            else -> ShowStatus.Completed
        }

        val slug = animeUrl.substringAfter("/anime/").trim('/')
        val episodesList = mutableListOf<Episode>()

        fun parsePlayerOptions(html: String) {
            val jsonString = extractPlayerOptionsJson(html) ?: return
            try {
                val playerOptions: B2PlayerOptions = jsonMapper.readValue(jsonString)
                val epSlug = playerOptions.slug ?: slug
                playerOptions.episodes?.forEach { ep ->
                    val epNum = ep.episodeNumber ?: return@forEach
                    val epTitle = ep.title?.ifBlank { null } ?: "Episode $epNum"
                    episodesList.add(
                        newEpisode("$mainUrl/anime/$epSlug/episode/$epNum") {
                            this.name = epTitle
                            this.episode = epNum
                        }
                    )
                }
            } catch (_: Exception) {
            }
        }

        parsePlayerOptions(docHtml)

        if (episodesList.isEmpty()) {
            val firstEpUrl = document.selectFirst("a[href*=\"/episode/\"]")?.attr("href")?.let { fixUrl(it) }
                ?: "$mainUrl/anime/$slug/episode/1"
            try {
                parsePlayerOptions(app.get(firstEpUrl, headers = desktopHeaders).text)
            } catch (_: Exception) {
            }
        }

        if (episodesList.isEmpty()) {
            val totalEpCount = Regex("(?i)(?:numberOfEpisodes|Total\\s*Episodes?)[^\\d]*(\\d+)")
                .find(docHtml)?.groupValues?.get(1)?.toIntOrNull() ?: 52
            val totalPages = maxOf(1, Math.ceil(totalEpCount / 52.0).toInt())
            for (pageNum in 1..minOf(totalPages, 50)) {
                try {
                    val pageDoc = if (pageNum == 1) document
                    else app.get("$animeUrl?page=$pageNum", headers = desktopHeaders).document
                    pageDoc.select("a[href*=\"/episode/\"], button[onclick*=\"__goEpisode\"]").forEach { elem ->
                        val epUrl = if (elem.tagName() == "a") {
                            fixUrl(elem.attr("href"))
                        } else {
                            Regex("__goEpisode\\s*\\(\\s*'([^']+)'\\s*,\\s*(\\d+)\\s*\\)")
                                .find(elem.attr("onclick"))
                                ?.let { "$mainUrl/anime/${it.groupValues[1]}/episode/${it.groupValues[2]}" }
                        }
                        if (epUrl != null && epUrl.contains("/episode/") && !epUrl.endsWith("/download")) {
                            val epNum = Regex("/episode/(\\d+)").find(epUrl)?.groupValues?.get(1)?.toIntOrNull()
                            val epTitle = elem.select(".sidebar-ep-title, h3, .title").text()
                                .ifBlank { elem.text() }.ifBlank { "Episode ${epNum ?: ""}" }
                            episodesList.add(
                                newEpisode(epUrl) {
                                    this.name = epTitle
                                    this.episode = epNum
                                }
                            )
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        return newAnimeLoadResponse(title, animeUrl, TvType.Anime) {
            this.posterUrl = fixUrlNull(posterUrl)
            this.plot = synopsis
            this.tags = genres
            this.showStatus = status
            addEpisodes(DubStatus.Subbed, episodesList.distinctBy { it.data }.sortedBy { it.episode ?: 0 })
        }
    }

    // =====================================================================
    //  LOAD LINKS (SESUAI player.js: /json?preflight=1, stream_urls,
    //  gdrive_sources, alternates, hls_url, mirror-on-demand)
    // =====================================================================

    private fun qualityFromLabel(label: String?): Int {
        val l = label?.lowercase() ?: return Qualities.Unknown.value
        return when {
            l.contains("2160") || l.contains("4k") -> Qualities.P2160.value
            l.contains("1080") -> Qualities.P1080.value
            l.contains("720") -> Qualities.P720.value
            l.contains("480") -> Qualities.P480.value
            l.contains("360") -> Qualities.P360.value
            l.contains("240") -> Qualities.P240.value
            else -> Qualities.Unknown.value
        }
    }

    private val urlKeys = setOf(
        "url", "src", "file", "link", "source", "stream", "stream_url", "streamurl",
        "hls", "hlsurl", "hls_url", "m3u8", "playlist", "download", "download_url",
        "direct", "direct_url", "video", "video_url", "embed", "embed_url", "mirror", "mirror_url"
    )

    private val ignoreKeys = setOf(
        "poster", "posterurl", "thumbnail", "thumb", "image", "logo", "logourl", "cover",
        "prevurl", "nexturl", "gridurl", "avatar", "banner", "ad_url", "adurl", "share_url",
        "spriteurl", "sprite"
    )

    private val labelKeys = listOf("resolution", "quality", "label", "res", "size", "name", "title", "server", "host")

    private data class FoundUrl(val url: String, val label: String?, val isSubtitle: Boolean)

    private fun harvestUrls(node: JsonNode?, parentLabel: String?, key: String?, out: MutableList<FoundUrl>) {
        if (node == null || node.isNull) return
        when {
            node.isObject -> {
                val ownLabel = labelKeys.firstNotNullOfOrNull { k ->
                    node.get(k)?.takeIf { it.isTextual || it.isNumber }?.asText()?.ifBlank { null }
                }
                val label = when {
                    ownLabel != null && parentLabel != null && key?.contains("alternate", true) == true ->
                        "$parentLabel (Mirror)"
                    ownLabel != null -> ownLabel
                    else -> parentLabel
                }
                node.fields().forEach { (k, v) -> harvestUrls(v, label, k, out) }
            }
            node.isArray -> {
                val lbl = if (key?.contains("alternate", true) == true && parentLabel != null)
                    "$parentLabel (Mirror)" else parentLabel
                node.forEach { harvestUrls(it, lbl, key, out) }
            }
            node.isTextual -> {
                val k = key?.lowercase() ?: return
                if (k in ignoreKeys) return
                val v = node.asText().trim().replace("\\/", "/")
                if (v.isBlank()) return
                val looksLikeUrl = v.startsWith("http") || v.startsWith("//") ||
                        (v.startsWith("/") && k in urlKeys)
                if (!looksLikeUrl) return
                val lower = v.lowercase().substringBefore("?")
                if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                    lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".svg") ||
                    lower.contains("sprite.vtt")
                ) return
                val isSub = lower.endsWith(".vtt") || lower.endsWith(".srt") || lower.endsWith(".ass") ||
                        k.contains("subtitle") || k.contains("caption")
                if (isSub || k in urlKeys || k.contains("url") || k.contains("hls") ||
                    lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains(".mkv")
                ) {
                    val lbl = when {
                        k.contains("hls") || k == "m3u8" -> parentLabel ?: "Auto (HLS)"
                        else -> parentLabel
                    }
                    out.add(FoundUrl(v, lbl, isSub))
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val slugEpMatch = Regex("/anime/([^/]+)/episode/(\\d+)").find(data)
            ?: Regex("/embed/([^/]+)/(\\d+)").find(data)
        val urlSlug = slugEpMatch?.groupValues?.get(1)
            ?: data.substringAfter("/anime/").substringBefore("/episode/").trim('/')
        val epNum = slugEpMatch?.groupValues?.get(2)?.toIntOrNull() ?: 1

        var foundLinks = false
        val addedUrls = mutableSetOf<String>()
        val cookieJar = mutableMapOf<String, String>()

        fun xsrfFromCookie(): String? =
            cookieJar["XSRF-TOKEN"]?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }

        suspend fun sGet(url: String, extra: Map<String, String> = emptyMap()): NiceResponse {
            val res = app.get(url, headers = desktopHeaders + extra, cookies = cookieJar.toMap())
            cookieJar.putAll(res.cookies)
            return res
        }

        suspend fun sPostJson(url: String, body: Map<String, Any?>, extra: Map<String, String>): NiceResponse {
            val cleanHeaders = desktopHeaders + extra.filterKeys { !it.equals("Content-Type", true) }
            val res = app.post(url, headers = cleanHeaders, cookies = cookieJar.toMap(), json = body)
            cookieJar.putAll(res.cookies)
            return res
        }

        fun cookieHeader(): String = cookieJar.entries.joinToString("; ") { "${it.key}=${it.value}" }

        fun isHtmlWebpageUrl(url: String): Boolean {
            val clean = url.lowercase().substringBefore("?")
            return clean.endsWith("/download") ||
                    clean.endsWith("/embed") ||
                    clean.contains("sprite.vtt") ||
                    clean.contains("auctionr.org") ||
                    clean.contains("bauval.org") ||
                    (clean.contains("mirainime.com/anime/") && !clean.contains("/stream") && !clean.contains(".m3u8") && !clean.contains(".mp4")) ||
                    (clean.contains("mirainime.com/embed/") && !clean.contains("/stream") && !clean.contains(".m3u8") && !clean.contains(".mp4"))
        }

        fun isDirectVideoUrl(url: String): Boolean {
            val clean = url.lowercase()
            return clean.contains(".mp4") ||
                    clean.contains(".m3u8") ||
                    clean.contains(".mkv") ||
                    clean.contains(".webm") ||
                    clean.contains("inline=true") ||
                    clean.contains("/stream/") ||
                    clean.contains("/video/") ||
                    clean.contains("arianeglenys") ||
                    clean.contains("suzune") ||
                    clean.contains("ichinose") ||
                    clean.contains("kurapika") ||
                    clean.contains("erisboreas") ||
                    clean.contains("suguha") ||
                    clean.contains("mirainime.com/storage/") ||
                    clean.contains("b2.mirainime") ||
                    clean.contains("dl.mirainime") ||
                    clean.contains("stream.mirainime") ||
                    clean.contains("my.id")
        }

        suspend fun addDirectLink(label: String, qualityVal: Int, url: String, referer: String) {
            val cleanUrl = fixUrl(url)
            if (cleanUrl.isBlank() || !cleanUrl.startsWith("http")) return
            if (isHtmlWebpageUrl(cleanUrl)) return
            if (!addedUrls.add(cleanUrl)) return

            val lowerUrl = cleanUrl.lowercase()
            val linkType = when {
                lowerUrl.contains(".m3u8") || lowerUrl.contains("hls") -> ExtractorLinkType.M3U8
                lowerUrl.contains(".mp4") || lowerUrl.contains(".mkv") || lowerUrl.contains(".webm") -> ExtractorLinkType.VIDEO
                else -> ExtractorLinkType.VIDEO
            }

            val linkHeaders = mutableMapOf(
                "User-Agent" to userAgent,
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl
            )
            if (lowerUrl.contains("mirainime") && cookieJar.isNotEmpty()) {
                linkHeaders["Cookie"] = cookieHeader()
            }

            callback(
                newExtractorLink(
                    "Mirainime",
                    label,
                    cleanUrl,
                    linkType
                ) {
                    this.quality = qualityVal
                    this.referer = "$mainUrl/"
                    this.headers = linkHeaders
                }
            )
            foundLinks = true
        }

        suspend fun resolveDownloadLink(href: String): String {
            val fixHref = fixUrl(href)
            if (!fixHref.startsWith("http")) return ""

            val paramRegex = Regex("[?&](?:url|link|target|data|dest|redirect|to)=([^&]+)")
            val paramValue = paramRegex.find(fixHref)?.groupValues?.get(1)
            if (!paramValue.isNullOrBlank()) {
                val decodedUrl = runCatching { URLDecoder.decode(paramValue, "UTF-8") }.getOrDefault(paramValue)
                if (decodedUrl.startsWith("http")) return decodedUrl
                val b64Decoded = runCatching {
                    String(java.util.Base64.getDecoder().decode(decodedUrl), Charsets.UTF_8)
                }.getOrNull()
                if (b64Decoded != null && b64Decoded.startsWith("http")) return b64Decoded
            }

            if (fixHref.contains("mirainime.com") && !isDirectVideoUrl(fixHref)) {
                try {
                    val res = app.get(fixHref, headers = desktopHeaders, cookies = cookieJar.toMap())
                    if (res.url.isNotBlank() && res.url != fixHref && res.url.startsWith("http")) {
                        return res.url
                    }
                } catch (_: Exception) {
                }
            }

            return fixHref
        }

        suspend fun processUrl(url: String, label: String?, referer: String) {
            val cleanUrl = fixUrl(if (url.startsWith("//")) "https:$url" else url)
            if (cleanUrl.isBlank() || cleanUrl.contains("javascript:") || !cleanUrl.startsWith("http")) return
            if (addedUrls.contains(cleanUrl) || isHtmlWebpageUrl(cleanUrl)) return
            val lbl = label?.ifBlank { null } ?: "Mirainime Server"
            val q = qualityFromLabel(lbl).takeIf { it != Qualities.Unknown.value }
                ?: qualityFromLabel(cleanUrl)

            if (isDirectVideoUrl(cleanUrl)) {
                addDirectLink(lbl, q, cleanUrl, referer)
            } else {
                val loaded = runCatching { loadExtractor(cleanUrl, referer, subtitleCallback, callback) }
                    .getOrDefault(false)
                addedUrls.add(cleanUrl)
                if (loaded) foundLinks = true
            }
        }

        // State token yang bisa diperbarui oleh response `/json`
        var epPageUrl = "$mainUrl/anime/$urlSlug/episode/$epNum"
        var realSlug = urlSlug
        var epId: String? = null
        var csrfToken: String? = null
        var xStreamToken: String? = null
        var mirrorToken: String? = null
        var grantUrl = "$mainUrl/player/gate/ad"
        var passUntil = 0L
        var clicksRequired = 4
        var embedUrlFromPage: String? = null
        var downloadUrlFromPage: String? = null
        var epDocHtml = ""

        /**
         * Memproses JSON sesuai struktur asli di player.js:
         * - stream_urls (dengan alternates)
         * - gdrive_sources / gdriveSources (dengan alternates)
         * - hls_url / hlsUrl
         * - sources
         */
        suspend fun processJsonText(text: String, referer: String): Pair<Boolean, Boolean> {
            val before = foundLinks
            val trimmed = text.trim()
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return false to false
            val root = runCatching { jsonMapper.readTree(trimmed) }.getOrNull() ?: return false to false

            // Update mirror_token jika ada di response (sesuai player.js)
            (root.get("mirror_token") ?: root.get("mirrorToken"))
                ?.asText()?.ifBlank { null }?.let { mirrorToken = it }

            val gateRequired = root.get("error")?.asText() == "gate_required"

            suspend fun parseSourceArray(arrNode: JsonNode?, prefix: String) {
                arrNode?.takeIf { it.isArray }?.forEach { node ->
                    val res = (node.get("resolution") ?: node.get("quality") ?: node.get("label"))
                        ?.asText()?.ifBlank { null } ?: "Auto"
                    val q = qualityFromLabel(res)
                    val mainUrlItem = (node.get("url") ?: node.get("file") ?: node.get("src"))
                        ?.asText()?.trim()?.replace("\\/", "/")
                    if (!mainUrlItem.isNullOrBlank()) {
                        addDirectLink("$prefix ($res)", q, mainUrlItem, referer)
                    }
                    // Parse mirror alternates sesuai _allUrlsFor() di player.js
                    node.get("alternates")?.takeIf { it.isArray }?.forEachIndexed { idx, alt ->
                        val altUrl = (if (alt.isTextual) alt.asText() else alt.get("url")?.asText())
                            ?.trim()?.replace("\\/", "/")
                        if (!altUrl.isNullOrBlank()) {
                            addDirectLink("$prefix Mirror ${idx + 1} ($res)", q, altUrl, referer)
                        }
                    }
                }
            }

            // 1. stream_urls (utama dari /json?preflight=1)
            parseSourceArray(root.get("stream_urls"), "Mirainime Stream")

            // 2. gdrive_sources & gdriveSources
            parseSourceArray(root.get("gdrive_sources"), "Mirainime MP4")
            parseSourceArray(root.get("gdriveSources"), "Mirainime MP4")

            // 3. hls_url & hlsUrl
            (root.get("hls_url") ?: root.get("hlsUrl"))
                ?.asText()?.trim()?.replace("\\/", "/")
                ?.takeIf { it.startsWith("http") }
                ?.let { hls ->
                    addDirectLink("Mirainime HLS (Auto)", Qualities.Unknown.value, hls, referer)
                }

            // 4. sources
            root.get("sources")?.takeIf { it.isArray }?.forEach { node ->
                val url = (node.get("url") ?: node.get("file") ?: node.get("src"))
                    ?.asText()?.trim()?.replace("\\/", "/") ?: return@forEach
                val res = (node.get("resolution") ?: node.get("quality") ?: node.get("label"))
                    ?.asText()?.ifBlank { null } ?: "Server"
                val name = node.get("name")?.asText()?.ifBlank { null } ?: "Mirainime $res"
                processUrl(url, name, referer)

                node.get("alternates")?.takeIf { it.isArray }?.forEachIndexed { idx, alt ->
                    val altUrl = (if (alt.isTextual) alt.asText() else alt.get("url")?.asText())
                        ?.trim()?.replace("\\/", "/")
                    if (!altUrl.isNullOrBlank()) {
                        processUrl(altUrl, "$name (Mirror ${idx + 1})", referer)
                    }
                }
            }

            // 5. Fallback recursive harvester untuk format JSON lain
            val found = mutableListOf<FoundUrl>()
            harvestUrls(root, null, null, found)
            for (f in found) {
                if (f.isSubtitle) {
                    subtitleCallback(SubtitleFile(f.label ?: "Indonesia", fixUrl(f.url)))
                } else {
                    processUrl(f.url, f.label, referer)
                }
            }

            return (foundLinks && !before) to gateRequired
        }

        // ---------- 1. Buka halaman episode ----------
        val epPageCandidates = listOf(
            "$mainUrl/anime/$urlSlug/episode/$epNum",
            "$mainUrl/anime/$urlSlug-sub-indo/episode/$epNum"
        ).distinct()

        fun extractTokensFromPlayerOptions(json: String) {
            runCatching {
                val node = jsonMapper.readTree(json)
                realSlug = node.get("slug")?.asText()?.ifBlank { null } ?: realSlug
                if (epId.isNullOrBlank()) epId = node.get("episodeId")?.asText()?.ifBlank { null }

                // Sesuai _streamToken(e) di player.js: exp + "." + sigs[String(ep)]
                val tokens = node.get("streamTokens")
                val exp = tokens?.get("exp")?.asText()
                val sigs = tokens?.get("sigs")
                val sig = sigs?.get(epNum.toString())?.asText()
                    ?: epId?.let { sigs?.get(it)?.asText() }
                    ?: node.get("streamToken")?.asText()

                if (!exp.isNullOrBlank() && !sig.isNullOrBlank()) {
                    xStreamToken = "$exp.$sig"
                } else if (!sig.isNullOrBlank() && sig.contains(".")) {
                    xStreamToken = sig
                }

                mirrorToken = (node.get("mirrorToken") ?: node.get("mirror_token"))
                    ?.asText()?.ifBlank { null } ?: mirrorToken
            }
        }

        for (candidate in epPageCandidates) {
            try {
                val res = sGet(candidate)
                if (res.code >= 400) continue
                val html = res.text
                val doc = res.document
                epPageUrl = candidate
                epDocHtml = html

                csrfToken = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.ifBlank { null }
                    ?: Regex("window\\.csrfToken\\s*=\\s*['\"]([^'\"]+)['\"]").find(html)?.groupValues?.get(1)

                val gate = doc.selectFirst("#player-gate")
                epId = gate?.attr("data-episode-id")?.ifBlank { null }
                    ?: doc.selectFirst("[data-episode-id]")?.attr("data-episode-id")?.ifBlank { null }
                grantUrl = gate?.attr("data-grant-url")?.ifBlank { null } ?: grantUrl
                passUntil = gate?.attr("data-pass-until")?.toLongOrNull() ?: 0L
                clicksRequired = gate?.attr("data-ad-clicks-required")?.toIntOrNull()
                    ?: gate?.attr("data-ad-clicks")?.toIntOrNull()
                    ?: 4

                embedUrlFromPage = Regex("\"embedUrl\"\\s*:\\s*\"([^\"]+)\"").find(html)
                    ?.groupValues?.get(1)?.replace("\\/", "/")
                downloadUrlFromPage = doc.selectFirst("a#download-link")?.attr("href")?.ifBlank { null }

                extractPlayerOptionsJson(html)?.let { extractTokensFromPlayerOptions(it) }
                break
            } catch (_: Exception) {
            }
        }

        val ajaxHeaders = mutableMapOf(
            "Accept" to "application/json, text/plain, */*",
            "X-Requested-With" to "XMLHttpRequest",
            "Referer" to epPageUrl
        )
        fun refreshAjaxTokens() {
            csrfToken?.let { ajaxHeaders["X-CSRF-TOKEN"] = it }
            xsrfFromCookie()?.let { ajaxHeaders["X-XSRF-TOKEN"] = it }
            xStreamToken?.let { ajaxHeaders["X-Stream-Token"] = it }
            mirrorToken?.let { ajaxHeaders["X-Mirror-Token"] = it }
        }
        refreshAjaxTokens()

        // Ambil source jika sudah tersedia di window.b2PlayerOptions
        extractPlayerOptionsJson(epDocHtml)?.let { processJsonText(it, epPageUrl) }

        // ---------- 2. Buka gerbang iklan ----------
        suspend fun unlockGate(): Boolean {
            if (epId.isNullOrBlank()) return false
            var isGranted = false
            val maxTries = maxOf(clicksRequired, 10)
            for (i in 1..maxTries) {
                try {
                    refreshAjaxTokens()
                    val res = sPostJson(
                        grantUrl,
                        mapOf(
                            "episode_id" to (epId!!.toIntOrNull() ?: epId),
                            "cf-turnstile-response" to ""
                        ),
                        ajaxHeaders
                    )
                    if (res.code >= 400 && res.code != 422) break
                    val tree = runCatching { jsonMapper.readTree(res.text) }.getOrNull() ?: break
                    val ok = tree.get("ok")?.asBoolean() == true
                    if (!ok) break

                    val grantedNode = tree.get("granted")
                    val isGrantedFalse = grantedNode != null && grantedNode.isBoolean && !grantedNode.asBoolean()
                    val passUntilVal = tree.get("pass_until")?.asLong(0) ?: 0L

                    if (!isGrantedFalse || passUntilVal > 0) {
                        isGranted = true
                        break
                    }
                } catch (_: Exception) {
                    break
                }
            }
            refreshAjaxTokens()
            return isGranted
        }

        if (passUntil <= System.currentTimeMillis() / 1000) {
            unlockGate()
        }

        try {
            val html = sGet(epPageUrl).text
            extractPlayerOptionsJson(html)?.let { json ->
                extractTokensFromPlayerOptions(json)
                processJsonText(json, epPageUrl)
            }
            Regex("<meta name=\"csrf-token\" content=\"([^\"]+)\"").find(html)?.groupValues?.get(1)?.let {
                csrfToken = it
            }
        } catch (_: Exception) {
        }
        refreshAjaxTokens()

        // ---------- 3. Endpoint JSON resmi dari player.js (`/json?preflight=1`) + fallback ----------
        val slugs = listOf(realSlug, urlSlug, "$urlSlug-sub-indo").distinct()
        val jsonEndpoints = buildList {
            slugs.forEach {
                // Endpoint utama sesuai player.js
                add("$mainUrl/anime/$it/episode/$epNum/json?preflight=1")
                add("$mainUrl/anime/$it/episode/$epNum/json")
                // Fallback endpoint lama
                add("$mainUrl/anime/$it/episode/$epNum/streams")
                add("$mainUrl/embed/$it/$epNum/streams")
            }
            if (!epId.isNullOrBlank()) {
                add("$mainUrl/episode/$epId/streams")
                add("$mainUrl/player/streams/$epId")
                add("$mainUrl/embed/$epId/streams")
            }
        }.distinct()

        suspend fun tryJsonEndpoint(url: String, retryGate: Boolean = true): Boolean {
            try {
                refreshAjaxTokens()
                val isEmbedEndpoint = url.contains("/embed/")
                val ref = if (isEmbedEndpoint) "$mainUrl/embed/$urlSlug/$epNum" else epPageUrl
                val headers = ajaxHeaders + mapOf("Referer" to ref)
                val res = sGet(url, headers)
                if ((res.code == 403 || res.code == 401) && retryGate && !isEmbedEndpoint) {
                    if (unlockGate()) return tryJsonEndpoint(url, retryGate = false)
                    return false
                }
                if (res.code < 400) {
                    val (gotLinks, gateRequired) = processJsonText(res.text, ref)
                    if (gateRequired && retryGate && !isEmbedEndpoint) {
                        if (unlockGate()) return tryJsonEndpoint(url, retryGate = false)
                    }
                    return gotLinks
                }
            } catch (_: Exception) {
            }
            return false
        }

        for (endpoint in jsonEndpoints) {
            val gotStreamFromEndpoint = tryJsonEndpoint(endpoint)
            if (gotStreamFromEndpoint) break
        }

        // ---------- 3b. Mirror on-demand (sesuai _reportMirrorNeeded di player.js) ----------
        if (!foundLinks && !epId.isNullOrBlank() && !mirrorToken.isNullOrBlank()) {
            val resList = listOf("720p", "480p", "360p")
            for (resLabel in resList) {
                runCatching {
                    refreshAjaxTokens()
                    sPostJson(
                        "$mainUrl/episode/${epId!!.encodeUri()}/mirror-on-demand",
                        mapOf("res" to resLabel),
                        ajaxHeaders
                    )
                }
            }
            // Cek ulang endpoint /json setelah memicu mirror-on-demand
            for (slugItem in slugs) {
                if (tryJsonEndpoint("$mainUrl/anime/$slugItem/episode/$epNum/json?preflight=1", retryGate = false)) {
                    break
                }
            }
        }

        // ---------- 4. Halaman embed (Fallback jika belum ada link) ----------
        if (!foundLinks) {
            val embedUrls = (listOfNotNull(embedUrlFromPage) + slugs.map { "$mainUrl/embed/$it/$epNum" }).distinct()
            for (embedUrl in embedUrls) {
                try {
                    val res = sGet(embedUrl, mapOf("Referer" to epPageUrl))
                    if (res.code >= 400) continue
                    val embedHtml = res.text
                    val embedDoc = res.document

                    val jsonUrl = Regex("jsonUrl[\"']?\\s*:\\s*[\"']([^\"']+)[\"']").find(embedHtml)
                        ?.groupValues?.get(1)?.replace("\\/", "/")
                    val token = Regex("streamToken[\"']?\\s*:\\s*[\"']([^\"']+)[\"']").find(embedHtml)
                        ?.groupValues?.get(1)
                    if (!jsonUrl.isNullOrBlank()) {
                        val h = ajaxHeaders.toMutableMap()
                        h["Referer"] = embedUrl
                        token?.let { h["X-Stream-Token"] = it }
                        try {
                            val jr = sGet(fixUrl(jsonUrl), h)
                            if (jr.code < 400) processJsonText(jr.text, embedUrl)
                        } catch (_: Exception) {
                        }
                    }

                    extractPlayerOptionsJson(embedHtml)?.let { processJsonText(it, embedUrl) }

                    for (elem in embedDoc.select("video[src], video source[src], source[src], iframe[src], [data-src]")) {
                        val src = elem.attr("src").ifBlank { elem.attr("data-src") }
                        if (src.isBlank() || src.contains("about:blank")) continue
                        val size = elem.attr("size").ifBlank { elem.attr("data-size") }
                            .ifBlank { elem.attr("label") }.ifBlank { elem.attr("data-quality") }
                        processUrl(src, size.ifBlank { null }?.let { if (it.all(Char::isDigit)) "${it}p" else it }, embedUrl)
                    }

                    Regex("https?:\\\\?/\\\\?/[^\"'\\s<>]+?\\.(?:m3u8|mp4)[^\"'\\s<>]*").findAll(embedHtml).forEach {
                        processUrl(it.value.replace("\\/", "/"), null, embedUrl)
                    }

                    if (foundLinks) break
                } catch (_: Exception) {
                }
            }
        }

        // ---------- 5. Halaman download (Fallback terakhir) ----------
        if (!foundLinks) {
            val downloadUrls = (listOfNotNull(downloadUrlFromPage) +
                    slugs.map { "$mainUrl/anime/$it/episode/$epNum/download" }).distinct()
            for (dlUrl in downloadUrls) {
                try {
                    val res = sGet(dlUrl, mapOf("Referer" to epPageUrl))
                    if (res.code >= 400) continue
                    val dlDoc = res.document
                    for (link in dlDoc.select("a[href]")) {
                        val rawHref = link.attr("href").trim()
                        if (rawHref.isBlank() || rawHref.contains("javascript:")) continue
                        val href = fixUrl(rawHref)
                        if (!href.startsWith("http") || href == dlUrl) continue

                        val resolvedUrl = resolveDownloadLink(href)
                        if (resolvedUrl.isBlank() || isHtmlWebpageUrl(resolvedUrl)) continue

                        val combinedText = "${link.text()} ${link.parent()?.text() ?: ""}"
                        val label = Regex("(\\d{3,4})p?").find(combinedText)?.groupValues?.get(1)?.let { "${it}p" }
                            ?: link.text().ifBlank { "Download" }

                        processUrl(resolvedUrl, label, dlUrl)
                    }
                    if (foundLinks) break
                } catch (_: Exception) {
                }
            }
        }

        return foundLinks
    }
}
