package eu.kanade.tachiyomi.extension.all.cubari

import android.os.Build
import android.text.InputType
import android.util.Base64
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.AppInfo
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import kotlinx.serialization.json.JsonArray
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Cubari :
    KeiSource(),
    ConfigurableSource {

    // KNS
    private val preferences by getPreferencesLazy()

    override fun Headers.Builder.configureHeaders() = set(
        "User-Agent",
        "(Android ${Build.VERSION.RELEASE}; " +
            "${Build.MANUFACTURER} ${Build.MODEL}) " +
            "Tachiyomi/${AppInfo.getVersionName()} ${Build.ID} " +
            "Keiyoushi",
    )

    // KNS
    override fun OkHttpClient.Builder.configureClient() = addInterceptor { chain ->
        val request = chain.request()
        val token = preferences.getString(PREF_GITHUB_TOKEN, "").orEmpty()

        val builder = request.newBuilder()
            .removeHeader("Accept-Encoding")

        if (
            token.isNotBlank() &&
            request.url.isHttps &&
            isGithubHost(request.url.host)
        ) {
            builder.header("Authorization", "token $token")
        }

        val privateImage = isPrivateGatewayImage(request.url)

        if (privateImage) {
            val key = preferences
                .getString(PREF_GATEWAY_KEY, "")
                .orEmpty()
                .trim()

            if (key.isNotEmpty()) {
                builder.header("Authorization", "Bearer $key")
            }
        }

        val response = chain.proceed(builder.build())

        if (privateImage) {
            when (response.code) {
                401, 403 -> {
                    response.close()
                    throw IOException(
                        "Private image gateway rejected the access key. " +
                            "Check the Cubari extension settings.",
                    )
                }

                503 -> {
                    response.close()
                    throw IOException(
                        "Private image gateway is busy preparing pages. " +
                            "Retry in a few seconds.",
                    )
                }
            }
        }

        response
    }

    private fun privateGateway(): HttpUrl? = preferences
        .getString(PREF_GATEWAY_URL, "")
        .orEmpty()
        .trim()
        .takeIf { it.isNotEmpty() }
        ?.toHttpUrlOrNull()
        ?.takeIf { it.isHttps }

    private fun isPrivateGatewayImage(url: HttpUrl): Boolean {
        val gateway = privateGateway() ?: return false

        return url.isHttps &&
            url.host.equals(gateway.host, ignoreCase = true) &&
            url.port == gateway.port &&
            (
                url.encodedPath.startsWith("/img/") ||
                    DOCUMENT_PAGE_PATH.matches(url.encodedPath)
                )
    }

    private fun isGithubHost(host: String): Boolean {
        val normalizedHost = host.lowercase()

        return normalizedHost == "github.com" ||
            normalizedHost.endsWith(".github.com") ||
            normalizedHost.endsWith(".githubusercontent.com")
    }

    private fun proxyUrlIfGithubHost(url: String): String {
        if (url.isBlank()) return url

        val host = url.toHttpUrlOrNull()?.host ?: return url

        if (!isGithubHost(host)) return url

        val encodedUrl = Base64.encodeToString(
            url.toByteArray(),
            Base64.URL_SAFE or Base64.NO_WRAP,
        )

        return "$CUBARI_PROXY_PREFIX$encodedUrl"
    }

    // History and pins only exist in the site's remoteStorage cache, reachable through its own JS
    private suspend fun fetchHistory(): List<HistoryEntryDto> = runWebView<String>(WEBVIEW_TIMEOUT) {
        userAgent = headers["User-Agent"]!!
        webMessageBridge("android", setOf(baseUrl)) { resolve(it) }
        onPageFinished {
            evaluateJs(
                "Promise.all([globalHistoryHandler.getAllPinnedSeries(), globalHistoryHandler.getAllUnpinnedSeries()])" +
                    ".then(e => android.postMessage(JSON.stringify(e.flat())))",
            )
        }
        loadUrl("$baseUrl/")
    }.parseAs()

    override suspend fun getPopularMangaList(page: Int): MangasPage = MangasPage(fetchHistory().filter { it.pinned }.map { it.toSManga() }, false)

    override suspend fun getLatestMangaList(page: Int): MangasPage = MangasPage(fetchHistory().filterNot { it.pinned }.map { it.toSManga() }, false)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        // KNS
        if (query.startsWith("github:")) {
            val repoMangas = githubRepoMangaList(query.removePrefix("github:").trim())
            require(repoMangas.mangas.isNotEmpty()) { "No .json files found in the specified GitHub repository." }
            return repoMangas
        }

        // legacy cubari:source/slug format
        if (query.startsWith("cubari:")) {
            val (source, slug) = query.substringAfter("cubari:").split("/", limit = 2)
            return MangasPage(listOf(fetchManga(source, slug)), false)
        }

        val mangas = fetchHistory().filter { it.matches(query.trim()) }.map { it.toSManga() }
        require(mangas.isNotEmpty()) { "Please enter a valid Cubari URL" }

        return MangasPage(mangas, false)
    }

    private suspend fun fetchSeries(url: String): SeriesDto {
        val (source, slug) = parseSeriesPath(url)!!
        return fetchSeries(source, slug)
    }

    private suspend fun fetchSeries(source: String, slug: String): SeriesDto = client.get("$baseUrl/read/api/$source/series/$slug/", Fetch.XHR).parseAs()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val series = fetchSeries(manga.url)

        return SMangaUpdate(series.toSManga(manga.url), series.toSChapters(manga.url))
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val images = if (chapter.url.contains("/chapter/")) {
            client.get(getChapterUrl(chapter), Fetch.XHR).parseAs<JsonArray>()
        } else {
            findInlinePages(fetchSeries(chapter.url), chapter)
        }

        // KNS
        if (images.isEmpty()) {
            throw IOException("Cubari chapter contains no pages. Refresh the chapter list or check the source JSON.")
        }

        return images.mapIndexed { index, image -> Page(index, imageUrl = resolveImageUrl(image.pageSrc())) }
    }

    // KNS: tolerate chapter keys and URLs saved by earlier versions
    private fun findInlinePages(series: SeriesDto, chapter: SChapter): JsonArray {
        val components = chapter.url.split("/")
        val chapterKey = components.getOrNull(4)?.takeIf { it.isNotEmpty() }
        val groupKey = components.getOrNull(5)?.takeIf { it.isNotEmpty() }

        val number = chapterKey?.toBigDecimalOrNull()
        val chapterDto = (
            if (chapterKey != null) {
                series.chapters[chapterKey]
                    ?: series.chapters.entries.singleOrNull { number != null && it.key.toBigDecimalOrNull()?.compareTo(number) == 0 }?.value
            } else {
                series.chapters.entries.singleOrNull { it.key.toDoubleOrNull() == chapter.number }?.value
            }
            ) ?: throw IOException("Cubari chapter not found: ${chapter.name}. Refresh the chapter list and try again.")

        val group = if (groupKey != null) {
            chapterDto.groups[groupKey]
        } else {
            val scanlator = chapter.scanlators.firstOrNull().orEmpty().ifEmpty { "default" }
            chapterDto.groups.entries.singleOrNull { series.groups[it.key].orEmpty().ifEmpty { "default" } == scanlator }?.value
        } ?: throw IOException("Cubari chapter group not found: ${chapter.name}. Refresh the chapter list and try again.")

        return group as? JsonArray
            ?: throw IOException("Cubari chapter no longer contains an inline page list. Refresh the chapter list and try again.")
    }

    private fun resolveImageUrl(url: String): String = proxyUrlIfGithubHost(
        when {
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$baseUrl$url"
            else -> url
        },
    )

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val (source, slug) = parseUrl(url) ?: return null
        return fetchManga(source, slug)
    }

    private suspend fun fetchManga(source: String, slug: String): SManga {
        val series = fetchSeries(source, slug)
        // Only tag for recently read on search; a failed tag shouldn't fail the search
        runCatching { tagHistory(source, slug) }

        return series.toSManga("/read/$source/$slug").apply { initialized = true }
    }

    // The series page adds itself to the site's history. tag() is re-run so that
    // history-ready fires after our listener is attached.
    private suspend fun tagHistory(source: String, slug: String) = runWebView<Unit>(WEBVIEW_TIMEOUT) {
        userAgent = headers["User-Agent"]!!
        webMessageBridge("android", setOf(baseUrl)) { resolve(Unit) }
        onPageFinished {
            evaluateJs("window.addEventListener('history-ready', () => android.postMessage(''), { once: true }); tag();")
        }
        loadUrl("$baseUrl/read/$source/$slug/")
    }

    // KNS
    private fun languageCodeAlias(raw: String): String? = when (raw.lowercase()) {
        "en", "english" -> "en"
        "ja", "jp", "japanese" -> "ja"
        "ko", "kr", "korean" -> "ko"
        "zh", "chinese", "zh-cn", "zh-hans", "zh-hant" -> "zh"
        else -> null
    }

    private fun extractSupportedLang(description: String?): String? {
        if (description.isNullOrBlank()) return null

        val lowerDescription = description.lowercase()

        val linePattern = Regex(
            """^\s*lang(?:uage)?[\s:]+([a-z0-9\-_]+)\s*$""",
            RegexOption.MULTILINE,
        )

        linePattern.find(lowerDescription)
            ?.groupValues
            ?.getOrNull(1)
            ?.let(::languageCodeAlias)
            ?.let { return it }

        Regex("""lang:\s*([a-z0-9\-_]+)""")
            .find(lowerDescription)
            ?.groupValues
            ?.getOrNull(1)
            ?.let(::languageCodeAlias)
            ?.let { return it }

        return when {
            "english" in lowerDescription -> "en"
            "japanese" in lowerDescription -> "ja"
            "korean" in lowerDescription -> "ko"

            "chinese" in lowerDescription ||
                "zh-cn" in lowerDescription ||
                "zh-hans" in lowerDescription ||
                "zh-hant" in lowerDescription -> "zh"

            else -> null
        }
    }

    private fun githubHeaders(): Headers = Headers.Builder()
        .add("Accept", "application/vnd.github+json")
        .build()

    private suspend fun githubRepoMangaList(
        repo: String,
    ): MangasPage {
        val repositoryParts = repo.split("/")

        require(
            repositoryParts.size == 2 &&
                repositoryParts.all { it.isNotBlank() },
        ) {
            "Please enter a GitHub repository as github:owner/repository."
        }

        val repository = client.get(
            "https://api.github.com/repos/$repo",
            githubHeaders(),
            Fetch.XHR,
        ).parseAs<GithubRepositoryDto>()

        val branch = repository.defaultBranch

        val tree = client.get(
            "https://api.github.com/repos/$repo/git/trees/$branch?recursive=1",
            githubHeaders(),
            Fetch.XHR,
        ).parseAs<GithubTreeDto>()

        val jsonPaths = tree.tree
            .filter {
                it.type == "blob" && it.path.endsWith(".json")
            }
            .map { it.path }

        val enforceLanguage = preferences.getBoolean(
            PREF_ENFORCE_LANGUAGE,
            true,
        )

        val sourceLang = lang.lowercase()

        val shouldFilterByLang = enforceLanguage &&
            sourceLang != "all" &&
            sourceLang != "other"

        val expectedLang = if (shouldFilterByLang) {
            languageCodeAlias(sourceLang)
        } else {
            null
        }

        val mangaList = jsonPaths.mapNotNull { path ->
            val rawUrl =
                "https://raw.githubusercontent.com/$repo/$branch/$path"

            runCatching {
                val json = client.get(
                    rawUrl,
                    Fetch.XHR,
                ).parseAs<GithubMangaDto>()

                val descField = json.description

                if (
                    expectedLang != null &&
                    extractSupportedLang(descField) != expectedLang
                ) {
                    return@runCatching null
                }

                val displayTitle = json.title
                    .takeIf { it.isNotBlank() }
                    ?: path.substringAfterLast("/")
                        .removeSuffix(".json")

                val gistBase64 = Base64.encodeToString(
                    "raw/$repo/$branch/$path".toByteArray(),
                    Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
                )

                SManga.create().apply {
                    title = displayTitle
                    url = "/read/gist/$gistBase64"

                    description = buildString {
                        append("GitHub: ").append(repo)
                        append("\nPath: ").append(path)

                        if (descField.isNotBlank()) {
                            append("\n\n").append(descField)
                        }
                    }

                    thumbnailUrl = json.cover.orEmpty()
                }
            }.getOrNull()
        }

        return MangasPage(mangaList, false)
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_GITHUB_TOKEN
            title = "GitHub Personal Access Token"

            summary = "Use to increase GitHub API rate limit " +
                "for repository searches and authenticated fetches."

            setDefaultValue("")

            setOnBindEditTextListener { editText ->
                editText.inputType =
                    InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_GATEWAY_URL
            title = "Private image gateway URL"

            summary = "HTTPS origin of your Facaccimo image gateway, " +
                "e.g. https://facaccimo-backend-….run.app. " +
                "Leave empty to disable."

            setDefaultValue("")

            setOnPreferenceChangeListener { _, value ->
                val text = (value as? String).orEmpty().trim()

                text.isEmpty() ||
                    text.toHttpUrlOrNull()?.isHttps == true
            }
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_GATEWAY_KEY
            title = "Private image access key"

            summary = "Read-only key, sent only to the gateway above. " +
                "Stored on this device only."

            setDefaultValue("")

            setOnBindEditTextListener { editText ->
                editText.inputType =
                    InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_ENFORCE_LANGUAGE
            title = "Enforce Language"

            summary = "When enabled, only manga matching the selected " +
                "language will be shown for repository searches. " +
                "Disable to show all."

            setDefaultValue(true)
        }.let(screen::addPreference)
    }

    // Cubari's name for the source and the series' slug on it
    private fun parseUrl(url: HttpUrl): Pair<String, String>? = when {
        url.isOn(baseUrl.toHttpUrl().host) -> parseSeriesPath(url.encodedPath)
        url.isOn("githubusercontent.com") -> "gist" to gistSlug(url)
        else -> parseGalleryLink(url)
    }

    private fun HttpUrl.isOn(domain: String) = host == domain || host.endsWith(".$domain")

    private fun parseSeriesPath(path: String): Pair<String, String>? = SERIES_PATH.find(path)?.destructured?.let { (source, slug) -> source to slug }

    private fun parseGalleryLink(url: HttpUrl): Pair<String, String>? {
        val link = url.host + url.encodedPath
        return GALLERY_LINKS.firstNotNullOfOrNull { (source, pattern) ->
            pattern.find(link)?.destructured?.let { (id) -> source to id }
        }
    }

    private fun gistSlug(url: HttpUrl): String {
        val location = url.host.substringBefore(".")
        return Base64.encodeToString(
            "$location${url.encodedPath}".encodeToByteArray(),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
    }

    companion object {
        const val AUTHOR_FALLBACK = "Unknown"
        const val ARTIST_FALLBACK = "Unknown"
        const val DESCRIPTION_FALLBACK = "No description."
        const val SEARCH_FALLBACK_MSG = "Please enter a valid Cubari URL"

        private const val CUBARI_PROXY_PREFIX = "cubari://proxy/"

        private const val PREF_GITHUB_TOKEN =
            "cubari_github_token"

        private const val PREF_ENFORCE_LANGUAGE =
            "cubari_enforce_language"

        private const val PREF_GATEWAY_URL =
            "cubari_private_gateway_url"

        private const val PREF_GATEWAY_KEY =
            "cubari_private_gateway_key"

        private val DOCUMENT_PAGE_PATH =
            Regex("^/doc/[A-Za-z0-9_-]{16}/[0-9]{1,6}$")
    }
}

private val WEBVIEW_TIMEOUT = 10.seconds

// /read/<source>/<slug>, on the site and at the start of stored urls
private val SERIES_PATH = Regex("""^/[^/]+/([^/]+)/([^/]+)""")

// By Cubari's name for the source; each host also needs a deeplink in build.gradle.kts
private val GALLERY_LINKS = mapOf(
    "imgur" to Regex("""^(?:.+\.)?imgur\.com/(?:a|gallery)/([^/]+)"""),
    "reddit" to Regex("""^(?:.+\.)?reddit\.com/gallery/([^/]+)"""),
    "imgchest" to Regex("""^(?:.+\.)?imgchest\.com/p/([^/]+)"""),
    "catbox" to Regex("""^(?:.+\.)?catbox\.moe/c/([^/]+)"""),
)
