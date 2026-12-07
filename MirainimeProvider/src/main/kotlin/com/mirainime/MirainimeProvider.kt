package com.mirainime

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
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
        "$mainUrl/ongoing?page=" to "Anime Ongoing",
        "$mainUrl/anime-list?page=" to "Daftar Anime",
        "$mainUrl?page=" to "Episode Terbaru"
    )

    private val jsonMapper = jacksonObjectMapper()

    private val desktopHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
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

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = request.data + page
        val document = app.get(url, headers = desktopHeaders).document
        val searchResults = mutableListOf<SearchResponse>()

        // 1. Parse .ctx-card elements
        document.select(".ctx-card").forEach { card ->
            card.toSearchResult()?.let { searchResults.add(it) }
        }

        // 2. If no .ctx-card elements, parse anime links
        if (searchResults.isEmpty()) {
            document.select("a[href*=\"/anime/\"]").forEach { link ->
                val href = link.attr("href")
                if (href.contains("/anime/") && !href.contains("/episode/")) {
                    val title = link.text().ifBlank { link.select("img").attr("alt") }
                    val poster = link.select("img").attr("src").ifBlank { link.select("img").attr("data-src") }
                    if (title.isNotBlank()) {
                        searchResults.add(
                            newAnimeSearchResponse(title, fixUrl(href), TvType.Anime) {
                                this.posterUrl = fixUrlNull(poster)
                            }
                        )
                    }
                }
            }
        }

        return newHomePageResponse(request.name, searchResults.distinctBy { it.url })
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
        val epMatch = Regex("(?i)(?:EP|Episode)?\\s*(\\d+)\\s*(?:Episode|EP)?").find(fullText)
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
            docText.contains("Completed", true) || docText.contains("Complete", true) -> ShowStatus.Completed
            else -> ShowStatus.Completed
        }

        val slug = animeUrl.substringAfter("/anime/").trim('/')
        val episodesList = mutableListOf<Episode>()

        fun parsePlayerOptionsScript(scriptHtml: String) {
            val jsonString = Regex("window\\.b2PlayerOptions\\s*=\\s*(\\{.*?\\});", RegexOption.DOT_MATCHES_ALL)
                .find(scriptHtml)?.groupValues?.get(1)
            if (jsonString != null) {
                try {
                    val playerOptions: B2PlayerOptions = jsonMapper.readValue(jsonString)
                    val epSlug = playerOptions.slug ?: slug
                    playerOptions.episodes?.forEach { ep ->
                        val epNum = ep.episodeNumber ?: return@forEach
                        val epTitle = ep.title?.ifBlank { null } ?: "Episode $epNum"
                        val epUrl = "$mainUrl/anime/$epSlug/episode/$epNum"
                        episodesList.add(
                            newEpisode(epUrl) {
                                this.name = epTitle
                                this.episode = epNum
                            }
                        )
                    }
                } catch (e: Exception) {
                    // Ignore JSON parse errors
                }
            }
        }

        // 1. Try parsing b2PlayerOptions script from anime detail document
        document.select("script").firstOrNull { it.html().contains("window.b2PlayerOptions") }?.html()?.let {
            parsePlayerOptionsScript(it)
        }

        // 2. Try fetching episode 1 page where window.b2PlayerOptions embeds all episodes
        if (episodesList.isEmpty()) {
            val firstEpUrl = document.selectFirst("a[href*=\"/episode/\"]")?.attr("href")?.let { fixUrl(it) }
                ?: "$mainUrl/anime/$slug/episode/1"
            try {
                val epDoc = app.get(firstEpUrl, headers = desktopHeaders).document
                epDoc.select("script").firstOrNull { it.html().contains("window.b2PlayerOptions") }?.html()?.let {
                    parsePlayerOptionsScript(it)
                }
            } catch (e: Exception) {
                // Ignore fetch error
            }
        }

        // 3. Extract total episodes from metadata to fetch all pages (52 episodes/page) if needed
        val totalEpMatch = Regex("(?i)(?:numberOfEpisodes|Total\\s*Episodes?)[^\\d]*(\\d+)").find(docHtml)
        val totalEpCount = totalEpMatch?.groupValues?.get(1)?.toIntOrNull() ?: 52
        val totalPages = maxOf(1, Math.ceil(totalEpCount / 52.0).toInt())

        // If b2PlayerOptions didn't return all episodes, fetch across all anime detail pages (?page=1..N)
        if (episodesList.size < totalEpCount) {
            val pagesToFetch = (1..minOf(totalPages, 50)).toList()
            for (pageNum in pagesToFetch) {
                val pageUrl = if (pageNum == 1) animeUrl else "$animeUrl?page=$pageNum"
                try {
                    val pageDoc = if (pageNum == 1) document else app.get(pageUrl, headers = desktopHeaders).document
                    pageDoc.select("a[href*=\"/episode/\"], button[onclick*=\"__goEpisode\"]").forEach { elem ->
                        val epUrl = if (elem.tagName() == "a") {
                            fixUrl(elem.attr("href"))
                        } else {
                            val onclick = elem.attr("onclick")
                            val epMatch = Regex("__goEpisode\\s*\\(\\s*'([^']+)'\\s*,\\s*(\\d+)\\s*\\)").find(onclick)
                            if (epMatch != null) {
                                val epSlug = epMatch.groupValues[1]
                                val epNum = epMatch.groupValues[2]
                                "$mainUrl/anime/$epSlug/episode/$epNum"
                            } else null
                        }

                        if (epUrl != null && epUrl.contains("/episode/")) {
                            val epNum = Regex("/episode/(\\d+)").find(epUrl)?.groupValues?.get(1)?.toIntOrNull()
                            val epTitle = elem.select(".sidebar-ep-title, h3, .title").text().ifBlank { elem.text() }.ifBlank { "Episode ${epNum ?: ""}" }
                            episodesList.add(
                                newEpisode(epUrl) {
                                    this.name = epTitle
                                    this.episode = epNum
                                }
                            )
                        }
                    }
                } catch (e: Exception) {
                    // Ignore page fetch errors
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

    data class MiraiAlternate(
        @JsonProperty("url") val url: String? = null
    )

    data class MiraiStreamItem(
        @JsonProperty("resolution") val resolution: String? = null,
        @JsonProperty("size") val size: Any? = null,
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("src") val src: String? = null,
        @JsonProperty("alternates") val alternates: List<MiraiAlternate>? = null
    )

    data class MiraiStreamsResponse(
        @JsonProperty("sources") val sources: List<MiraiStreamItem>? = null,
        @JsonProperty("gdriveSources") val gdriveSources: List<MiraiStreamItem>? = null,
        @JsonProperty("gdrive_sources") val gdrive_sources: List<MiraiStreamItem>? = null,
        @JsonProperty("stream_urls") val stream_urls: List<MiraiStreamItem>? = null,
        @JsonProperty("hlsUrl") val hlsUrl: String? = null,
        @JsonProperty("hls_url") val hls_url: String? = null
    )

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

        fun isDirectVideoUrl(url: String): Boolean {
            val clean = url.lowercase()
            return clean.contains(".mp4") ||
                   clean.contains(".m3u8") ||
                   clean.contains(".mkv") ||
                   clean.contains("inline=true") ||
                   clean.contains("arianeglenys") ||
                   clean.contains("suzune") ||
                   clean.contains("ichinose") ||
                   clean.contains("kurapika") ||
                   clean.contains("erisboreas") ||
                   clean.contains("suguha") ||
                   clean.contains("b2.mirainime") ||
                   clean.contains("dl.mirainime") ||
                   clean.contains("my.id")
        }

        fun isHtmlWebpageUrl(url: String): Boolean {
            val clean = url.lowercase()
            return clean.endsWith("/download") ||
                   clean.endsWith("/embed") ||
                   clean.contains("mirainime.com/anime/") ||
                   clean.contains("mirainime.com/embed/")
        }

        suspend fun addDirectLink(label: String, qualityVal: Int, url: String) {
            val cleanUrl = fixUrl(url)
            if (cleanUrl.isBlank() || cleanUrl.contains("javascript:") || !cleanUrl.startsWith("http")) return
            if (isHtmlWebpageUrl(cleanUrl)) return
            if (!addedUrls.add(cleanUrl)) return

            val linkType = if (cleanUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(
                newExtractorLink(
                    "Mirainime",
                    "Mirainime $label",
                    cleanUrl,
                    linkType
                ) {
                    this.quality = qualityVal
                    this.referer = "$mainUrl/"
                    this.headers = mapOf(
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
                        "Referer" to "$mainUrl/"
                    )
                }
            )
            foundLinks = true
        }

        suspend fun processExtractorOrLink(url: String, qualityVal: Int, qualityLabel: String, reqReferer: String) {
            val cleanUrl = fixUrl(url)
            if (cleanUrl.isBlank() || cleanUrl.contains("javascript:") || !cleanUrl.startsWith("http")) return
            if (addedUrls.contains(cleanUrl)) return

            if (isDirectVideoUrl(cleanUrl) && !isHtmlWebpageUrl(cleanUrl)) {
                addDirectLink(qualityLabel, qualityVal, cleanUrl)
            } else if (!isHtmlWebpageUrl(cleanUrl)) {
                val loaded = loadExtractor(cleanUrl, reqReferer, subtitleCallback, callback)
                if (loaded) {
                    addedUrls.add(cleanUrl)
                    foundLinks = true
                }
            }
        }

        val candidateSlugs = listOf(urlSlug, "$urlSlug-sub-indo").distinct()

        // 1. PRIMARY METHOD: Fetch /embed/$slug/$epNum & /json?embed=1 API (Gateless Instant Embed API)
        val embedUrls = candidateSlugs.map { "$mainUrl/embed/$it/$epNum" }.distinct()
        for (embedUrl in embedUrls) {
            try {
                val embedRes = app.get(embedUrl, headers = desktopHeaders)
                val embedDoc = embedRes.document
                val embedHtml = embedDoc.html()

                // Extract jsonUrl & streamToken from window.__embedConfig
                val jsonUrlMatch = Regex("jsonUrl:\\s*\"([^\"]+)\"").find(embedHtml)?.groupValues?.get(1)?.replace("\\/", "/")
                val tokenMatch = Regex("streamToken:\\s*\"([^\"]+)\"").find(embedHtml)?.groupValues?.get(1)

                if (!jsonUrlMatch.isNullOrBlank()) {
                    val jsonHeaders = mapOf(
                        "Accept" to "application/json",
                        "X-Requested-With" to "XMLHttpRequest",
                        "X-Stream-Token" to (tokenMatch ?: ""),
                        "Referer" to embedUrl,
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                    )

                    try {
                        val jsonRespText = app.get(jsonUrlMatch, headers = jsonHeaders).text
                        if (jsonRespText.contains("stream_urls") || jsonRespText.contains("gdrive_sources") || jsonRespText.contains("hls_url")) {
                            val embedData: MiraiStreamsResponse = jsonMapper.readValue(jsonRespText)

                            val masterHls = embedData.hls_url ?: embedData.hlsUrl
                            if (!masterHls.isNullOrBlank()) {
                                addDirectLink("Auto (HLS)", Qualities.Unknown.value, masterHls)
                            }

                            val allItems = mutableListOf<MiraiStreamItem>()
                            embedData.gdrive_sources?.let { allItems.addAll(it) }
                            embedData.gdriveSources?.let { allItems.addAll(it) }
                            embedData.stream_urls?.let { allItems.addAll(it) }
                            embedData.sources?.let { allItems.addAll(it) }

                            for (item in allItems) {
                                val itemUrl = item.url ?: item.src
                                if (!itemUrl.isNullOrBlank()) {
                                    val resLabel = item.resolution ?: item.size?.toString() ?: "720p"
                                    val qVal = when {
                                        resLabel.contains("1080") -> Qualities.P1080.value
                                        resLabel.contains("720") -> Qualities.P720.value
                                        resLabel.contains("480") -> Qualities.P480.value
                                        resLabel.contains("360") -> Qualities.P360.value
                                        else -> Qualities.P720.value
                                    }
                                    processExtractorOrLink(itemUrl, qVal, resLabel, embedUrl)

                                    item.alternates?.forEach { alt ->
                                        if (!alt.url.isNullOrBlank()) {
                                            processExtractorOrLink(alt.url, qVal, "$resLabel (Mirror)", embedUrl)
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        // Ignore /json?embed=1 fetch error
                    }
                }

                // Fallback: Parse video/source/iframe tags in embed HTML directly
                for (elem in embedDoc.select("video source[src], source[src], video[src], iframe[src]")) {
                    val src = fixUrl(elem.attr("src"))
                    if (src.isNotBlank() && !src.contains("about:blank") && !src.contains("mirainime.com/embed")) {
                        val size = elem.attr("size").ifEmpty { elem.attr("data-size") }
                        val (qVal, qLabel) = when (size) {
                            "1080" -> Qualities.P1080.value to "1080p"
                            "720" -> Qualities.P720.value to "720p"
                            "480" -> Qualities.P480.value to "480p"
                            "360" -> Qualities.P360.value to "360p"
                            else -> Qualities.P720.value to "720p"
                        }
                        processExtractorOrLink(src, qVal, qLabel, embedUrl)
                    }
                }

                if (foundLinks) break
            } catch (e: Exception) {
                // Ignore embed fetch error
            }
        }

        // 2. SECONDARY METHOD: Player Gate Unlock + /streams API
        if (!foundLinks) {
            val epPageUrls = listOf(
                "$mainUrl/anime/$urlSlug/episode/$epNum",
                "$mainUrl/anime/$urlSlug-sub-indo/episode/$epNum"
            ).distinct()

            var realSlug: String = urlSlug
            var epId: String? = null
            var csrfToken: String? = null
            var xStreamToken: String? = null

            for (epPageUrl in epPageUrls) {
                try {
                    val epRes = app.get(epPageUrl, headers = desktopHeaders)
                    val epDoc = epRes.document
                    val epHtml = epDoc.html()

                    csrfToken = epDoc.selectFirst("meta[name=csrf-token]")?.attr("content")?.ifBlank { null }
                        ?: Regex("<meta name=\"csrf-token\" content=\"([^\"]+)\"").find(epHtml)?.groupValues?.get(1)

                    epId = epDoc.selectFirst("[data-episode-id]")?.attr("data-episode-id")?.ifBlank { null }
                        ?: Regex("data-episode-id=\"(\\d+)\"").find(epHtml)?.groupValues?.get(1)

                    val epScripts = epDoc.select("script")
                    for (script in epScripts) {
                        val scriptText = script.html()
                        if (scriptText.contains("window.b2PlayerOptions")) {
                            val jsonString = Regex("window\\.b2PlayerOptions\\s*=\\s*(\\{.*?\\});", RegexOption.DOT_MATCHES_ALL)
                                .find(scriptText)?.groupValues?.get(1)
                            if (jsonString != null) {
                                try {
                                    val jsonNode = jsonMapper.readTree(jsonString)
                                    realSlug = jsonNode.get("slug")?.asText()?.ifBlank { null } ?: realSlug
                                    val tokensNode = jsonNode.get("streamTokens")
                                    val exp = tokensNode?.get("exp")?.asText()
                                    val sigsNode = tokensNode?.get("sigs")
                                    val sig = sigsNode?.get(epNum.toString())?.asText()
                                        ?: sigsNode?.fields()?.asSequence()?.firstOrNull()?.value?.asText()

                                    if (!exp.isNullOrBlank() && !sig.isNullOrBlank()) {
                                        xStreamToken = "$exp.$sig"
                                    }
                                } catch (e: Exception) {
                                    // Ignore json parse error
                                }
                            }
                        }
                    }

                    if (xStreamToken == null) {
                        xStreamToken = Regex("\\d{10}\\.[a-zA-Z0-9_-]+").find(epHtml)?.value
                    }

                    if (!csrfToken.isNullOrBlank() || !epId.isNullOrBlank()) break
                } catch (e: Exception) {
                    // Ignore epPageUrl fetch error
                }
            }

            if (!epId.isNullOrBlank()) {
                try {
                    val gateHeaders = mutableMapOf(
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
                        "Accept" to "application/json",
                        "X-Requested-With" to "XMLHttpRequest",
                        "Referer" to "$mainUrl/anime/$realSlug/episode/$epNum"
                    )
                    if (!csrfToken.isNullOrBlank()) {
                        gateHeaders["X-CSRF-TOKEN"] = csrfToken
                    }

                    app.post(
                        "$mainUrl/player/gate/ad",
                        json = mapOf("episode_id" to epId),
                        headers = gateHeaders
                    )
                } catch (e: Exception) {
                    // Ignore gate unlock error
                }
            }

            val streamsSlugs = listOf(realSlug, urlSlug, "$urlSlug-sub-indo").distinct()
            for (s in streamsSlugs) {
                val streamsUrl = "$mainUrl/anime/$s/episode/$epNum/streams"
                val streamsHeaders = mutableMapOf(
                    "Accept" to "application/json",
                    "X-Requested-With" to "XMLHttpRequest",
                    "Referer" to "$mainUrl/anime/$s/episode/$epNum",
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                )
                if (!xStreamToken.isNullOrBlank()) {
                    streamsHeaders["X-Stream-Token"] = xStreamToken
                }

                try {
                    val streamsResponseText = app.get(streamsUrl, headers = streamsHeaders).text
                    if (streamsResponseText.contains("gdriveSources") || streamsResponseText.contains("sources") || streamsResponseText.contains("hlsUrl")) {
                        val streamsData: MiraiStreamsResponse = jsonMapper.readValue(streamsResponseText)

                        val masterHls = streamsData.hls_url ?: streamsData.hlsUrl
                        if (!masterHls.isNullOrBlank()) {
                            addDirectLink("Auto (HLS)", Qualities.Unknown.value, masterHls)
                        }

                        val allStreamItems = mutableListOf<MiraiStreamItem>()
                        streamsData.gdriveSources?.let { allStreamItems.addAll(it) }
                        streamsData.sources?.let { allStreamItems.addAll(it) }

                        for (item in allStreamItems) {
                            val resLabel = item.resolution?.ifBlank { null } ?: "720p"
                            val qVal = when {
                                resLabel.contains("1080") -> Qualities.P1080.value
                                resLabel.contains("720") -> Qualities.P720.value
                                resLabel.contains("480") -> Qualities.P480.value
                                resLabel.contains("360") -> Qualities.P360.value
                                else -> Qualities.P720.value
                            }

                            val itemUrl = item.url ?: item.src
                            if (!itemUrl.isNullOrBlank()) {
                                processExtractorOrLink(itemUrl, qVal, resLabel, "$mainUrl/anime/$s/episode/$epNum")
                            }

                            item.alternates?.forEach { alt ->
                                if (!alt.url.isNullOrBlank()) {
                                    processExtractorOrLink(alt.url, qVal, "$resLabel (Mirror)", "$mainUrl/anime/$s/episode/$epNum")
                                }
                            }
                        }
                        if (foundLinks) break
                    }
                } catch (e: Exception) {
                    // Ignore /streams error
                }
            }
        }

        // 3. TERTIARY METHOD: Fetch Download Page (https://mirainime.com/anime/$slug/episode/$epNum/download)
        if (!foundLinks) {
            val downloadUrls = candidateSlugs.map { "$mainUrl/anime/$it/episode/$epNum/download" }.distinct()
            for (dlUrl in downloadUrls) {
                try {
                    val dlDoc = app.get(dlUrl, headers = desktopHeaders).document

                    for (link in dlDoc.select("a[href]")) {
                        val href = fixUrl(link.attr("href"))
                        val text = link.text()
                        val parentText = link.parent()?.text() ?: ""
                        val combinedText = "$text $parentText"

                        if (href.startsWith("http") && !href.contains("javascript:") && href != dlUrl && !isHtmlWebpageUrl(href)) {
                            val (qVal, qLabel) = when {
                                combinedText.contains("1080") -> Qualities.P1080.value to "1080p"
                                combinedText.contains("720") -> Qualities.P720.value to "720p"
                                combinedText.contains("480") -> Qualities.P480.value to "480p"
                                combinedText.contains("360") -> Qualities.P360.value to "360p"
                                else -> Qualities.Unknown.value to "HD"
                            }
                            processExtractorOrLink(href, qVal, qLabel, dlUrl)
                        }
                    }
                } catch (e: Exception) {
                    // Ignore download fetch error
                }
            }
        }

        return foundLinks
    }
}
