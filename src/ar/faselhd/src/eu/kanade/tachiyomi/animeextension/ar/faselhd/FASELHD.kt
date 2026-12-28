package eu.kanade.tachiyomi.animeextension.ar.faselhd

import android.annotation.SuppressLint
import android.app.Application
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.ParsedAnimeHttpSource
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.synchrony.Deobfuscator
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import eu.kanade.tachiyomi.util.parallelCatchingFlatMapBlocking
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class FASELHD : ConfigurableAnimeSource, ParsedAnimeHttpSource() {

    override val name = "فاصل اعلاني"

    // الدومين يتغير باستمرار، لذلك يمكن تعديله من إعدادات المصدر
    override val baseUrl by lazy {
        preferences.getString("base_url", DEFAULT_BASE_URL)!!.trim().trimEnd('/')
    }

    override val lang = "ar"

    override val supportsLatest = true

    private val preferences: SharedPreferences by lazy {
        Injekt.get<Application>().getSharedPreferences("source_$id", 0x0000)
    }

    // سجل مؤقت لمعرفة سبب البطء (احذفه بعد التشخيص)
    override val client = network.client.newBuilder()
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val start = System.currentTimeMillis()
            val response = chain.proceed(request)
            Log.d("FASELHD", "${response.code} ${System.currentTimeMillis() - start}ms ${request.url}")
            response
        }
        .build()

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun headersBuilder(): Headers.Builder {
        return super.headersBuilder()
            .add("Referer", baseUrl)
    }

    // ============================== Popular ===============================
    override fun popularAnimeSelector(): String = "div#postList div.col-xl-2 a"

    override fun popularAnimeRequest(page: Int): Request = GET("$baseUrl/anime/page/$page", headers)

    override fun popularAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.attr("href"))
        element.select("div.imgdiv-class img").let {
            anime.title = it.attr("alt")
            anime.thumbnail_url = it.attr("data-src")
        }
        return anime
    }

    override fun popularAnimeNextPageSelector(): String = "ul.pagination li a.page-link:contains(›)"

    // ============================== Episodes ==============================
    override fun episodeListSelector() = "div.epAll a"

    // onclick = "window.location.href = 'https://.../series/...'"
    private val seasonUrlRegex by lazy { Regex("""href\s*=\s*['"]([^'"]+)['"]""") }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val seasons = document.select("div.seasonDiv").toList()

        if (seasons.isEmpty()) return parseSeason(document).reversed()

        // موسم بعد موسم بمهلة قصيرة حتى لا يشتد تحقق Cloudflare
        return seasons.flatMap { season ->
            val url = seasonUrlRegex.find(season.attr("onclick"))?.groupValues?.get(1)
            when {
                season.hasClass("active") -> parseSeason(document)
                url != null -> parseSeason(fetchSeason(response.request.url, url))
                else -> emptyList()
            }
        }.distinctBy { it.url }.reversed()
    }

    private fun fetchSeason(pageUrl: HttpUrl, seasonUrl: String): Document {
        // نفس دومين الصفحة الحالية حتى تبقى جلسة Cloudflare نفسها
        val url = pageUrl.newBuilder()
            .encodedPath(pageUrl.resolve(seasonUrl)!!.encodedPath)
            .query(null)
            .build()
            .toString()

        var lastError: IOException? = null
        repeat(3) { attempt ->
            Thread.sleep(1000L + attempt * 2000L)
            try {
                return client.newCall(GET(url, headers)).execute().asJsoup()
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw lastError!!
    }

    private fun parseSeason(document: Document): List<SEpisode> =
        document.select(episodeListSelector()).map(::episodeFromElement).ifEmpty {
            document.select("div.shortLink").map {
                SEpisode.create().apply {
                    setUrlWithoutDomain(it.select("span#liskSh").text())
                    name = "مشاهدة"
                }
            }
        }

    private val episodeNumberRegex by lazy { Regex("""\d+(\.\d+)?""") }

    override fun episodeFromElement(element: Element): SEpisode {
        val episode = SEpisode.create()
        episode.setUrlWithoutDomain(element.attr("abs:href"))
        episode.name = element.ownerDocument()!!.select("div.seasonDiv.active > div.title")
            .text() + " : " + element.text()
        episode.episode_number = episodeNumberRegex.find(element.text())?.value?.toFloat() ?: 0F
        return episode
    }

    // ============================ Video Links =============================
    override fun videoListSelector(): String = "li:contains(سيرفر)"

    private val videoRegex by lazy { Regex("""(https?:)?//[^"'\s]+\.m3u8[^"'\s]*""") }
    private val onClickRegex by lazy { Regex("""['"](https?://[^'"]+)['"]""") }

    override fun videoListParse(response: Response): List<Video> {
        return response.asJsoup().select(videoListSelector()).parallelCatchingFlatMapBlocking { element ->
            val url = onClickRegex.find(element.attr("onclick"))?.groupValues?.get(1)
                ?: return@parallelCatchingFlatMapBlocking emptyList()
            // 1) الطريقة السريعة: استخراج الرابط من سكربت الصفحة
            val direct = runCatching {
                val doc = client.newCall(GET(url, headers)).execute().asJsoup()
                val data = doc.selectFirst("script:containsData(video), script:containsData(mainPlayer)")
                    ?.data().orEmpty()
                val link = videoRegex.find(data)?.value
                    ?: Deobfuscator.deobfuscateScript(data)?.let { videoRegex.find(it)?.value }
                link?.let { extractVideos(it, url) }
            }.getOrNull().orEmpty()

            // 2) إذا فشلت: نشغل الصفحة في WebView ونلتقط طلب m3u8
            direct.ifEmpty {
                val link = sniffM3u8(url)
                Log.d("FASELHD", "webview: $url -> ${link ?: "no m3u8"}")
                link?.let { extractVideos(it, url) } ?: emptyList()
            }
        }
    }

    private fun extractVideos(link: String, pageUrl: String): List<Video> {
        val fullLink = if (link.startsWith("//")) "https:$link" else link
        Log.d("FASELHD", "m3u8: $fullLink")
        return playlistUtils.extractFromHls(fullLink, referer = pageUrl).filter(::isPlayable)
    }

    // يستبعد السيرفر الخربان: لازم الرابط يرجع قائمة تشغيل صحيحة
    private fun isPlayable(video: Video): Boolean {
        val videoUrl = video.videoUrl ?: return false
        return runCatching {
            client.newCall(GET(videoUrl, video.headers ?: headers)).execute().use {
                it.isSuccessful && it.body.string().trimStart().startsWith("#EXTM3U")
            }
        }.getOrDefault(false)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun sniffM3u8(pageUrl: String): String? {
        val latch = CountDownLatch(1)
        val handler = Handler(Looper.getMainLooper())
        var webView: WebView? = null
        var result: String? = null

        handler.post {
            val view = WebView(Injekt.get<Application>())
            webView = view
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.mediaPlaybackRequiresUserGesture = false
            headers["User-Agent"]?.let { view.settings.userAgentString = it }
            view.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? {
                    val requestUrl = request.url.toString()
                    if (requestUrl.contains(".m3u8")) {
                        result = requestUrl
                        latch.countDown()
                    }
                    return super.shouldInterceptRequest(view, request)
                }
            }
            view.loadUrl(pageUrl, mapOf("Referer" to "$baseUrl/"))
        }

        latch.await(20, TimeUnit.SECONDS)
        handler.post {
            webView?.stopLoading()
            webView?.destroy()
        }
        return result
    }

    override fun List<Video>.sort(): List<Video> {
        val quality = preferences.getString("preferred_quality", "1080")!!
        return sortedByDescending { it.quality.contains(quality) }
    }

    override fun videoFromElement(element: Element) = throw UnsupportedOperationException()

    override fun videoUrlParse(document: Document) = throw UnsupportedOperationException()

    // =============================== Search ===============================
    override fun searchAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.attr("href"))
        anime.title = element.select("div.imgdiv-class img, img").attr("alt")
        anime.thumbnail_url = element.select("div.imgdiv-class img, img").attr("data-src")
        return anime
    }

    override fun searchAnimeNextPageSelector(): String = "ul.pagination li a.page-link:contains(›)"

    override fun searchAnimeSelector(): String = "div#postList div.col-xl-2 a"

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isNotBlank()) {
            val url = "$baseUrl/page/$page".toHttpUrl().newBuilder()
                .addQueryParameter("s", query)
                .build()
            return GET(url.toString(), headers)
        }

        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val sectionFilter = filterList.find { it is SectionFilter } as SectionFilter
        val categoryFilter = filterList.find { it is CategoryFilter } as CategoryFilter
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter

        val url = baseUrl.toHttpUrl().newBuilder()
        if (sectionFilter.state != 0) {
            url.addPathSegment(sectionFilter.toUriPart())
        } else if (categoryFilter.state != 0) {
            url.addPathSegment(categoryFilter.toUriPart())
            url.addPathSegment(genreFilter.toUriPart().lowercase())
        } else {
            throw Exception("من فضلك اختر قسم او نوع")
        }
        url.addPathSegment("page")
        url.addPathSegment("$page")
        return GET(url.build().toString(), headers)
    }

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        anime.title = document.select("meta[itemprop=name]").attr("content")
        anime.genre = document.select("span:contains(تصنيف) > a, span:contains(مستوى) > a")
            .joinToString(", ") { it.text() }
        val cover = document.select("div.posterImg img.poster").attr("src")
        anime.thumbnail_url = cover.ifEmpty {
            document.select("div.col-xl-2 > div.seasonDiv:nth-child(1) > img").attr("data-src")
        }
        anime.description = document.select("div.singleDesc").text()
        anime.status = parseStatus(document.select("span:contains(حالة)").text())
        return anime
    }

    private fun parseStatus(status: String): Int = when {
        status.contains("مستمر") -> SAnime.ONGOING
        status.contains("مكتمل") -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    // =============================== Latest ===============================
    override fun latestUpdatesNextPageSelector(): String = "ul.pagination li a.page-link:contains(›)"

    override fun latestUpdatesFromElement(element: Element): SAnime = popularAnimeFromElement(element)

    override fun latestUpdatesRequest(page: Int): Request =
        GET("$baseUrl/most_recent/page/$page", headers)

    override fun latestUpdatesSelector(): String = "div#postList div.col-xl-2 a"

    // ============================== Filters ===============================
    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("هذا القسم يعمل لو كان البحث فارع"),
        SectionFilter(),
        AnimeFilter.Separator(),
        AnimeFilter.Header("الفلتره تعمل فقط لو كان اقسام الموقع على 'اختر'"),
        CategoryFilter(),
        GenreFilter(),
    )

    private class SectionFilter : PairFilter(
        "اقسام الموقع",
        arrayOf(
            Pair("اختر", "none"),
            Pair("جميع الافلام", "all-movies"),
            Pair("افلام اجنبي", "movies"),
            Pair("افلام مدبلجة", "dubbed-movies"),
            Pair("افلام هندي", "hindi"),
            Pair("افلام اسيوي", "asian-movies"),
            Pair("افلام انمي", "anime-movies"),
            Pair("الافلام الاعلي تصويتا", "movies_top_votes"),
            Pair("الافلام الاعلي مشاهدة", "movies_top_views"),
            Pair("الافلام الاعلي تقييما IMDB", "movies_top_imdb"),
            Pair("جميع المسلسلات", "series"),
            Pair("مسلسلات الأنمي", "anime"),
            Pair("المسلسلات الاعلي تقييما IMDB", "series_top_imdb"),
            Pair("المسلسلات القصيرة", "short_series"),
            Pair("المسلسلات الاسيوية", "asian-series"),
            Pair("المسلسلات الاعلي مشاهدة", "series_top_views"),
            Pair("المسلسلات الاسيوية الاعلي مشاهدة", "asian_top_views"),
            Pair("الانمي الاعلي مشاهدة", "anime_top_views"),
            Pair("البرامج التليفزيونية", "tvshows"),
            Pair("البرامج التليفزيونية الاعلي مشاهدة", "tvshows_top_views"),
        ),
    )

    private class CategoryFilter : PairFilter(
        "النوع",
        arrayOf(
            Pair("اختر", "none"),
            Pair("افلام", "movies-cats"),
            Pair("مسلسلات", "series_genres"),
            Pair("انمى", "anime-cats"),
        ),
    )

    private class GenreFilter : SingleFilter(
        "التصنيف",
        arrayOf(
            "Action",
            "Adventure",
            "Animation",
            "Western",
            "Sport",
            "Short",
            "Documentary",
            "Fantasy",
            "Sci-fi",
            "Romance",
            "Comedy",
            "Family",
            "Drama",
            "Thriller",
            "Crime",
            "Horror",
            "Biography",
        ).sortedArray(),
    )

    open class SingleFilter(displayName: String, private val vals: Array<String>) :
        AnimeFilter.Select<String>(displayName, vals) {
        fun toUriPart() = vals[state]
    }

    open class PairFilter(displayName: String, private val vals: Array<Pair<String, String>>) :
        AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferred quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080", "720", "480", "360")
            setDefaultValue("1080")
            summary = "%s"
        }
        screen.addPreference(videoQualityPref)

        val baseUrlPref = EditTextPreference(screen.context).apply {
            key = "base_url"
            title = "رابط الموقع"
            summary = "أعد تشغيل التطبيق بعد التغيير"
            setDefaultValue(DEFAULT_BASE_URL)
        }
        screen.addPreference(baseUrlPref)
    }

    companion object {
        private const val DEFAULT_BASE_URL = "https://web12286x.faselhdx.buzz"
    }
}
