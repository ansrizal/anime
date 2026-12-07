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
        val document = app.get(url).document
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
            val responseText = app.get(url).text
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
        val document = app.get(url).document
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
        val document = app.get(animeUrl).document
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
                val epDoc = app.get(firstEpUrl).document
                epDoc.select("script").firstOrNull { it.html().contains("window.b2PlayerOptions") }?.html()?.let {
                    parsePlayerOptionsScript(it)
                }
            } catch (e: Exception) {
                // Ignore fetch error
            }
        }

        // 3. Extract total episodes to iterate over episode pages if needed
        val totalEpMatch = Regex("(?i)(?:numberOfEpisodes|Total\\s*Episodes?)[^\\d]*(\\d+)").find(document.html())
        val totalEpCount = totalEpMatch?.groupValues?.get(1)?.toIntOrNull() ?: 52
        val totalPages = maxOf(1, Math.ceil(totalEpCount / 52.0).toInt())

        // If b2PlayerOptions didn't return all episodes, fetch across all anime detail pages (?page=1..N)
        if (episodesList.size < totalEpCount) {
            val pagesToFetch = (1..minOf(totalPages, 30)).toList()
            pagesToFetch.forEach { pageNum ->
                val pageUrl = if (pageNum == 1) animeUrl else "$animeUrl?page=$pageNum"
                try {
                    val pageDoc = if (pageNum == 1) document else app.get(pageUrl).document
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
                            val epTitle = elem.text().ifBlank { "Episode ${epNum ?: ""}" }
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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val headers = mapOf(
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl,
            "User-Agent" to USER_AGENT
        )

        val slugEpMatch = Regex("/anime/([^/]+)/episode/(\\d+)").find(data)
        val slug = slugEpMatch?.groupValues?.get(1) ?: data.substringAfter("/anime/").substringBefore("/episode/")
        val epNum = slugEpMatch?.groupValues?.get(2)?.toIntOrNull() ?: 1

        var foundLinks = false

        // 1. Fetch Download Page: https://mirainime.com/anime/$slug/episode/$epNum/download
        val downloadUrls = listOf(
            if (data.endsWith("/download")) data else "$data/download",
            "$mainUrl/anime/$slug/episode/$epNum/download",
            "$mainUrl/anime/$slug-sub-indo/episode/$epNum/download"
        ).distinct()

        for (dlUrl in downloadUrls) {
            try {
                val dlDoc = app.get(dlUrl).document

                val qualityBlocks = dlDoc.select("div, tr, li, .download-item, .quality-block").filter { elem ->
                    elem.select("a[href]").isNotEmpty() &&
                            (elem.text().contains("1080", true) ||
                             elem.text().contains("720", true) ||
                             elem.text().contains("480", true) ||
                             elem.text().contains("360", true))
                }

                if (qualityBlocks.isNotEmpty()) {
                    qualityBlocks.forEach { block ->
                        val blockText = block.text()
                        val (qualityVal, qualityLabel) = when {
                            blockText.contains("1080") -> Qualities.P1080.value to "1080p"
                            blockText.contains("720") -> Qualities.P720.value to "720p"
                            blockText.contains("480") -> Qualities.P480.value to "480p"
                            blockText.contains("360") -> Qualities.P360.value to "360p"
                            else -> Qualities.Unknown.value to "HD"
                        }

                        block.select("a[href]").forEach { link ->
                            val href = fixUrl(link.attr("href"))
                            val serverName = link.text().trim().ifBlank { "Server" }
                            if (href.startsWith("http") && !href.contains("javascript:")) {
                                if (href.contains(".m3u8") || href.contains(".mp4") || href.contains("stream") || href.contains("dl.")) {
                                    val linkType = if (href.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                    callback(
                                        newExtractorLink(
                                            "Mirainime",
                                            "Mirainime $qualityLabel ($serverName)",
                                            href,
                                            linkType
                                        ) {
                                            this.quality = qualityVal
                                            this.referer = "$mainUrl/"
                                            this.headers = headers
                                        }
                                    )
                                    foundLinks = true
                                } else {
                                    loadExtractor(href, subtitleCallback, callback)
                                    foundLinks = true
                                }
                            }
                        }
                    }
                }

                if (!foundLinks) {
                    dlDoc.select("a[href]").forEach { link ->
                        val href = fixUrl(link.attr("href"))
                        val text = link.text()
                        if (href.startsWith("http") && !href.contains("javascript:") && href != dlUrl) {
                            val (qualityVal, qualityLabel) = when {
                                text.contains("1080") -> Qualities.P1080.value to "1080p"
                                text.contains("720") -> Qualities.P720.value to "720p"
                                text.contains("480") -> Qualities.P480.value to "480p"
                                text.contains("360") -> Qualities.P360.value to "360p"
                                else -> Qualities.Unknown.value to "HD"
                            }

                            if (href.contains(".m3u8") || href.contains(".mp4") || href.contains("stream") || href.contains("dl.")) {
                                val linkType = if (href.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                callback(
                                    newExtractorLink(
                                        "Mirainime",
                                        "Mirainime $qualityLabel",
                                        href,
                                        linkType
                                    ) {
                                        this.quality = qualityVal
                                        this.referer = "$mainUrl/"
                                        this.headers = headers
                                    }
                                )
                                foundLinks = true
                            } else {
                                loadExtractor(href, subtitleCallback, callback)
                                foundLinks = true
                            }
                        }
                    }
                }
                if (foundLinks) break
            } catch (e: Exception) {
                // Try next download URL
            }
        }

        // 2. Fetch Embed Page: https://mirainime.com/embed/$slug/$epNum
        val embedUrls = listOf(
            "$mainUrl/embed/$slug/$epNum",
            "$mainUrl/embed/$slug-sub-indo/$epNum"
        )
        for (embedUrl in embedUrls) {
            try {
                val embedDoc = app.get(embedUrl).document
                val embedHtml = embedDoc.html()

                Regex("https?://[^\"'\\s]+\\.(?:m3u8|mp4)[^\"'\\s]*").findAll(embedHtml).forEach { match ->
                    val mediaUrl = fixUrl(match.value)
                    val (qualityVal, qualityLabel) = when {
                        mediaUrl.contains("1080") -> Qualities.P1080.value to "1080p"
                        mediaUrl.contains("720") -> Qualities.P720.value to "720p"
                        mediaUrl.contains("480") -> Qualities.P480.value to "480p"
                        mediaUrl.contains("360") -> Qualities.P360.value to "360p"
                        else -> Qualities.P720.value to "720p"
                    }
                    val linkType = if (mediaUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    callback(
                        newExtractorLink("Mirainime Embed", "Mirainime $qualityLabel", mediaUrl, linkType) {
                            this.quality = qualityVal
                            this.referer = "$mainUrl/"
                            this.headers = headers
                        }
                    )
                    foundLinks = true
                }

                embedDoc.select("iframe[src], video source[src], source[src]").forEach { element ->
                    val src = fixUrl(element.attr("src"))
                    if (src.isNotBlank() && !src.contains("about:blank")) {
                        if (src.contains(".m3u8") || src.contains(".mp4")) {
                            callback(
                                newExtractorLink("Mirainime Embed", "Mirainime Embed", src, INFER_TYPE) {
                                    this.referer = "$mainUrl/"
                                    this.headers = headers
                                }
                            )
                            foundLinks = true
                        } else {
                            loadExtractor(src, subtitleCallback, callback)
                            foundLinks = true
                        }
                    }
                }
                if (foundLinks) break
            } catch (e: Exception) {
                // Ignore embed error
            }
        }

        // 3. Fetch Episode Page HTML and check b2PlayerOptions streamTokens / iframe / sources
        try {
            val epDoc = app.get(data).document
            val epHtml = epDoc.html()

            val scriptHtml = epDoc.select("script").firstOrNull { it.html().contains("window.b2PlayerOptions") }?.html()
            if (scriptHtml != null) {
                val jsonString = Regex("window\\.b2PlayerOptions\\s*=\\s*(\\{.*?\\});", RegexOption.DOT_MATCHES_ALL)
                    .find(scriptHtml)?.groupValues?.get(1)
                if (jsonString != null) {
                    try {
                        val jsonNode = jsonMapper.readTree(jsonString)
                        val tokensNode = jsonNode.get("streamTokens")
                        val exp = tokensNode?.get("exp")?.asText()
                        val sig = tokensNode?.get("sigs")?.get(epNum.toString())?.asText()
                        val epSlug = jsonNode.get("slug")?.asText() ?: slug

                        if (!sig.isNullOrBlank() && !exp.isNullOrBlank()) {
                            val qualities = listOf(
                                Triple("720p", Qualities.P720.value, "https://stream.mirainime.web.id/stream/$epSlug/$epNum?sig=$sig&exp=$exp"),
                                Triple("480p", Qualities.P480.value, "https://stream.mirainime.web.id/stream/$epSlug/$epNum/480p?sig=$sig&exp=$exp"),
                                Triple("360p", Qualities.P360.value, "https://stream.mirainime.web.id/stream/$epSlug/$epNum/360p?sig=$sig&exp=$exp")
                            )
                            qualities.forEach { (qLabel, qVal, qUrl) ->
                                callback(
                                    newExtractorLink("Mirainime", "Mirainime $qLabel", qUrl, ExtractorLinkType.M3U8) {
                                        this.quality = qVal
                                        this.referer = "$mainUrl/"
                                        this.headers = headers
                                    }
                                )
                            }
                            foundLinks = true
                        }
                    } catch (e: Exception) {
                        // Ignore JSON error
                    }
                }
            }

            Regex("https?://[^\"'\\s]+\\.(?:m3u8|mp4)[^\"'\\s]*").findAll(epHtml).forEach { match ->
                val mediaUrl = fixUrl(match.value)
                val linkType = if (mediaUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                callback(
                    newExtractorLink("Mirainime Direct", "Mirainime Direct", mediaUrl, linkType) {
                        this.referer = "$mainUrl/"
                        this.headers = headers
                    }
                )
                foundLinks = true
            }
        } catch (e: Exception) {
            // Ignore episode page error
        }

        return foundLinks
    }
}
