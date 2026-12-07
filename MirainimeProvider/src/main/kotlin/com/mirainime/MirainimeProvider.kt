package com.mirainime

import com.fasterxml.jackson.annotation.JsonProperty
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

        return newAnimeSearchResponse(title.trim(), href, TvType.Anime) {
            this.posterUrl = fixUrlNull(posterUrl)
            this.dubStatus = mutableSetOf(DubStatus.Subbed)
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
        @JsonProperty("episode_url") val episodeUrl: String? = null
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
                newAnimeSearchResponse(title, cleanUrl, TvType.Anime) {
                    this.posterUrl = fixUrlNull(item.poster)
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

        val title = document.selectFirst("h2, h1, meta[property=\"og:title\"]")?.run {
            if (tagName() == "meta") attr("content") else text()
        }?.replace(Regex("(?i)Nonton|Sub Indo|Streaming|Download|Gratis|Mirainime"), "")?.trim() ?: "Anime"

        val posterUrl = document.selectFirst("meta[property=\"og:image\"]")?.attr("content")
            ?: document.selectFirst(".poster-skeleton + img, img[alt*=\"poster\" i], img[src*=\"storage\"]")?.attr("src")

        val synopsis = document.selectFirst("div[itemprop=\"description\"], meta[name=\"description\"]")?.run {
            if (tagName() == "meta") attr("content") else text()
        }

        val genres = document.select("a[href*=\"/genre/\"]").map { it.text() }.distinct()

        val statusText = document.text()
        val status = when {
            statusText.contains("Ongoing", true) -> ShowStatus.Ongoing
            statusText.contains("Completed", true) || statusText.contains("Complete", true) -> ShowStatus.Completed
            else -> ShowStatus.Completed
        }

        val episodesList = mutableListOf<Episode>()

        // Try extracting b2PlayerOptions script JSON if present
        val scriptText = document.select("script").firstOrNull { it.html().contains("window.b2PlayerOptions") }?.html()
        if (scriptText != null) {
            val jsonString = Regex("window\\.b2PlayerOptions\\s*=\\s*(\\{.*?\\});", RegexOption.DOT_MATCHES_ALL)
                .find(scriptText)?.groupValues?.get(1)
            if (jsonString != null) {
                try {
                    val playerOptions: B2PlayerOptions = jsonMapper.readValue(jsonString)
                    val slug = playerOptions.slug ?: animeUrl.substringAfter("/anime/").trim('/')
                    playerOptions.episodes?.forEach { ep ->
                        val epNum = ep.episodeNumber ?: return@forEach
                        val epTitle = ep.title ?: "Episode $epNum"
                        val epUrl = "$mainUrl/anime/$slug/episode/$epNum"
                        episodesList.add(
                            newEpisode(epUrl) {
                                this.name = epTitle
                                this.episode = epNum
                            }
                        )
                    }
                } catch (e: Exception) {
                    // Fallback to DOM parsing
                }
            }
        }

        // Fallback DOM episode extraction if b2PlayerOptions failed or was empty
        if (episodesList.isEmpty()) {
            document.select("a[href*=\"/episode/\"], button[onclick*=\"__goEpisode\"]").forEach { elem ->
                val epUrl = if (elem.tagName() == "a") {
                    fixUrl(elem.attr("href"))
                } else {
                    val onclick = elem.attr("onclick")
                    val epMatch = Regex("__goEpisode\\s*\\(\\s*'([^']+)'\\s*,\\s*(\\d+)\\s*\\)").find(onclick)
                    if (epMatch != null) {
                        val slug = epMatch.groupValues[1]
                        val epNum = epMatch.groupValues[2]
                        "$mainUrl/anime/$slug/episode/$epNum"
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
        val document = app.get(data).document

        // 1. Check embedded iframes and video tags on the episode page
        document.select("iframe[src], video source[src], video[src]").forEach { element ->
            val src = fixUrl(element.attr("src"))
            if (src.isNotBlank()) {
                if (src.contains(".m3u8") || src.contains(".mp4")) {
                    callback(
                        newExtractorLink(name, name, src, INFER_TYPE)
                    )
                } else {
                    loadExtractor(src, subtitleCallback, callback)
                }
            }
        }

        // 2. Check embed page endpoint
        val slugEpMatch = Regex("/anime/([^/]+)/episode/(\\d+)").find(data)
        if (slugEpMatch != null) {
            val slug = slugEpMatch.groupValues[1]
            val epNum = slugEpMatch.groupValues[2]
            val embedUrl = "$mainUrl/embed/$slug/$epNum"
            try {
                val embedDoc = app.get(embedUrl).document
                embedDoc.select("iframe[src], video source[src], source[src]").forEach { element ->
                    val src = fixUrl(element.attr("src"))
                    if (src.isNotBlank()) {
                        if (src.contains(".m3u8") || src.contains(".mp4")) {
                            callback(
                                newExtractorLink("Mirainime Embed", "Mirainime Embed", src, INFER_TYPE)
                            )
                        } else {
                            loadExtractor(src, subtitleCallback, callback)
                        }
                    }
                }
            } catch (e: Exception) {
                // Ignore embed fetch errors
            }
        }

        // 3. Check download page
        val downloadUrl = if (data.endsWith("/download")) data else "$data/download"
        try {
            val downloadDoc = app.get(downloadUrl).document
            downloadDoc.select("a[href]").forEach { link ->
                val href = fixUrl(link.attr("href"))
                val text = link.text()
                if (href.contains("stream") || href.contains("dl") || href.contains(".mp4") || href.contains(".m3u8") || href.contains("drive") || href.contains("file")) {
                    val quality = when {
                        text.contains("1080") -> Qualities.P1080.value
                        text.contains("720") -> Qualities.P720.value
                        text.contains("480") -> Qualities.P480.value
                        text.contains("360") -> Qualities.P360.value
                        else -> Qualities.Unknown.value
                    }

                    if (href.contains(".m3u8") || href.contains(".mp4")) {
                        callback(
                            newExtractorLink("Mirainime", "Mirainime $text", href, INFER_TYPE) {
                                this.quality = quality
                            }
                        )
                    } else if (href.startsWith("http")) {
                        loadExtractor(href, subtitleCallback, callback)
                    }
                }
            }
        } catch (e: Exception) {
            // Ignore download page fetch errors
        }

        return true
    }
}
