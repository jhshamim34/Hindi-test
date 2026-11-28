package ani.dantotsu.aniyomi.anime.sources.animesalt

import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.ParsedAnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.interceptor.rateLimitHost
import eu.kanade.tachiyomi.util.asJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class AnimeSalt(
    private val preferences: SharedPreferences,
) : ParsedAnimeHttpSource(), ConfigurableAnimeSource {

    override val name = "AnimeSalt"
    override val lang = "en"
    override val supportsLatest = true

    private val defaultBaseUrl = "https://${domainEntries.first()}"
    private val domainValues = domainEntries.map { "https://$it" }

    override var baseUrl: String
        get() = preferences.getString(PREF_DOMAIN_KEY, defaultBaseUrl) ?: defaultBaseUrl
        set(value) {
            if (value == baseUrl) return
            preferences.edit().putString(PREF_DOMAIN_KEY, value).apply()
            docHeaders = headersBuilder().build()
            client = network.client.newBuilder()
                .rateLimitHost(baseUrl.toHttpUrl(), permits = 5, period = 1L, unit = TimeUnit.SECONDS)
                .build()
        }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", USER_AGENT)
        .set("Referer", "$baseUrl/")

    private var docHeaders: Headers = headersBuilder().build()

    override var client: OkHttpClient = network.client.newBuilder()
        .rateLimitHost(baseUrl.toHttpUrl(), permits = 5, period = 1L, unit = TimeUnit.SECONDS)
        .build()

    private val playlistClient by lazy {
        client.newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        val url = if (page <= 1) "$baseUrl/series/" else "$baseUrl/series/page/$page/"
        return GET(url, docHeaders)
    }

    override fun popularAnimeSelector(): String = "article.post"

    override fun popularAnimeParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val seen = HashSet<String>()
        val animes = document.select(popularAnimeSelector()).mapNotNull { element ->
            parseAnimeCard(element, seen)
        }
        val hasNextPage = document.selectFirst(popularAnimeNextPageSelector()) != null
        return AnimesPage(animes, hasNextPage)
    }

    override fun popularAnimeFromElement(element: Element): SAnime {
        return parseAnimeCard(element, null) ?: SAnime.create()
    }

    override fun popularAnimeNextPageSelector(): String =
        "nav.navigation.pagination a:contains(NEXT), nav.navigation.pagination a.next, div.nav-links a:contains(NEXT)"

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        val url = if (page <= 1) {
            "$baseUrl/category/status/ongoing/"
        } else {
            "$baseUrl/category/status/ongoing/page/$page/"
        }
        return GET(url, docHeaders)
    }

    override fun latestUpdatesSelector(): String = popularAnimeSelector()

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    override fun latestUpdatesFromElement(element: Element): SAnime = popularAnimeFromElement(element)

    override fun latestUpdatesNextPageSelector(): String = popularAnimeNextPageSelector()

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val trimmed = query.trim()
        val url = if (trimmed.isNotEmpty()) {
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            if (page <= 1) {
                "$baseUrl/?s=$encoded"
            } else {
                "$baseUrl/page/$page/?s=$encoded"
            }
        } else {
            val browsePath = AnimeSaltFilters.resolveBrowsePath(filters)
            buildPaginatedUrl(browsePath, page)
        }
        return GET(url, docHeaders)
    }

    override fun searchAnimeSelector(): String = popularAnimeSelector()

    override fun searchAnimeParse(response: Response): AnimesPage = popularAnimeParse(response)

    override fun searchAnimeFromElement(element: Element): SAnime = popularAnimeFromElement(element)

    override fun searchAnimeNextPageSelector(): String = popularAnimeNextPageSelector()

    override fun getFilterList(): AnimeFilterList = AnimeSaltFilters.FILTER_LIST

    private fun buildPaginatedUrl(pathWithQuery: String, page: Int): String {
        val path = pathWithQuery.substringBefore("?")
        val queryPart = pathWithQuery.substringAfter("?", "")
        val normalizedPath = if (page <= 1) {
            path
        } else {
            "${path.trimEnd('/')}/page/$page/"
        }
        return if (queryPart.isNotEmpty()) {
            "$baseUrl$normalizedPath?$queryPart"
        } else {
            "$baseUrl$normalizedPath"
        }
    }

    private fun parseAnimeCard(element: Element, seen: MutableSet<String>?): SAnime? {
        val linkEl = element.selectFirst("a.lnk-blk[href], header a[href], a[href]") ?: return null
        val rawHref = linkEl.attr("href").trim()
        if (rawHref.isEmpty() || rawHref.contains("/episode/", ignoreCase = true)) return null
        val fullUrl = fixUrl(rawHref)
        if (!fullUrl.startsWith("http")) return null
        if (seen != null && !seen.add(fullUrl)) return null

        val title = element.selectFirst("h2.entry-title, h3.entry-title, h2, h3, h4")
            ?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: linkEl.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null

        val img = element.selectFirst("img")
        val rawThumb = img?.attr("data-src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            ?: img?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }

        return SAnime.create().apply {
            setUrlWithoutDomain(fullUrl)
            this.title = title
            if (!rawThumb.isNullOrBlank()) {
                thumbnail_url = fixUrl(rawThumb)
            }
        }
    }

    // =========================== Anime Details ============================

    override fun animeDetailsParse(document: Document): SAnime {
        return SAnime.create().apply {
            setUrlWithoutDomain(document.location())

            val h1Title = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val ogTitle = document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore(" - Watch Now")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            title = h1Title ?: ogTitle ?: ""

            val posterImg = document.selectFirst("article.post .post-thumbnail img, div.post-thumbnail img, figure img[data-src]")
            val rawThumb = posterImg?.attr("data-src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                ?: posterImg?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")
            if (!rawThumb.isNullOrBlank()) {
                thumbnail_url = fixUrl(rawThumb)
            }

            description = document.selectFirst("div.description, .entry-content p, meta[property=og:description], meta[name=description]")
                ?.let { el ->
                    if (el.tagName().equals("meta", ignoreCase = true)) {
                        el.attr("content")
                    } else {
                        el.text()
                    }
                }
                ?.trim()

            val genres = document.select("a[href*=/category/language/], a[href*=/category/genre/], a[href*=/category/network/]")
                .map { it.text().trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            if (genres.isNotEmpty()) {
                genre = genres.joinToString(", ")
            }

            status = when {
                document.selectFirst("a[href*=/category/status/ongoing/]") != null -> SAnime.ONGOING
                document.selectFirst("a[href*=/category/status/completed/]") != null -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        val fullUrl = if (anime.url.startsWith("http")) anime.url else "$baseUrl${anime.url}"
        return GET(fullUrl, docHeaders)
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val response = client.newCall(episodeListRequest(anime)).awaitSuccess()
        val pageUrl = response.request.url.toString()
        val doc = response.asJsoup()

        val seasonButtons = doc.select("a.season-btn.sel-temp[data-post][data-season], .sel-temp[data-post][data-season]")
        if (seasonButtons.isEmpty()) {
            val inlineEpisodes = parseEpisodesFromContainer(doc, 1)
            if (inlineEpisodes.isNotEmpty()) {
                return inlineEpisodes.mapIndexed { idx, ep ->
                    ep.second.apply { episode_number = (idx + 1).toFloat() }
                }
            }
            // Movie or single-video page (e.g. /movies/your-name/)
            return listOf(
                SEpisode.create().apply {
                    setUrlWithoutDomain(pageUrl)
                    name = anime.title.takeIf { it.isNotBlank() } ?: "Movie"
                    episode_number = 1f
                },
            )
        }

        val multiSeason = seasonButtons.size > 1
        val activeBtn = seasonButtons.firstOrNull { it.hasClass("active") } ?: seasonButtons.firstOrNull()
        val activeSeason = activeBtn?.attr("data-season")?.toIntOrNull() ?: 1

        val seasonBuckets = LinkedHashMap<Int, List<Pair<Int, SEpisode>>>()
        val activeContainer = doc.selectFirst("#episode_by_temp") ?: doc
        seasonBuckets[activeSeason] = parseEpisodesFromContainer(activeContainer, activeSeason)

        val remainingSeasons = seasonButtons.mapNotNull { btn ->
            val postId = btn.attr("data-post").trim()
            val seasonNum = btn.attr("data-season").trim().toIntOrNull()
            if (postId.isNotEmpty() && seasonNum != null && seasonNum != activeSeason) {
                postId to seasonNum
            } else {
                null
            }
        }.distinctBy { it.second }

        if (remainingSeasons.isNotEmpty()) {
            val ajaxHeaders = headers.newBuilder()
                .set("Referer", pageUrl)
                .set("X-Requested-With", "XMLHttpRequest")
                .build()
            val fetched = coroutineScope {
                remainingSeasons.map { (postId, seasonNum) ->
                    async(Dispatchers.IO) {
                        val ajaxUrl = "$baseUrl/wp-admin/admin-ajax.php?action=action_select_season&season=$seasonNum&post=$postId"
                        val html = try {
                            client.newCall(GET(ajaxUrl, ajaxHeaders)).awaitSuccess().use { it.body.string() }
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to load season $seasonNum: ${e.message}")
                            ""
                        }
                        val fragmentDoc = Jsoup.parseBodyFragment(html, baseUrl)
                        seasonNum to parseEpisodesFromContainer(fragmentDoc, seasonNum)
                    }
                }.awaitAll()
            }
            fetched.forEach { (seasonNum, eps) ->
                if (eps.isNotEmpty()) {
                    seasonBuckets[seasonNum] = eps
                }
            }
        }

        val sortedSeasons = seasonBuckets.keys.sorted()
        val allEpisodes = mutableListOf<SEpisode>()
        var globalNumber = 1
        for (seasonNum in sortedSeasons) {
            val eps = seasonBuckets[seasonNum].orEmpty().sortedBy { it.first }
            for ((epNum, ep) in eps) {
                if (multiSeason) {
                    ep.episode_number = globalNumber.toFloat()
                    ep.name = "S%02dE%02d".format(Locale.ENGLISH, seasonNum, epNum)
                } else {
                    ep.episode_number = epNum.toFloat()
                }
                allEpisodes.add(ep)
                globalNumber++
            }
        }

        if (allEpisodes.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    setUrlWithoutDomain(pageUrl)
                    name = anime.title.takeIf { it.isNotBlank() } ?: "Movie"
                    episode_number = 1f
                },
            )
        }

        return allEpisodes
    }

    private fun parseEpisodesFromContainer(root: Element, seasonNum: Int): List<Pair<Int, SEpisode>> {
        val articles = root.select("li article.post, article.episodes")
        val seenUrls = HashSet<String>()
        val result = mutableListOf<Pair<Int, SEpisode>>()

        if (articles.isNotEmpty()) {
            articles.forEachIndexed { idx, article ->
                val linkEl = article.selectFirst("a.lnk-blk[href], a[href*=/episode/], a[href]") ?: return@forEachIndexed
                val rawHref = linkEl.attr("href").trim()
                if (rawHref.isEmpty()) return@forEachIndexed
                val fullUrl = fixUrl(rawHref)
                if (!seenUrls.add(fullUrl)) return@forEachIndexed

                val numText = article.selectFirst("span.num-epi")?.text()?.trim()
                val titleText = article.selectFirst("h2.entry-title, h3.entry-title")?.text()?.trim().orEmpty()
                val epNum = numText?.let { EP_NUM_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                    ?: SEASON_EP_REGEX.find(fullUrl)?.groupValues?.get(2)?.toIntOrNull()
                    ?: SEASON_EP_REGEX.find(titleText)?.groupValues?.get(2)?.toIntOrNull()
                    ?: (idx + 1)

                val cleanName = if (titleText.isNotEmpty() && !titleText.matches(Regex("""^.+?\s+\d+x\d+$"""))) {
                    titleText
                } else {
                    "Episode $epNum"
                }

                val ep = SEpisode.create().apply {
                    setUrlWithoutDomain(fullUrl)
                    name = cleanName
                    episode_number = epNum.toFloat()
                }
                result.add(epNum to ep)
            }
            return result
        }

        // Fallback: direct /episode/ links
        val links = root.select("a[href*=/episode/]")
        links.forEachIndexed { idx, link ->
            val rawHref = link.attr("href").trim()
            if (rawHref.isEmpty()) return@forEachIndexed
            val fullUrl = fixUrl(rawHref)
            if (!seenUrls.add(fullUrl)) return@forEachIndexed
            val epNum = SEASON_EP_REGEX.find(fullUrl)?.groupValues?.get(2)?.toIntOrNull() ?: (idx + 1)
            val ep = SEpisode.create().apply {
                setUrlWithoutDomain(fullUrl)
                name = "Episode $epNum"
                episode_number = epNum.toFloat()
            }
            result.add(epNum to ep)
        }
        return result
    }

    override fun episodeListSelector(): String = "li article.post"
    override fun episodeFromElement(element: Element): SEpisode = throw UnsupportedOperationException()
    override fun episodeVideoParse(response: Response): SEpisode = throw UnsupportedOperationException()

    // ============================ Video List ==============================

    data class ServerEmbed(
        val label: String,
        val embedUrl: String,
    )

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val epFullUrl = if (episode.url.startsWith("http")) episode.url else "$baseUrl${episode.url}"
        val doc = client.newCall(GET(epFullUrl, docHeaders)).awaitSuccess().asJsoup()

        val serverLabels = LinkedHashMap<Int, String>()
        doc.select("[onclick*=changeServer]").forEach { el ->
            val onClick = el.attr("onclick")
            val idx = CHANGE_SERVER_REGEX.find(onClick)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
            val sName = el.selectFirst(".server-name")?.text()?.trim().orEmpty()
            val sInfo = el.selectFirst(".server-info")?.text()?.trim().orEmpty()
            val combined = listOf(sName, sInfo).filter { it.isNotEmpty() }.joinToString(" - ")
            if (combined.isNotEmpty()) serverLabels[idx] = combined
        }

        val embeds = mutableListOf<ServerEmbed>()
        val seenEmbedUrls = HashSet<String>()

        doc.select("#aa-options .video").forEachIndexed { idx, container ->
            val idIndex = container.id().removePrefix("options-").toIntOrNull() ?: idx
            val iframe = container.selectFirst("iframe") ?: return@forEachIndexed
            val rawSrc = iframe.attr("data-src").ifBlank { iframe.attr("src") }.trim()
            if (rawSrc.isEmpty() || rawSrc == "about:blank") return@forEachIndexed
            val absSrc = fixUrl(rawSrc)
            if (seenEmbedUrls.add(absSrc)) {
                val label = serverLabels[idIndex] ?: "Server ${idIndex + 1}"
                embeds.add(ServerEmbed(label, absSrc))
            }
        }

        // Fallback: any iframe or /player/index.php token in HTML
        if (embeds.isEmpty()) {
            doc.select("iframe[data-src], iframe[src]").forEachIndexed { idx, iframe ->
                val rawSrc = iframe.attr("data-src").ifBlank { iframe.attr("src") }.trim()
                if (rawSrc.isEmpty() || rawSrc == "about:blank") return@forEachIndexed
                val absSrc = fixUrl(rawSrc)
                if (seenEmbedUrls.add(absSrc)) {
                    embeds.add(ServerEmbed("Server ${idx + 1}", absSrc))
                }
            }
        }

        if (embeds.isEmpty()) return emptyList()

        val extracted = coroutineScope {
            embeds.map { embed ->
                async(Dispatchers.IO) {
                    try {
                        extractFromEmbed(embed.embedUrl, embed.label, epFullUrl)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed extracting ${embed.label} (${embed.embedUrl}): ${e.message}")
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }

        return sortVideosByQualityPreference(extracted)
    }

    private suspend fun extractFromEmbed(
        embedUrl: String,
        serverLabel: String,
        pageReferer: String,
    ): List<Video> {
        // 1) Torofilm multi-language plyr wrapper: .../plyr/player.php?data=<base64 json>
        if (embedUrl.contains("plyr/player.php", ignoreCase = true) && embedUrl.contains("data=")) {
            return extractFromPlyrWrapper(embedUrl, serverLabel, pageReferer)
        }

        val host = try {
            embedUrl.toHttpUrl().host
        } catch (_: Exception) {
            return emptyList()
        }

        // 2) Direct m3u8 / mp4
        if (embedUrl.contains(".m3u8", ignoreCase = true)) {
            val vidHeaders = headers.newBuilder().set("Referer", pageReferer).build()
            return extractFromHls(embedUrl, serverLabel, emptyList(), vidHeaders)
        }
        if (embedUrl.contains(".mp4", ignoreCase = true)) {
            val vidHeaders = headers.newBuilder().set("Referer", pageReferer).build()
            return listOf(Video(embedUrl, "$serverLabel - MP4", embedUrl, headers = vidHeaders))
        }

        // 3) AbyssPlayer (try dec-abyss if supported, else skip cleanly)
        if (host.contains("abyss", ignoreCase = true) || host.contains("hydrax", ignoreCase = true)) {
            return extractFromAbyss(embedUrl, serverLabel, pageReferer)
        }

        // Fetch embed HTML once to dispatch Ravok/FirePlayer vs MegaPlay vs generic
        val embedHeaders = headers.newBuilder()
            .set("Referer", pageReferer)
            .build()
        val pageBody = client.newCall(GET(embedUrl, embedHeaders)).awaitSuccess().use {
            if (!it.isSuccessful) throw Exception("Embed HTTP ${it.code}")
            it.body.string()
        }

        // 4) MegaPlay (megaplay-player / data-id + getSources)
        val dataId = DATA_ID_REGEX.find(pageBody)?.groupValues?.get(1)
            ?: if (host.contains("megaplay", ignoreCase = true)) {
                EMBED_PATH_ID_REGEX.find(embedUrl)?.groupValues?.get(1)
            } else {
                null
            }
        if (dataId != null && (host.contains("megaplay", ignoreCase = true) || pageBody.contains("getSources"))) {
            return extractFromMegaPlay(dataId, host, embedUrl, serverLabel)
        }

        // 5) Ravok / FirePlayer / VPlayer (/player/index.php?data=<hash>&do=getVideo)
        val ravokHash = FIREPLAYER_HASH_REGEX.find(embedUrl)?.groupValues?.get(1)
            ?: PLAYER_DATA_REGEX.find(embedUrl)?.groupValues?.get(1)
        if (ravokHash != null && (pageBody.contains("VPlayer") || pageBody.contains("FirePlayer") || pageBody.contains("playerjsSubtitle") || pageBody.contains("getVideo"))) {
            return extractFromRavok(ravokHash, host, embedUrl, pageBody, serverLabel, pageReferer)
        }

        // 6) Generic m3u8/mp4/nested iframe scan
        val m3u8 = M3U8_REGEX.find(pageBody)?.value
        if (m3u8 != null) {
            val vidHeaders = headers.newBuilder()
                .set("Referer", "https://$host/")
                .set("Origin", "https://$host")
                .build()
            return extractFromHls(m3u8, serverLabel, emptyList(), vidHeaders)
        }

        val mp4 = MP4_REGEX.find(pageBody)?.value
        if (mp4 != null) {
            val vidHeaders = headers.newBuilder().set("Referer", "https://$host/").build()
            return listOf(Video(mp4, "$serverLabel - MP4", mp4, headers = vidHeaders))
        }

        val nestedIframe = IFRAME_SRC_REGEX.find(pageBody)?.groupValues?.get(1)
        if (nestedIframe != null && nestedIframe != embedUrl) {
            return extractFromEmbed(fixUrl(nestedIframe, "https://$host"), serverLabel, embedUrl)
        }

        return emptyList()
    }

    private suspend fun extractFromPlyrWrapper(
        wrapperUrl: String,
        serverLabel: String,
        pageReferer: String,
    ): List<Video> {
        val rawData = try {
            wrapperUrl.toHttpUrl().queryParameter("data")
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        val jsonStr = try {
            String(Base64.decode(rawData, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            try {
                String(Base64.decode(rawData, Base64.URL_SAFE or Base64.DEFAULT), Charsets.UTF_8)
            } catch (_: Exception) {
                return emptyList()
            }
        }

        val items = try {
            JSONArray(jsonStr)
        } catch (_: Exception) {
            return emptyList()
        }

        val results = mutableListOf<Video>()
        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            val language = obj.optString("language").trim()
            val link = obj.optString("link").trim()
            if (link.isEmpty()) continue
            val label = if (language.isNotEmpty()) "$serverLabel ($language)" else serverLabel
            try {
                results.addAll(extractFromEmbed(fixUrl(link), label, wrapperUrl))
            } catch (e: Exception) {
                Log.e(TAG, "Plyr child failed ($label): ${e.message}")
            }
        }
        return results
    }

    private suspend fun extractFromRavok(
        hash: String,
        host: String,
        embedUrl: String,
        embedHtml: String,
        serverLabel: String,
        pageReferer: String,
    ): List<Video> {
        val subtitles = parsePlayerJsSubtitles(embedHtml)

        val apiUrl = "https://$host/player/index.php?data=$hash&do=getVideo"
        val body = FormBody.Builder()
            .add("hash", hash)
            .add("r", pageReferer)
            .build()
        val apiHeaders = headers.newBuilder()
            .set("Accept", "*/*")
            .set("Referer", embedUrl)
            .set("Origin", "https://$host")
            .set("X-Requested-With", "XMLHttpRequest")
            .build()

        val jsonStr = client.newCall(POST(apiUrl, apiHeaders, body)).awaitSuccess().use { response ->
            if (!response.isSuccessful) throw Exception("Ravok getVideo HTTP ${response.code}")
            response.body.string()
        }

        val json = JSONObject(jsonStr)
        val videoSource = json.optString("videoSource").takeIf { it.startsWith("http") }
            ?: json.optString("securedLink").takeIf { it.startsWith("http") }
            ?: throw Exception("No videoSource in Ravok response")

        val vidHeaders = headers.newBuilder()
            .set("Referer", "https://$host/")
            .set("Origin", "https://$host")
            .build()

        return if (json.optBoolean("hls", true) || videoSource.contains(".m3u8", ignoreCase = true) || videoSource.contains("/hls/", ignoreCase = true)) {
            extractFromHls(videoSource, serverLabel, subtitles, vidHeaders)
        } else {
            listOf(
                Video(
                    url = videoSource,
                    quality = "$serverLabel - Auto",
                    videoUrl = videoSource,
                    headers = vidHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }
    }

    private fun parsePlayerJsSubtitles(html: String): List<Track> {
        val raw = PLAYERJS_SUB_REGEX.find(html)?.groupValues?.get(1)?.trim() ?: return emptyList()
        if (raw.isEmpty()) return emptyList()
        val tracks = mutableListOf<Track>()
        for (match in PLAYERJS_SUB_ENTRY_REGEX.findAll(raw)) {
            val lang = match.groupValues[1].trim().ifEmpty { "Subtitle" }
            val url = match.groupValues[2].trim().replace("\\/", "/")
            if (url.startsWith("http")) {
                tracks.add(Track(url, lang))
            }
        }
        return tracks
    }

    private suspend fun extractFromMegaPlay(
        dataId: String,
        host: String,
        embedUrl: String,
        serverLabel: String,
    ): List<Video> {
        val streamType = try {
            embedUrl.toHttpUrl().pathSegments.lastOrNull()
                ?.takeIf { it == "sub" || it == "dub" }
        } catch (_: Exception) {
            null
        } ?: ""

        val apiHeaders = headers.newBuilder()
            .set("Accept", "*/*")
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Referer", embedUrl)
            .set("Origin", "https://$host")
            .build()

        val jsonStr = try {
            client.newCall(GET("https://$host/stream/getSources?id=$dataId", apiHeaders))
                .awaitSuccess().use { resp ->
                    if (!resp.isSuccessful) throw Exception("getSources HTTP ${resp.code}")
                    resp.body.string()
                }
        } catch (_: Exception) {
            val fallbackUrl = if (streamType.isNotEmpty()) {
                "https://$host/stream/getSourcesNew?id=$dataId&type=$streamType"
            } else {
                "https://$host/stream/getSourcesNew?id=$dataId"
            }
            client.newCall(GET(fallbackUrl, apiHeaders)).awaitSuccess().use { resp ->
                if (!resp.isSuccessful) throw Exception("getSourcesNew HTTP ${resp.code}")
                resp.body.string()
            }
        }

        val obj = JSONObject(jsonStr)
        val m3u8Url = extractMegaPlayUrl(obj)
        val subtitles = extractMegaPlaySubtitles(obj)

        val vidHeaders = headers.newBuilder()
            .set("Referer", "https://$host/")
            .set("Origin", "https://$host")
            .build()

        return extractFromHls(m3u8Url, serverLabel, subtitles, vidHeaders)
    }

    private fun extractMegaPlayUrl(obj: JSONObject): String {
        val enc = obj.optString("enc")
        if (enc.isNotEmpty()) {
            val decrypted = decryptMegaPlaySource(enc)
            if (decrypted.isNotEmpty()) return signCdnToken(decrypted)
        }
        val sources = obj.opt("sources")
        if (sources is String && sources.startsWith("http")) return signCdnToken(sources)
        if (sources is JSONObject) {
            sources.optString("file").takeIf { it.isNotEmpty() }?.let { return signCdnToken(it) }
        }
        if (sources is JSONArray) {
            for (i in 0 until sources.length()) {
                val item = sources.get(i)
                if (item is JSONObject) {
                    val f = item.optString("file")
                    if (f.isNotEmpty()) return signCdnToken(f)
                } else if (item is String && item.startsWith("http")) {
                    return signCdnToken(item)
                }
            }
        }
        throw Exception("No valid m3u8 in MegaPlay sources")
    }

    private fun decryptMegaPlaySource(enc: String): String {
        return try {
            val keyBytes = ByteArray(32)
            val rawKey = MEGAPLAY_AES_KEY.toByteArray(Charsets.UTF_8)
            System.arraycopy(rawKey, 0, keyBytes, 0, minOf(32, rawKey.size))
            val secretKey = SecretKeySpec(keyBytes, "AES")
            val iv = IvParameterSpec(MEGAPLAY_AES_IV.toByteArray(Charsets.UTF_8))

            val decoded = Base64.decode(enc, Base64.URL_SAFE or Base64.DEFAULT)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, iv)
            val decryptedJson = String(cipher.doFinal(decoded), Charsets.UTF_8)
            JSONObject(decryptedJson).optString("file")
        } catch (e: Exception) {
            Log.e(TAG, "MegaPlay decrypt failed: ${e.message}")
            ""
        }
    }

    private fun signCdnToken(url: String): String {
        if (url.isEmpty() || url.contains("token=")) return url
        val match = CDN_PATH_REGEX.find(url) ?: return url
        return try {
            val pathKey = "${match.groupValues[1].lowercase()}/${match.groupValues[2].lowercase()}"
            val expiry = (System.currentTimeMillis() / 1000) + 3600
            val payload = "$expiry|$pathKey"
            val hmac = Mac.getInstance("HmacSHA256")
            hmac.init(SecretKeySpec(MEGAPLAY_CDN_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val signature = hmac.doFinal(payload.toByteArray(Charsets.UTF_8))
            val payloadB64 = Base64.encodeToString(
                payload.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            ).trimEnd('=')
            val sigB64 = Base64.encodeToString(
                signature,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            ).trimEnd('=')
            val sep = if (url.contains("?")) "&" else "?"
            "$url${sep}token=$payloadB64.$sigB64"
        } catch (e: Exception) {
            Log.e(TAG, "CDN token sign failed: ${e.message}")
            url
        }
    }

    private fun extractMegaPlaySubtitles(obj: JSONObject): List<Track> {
        val list = mutableListOf<Track>()
        val tracksRaw = obj.optJSONArray("tracks") ?: return list
        for (i in 0 until tracksRaw.length()) {
            val track = tracksRaw.optJSONObject(i) ?: continue
            val kind = track.optString("kind").lowercase()
            if (kind.contains("caption") || kind.contains("subtitle")) {
                val file = track.optString("file")
                if (file.isEmpty()) continue
                val label = track.optString("label", "Subtitle").ifEmpty { "Subtitle" }
                list.add(Track(file, label))
            }
        }
        return list
    }

    private suspend fun extractFromAbyss(
        embedUrl: String,
        serverLabel: String,
        pageReferer: String,
    ): List<Video> {
        return try {
            val pageHeaders = headers.newBuilder().set("Referer", pageReferer).build()
            val body = client.newCall(GET(embedUrl, pageHeaders)).awaitSuccess().use {
                if (!it.isSuccessful) return emptyList()
                it.body.string()
            }
            val encodedDatas = ABYSS_DATAS_REGEX.find(body)?.groupValues?.get(1) ?: return emptyList()
            val datasJson = JSONObject(String(Base64.decode(encodedDatas, Base64.DEFAULT), Charsets.UTF_8))
            val mediaPayload = datasJson.optString("media").takeIf { it.isNotEmpty() } ?: return emptyList()

            val decBody = JSONObject().put("text", mediaPayload).toString()
                .toRequestBody("application/json".toMediaType())
            val decHeaders = headers.newBuilder()
                .set("Content-Type", "application/json")
                .set("Referer", "https://enc-dec.app/")
                .build()

            val decStr = client.newCall(POST("https://enc-dec.app/api/dec-abyss", decHeaders, decBody))
                .awaitSuccess().use { resp ->
                    if (!resp.isSuccessful) return emptyList()
                    resp.body.string()
                }
            val decJson = JSONObject(decStr)
            val resultObj = decJson.optJSONObject("result") ?: decJson
            val sources = resultObj.optJSONArray("sources") ?: return emptyList()
            val vidHeaders = headers.newBuilder()
                .set("Referer", "https://abysscdn.com/")
                .build()

            val videos = mutableListOf<Video>()
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                val url = src.optString("url").takeIf { it.startsWith("http") } ?: continue
                val qLabel = src.optString("label", "Auto").ifEmpty { "Auto" }
                videos.add(Video(url, "$serverLabel - $qLabel", url, headers = vidHeaders))
            }
            videos
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ============================ HLS Extraction ==========================

    private data class HlsAudioEntry(
        val groupId: String,
        val language: String,
        val name: String,
        val isDefault: Boolean,
        val isAutoSelect: Boolean,
        val track: Track,
    )

    private fun extractFromHls(
        m3u8Url: String,
        displayName: String,
        subtitleList: List<Track>,
        vidHeaders: Headers,
    ): List<Video> {
        return try {
            val signedM3u8 = signCdnToken(m3u8Url)
            val response = playlistClient.newCall(GET(signedM3u8, vidHeaders)).execute()
            if (!response.isSuccessful) {
                Log.e(TAG, "HLS fetch failed: HTTP ${response.code}")
                return emptyList()
            }
            val body = response.body.string()
            if (!body.trimStart().startsWith("#EXTM3U")) {
                Log.e(TAG, "Invalid m3u8 playlist")
                return emptyList()
            }

            val lines = body.lines()
            val hlsAudioEntries = mutableListOf<HlsAudioEntry>()
            val mergedSubtitles = subtitleList.toMutableList()
            val seenSubUrls = subtitleList.map { it.url }.toMutableSet()

            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.startsWith("#EXT-X-MEDIA:")) {
                    val attrs = parseHlsAttributes(line.removePrefix("#EXT-X-MEDIA:"))
                    val type = attrs["TYPE"]?.uppercase(Locale.ENGLISH).orEmpty()
                    val uri = attrs["URI"]?.takeIf { it.isNotEmpty() } ?: continue
                    val resolvedUri = signCdnToken(resolveUrl(uri, signedM3u8))
                    val trackName = attrs["NAME"].orEmpty()
                    val language = attrs["LANGUAGE"].orEmpty()
                    val label = trackName.ifBlank { language }.ifBlank { "Audio" }

                    when (type) {
                        "AUDIO" -> {
                            hlsAudioEntries.add(
                                HlsAudioEntry(
                                    groupId = attrs["GROUP-ID"].orEmpty(),
                                    language = language,
                                    name = trackName,
                                    isDefault = attrs["DEFAULT"].equals("YES", ignoreCase = true),
                                    isAutoSelect = attrs["AUTOSELECT"].equals("YES", ignoreCase = true),
                                    track = Track(resolvedUri, label),
                                ),
                            )
                        }
                        "SUBTITLES" -> {
                            if (seenSubUrls.add(resolvedUri)) {
                                mergedSubtitles.add(Track(resolvedUri, label))
                            }
                        }
                    }
                }
            }

            val preferredLang = prefAudioLang.lowercase(Locale.ENGLISH)
            val isDubType = displayName.contains("dub", ignoreCase = true) ||
                (!displayName.contains("sub", ignoreCase = true) && prefType.equals("Dub", ignoreCase = true))

            fun audioMatchScore(entry: HlsAudioEntry): Int {
                val langLower = entry.language.lowercase(Locale.ENGLISH)
                val nameLower = entry.name.lowercase(Locale.ENGLISH)
                val matchesPref = when (preferredLang) {
                    "hindi" -> langLower.startsWith("hi") || nameLower.contains("hindi")
                    "english" -> langLower.startsWith("en") || nameLower.contains("english")
                    "japanese" -> langLower.startsWith("ja") || langLower.startsWith("jp") || nameLower.contains("japan")
                    "tamil" -> langLower.startsWith("ta") || nameLower.contains("tamil")
                    "telugu" -> langLower.startsWith("te") || nameLower.contains("telugu")
                    "bengali" -> langLower.startsWith("be") || langLower.startsWith("bn") || nameLower.contains("bengal")
                    "malayalam" -> langLower.startsWith("ml") || nameLower.contains("malayalam")
                    "kannada" -> langLower.startsWith("kn") || langLower.startsWith("ka") || nameLower.contains("kannada")
                    "korean" -> langLower.startsWith("ko") || nameLower.contains("korean")
                    else -> false
                }
                if (matchesPref) return 5
                val isJapanese = langLower.startsWith("ja") || langLower.startsWith("jp") || nameLower.contains("japan")
                val isEnglish = langLower.startsWith("en") || nameLower.contains("english")
                return when {
                    !isDubType && isJapanese -> 4
                    isDubType && isEnglish -> 4
                    entry.isDefault -> 3
                    entry.isAutoSelect -> 2
                    else -> 0
                }
            }

            fun orderAudioTracks(groupId: String?): List<Track> {
                if (hlsAudioEntries.isEmpty()) return emptyList()
                val candidates = if (!groupId.isNullOrEmpty()) {
                    hlsAudioEntries.filter { it.groupId == groupId }.ifEmpty { hlsAudioEntries }
                } else {
                    hlsAudioEntries
                }
                return candidates.sortedByDescending { audioMatchScore(it) }
                    .map { it.track }
                    .distinctBy { it.url }
            }

            val videos = mutableListOf<Video>()
            var i = 0
            while (i < lines.size) {
                val line = lines[i].trim()
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val attrs = parseHlsAttributes(line.removePrefix("#EXT-X-STREAM-INF:"))
                    val resolutionMatch = RESOLUTION_REGEX.find(line)
                    val bandwidthMatch = BANDWIDTH_REGEX.find(line)
                    val qualityName = when {
                        resolutionMatch != null -> "${resolutionMatch.groupValues[2]}p"
                        !attrs["NAME"].isNullOrBlank() -> attrs["NAME"]!!
                        bandwidthMatch != null -> {
                            val bw = bandwidthMatch.groupValues[1].toLongOrNull() ?: 0
                            when {
                                bw > 5_000_000 -> "1080p"
                                bw > 2_500_000 -> "720p"
                                bw > 1_000_000 -> "480p"
                                else -> "360p"
                            }
                        }
                        else -> "Auto"
                    }

                    var variantUrl: String? = null
                    var j = i + 1
                    while (j < lines.size) {
                        val nextLine = lines[j].trim()
                        if (nextLine.isEmpty()) {
                            j++
                            continue
                        }
                        if (nextLine.startsWith("#")) break
                        variantUrl = signCdnToken(resolveUrl(nextLine, signedM3u8))
                        break
                    }

                    if (variantUrl != null) {
                        videos.add(
                            Video(
                                url = variantUrl,
                                quality = "$displayName - $qualityName",
                                videoUrl = variantUrl,
                                headers = vidHeaders,
                                subtitleTracks = mergedSubtitles,
                                audioTracks = orderAudioTracks(attrs["AUDIO"]),
                            ),
                        )
                    }
                }
                i++
            }

            if (videos.isEmpty()) {
                videos.add(
                    Video(
                        url = signedM3u8,
                        quality = "$displayName - Auto",
                        videoUrl = signedM3u8,
                        headers = vidHeaders,
                        subtitleTracks = mergedSubtitles,
                        audioTracks = orderAudioTracks(null),
                    ),
                )
            }

            videos
        } catch (e: Exception) {
            Log.e(TAG, "HLS extraction failed: ${e.message}")
            emptyList()
        }
    }

    private fun parseHlsAttributes(attrString: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (match in HLS_ATTR_REGEX.findAll(attrString)) {
            val key = match.groupValues[1].uppercase(Locale.ENGLISH)
            val value = match.groupValues[3].ifEmpty { match.groupValues[4] }
            result[key] = value
        }
        return result
    }

    private fun sortVideosByQualityPreference(videos: List<Video>): List<Video> {
        val preferred = prefQuality
        return videos.sortedWith(
            compareByDescending<Video> { it.quality.contains(preferred) }
                .thenByDescending { QUALITY_NUM_REGEX.find(it.quality)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    override fun videoListSelector(): String = throw UnsupportedOperationException()
    override fun videoFromElement(element: Element): Video = throw UnsupportedOperationException()
    override fun videoUrlParse(document: Document): String = throw UnsupportedOperationException()

    // ============================== Preferences ===========================

    private val prefQuality: String
        get() = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT

    private val prefAudioLang: String
        get() = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT

    private val prefType: String
        get() = preferences.getString(PREF_TYPE_KEY, PREF_TYPE_DEFAULT) ?: PREF_TYPE_DEFAULT

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val context = screen.context

        ListPreference(context).apply {
            key = PREF_DOMAIN_KEY
            title = "Preferred Domain"
            entries = domainEntries.toTypedArray()
            entryValues = domainValues.toTypedArray()
            setDefaultValue(defaultBaseUrl)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(context).apply {
            key = PREF_AUDIO_KEY
            title = "Preferred Audio Language"
            entries = PREF_AUDIO_ENTRIES
            entryValues = PREF_AUDIO_ENTRIES
            setDefaultValue(PREF_AUDIO_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(context).apply {
            key = PREF_TYPE_KEY
            title = "Preferred Stream Mode"
            entries = PREF_TYPE_ENTRIES
            entryValues = PREF_TYPE_ENTRIES
            setDefaultValue(PREF_TYPE_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred Quality"
            entries = PREF_QUALITY_DISPLAY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    // ============================== Helpers ===============================

    private fun fixUrl(raw: String, origin: String = baseUrl): String {
        val url = raw.trim()
        return when {
            url.isEmpty() || url.startsWith("data:") -> ""
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "${origin.trimEnd('/')}$url"
            else -> url
        }
    }

    private fun resolveUrl(url: String, base: String): String {
        if (url.startsWith("http")) return url
        val parsedBase = try {
            base.toHttpUrl()
        } catch (_: Exception) {
            return url
        }
        return parsedBase.resolve(url)?.toString() ?: url
    }

    companion object {
        private const val TAG = "AnimeSalt"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        val domainEntries = listOf(
            "animesalt.cx",
            "animesalt.cc",
            "animesalt.top",
        )

        private const val PREF_DOMAIN_KEY = "preferred_domain"
        private const val PREF_AUDIO_KEY = "preferred_audio_lang"
        private const val PREF_AUDIO_DEFAULT = "Hindi"
        private val PREF_AUDIO_ENTRIES = arrayOf(
            "Hindi",
            "English",
            "Japanese",
            "Tamil",
            "Telugu",
            "Bengali",
            "Malayalam",
            "Kannada",
            "Korean",
        )

        private const val PREF_TYPE_KEY = "preferred_language"
        private const val PREF_TYPE_DEFAULT = "Dub"
        private val PREF_TYPE_ENTRIES = arrayOf("Dub", "Sub")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080", "720", "480", "360")
        private val PREF_QUALITY_DISPLAY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
        private val PREF_QUALITY_DEFAULT = PREF_QUALITY_ENTRIES[0]

        private val EP_NUM_REGEX = Regex("""(\d+)""")
        private val SEASON_EP_REGEX = Regex("""(\d+)x(\d+)""", RegexOption.IGNORE_CASE)
        private val CHANGE_SERVER_REGEX = Regex("""changeServer\((\d+)\)""")

        private val DATA_ID_REGEX = Regex("""data-id="([^"]+)"""")
        private val EMBED_PATH_ID_REGEX = Regex("""/(?:embed|stream/[^/]+)/(\d+)""")
        private val FIREPLAYER_HASH_REGEX = Regex("""/video/([a-f0-9]+)""", RegexOption.IGNORE_CASE)
        private val PLAYER_DATA_REGEX = Regex("""[?&]data=([^"'&\s]+)""")
        private val ABYSS_DATAS_REGEX = Regex("""const\s+datas\s*=\s*"([^"]+)"""")

        private val PLAYERJS_SUB_REGEX = Regex("""var\s+playerjsSubtitle\s*=\s*"([^"]*)"""")
        private val PLAYERJS_SUB_ENTRY_REGEX = Regex("""\[([^\]]+)\](https?://[^,\s"]+)""")

        private val BANDWIDTH_REGEX = Regex("""BANDWIDTH=(\d+)""")
        private val RESOLUTION_REGEX = Regex("""RESOLUTION=(\d+)x(\d+)""")
        private val HLS_ATTR_REGEX = Regex("""([A-Z0-9-]+)=("([^"]*)"|([^,]*))""")
        private val QUALITY_NUM_REGEX = Regex("""(\d{3,4})p""")

        private val IFRAME_SRC_REGEX = Regex("""<iframe[^>]+(?:data-src|src)=["']([^"']+)["']""")
        private val M3U8_REGEX = Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""")
        private val MP4_REGEX = Regex("""https?://[^\s"'<>\\]+\.mp4[^\s"'<>\\]*""")

        private val CDN_PATH_REGEX = Regex("""/([a-f0-9]{32})/([a-f0-9]{32})/""", RegexOption.IGNORE_CASE)
        private const val MEGAPLAY_AES_KEY = "i?LMTAx0Q6,:}50U"
        private const val MEGAPLAY_AES_IV = "W0;27ToaUpl_P%'c"
        private const val MEGAPLAY_CDN_KEY = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s"
    }
}
