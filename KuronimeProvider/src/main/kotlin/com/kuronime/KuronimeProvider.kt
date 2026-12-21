package com.kuronime

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jsoup.nodes.Document
import java.math.BigInteger
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.ArrayList
import java.util.LinkedHashMap
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.collections.distinctBy
import kotlin.collections.filter
import kotlin.text.substringAfter
import kotlin.text.substringAfterLast

private fun itagToQuality(itag: Int?): Int {
    return when (itag) {
        18 -> Qualities.P360.value
        22 -> Qualities.P720.value
        37 -> Qualities.P1080.value
        59 -> Qualities.P480.value
        43 -> Qualities.P360.value
        36 -> Qualities.P240.value
        17 -> Qualities.P144.value
        137 -> Qualities.P1080.value
        136 -> Qualities.P720.value
        135 -> Qualities.P480.value
        134 -> Qualities.P360.value
        133 -> Qualities.P240.value
        160 -> Qualities.P144.value
        else -> Qualities.Unknown.value
    }
}

private fun decodeUnicodeEscapes(input: String): String {
    val unicodeRegex = Regex("""\\u([0-9a-fA-F]{4})""")
    var output = input
    for (step in 0..1) {
        output = unicodeRegex.replace(output) { match ->
            match.groupValues[1].toInt(16).toChar().toString()
        }
    }
    output = output.replace("\\/", "/")
    output = output.replace("\\=", "=")
    output = output.replace("\\&", "&")
    output = output.replace("\\\\", "\\")
    output = output.replace("\\\"", "\"")
    return output
}

private fun normalizeVideoUrl(input: String): String {
    return decodeUnicodeEscapes(input)
        .replace("\\u003d", "=")
        .replace("\\u0026", "&")
        .replace("\\u002F", "/")
        .replace("\\/", "/")
        .replace("\\", "")
}

class BloggerExtractor : ExtractorApi() {
    override val name = "Blogger"
    override val mainUrl = "https://www.blogger.com"
    override val requiresReferer = true
    private val googleVideoReferer = "https://youtube.googleapis.com/"
    private val rpcId = "WcwnYd"

    data class ResolvedVideo(
        val url: String,
        val quality: Int
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val fixedUrl = if (url.startsWith("//")) "https:$url" else url
        val resolvedVideos = extractDirectVideos(fixedUrl, referer)
        for (video in resolvedVideos) {
            val directReferer = if (video.url.contains("googlevideo.com/", true)) {
                googleVideoReferer
            } else {
                fixedUrl
            }
            callback.invoke(
                newExtractorLink(
                    this.name,
                    this.name,
                    video.url,
                    ExtractorLinkType.VIDEO
                ) {
                    this.referer = directReferer
                    this.headers = mapOf(
                        "Referer" to directReferer,
                        "User-Agent" to USER_AGENT,
                        "Accept" to "*/*"
                    )
                    this.quality = video.quality
                }
            )
        }
    }

    suspend fun extractDirectVideos(url: String, referer: String?): List<ResolvedVideo> {
        val fixedUrl = if (url.startsWith("//")) "https:$url" else url

        if (fixedUrl.contains("blogger.googleusercontent.com", true) || fixedUrl.contains("googlevideo.com", true)) {
            return listOf(
                ResolvedVideo(
                    fixedUrl,
                    itagToQuality(
                        Regex("[?&]itag=(\\d+)")
                            .find(fixedUrl)
                            ?.groupValues
                            ?.getOrNull(1)
                            ?.toIntOrNull()
                    )
                )
            )
        }

        val token = Regex("[?&](?:token|t)=([^&]+)")
            .find(fixedUrl)
            ?.groupValues
            ?.getOrNull(1)
            ?: return emptyList<ResolvedVideo>()

        val page = runCatching {
            app.get(
                fixedUrl,
                referer = referer ?: "$mainUrl/",
                headers = mapOf(
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "User-Agent" to USER_AGENT
                )
            )
        }.getOrNull() ?: return emptyList<ResolvedVideo>()

        val finalUrl = page.url
        if (finalUrl.contains("googlevideo.com", true) || finalUrl.contains("blogger.googleusercontent.com", true)) {
            return listOf(
                ResolvedVideo(
                    finalUrl,
                    itagToQuality(
                        Regex("[?&]itag=(\\d+)")
                            .find(finalUrl)
                            ?.groupValues
                            ?.getOrNull(1)
                            ?.toIntOrNull()
                    )
                )
            )
        }

        val html = page.text
        val cookies = page.cookies

        val fSid = Regex("FdrFJe\":\"(-?\\d+)\"")
            .find(html)
            ?.groupValues
            ?.getOrNull(1)
            ?: ""
        val bl = Regex("cfb2h\":\"([^\"]+)\"")
            .find(html)
            ?.groupValues
            ?.getOrNull(1)
            ?: return emptyList<ResolvedVideo>()
        val hl = Regex("lang=\"([^\"]+)\"")
            .find(html)
            ?.groupValues
            ?.getOrNull(1)
            ?.ifEmpty { null }
            ?: "en-US"
        val reqId = (10000..99999).random()

        val payload = """[[["$rpcId","[\"$token\",\"\",0]",null,"generic"]]]"""
        val apiUrl = "$mainUrl/_/BloggerVideoPlayerUi/data/batchexecute" +
            "?rpcids=$rpcId&source-path=%2Fvideo.g&f.sid=$fSid&bl=$bl&hl=$hl&_reqid=$reqId&rt=c"

        val response = runCatching {
            app.post(
                apiUrl,
                data = mapOf("f.req" to payload),
                referer = fixedUrl,
                cookies = cookies,
                headers = mapOf(
                    "Origin" to mainUrl,
                    "Accept" to "*/*",
                    "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                    "X-Same-Domain" to "1",
                    "User-Agent" to USER_AGENT
                )
            ).text
        }.getOrNull() ?: return emptyList<ResolvedVideo>()

        return Regex("""https://[^\s"']+""")
            .findAll(decodeUnicodeEscapes(response))
            .map { it.value }
            .plus(
                Regex("""https://[^\s"']+""")
                    .findAll(response)
                    .map { it.value }
            )
            .map { normalizeVideoUrl(it) }
            .filter {
                it.contains("googlevideo.com/videoplayback") ||
                    it.contains("blogger.googleusercontent.com")
            }
            .distinctBy { it }
            .map { videoUrl: String ->
                ResolvedVideo(
                    videoUrl,
                    itagToQuality(
                        Regex("[?&]itag=(\\d+)")
                            .find(videoUrl)
                            ?.groupValues
                            ?.getOrNull(1)
                            ?.toIntOrNull()
                    )
                )
            }
            .toList()
    }
}

class KuronimeProvider : MainAPI() {
    override var mainUrl = "https://kuronime.sbs"
    override var name = "Kuronime"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "latest" to "Episode Terbaru",
        "ongoing-anime" to "Ongoing",
        "completed-anime" to "Completed",
        "movies" to "Movie",
        "anime" to "Daftar Anime",
    )

    // ---- page data ----

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class InertiaPage(val component: String? = null, val props: Props? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ServerItem(
        val kind: String? = null,
        val host: String? = null,
        val label: String? = null,
        val name: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeDetail(
        val number: Int? = null,
        val slug: String? = null,
        val title: String? = null,
        val href: String? = null,
        val servers: List<ServerItem>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Props(
        val anime: Any? = null,
        val animes: Any? = null,
        val latest: Latest? = null,
        val episode: EpisodeDetail? = null,
        val episodes: Any? = null,
        val pagination: Pagination? = null,
        val servers: List<ServerItem>? = null,
        val heroSlides: List<AnimeItem>? = null,
        val newRelease: List<AnimeItem>? = null,
        val newAdded: List<AnimeItem>? = null,
        val justCompleted: List<AnimeItem>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Latest(val all: List<AnimeItem>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Pagination(
        @JsonProperty("page") val page: Int? = null,
        @JsonProperty("current_page") val currentPage: Int? = null,
        @JsonProperty("last_page") val lastPage: Int? = null,
        @JsonProperty("lastPage") val lastPageAlt: Int? = null,
    ) {
        val actualPage: Int? get() = page ?: currentPage
        val actualLastPage: Int? get() = lastPage ?: lastPageAlt
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Label(val label: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AnimeItem(
        val title: String? = null,
        val name: String? = null,
        val href: String? = null,
        val url: String? = null,
        val slug: String? = null,
        val poster: String? = null,
        val thumbnail: String? = null,
        val banner: String? = null,
        val type: String? = null,
        val year: Int? = null,
        val episode: Int? = null,
        val description: String? = null,
        val status: String? = null,
        val score: Double? = null,
        val trailer: String? = null,
        val genres: Any? = null,
        val episodes: Any? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeItem(val number: Int? = null, val title: String? = null, val href: String? = null)

    private fun pageData(doc: Document): InertiaPage? {
        val el = doc.selectFirst("#app[data-page]")
            ?: doc.selectFirst("[data-page]")
            ?: doc.selectFirst("script[data-page]")
            ?: doc.selectFirst("script[id=app]")

        val attrJson = el?.attr("data-page")?.trim()
        val dataJson = el?.data()?.trim()?.ifEmpty { null }
            ?: el?.text()?.trim()?.ifEmpty { null }

        val json = when {
            !attrJson.isNullOrEmpty() && attrJson.startsWith("{") -> attrJson
            !dataJson.isNullOrEmpty() && dataJson.startsWith("{") -> dataJson
            else -> null
        }
        return tryParseJson<InertiaPage>(json)
    }

    private fun parseHtmlAnimeList(doc: Document): List<AnimeItem> {
        val items = ArrayList<AnimeItem>()
        for (article in doc.select("article")) {
            val a = article.selectFirst("h3 a") ?: article.selectFirst("a[href]") ?: continue
            val href = a.attr("href")
            if (href.length == 0) continue
            val img = article.selectFirst("img")
            val alt = img?.attr("alt") ?: ""
            val title = if (a.text().isNotEmpty()) a.text() else alt
            if (title.length == 0) continue
            val poster = img?.attr("src")?.let { if (it.isNotEmpty()) it else img.attr("data-src") }
            val epText = article.selectFirst(".bg-type-tv, .bg-type-ona, [class*=bg-type]")?.text()
                ?: article.text().let { Regex("""EP\s*(\d+)""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
            val epNum = epText?.let { Regex("[^0-9]").replace(it, "") }?.toIntOrNull()
            items.add(
                AnimeItem(
                    title = title,
                    href = href,
                    poster = poster,
                    thumbnail = poster,
                    episode = epNum
                )
            )
        }
        if (items.isEmpty()) {
            for (a in doc.select("a[href*=/anime/], a[href*=-episode-]")) {
                val href = a.attr("href")
                val title = if (a.attr("aria-label").isNotEmpty()) a.attr("aria-label") else a.text()
                val img = a.selectFirst("img")
                val poster = img?.attr("src")
                if (title.length > 0 && href.length > 0) {
                    items.add(AnimeItem(title = title, href = href, poster = poster))
                }
            }
        }
        return items
    }

    private fun animeList(props: Props?, doc: Document? = null): List<AnimeItem> {
        fun extractList(any: Any?): List<*>? = when (any) {
            is List<*> -> any
            is Map<*, *> -> (any["data"] as? List<*>) ?: (any["all"] as? List<*>)
            else -> null
        }

        val rawList = if (props != null) {
            extractList(props.anime)
                ?: extractList(props.animes)
                ?: props.latest?.all
                ?: props.heroSlides
                ?: props.newRelease
                ?: props.newAdded
                ?: props.justCompleted
        } else null

        val parsed = rawList?.mapNotNull { item ->
            when (item) {
                is AnimeItem -> item
                null -> null
                else -> tryParseJson<AnimeItem>(item.toJson())
            }
        }.orEmpty()

        if (parsed.isNotEmpty()) return parsed
        return doc?.let { parseHtmlAnimeList(it) }.orEmpty()
    }

    private fun animeObject(props: Props?): AnimeItem? {
        val map = props?.anime as? Map<*, *> ?: return null
        val target = if (map.containsKey("data") && map["data"] is Map<*, *>) map["data"] else map
        return target?.let { tryParseJson<AnimeItem>(it.toJson()) }
    }

    private fun tvType(type: String?) = when (type?.lowercase()) {
        "movie" -> TvType.AnimeMovie
        "ova", "special" -> TvType.OVA
        else -> TvType.Anime
    }

    private fun AnimeItem.toSearch(): SearchResponse? {
        val rawLink = href ?: url ?: slug?.let { if (it.contains("episode")) "/$it" else "/anime/$it" }
        val link = rawLink?.let { fixUrl(it) } ?: return null
        val rawTitle = title ?: name ?: return null
        val titleName = rawTitle.trim().ifEmpty { null } ?: return null
        val item = this
        return newAnimeSearchResponse(titleName, link, tvType(type)) {
            posterUrl = item.poster ?: item.thumbnail
            addSub(item.episode)
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = when (request.data) {
            "latest" -> if (page > 1) "$mainUrl/page/$page" else mainUrl
            "anime", "" -> if (page > 1) "$mainUrl/anime/page/$page" else "$mainUrl/anime"
            else -> {
                val category = request.data.substringBefore('?')
                val query = if (request.data.contains('?')) "?" + request.data.substringAfter('?') else ""
                if (page > 1) "$mainUrl/$category/page/$page$query" else "$mainUrl/$category$query"
            }
        }
        val doc = app.get(url).document
        val props = pageData(doc)?.props
        val items = animeList(props, doc).mapNotNull { it.toSearch() }.distinctBy { it.url }

        val pagination = props?.pagination ?: (props?.anime as? Map<*, *>)?.let { tryParseJson<Pagination>(it.toJson()) }
        val currentPageNum = pagination?.actualPage ?: page
        val lastPageNum = pagination?.actualLastPage ?: 0
        val hasNext = if (lastPageNum > 0) currentPageNum < lastPageNum else (page == 1 && items.isNotEmpty())

        return newHomePageResponse(HomePageList(request.name, items), hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query, "UTF-8")
        val doc = app.get("$mainUrl/anime?q=$q").document
        return animeList(pageData(doc)?.props, doc)
            .mapNotNull { it.toSearch() }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url).document
        var page = pageData(doc)

        // HTML fallback for load
        if (page?.props == null) {
            val title = doc.selectFirst("h1")?.text()?.trim() ?: doc.title().substringBefore(" Sub")
            val poster = doc.selectFirst("img[src*=kuroni], img[src*=images]")?.attr("src")
            val desc = doc.selectFirst(".description, .synopsis, p")?.text()
            val episodes = doc.select("ol li a, ul li a, .episode-list a, a[href*=-episode-]").mapNotNull { a ->
                val href = a.attr("href")
                if (href.isEmpty()) return@mapNotNull null
                val epNum = Regex("[^0-9]").replace(a.text(), "").toIntOrNull()
                newEpisode(fixUrl(href)) {
                    this.name = a.text()
                    this.episode = epNum
                }
            }.distinctBy { it.data }

            return newAnimeLoadResponse(title, url, TvType.Anime) {
                posterUrl = poster
                plot = desc
                addEpisodes(DubStatus.Subbed, episodes)
            }
        }

        // Episode links (from "Episode Terbaru") open the anime they belong to.
        if (page.component?.lowercase()?.contains("episode") == true) {
            val animeHref = animeObject(page.props)?.href
            if (animeHref != null) {
                page = pageData(app.get(fixUrl(animeHref)).document) ?: page
            }
        }
        val anime = animeObject(page.props)
        val title = anime?.title ?: anime?.name ?: page.props?.episode?.title ?: doc.selectFirst("h1")?.text() ?: "Anime"
        val animeUrl = anime?.href?.let { fixUrl(it) } ?: url

        val rawEpisodes: List<*>? = when (val ep = page.props?.episodes ?: anime?.episodes) {
            is List<*> -> ep
            is Map<*, *> -> ep["data"] as? List<*>
            else -> null
        }
        val episodes = rawEpisodes.orEmpty().mapNotNull { ep ->
            val item = tryParseJson<EpisodeItem>(ep?.toJson()) ?: return@mapNotNull null
            val href = item.href ?: return@mapNotNull null
            newEpisode(fixUrl(href)) {
                this.name = item.number?.let { "Episode $it" } ?: item.title
                this.episode = item.number
            }
        }.distinctBy { it.data }.sortedBy { it.episode }

        val genreList: List<String>? = when (val g = anime?.genres) {
            is List<*> -> g.mapNotNull {
                when (it) {
                    is String -> it
                    is Map<*, *> -> (it["label"] ?: it["name"])?.toString()
                    else -> tryParseJson<Label>(it?.toJson())?.label
                }
            }
            else -> null
        }

        return newAnimeLoadResponse(title, animeUrl, tvType(anime?.type)) {
            engName = title
            posterUrl = anime?.poster ?: anime?.thumbnail
            backgroundPosterUrl = anime?.banner ?: anime?.poster ?: anime?.thumbnail
            year = anime?.year
            plot = anime?.description
            tags = genreList
            showStatus = when (anime?.status?.lowercase()) {
                "ongoing" -> ShowStatus.Ongoing
                "completed" -> ShowStatus.Completed
                else -> null
            }
            anime?.score?.let { score = Score.from10(it) }
            addTrailer(anime?.trailer)
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    // ---- sources ----

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Envelope(val v: Int? = null, val k: String? = null, val n: String? = null, val c: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Stream(val url: String? = null, val isWaiting: Boolean? = null, val reason: String? = null)

    private data class CsrfSession(val cookies: Map<String, String>, val xsrf: String)

    private fun unpackJs(packed: String): String {
        val p = Regex("""\}\('([^']*)'""").find(packed)?.groupValues?.get(1) ?: return packed
        val aStr = Regex(""",(\d+),""").find(packed)?.groupValues?.get(1) ?: "62"
        val a = aStr.toIntOrNull() ?: 62
        val kStr = Regex("""'([^']*)'\.split""").find(packed)?.groupValues?.get(1) ?: return packed
        val k = kStr.split('|')
        var result = p
        for (i in (k.size - 1) downTo 0) {
            val key = i.toString(a)
            val word = k[i]
            if (word.isNotEmpty()) {
                result = result.replace(Regex("""\b$key\b"""), word)
            }
        }
        return result
    }

    private suspend fun extractMp4UploadUrl(embedUrl: String): String? {
        val html = runCatching { app.get(embedUrl, referer = "$mainUrl/").text }.getOrNull() ?: return null
        val directUrl = Regex("""player\.src\(\s*["'](https?://[^"']+\.mp4[^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
            ?: Regex("""src:\s*["'](https?://[^"']+\.mp4[^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
            ?: Regex("""(https?://[a-zA-Z0-9\.\-_]+:\d+/d/[a-zA-Z0-9\-_]+/video\.mp4)""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)

        if (directUrl != null) return directUrl

        val packedMatch = Regex("""eval\(function\(p,a,c,k,e,d\).*\)""").find(html)?.value
        if (packedMatch != null) {
            val unpacked = unpackJs(packedMatch)
            return Regex("""(https?://[^\s"']+\.mp4[^\s"']*)""", RegexOption.IGNORE_CASE)
                .find(unpacked)?.groupValues?.get(1)
        }
        return null
    }

    private suspend fun extractDoodUrl(url: String): String? {
        val doodUrl = url.replace("doodstream.com", "dood.to")
            .replace("dood.so", "dood.to")
            .replace("dood.la", "dood.to")
            .replace("dood.ws", "dood.to")
            .replace("ds2play.com", "dood.to")
        val html = runCatching { app.get(doodUrl, referer = "$mainUrl/").text }.getOrNull() ?: return null
        val md5Path = Regex("""/pass_md5/[^'"]+""").find(html)?.value ?: return null
        val md5Url = "https://dood.to$md5Path"
        val md5Res = runCatching { app.get(md5Url, referer = doodUrl).text }.getOrNull() ?: return null
        val token = md5Path.substringAfterLast('/')
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val randomStr = (1..10).map { chars.random() }.joinToString("")
        return "$md5Res$randomStr?token=$token&expiry=${System.currentTimeMillis()}"
    }

    private suspend fun extractBloggerStream(
        mirrorUrl: String,
        serverLabel: String?,
        displayName: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val targetQuality = getQualityFromName(serverLabel) ?: Qualities.Unknown.value

        // Direct googlevideo URL
        if (mirrorUrl.contains("googlevideo.com") || mirrorUrl.contains("googleusercontent.com")) {
            val itagStr = Regex("[?&]itag=(\\d+)").find(mirrorUrl)?.groupValues?.get(1)
            val itag = itagStr?.toIntOrNull()
            val q = if (itag != null) itagToQuality(itag) else targetQuality
            callback(
                newExtractorLink(
                    name = "$displayName ${if (q > 0) "${q}p" else serverLabel ?: ""}".trim(),
                    source = "$name ($displayName)",
                    url = mirrorUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "https://youtube.googleapis.com/"
                    this.quality = q
                }
            )
            return
        }

        val pageRes = runCatching {
            app.get(mirrorUrl, referer = "$mainUrl/")
        }.getOrNull()

        val finalUrl = pageRes?.url ?: mirrorUrl
        val text = pageRes?.text ?: ""

        if (finalUrl.contains("googlevideo.com") || finalUrl.contains("googleusercontent.com")) {
            val itagStr = Regex("[?&]itag=(\\d+)").find(finalUrl)?.groupValues?.get(1)
            val itag = itagStr?.toIntOrNull()
            val q = if (itag != null) itagToQuality(itag) else targetQuality
            callback(
                newExtractorLink(
                    name = "$displayName ${if (q > 0) "${q}p" else serverLabel ?: ""}".trim(),
                    source = "$name ($displayName)",
                    url = finalUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "https://youtube.googleapis.com/"
                    this.quality = q
                }
            )
            return
        }

        val googleVideoUrls = Regex("""https://[^\s"']*(?:googlevideo\.com/videoplayback|blogger\.googleusercontent\.com)[^\s"']*""")
            .findAll(decodeUnicodeEscapes(text))
            .map { it.value }
            .plus(
                Regex("""https://[^\s"']*(?:googlevideo\.com/videoplayback|blogger\.googleusercontent\.com)[^\s"']*""")
                    .findAll(text)
                    .map { it.value }
            )
            .distinctBy { it }
            .toList()

        if (googleVideoUrls.isNotEmpty()) {
            for (gUrl in googleVideoUrls) {
                val cleanUrl = normalizeVideoUrl(gUrl)
                val itagStr = Regex("[?&]itag=(\\d+)").find(cleanUrl)?.groupValues?.get(1)
                val itag = itagStr?.toIntOrNull()
                val q = if (itag != null) itagToQuality(itag) else targetQuality
                callback(
                    newExtractorLink(
                        name = "$displayName ${if (q > 0) "${q}p" else serverLabel ?: ""}".trim(),
                        source = "$name ($displayName)",
                        url = cleanUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "https://youtube.googleapis.com/"
                        this.quality = q
                    }
                )
            }
            return
        }

        val token = Regex("[?&](?:token|t)=([^&]+)").find(mirrorUrl)?.groupValues?.get(1)
        val bloggerUrl = if (token != null && !mirrorUrl.contains("blogger.com")) {
            "https://www.blogger.com/video.g?token=$token"
        } else mirrorUrl

        BloggerExtractor().getUrl(bloggerUrl, "$mainUrl/", {}) { link ->
            callback(
                ExtractorLink(
                    source = "$name ($displayName)",
                    name = "$displayName ${if (link.quality > 0) "${link.quality}p" else serverLabel ?: ""}".trim(),
                    url = link.url,
                    referer = link.referer,
                    quality = if (link.quality > 0) link.quality else targetQuality,
                    type = link.type,
                    headers = link.headers
                )
            )
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val slug = data.trimEnd('/').substringAfterLast('/')
        val doc = runCatching { app.get(data).document }.getOrNull()
        val props = doc?.let { pageData(it)?.props }
        val serverList = props?.episode?.servers ?: props?.servers

        val session = getCsrfSession(data)

        val headers = mapOf(
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl,
            "User-Agent" to USER_AGENT
        )

        val defaultServers = listOf(
            // Nova
            ServerItem(kind = "embed", host = "nova", label = "1080p"),
            ServerItem(kind = "embed", host = "nova", label = "720p"),
            ServerItem(kind = "embed", host = "nova", label = "480p"),
            // Mp4Upload
            ServerItem(kind = "embed", host = "mp4upload", label = "1080p"),
            ServerItem(kind = "embed", host = "mp4upload", label = "720p"),
            ServerItem(kind = "embed", host = "mp4upload", label = "480p"),
            ServerItem(kind = "embed", host = "mp4upload", label = "360p"),
            // Pixeldrain
            ServerItem(kind = "embed", host = "pixeldrain", label = "1080p"),
            ServerItem(kind = "embed", host = "pixeldrain", label = "720p"),
            ServerItem(kind = "embed", host = "pixeldrain", label = "480p"),
            // Doodstream
            ServerItem(kind = "embed", host = "doodstream", label = "1080p"),
            ServerItem(kind = "embed", host = "doodstream", label = "720p"),
            ServerItem(kind = "embed", host = "doodstream", label = "480p"),
            ServerItem(kind = "embed", host = "doodstream", label = "360p"),
            // FileLions
            ServerItem(kind = "embed", host = "filelions", label = "1080p"),
            ServerItem(kind = "embed", host = "filelions", label = "720p"),
            ServerItem(kind = "embed", host = "filelions", label = "480p"),
            // StreamWish
            ServerItem(kind = "embed", host = "streamwish", label = "1080p"),
            ServerItem(kind = "embed", host = "streamwish", label = "720p"),
            ServerItem(kind = "embed", host = "streamwish", label = "480p"),
            // Blogger moved to VERY END as requested
            ServerItem(kind = "embed", host = "blogger", label = "1080p"),
            ServerItem(kind = "embed", host = "blogger", label = "720p"),
            ServerItem(kind = "embed", host = "blogger", label = "480p"),
            ServerItem(kind = "embed", host = "blogger", label = "360p"),
        )

        val serversToFetch = (serverList.orEmpty() + defaultServers)
            .filter { it.host?.lowercase() != "kuroplayer" && it.host?.lowercase() != "stream" }
            .distinctBy { "${it.host?.lowercase()}_${it.label?.lowercase()}" }

        coroutineScope {
            // 1. Primary Master Stream (KuroPlayer)
            launch {
                if (session != null) {
                    val streamUrl = fetchKuroApi(slug, "stream", emptyMap(), data, session)
                    if (!streamUrl.isNullOrBlank()) {
                        if (streamUrl.contains(".m3u8")) {
                            callback(
                                newExtractorLink(
                                    "Kuronime (Auto)",
                                    "$name Auto",
                                    streamUrl,
                                    ExtractorLinkType.M3U8
                                ) {
                                    this.referer = "$mainUrl/"
                                    this.headers = headers
                                }
                            )
                            try {
                                M3u8Helper.generateM3u8(name, streamUrl, "$mainUrl/", headers = headers).forEach { link ->
                                    callback(
                                        ExtractorLink(
                                            source = link.source,
                                            name = "Kuronime ${link.name}",
                                            url = link.url,
                                            referer = "$mainUrl/",
                                            quality = link.quality,
                                            type = ExtractorLinkType.M3U8,
                                            headers = headers
                                        )
                                    )
                                }
                            } catch (_: Exception) {}
                        } else {
                            loadExtractor(streamUrl, "$mainUrl/", subtitleCallback, callback)
                        }
                    }
                }
            }

            // 2. Mirror servers (Blogger, Nova, Mp4Upload, Pixeldrain, Doodstream, etc.)
            for (server in serversToFetch) {
                val host = server.host?.lowercase() ?: continue
                val label = server.label ?: "1080p"
                launch {
                    val currentSession = session ?: getCsrfSession(data) ?: return@launch
                    val mirrorUrl = fetchKuroApi(
                        slug,
                        "mirror",
                        mapOf(
                            "kind" to (server.kind ?: "embed"),
                            "host" to host,
                            "label" to label
                        ),
                        data,
                        currentSession
                    )
                    if (!mirrorUrl.isNullOrBlank()) {
                        val displayName = host.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                        val serverName = "$displayName $label".trim()
                        val targetQuality = getQualityFromName(label) ?: Qualities.Unknown.value

                        when {
                            // Nova direct MP4 files
                            mirrorUrl.contains("nova.storage") || mirrorUrl.contains("/api/filesystem/") -> {
                                val novaId = mirrorUrl.substringAfter("/filesystem/", "").substringBefore("?", "")
                                val novaReferer = if (novaId.isNotEmpty()) "https://nova.storage/d/$novaId" else "https://nova.storage/"
                                callback(
                                    newExtractorLink(
                                        name = serverName,
                                        source = "$name ($displayName)",
                                        url = mirrorUrl,
                                        type = ExtractorLinkType.VIDEO
                                    ) {
                                        this.referer = novaReferer
                                        this.headers = mapOf(
                                            "Referer" to novaReferer,
                                            "User-Agent" to USER_AGENT,
                                            "Origin" to "https://nova.storage"
                                        )
                                        this.quality = targetQuality
                                    }
                                )
                            }
                            // Pixeldrain direct files
                            mirrorUrl.contains("pixeldrain.com") -> {
                                val fileId = mirrorUrl.substringAfterLast('/')
                                val directPixel = if (mirrorUrl.contains("/api/file/")) mirrorUrl else "https://pixeldrain.com/api/file/$fileId"
                                callback(
                                    newExtractorLink(
                                        name = serverName,
                                        source = "$name ($displayName)",
                                        url = directPixel,
                                        type = ExtractorLinkType.VIDEO
                                    ) {
                                        this.referer = "$mainUrl/"
                                        this.headers = headers
                                        this.quality = targetQuality
                                    }
                                )
                            }
                            // Mp4Upload
                            mirrorUrl.contains("mp4upload.com") -> {
                                val mp4Direct = extractMp4UploadUrl(mirrorUrl)
                                if (mp4Direct != null) {
                                    callback(
                                        newExtractorLink(
                                            name = serverName,
                                            source = "$name ($displayName)",
                                            url = mp4Direct,
                                            type = ExtractorLinkType.VIDEO
                                        ) {
                                            this.referer = "https://www.mp4upload.com/"
                                            this.quality = targetQuality
                                        }
                                    )
                                } else {
                                    runCatching {
                                        loadExtractor(mirrorUrl, "$mainUrl/", subtitleCallback) { link ->
                                            callback(
                                                ExtractorLink(
                                                    source = "$name ($displayName)",
                                                    name = serverName,
                                                    url = link.url,
                                                    referer = link.referer,
                                                    quality = targetQuality,
                                                    type = link.type,
                                                    headers = link.headers
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                            // Doodstream
                            mirrorUrl.contains("dood") || mirrorUrl.contains("ds2play") -> {
                                val doodDirect = extractDoodUrl(mirrorUrl)
                                if (doodDirect != null) {
                                    callback(
                                        newExtractorLink(
                                            name = serverName,
                                            source = "$name ($displayName)",
                                            url = doodDirect,
                                            type = ExtractorLinkType.VIDEO
                                        ) {
                                            this.referer = "https://dood.to/"
                                            this.quality = targetQuality
                                        }
                                    )
                                } else {
                                    runCatching {
                                        loadExtractor(mirrorUrl, "$mainUrl/", subtitleCallback) { link ->
                                            callback(
                                                ExtractorLink(
                                                    source = "$name ($displayName)",
                                                    name = serverName,
                                                    url = link.url,
                                                    referer = link.referer,
                                                    quality = targetQuality,
                                                    type = link.type,
                                                    headers = link.headers
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                            // Blogger / Google Drive
                            mirrorUrl.contains("blogger.com") || mirrorUrl.contains("/api/rs/blogger") || mirrorUrl.contains("blogspot.com") || mirrorUrl.contains("googlevideo.com") -> {
                                extractBloggerStream(mirrorUrl, label, displayName, callback)
                            }
                            // Generic M3U8
                            mirrorUrl.contains(".m3u8") -> {
                                callback(
                                    newExtractorLink(
                                        name = serverName,
                                        source = name,
                                        url = mirrorUrl,
                                        type = ExtractorLinkType.M3U8
                                    ) {
                                        this.referer = "$mainUrl/"
                                        this.headers = headers
                                    }
                                )
                            }
                            // Generic Fallback
                            else -> {
                                val loaded = runCatching {
                                    var count = 0
                                    loadExtractor(mirrorUrl, "$mainUrl/", subtitleCallback) { link ->
                                        count++
                                        callback(
                                            ExtractorLink(
                                                source = "$name ($displayName)",
                                                name = serverName,
                                                url = link.url,
                                                referer = link.referer,
                                                quality = targetQuality,
                                                type = link.type,
                                                headers = link.headers
                                            )
                                        )
                                    }
                                    count > 0
                                }.getOrDefault(false)

                                if (!loaded) {
                                    val isM3u8 = mirrorUrl.contains(".m3u8")
                                    callback(
                                        newExtractorLink(
                                            name = serverName,
                                            source = "$name ($displayName)",
                                            url = mirrorUrl,
                                            type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                        ) {
                                            this.referer = "$mainUrl/"
                                            this.headers = headers
                                            this.quality = targetQuality
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        return true
    }

    private suspend fun getCsrfSession(referer: String): CsrfSession? {
        for (attempt in 1..3) {
            val tokenRes = runCatching {
                app.get(
                    "$mainUrl/api/v1/csrf-token",
                    headers = mapOf(
                        "Accept" to "application/json",
                        "User-Agent" to USER_AGENT
                    ),
                    referer = referer
                )
            }.getOrNull()
            val cookies = tokenRes?.cookies.orEmpty()
            val xsrf = cookies.entries.firstOrNull {
                it.key.equals("XSRF-TOKEN", ignoreCase = true) || it.key.lowercase().contains("xsrf")
            }?.value?.let { URLDecoder.decode(it, "UTF-8") }
            if (!xsrf.isNullOrBlank()) {
                return CsrfSession(cookies, xsrf)
            }
            delay(200L * attempt)
        }
        return null
    }

    private suspend fun fetchKuroApi(
        slug: String,
        endpoint: String,
        extraBody: Map<String, Any?>,
        referer: String,
        session: CsrfSession?
    ): String? {
        val currentSession = session ?: getCsrfSession(referer) ?: return null

        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val publicKey = keyPair.public as ECPublicKey
        val rawPublic = byteArrayOf(4) + publicKey.w.affineX.toFixed(32) + publicKey.w.affineY.toFixed(32)

        val jsonBody = LinkedHashMap<String, Any?>()
        jsonBody.putAll(extraBody)
        jsonBody.put("k", rawPublic.b64url())

        var res = runCatching {
            app.post(
                "$mainUrl/api/v1/episodes/$slug/$endpoint",
                headers = mapOf(
                    "Accept" to "application/json",
                    "X-Requested-With" to "XMLHttpRequest",
                    "X-XSRF-TOKEN" to currentSession.xsrf,
                    "Origin" to mainUrl,
                    "User-Agent" to USER_AGENT
                ),
                referer = referer,
                cookies = currentSession.cookies,
                json = jsonBody
            ).text
        }.getOrNull()

        if (res.isNullOrBlank() || res.contains("419") || res.contains("CSRF") || res.contains("Unauthenticated")) {
            val freshSession = getCsrfSession(referer) ?: currentSession
            res = runCatching {
                app.post(
                    "$mainUrl/api/v1/episodes/$slug/$endpoint",
                    headers = mapOf(
                        "Accept" to "application/json",
                        "X-Requested-With" to "XMLHttpRequest",
                        "X-XSRF-TOKEN" to freshSession.xsrf,
                        "Origin" to mainUrl,
                        "User-Agent" to USER_AGENT
                    ),
                    referer = referer,
                    cookies = freshSession.cookies,
                    json = jsonBody
                ).text
            }.getOrNull()
        }

        if (res.isNullOrBlank()) return null

        val envelope = tryParseJson<Envelope>(res)
        val serverKeyText = envelope?.k
        val nonce = envelope?.n
        val cipherText = envelope?.c
        if (envelope?.v != 1 || serverKeyText == null || nonce == null || cipherText == null) {
            return tryParseJson<Stream>(res)?.url
        }

        val serverRaw = serverKeyText.unb64url()
        val serverKey = KeyFactory.getInstance("EC").generatePublic(
            ECPublicKeySpec(
                ECPoint(BigInteger(1, serverRaw.copyOfRange(1, 33)), BigInteger(1, serverRaw.copyOfRange(33, 65))),
                publicKey.params
            )
        )
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(keyPair.private)
            doPhase(serverKey, true)
            generateSecret()
        }
        val aesKey = hkdfSha256(shared, salt = rawPublic, info = "kuro-response-v1:$endpoint".toByteArray())
        val plain = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, nonce.unb64url()))
            updateAAD("v1:$endpoint".toByteArray())
            doFinal(cipherText.unb64url())
        }
        val plainText = String(plain)
        return tryParseJson<Stream>(plainText)?.url
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        return mac.doFinal(info + byteArrayOf(1)).copyOf(32)
    }

    private fun BigInteger.toFixed(size: Int): ByteArray {
        val bytes = toByteArray()
        return when {
            bytes.size == size -> bytes
            bytes.size > size -> bytes.copyOfRange(bytes.size - size, bytes.size)
            else -> ByteArray(size - bytes.size) + bytes
        }
    }

    private val b64Flags = android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
    private fun ByteArray.b64url(): String = android.util.Base64.encodeToString(this, b64Flags)
    private fun String.unb64url(): ByteArray = android.util.Base64.decode(this, b64Flags)
}
