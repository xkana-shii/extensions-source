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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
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

    private val preferences by getPreferencesLazy()

    override val supportsLatest = true

    override fun Headers.Builder.configureHeaders() = set(
        "User-Agent",
        "(Android ${Build.VERSION.RELEASE}; " +
            "${Build.MANUFACTURER} ${Build.MODEL}) " +
            "Tachiyomi/${AppInfo.getVersionName()} ${Build.ID} " +
            "Keiyoushi",
    )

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

    private suspend fun fetchHistory(): List<HistoryEntryDto> = runWebView(10.seconds) {
        userAgent = headers["User-Agent"].orEmpty()

        webMessageBridge("android", setOf(baseUrl)) {
            resolve(it)
        }

        onPageFinished {
            evaluateJs(
                "Promise.all([globalHistoryHandler.getAllPinnedSeries(), " +
                    "globalHistoryHandler.getAllUnpinnedSeries()])" +
                    ".then(e => android.postMessage(JSON.stringify(e.flat())))",
            )
        }

        loadUrl("$baseUrl/")
    }.parseAs()

    override suspend fun getLatestMangaList(page: Int): MangasPage = parseMangaList(fetchHistory(), SortType.UNPINNED)

    override suspend fun getPopularMangaList(page: Int): MangasPage = parseMangaList(fetchHistory(), SortType.PINNED)

    private fun seriesApiUrl(url: String): String {
        val relativeUrl = url.removePrefix(baseUrl)
        val components = relativeUrl.split("/")

        val source = components.getOrNull(2)
            ?.takeIf { it.isNotBlank() }

        val slug = components.getOrNull(3)
            ?.takeIf { it.isNotBlank() }

        if (
            components.getOrNull(1) != "read" ||
            source == null ||
            slug == null
        ) {
            throw IOException("Invalid Cubari series URL.")
        }

        return "$baseUrl/read/api/$source/series/$slug/"
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchDetails && !fetchChapters) {
            return SMangaUpdate(manga, chapters)
        }

        val series = client.get(
            seriesApiUrl(manga.url),
            Fetch.XHR,
        ).parseAs<SeriesDto>()

        return SMangaUpdate(
            if (fetchDetails) series.toSManga(manga.url) else manga,
            if (fetchChapters) parseChapterList(series, manga) else chapters,
        )
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val relativeUrl = chapter.url.removePrefix(baseUrl)

        if (relativeUrl.startsWith("/read/api/") &&
            relativeUrl.contains("/chapter/")
        ) {
            val pages = client.get(
                "$baseUrl$relativeUrl",
                Fetch.XHR,
            ).parseAs<JsonArray>()

            return parsePages(pages)
        }

        if (relativeUrl.contains("/chapter/") &&
            !relativeUrl.startsWith("/read/")
        ) {
            val endpoint = relativeUrl.toHttpUrlOrNull()
                ?: "$baseUrl$relativeUrl".toHttpUrlOrNull()
                ?: throw IOException("Invalid Cubari chapter endpoint.")

            val base = baseUrl.toHttpUrl()

            if (
                endpoint.host != base.host ||
                endpoint.scheme != base.scheme ||
                endpoint.port != base.port
            ) {
                throw IOException("Invalid Cubari chapter endpoint.")
            }

            val pages = client.get(
                endpoint.toString(),
                Fetch.XHR,
            ).parseAs<JsonArray>()

            return parsePages(pages)
        }

        val series = client.get(
            seriesApiUrl(chapter.url),
            Fetch.XHR,
        ).parseAs<SeriesDto>()

        return seriesJsonPageListParse(series, chapter)
    }

    private fun seriesJsonPageListParse(
        series: SeriesDto,
        chapter: SChapter,
    ): List<Page> {
        val relativeUrl = chapter.url.removePrefix(baseUrl)
        val components = relativeUrl.split("/")

        val chapterKey = components.getOrNull(4)
            ?.takeIf { it.isNotEmpty() }

        val groupId = components.getOrNull(5)
            ?.takeIf { it.isNotEmpty() }

        val chapterDto = if (chapterKey != null) {
            series.chapters[chapterKey]
                ?: findEquivalentChapter(series, chapterKey)
        } else {
            findLegacyChapter(series, chapter)
        } ?: throw IOException(
            "Cubari chapter not found: ${chapter.name}. " +
                "Refresh the chapter list and try again.",
        )

        val group = if (groupId != null) {
            chapterDto.groups[groupId]
        } else {
            findLegacyGroup(series, chapterDto, chapter)
        } ?: throw IOException(
            "Cubari chapter group not found: ${chapter.name}. " +
                "Refresh the chapter list and try again.",
        )

        val pages = group as? JsonArray
            ?: throw IOException(
                "Cubari chapter no longer contains an inline page list. " +
                    "Refresh the chapter list and try again.",
            )

        return parsePages(pages)
    }

    private fun findEquivalentChapter(
        series: SeriesDto,
        chapterKey: String,
    ): ChapterDto? {
        val number = chapterKey.toBigDecimalOrNull()
            ?: return null

        return series.chapters.entries.singleOrNull {
            it.key.toBigDecimalOrNull()?.compareTo(number) == 0
        }?.value
    }

    private fun findLegacyChapter(
        series: SeriesDto,
        chapter: SChapter,
    ): ChapterDto? {
        val number = chapter.chapterNumber

        if (!number.isFinite() || number < 0f) {
            return null
        }

        return series.chapters.entries.singleOrNull {
            it.key.toFloatOrNull() == number
        }?.value
    }

    private fun findLegacyGroup(
        series: SeriesDto,
        chapterDto: ChapterDto,
        chapter: SChapter,
    ): JsonElement? {
        val scanlator = chapter.scanlators.firstOrNull()
            .orEmpty()
            .ifEmpty { "default" }

        return chapterDto.groups.entries.singleOrNull {
            series.groups[it.key]
                .orEmpty()
                .ifEmpty { "default" } == scanlator
        }?.value
    }

    private fun parsePages(pages: JsonArray): List<Page> {
        if (pages.isEmpty()) {
            throw IOException(
                "Cubari chapter contains no pages. " +
                    "Refresh the chapter list or check the source JSON.",
            )
        }

        return pages.mapIndexed { index, element ->
            val imageUrl = readPageSource(element)
                ?: throw IOException(
                    "Cubari page ${index + 1} is missing a valid image URL.",
                )

            val resolvedUrl = when {
                imageUrl.startsWith("//") -> "https:$imageUrl"
                imageUrl.startsWith("/") -> "$baseUrl$imageUrl"
                else -> imageUrl
            }

            if (
                !resolvedUrl.startsWith(CUBARI_PROXY_PREFIX) &&
                resolvedUrl.toHttpUrlOrNull() == null
            ) {
                throw IOException(
                    "Cubari page ${index + 1} contains an invalid image URL.",
                )
            }

            Page(
                index,
                imageUrl = proxyUrlIfGithubHost(resolvedUrl),
            )
        }
    }

    private fun readPageSource(element: JsonElement): String? {
        val value = if (element is JsonObject) {
            element["src"]
        } else {
            element
        }

        return (value as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.takeIf { it.isNotBlank() }
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val (source, slug) = parseUrl(url) ?: return null

        return fetchSeries(source, slug)
    }

    private suspend fun fetchSeries(
        source: String,
        slug: String,
    ): SManga {
        val series = client.get(
            "$baseUrl/read/api/$source/series/$slug/",
            Fetch.XHR,
        ).parseAs<SeriesDto>()

        runCatching {
            tagHistory(source, slug)
        }

        return series.toSManga("/read/$source/$slug")
    }

    private suspend fun tagHistory(
        source: String,
        slug: String,
    ) = runWebView(10.seconds) {
        userAgent = headers["User-Agent"].orEmpty()

        webMessageBridge("android", setOf(baseUrl)) {
            resolve(Unit)
        }

        onPageFinished {
            evaluateJs(
                "window.addEventListener('history-ready', " +
                    "() => android.postMessage(''), { once: true }); tag();",
            )
        }

        loadUrl("$baseUrl/read/$source/$slug/")
    }

    override suspend fun getSearchMangaList(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage {
        val searchQuery = query.trim()

        if (searchQuery.startsWith("github:")) {
            val mangasPage = githubRepoMangaList(
                searchQuery.removePrefix("github:").trim(),
            )

            require(mangasPage.mangas.isNotEmpty()) {
                "No .json files found in the specified GitHub repository."
            }

            return mangasPage
        }

        if (searchQuery.startsWith("cubari:")) {
            val queryFragments = searchQuery
                .substringAfter("cubari:")
                .split("/", limit = 2)

            require(
                queryFragments.size == 2 &&
                    queryFragments.all { it.isNotBlank() },
            ) {
                SEARCH_FALLBACK_MSG
            }

            return MangasPage(
                listOf(
                    fetchSeries(
                        queryFragments[0],
                        queryFragments[1],
                    ),
                ),
                false,
            )
        }

        if (
            searchQuery.startsWith("https://") ||
            searchQuery.startsWith("http://")
        ) {
            val parsedUrl = searchQuery.toHttpUrlOrNull()
                ?: throw IllegalArgumentException(SEARCH_FALLBACK_MSG)

            val (source, slug) = parseUrl(parsedUrl)
                ?: throw IllegalArgumentException(SEARCH_FALLBACK_MSG)

            return MangasPage(
                listOf(fetchSeries(source, slug)),
                false,
            )
        }

        val filtered = fetchHistory().filter {
            it.matches(searchQuery)
        }

        val mangasPage = parseMangaList(filtered, SortType.ALL)

        require(mangasPage.mangas.isNotEmpty()) {
            SEARCH_FALLBACK_MSG
        }

        return mangasPage
    }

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
                    Base64.NO_PADDING or Base64.NO_WRAP,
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

    private fun parseUrl(url: HttpUrl): Pair<String, String>? {
        val host = url.host
        val pathSegments = url.pathSegments

        return when {
            host.endsWith("imgur.com") &&
                pathSegments.size >= 2 &&
                pathSegments[0] in listOf("a", "gallery") -> {
                "imgur" to pathSegments[1]
            }

            host.endsWith("reddit.com") &&
                pathSegments.size >= 2 &&
                pathSegments[0] == "gallery" -> {
                "reddit" to pathSegments[1]
            }

            host == "imgchest.com" &&
                pathSegments.size >= 2 &&
                pathSegments[0] == "p" -> {
                "imgchest" to pathSegments[1]
            }

            host.endsWith("catbox.moe") &&
                pathSegments.size >= 2 &&
                pathSegments[0] == "c" -> {
                "catbox" to pathSegments[1]
            }

            host.endsWith("cubari.moe") &&
                pathSegments.size >= 3 -> {
                pathSegments[1] to pathSegments[2]
            }

            host.endsWith(".githubusercontent.com") -> {
                val src = host.substringBefore(".")
                val path = url.encodedPath

                "gist" to Base64.encodeToString(
                    "$src$path".toByteArray(),
                    Base64.NO_PADDING or Base64.NO_WRAP,
                )
            }

            else -> null
        }
    }

    private val volumeNotSpecifiedTerms =
        setOf("Uncategorized", "null", "")

    private fun parseChapterList(
        series: SeriesDto,
        manga: SManga,
    ): List<SChapter> {
        val chapterList = series.chapters.entries.flatMap { chapterEntry ->
            val chapterNum = chapterEntry.key
            val chapterObj = chapterEntry.value

            val volume = chapterObj.volume.content.let {
                if (volumeNotSpecifiedTerms.contains(it)) {
                    null
                } else {
                    it
                }
            }

            val title = chapterObj.title.orEmpty()

            chapterObj.groups.entries.mapNotNull { groupEntry ->
                val groupNum = groupEntry.key
                val releaseDate = chapterObj.releaseDate?.get(groupNum)

                val chapterUrl = if (groupEntry.value is JsonArray) {
                    "${manga.url}/$chapterNum/$groupNum"
                } else {
                    readPageSource(groupEntry.value)
                        ?: return@mapNotNull null
                }

                SChapter.create().apply {
                    scanlators = listOfNotNull(
                        series.groups[groupNum]?.ifEmpty { null },
                    )

                    chapterNum.toDoubleOrNull()?.let { number = it }
                    this.volume = volume?.toIntOrNull()

                    dateUpload = releaseDate
                        ?.doubleOrNull
                        ?.takeIf { it.isFinite() }
                        ?.toLong()
                        ?.times(1000L)
                        ?: 0L

                    name = buildString {
                        if (!volume.isNullOrBlank()) {
                            append("Vol.$volume ")
                        }

                        append("Ch.$chapterNum")

                        if (title.isNotBlank()) {
                            append(" - $title")
                        }
                    }

                    url = chapterUrl
                }
            }
        }

        return chapterList.sortedByDescending {
            it.number?.takeUnless(Double::isNaN) ?: -1.0
        }
    }

    private fun parseMangaList(
        payload: List<HistoryEntryDto>,
        sortType: SortType,
    ): MangasPage {
        val mangaList = payload.mapNotNull { entry ->
            when (sortType) {
                SortType.PINNED -> {
                    if (entry.pinned) entry.toSManga() else null
                }

                SortType.UNPINNED -> {
                    if (!entry.pinned) entry.toSManga() else null
                }

                SortType.ALL -> entry.toSManga()
            }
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

        enum class SortType {
            PINNED,
            UNPINNED,
            ALL,
        }
    }
}
