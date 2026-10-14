package dev.sago.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.sago.app.settings.SearchProvider
import dev.sago.app.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.temporal.ChronoUnit

/** One search result; [url] when there is a page the model may ask to read in full. */
data class SearchResult(val title: String, val site: String, val date: String?, val snippet: String, val url: String? = null)

/** A web search provider. Implementations do one HTTP request and never retry. */
interface SearchBackend {
    val name: String
    suspend fun search(query: String, recency: Recency?): List<SearchResult>
}

/** Exa search with highlights (research/sago-stack.md §7: the default primary). */
class ExaSearch(private val key: String) : SearchBackend {
    override val name = "Exa"

    override suspend fun search(query: String, recency: Recency?): List<SearchResult> {
        val body = JsonObject().apply {
            addProperty("query", query)
            addProperty("type", "instant")
            addProperty("numResults", 5)
            add("contents", JsonObject().apply { add("highlights", JsonObject().apply { addProperty("maxCharacters", 400) }) })
            recency?.let { addProperty("startPublishedDate", Instant.now().minus(it.days.toLong(), ChronoUnit.DAYS).toString()) }
        }
        val json = Http.post("https://api.exa.ai/search", body.toString(), mapOf("x-api-key" to key))
        return json.getAsJsonArray("results")?.mapNotNull { e ->
            val r = e.asJsonObject
            val url = r.str("url") ?: return@mapNotNull null
            val snippet = r.getAsJsonArray("highlights")?.joinToString(" ") { it.asString }?.ifBlank { null } ?: r.str("text")?.take(400)
            SearchResult(r.str("title").orEmpty(), host(url), r.str("publishedDate")?.take(10), snippet.orEmpty(), url)
        }.orEmpty()
    }
}

/** Brave Search web results (research: the fallback; independent index, freshness filter). */
class BraveSearch(private val key: String) : SearchBackend {
    override val name = "Brave"

    override suspend fun search(query: String, recency: Recency?): List<SearchResult> {
        val freshness = when (recency) {
            Recency.DAY -> "pd"
            Recency.WEEK -> "pw"
            Recency.MONTH -> "pm"
            Recency.YEAR -> "py"
            null -> null
        }
        val url = buildString {
            append("https://api.search.brave.com/res/v1/web/search?count=5&q=").append(URLEncoder.encode(query, "UTF-8"))
            freshness?.let { append("&freshness=").append(it) }
        }
        val json = Http.get(url, mapOf("X-Subscription-Token" to key, "Accept" to "application/json"))
        return json.getAsJsonObject("web")?.getAsJsonArray("results")?.mapNotNull { e ->
            val r = e.asJsonObject
            val link = r.str("url") ?: return@mapNotNull null
            val extra = r.getAsJsonArray("extra_snippets")?.take(2)?.joinToString(" ") { it.asString }.orEmpty()
            SearchResult(r.str("title").orEmpty(), host(link), r.str("page_age")?.take(10) ?: r.str("age"), stripTags("${r.str("description").orEmpty()} $extra").trim(), link)
        }.orEmpty()
    }
}

/**
 * DuckDuckGo's plain-HTML results page (the one it serves to browsers without JavaScript): no key,
 * one GET, about 0.8-1.1 s from the PC. Sago names itself in the User-Agent rather than posing as a
 * browser. A quick second query got DuckDuckGo's "anomaly" page (HTTP 202), so it is asked at most
 * once per question and its results are cached like the others.
 */
class DuckDuckGoSearch : SearchBackend {
    override val name = "DuckDuckGo"

    override suspend fun search(query: String, recency: Recency?): List<SearchResult> {
        val df = when (recency) {
            Recency.DAY -> "d"
            Recency.WEEK -> "w"
            Recency.MONTH -> "m"
            Recency.YEAR -> "y"
            null -> null
        }
        val url = buildString {
            append("https://html.duckduckgo.com/html/?q=").append(URLEncoder.encode(query, "UTF-8"))
            df?.let { append("&df=").append(it) }
        }
        val page = Http.getText(url, mapOf("User-Agent" to USER_AGENT, "Accept" to "text/html"))
        return parse(page)
    }

    companion object {
        const val USER_AGENT = "Sago/0.1 (Android; on-device voice assistant)"
        private val RESULT = Regex("""class="result results_links""")
        private val TITLE = Regex("""class="result__a"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        private val LINK = Regex("""class="result__a"[^>]*href="([^"]+)"|href="([^"]+)"[^>]*class="result__a"""")
        private val SNIPPET = Regex("""class="result__snippet"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        private val TARGET = Regex("""[?&]uddg=([^&]+)""")

        /** The results on a DuckDuckGo HTML page; ads (y.js links) are skipped. */
        fun parse(page: String): List<SearchResult> = page.split(RESULT).drop(1).mapNotNull { block ->
            val title = TITLE.find(block)?.groupValues?.get(1)?.let(::text) ?: return@mapNotNull null
            val href = LINK.find(block)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() } ?: return@mapNotNull null
            val target = TARGET.find(href)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") } ?: href
            if ("duckduckgo.com/y.js" in target) return@mapNotNull null
            SearchResult(title, host(target), null, SNIPPET.find(block)?.groupValues?.get(1)?.let(::text).orEmpty(), target)
        }.take(8)

        private fun text(html: String) = android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim()
    }
}

/**
 * The search Sago runs: the chosen provider first, the other as fallback, a short in-memory cache,
 * and every request counted by [NetworkTracker] so the online lamp is lit while it runs.
 */
class SearchService(private val context: Context, private val settings: Settings, private val network: NetworkTracker) {

    sealed interface Outcome {
        data class Found(val results: List<SearchResult>, val provider: String) : Outcome
        data class Unavailable(val reason: String) : Outcome
    }

    private val cache = LinkedHashMap<String, Pair<Long, Outcome.Found>>()

    val configured: Boolean get() = backends().isNotEmpty()

    /** Free sources for common fresh facts, tried before any search engine. */
    private val facts: List<FactSource> = listOf(
        OfficeholderSource(),
        WeatherSource { settings.homeCity },
        MoneySource(),
        CryptoSource(),
        NewsSource(),
    )

    private val reader = PageReader(context, network)

    /** The main text of a result's page, read in a hidden browser; null offline or when nothing readable came back. */
    suspend fun read(url: String): Page? = if (online()) reader.read(url) else null

    /** A free source knows this kind of question (money, weather, officeholders, news): worth looking up. */
    fun hasFactSource(question: String): Boolean = facts.any { it.handles(question) }

    /**
     * Fresh facts for [question]: a free source that knows the kind of question first, then the
     * search engines with [query]. The model's own web_search calls pass only a query, which then
     * serves as the question too.
     */
    suspend fun search(query: String, recency: Recency?, question: String = query): Outcome {
        val key = "$question|$query|$recency"
        synchronized(cache) {
            cache[key]?.let { (at, found) -> if (System.currentTimeMillis() - at < CACHE_MS) return found }
        }
        val backends = backends()
        if (backends.isEmpty()) return Outcome.Unavailable("no search provider is set up")
        if (!online()) return Outcome.Unavailable("the phone is offline")
        var last = "search failed"
        val tries = facts.filter { it.handles(question) }.map { s -> s.name to suspend { s.lookup(question) } } +
            backends.map { b -> b.name to suspend { b.search(query, recency) } }
        for ((name, run) in tries) {
            val t0 = System.nanoTime()
            try {
                val results = network.track { run() }
                Log.i(TAG, "Search: %s gave %d results in %.0f ms".format(name, results.size, (System.nanoTime() - t0) / 1e6))
                // A free source with nothing to say hands over to the next; a search engine's answer stands.
                if (results.isEmpty() && facts.any { it.name == name }) continue
                val found = Outcome.Found(results, name)
                synchronized(cache) {
                    cache[key] = System.currentTimeMillis() to found
                    if (cache.size > 32) cache.remove(cache.keys.first())
                }
                return found
            } catch (t: Throwable) {
                last = "$name: ${t.message ?: t::class.simpleName}"
                Log.w(TAG, "Search: $last after %.0f ms".format((System.nanoTime() - t0) / 1e6))
            }
        }
        return Outcome.Unavailable(last)
    }

    private fun backends(): List<SearchBackend> {
        val exa = settings.exaKey.takeIf { it.isNotBlank() }?.let { ExaSearch(it) }
        val brave = settings.braveKey.takeIf { it.isNotBlank() }?.let { BraveSearch(it) }
        // DuckDuckGo needs no key, so it is always there last: search works before any key is set.
        val free = DuckDuckGoSearch()
        return when (settings.searchProvider.value) {
            SearchProvider.OFF -> emptyList()
            SearchProvider.FREE -> listOf(free)
            SearchProvider.EXA -> listOfNotNull(exa, brave, free)
            SearchProvider.BRAVE -> listOfNotNull(brave, exa, free)
        }
    }

    private fun online(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    companion object {
        private const val CACHE_MS = 10 * 60 * 1000L
        private const val TAG = "Sago"

        /** Results as the model sees them: "[n] site · date · title: snippet", at most about 1,500 tokens. */
        fun format(results: List<SearchResult>): String = results.take(5).mapIndexed { i, r ->
            "[${i + 1}] ${r.site}${r.date?.let { " · $it" } ?: ""} · ${r.title}: ${r.snippet.take(700)}"
        }.joinToString("\n").take(6000)
    }
}

/** Minimal HTTPS client with tight timeouts; only [SearchService] and its sources use it. */
internal object Http {
    private const val CONNECT_MS = 1500
    private const val READ_MS = 2500

    suspend fun get(url: String, headers: Map<String, String>): JsonObject = JsonParser.parseString(call(url, "GET", null, headers)).asJsonObject
    suspend fun getText(url: String, headers: Map<String, String>, readMs: Int = READ_MS): String = call(url, "GET", null, headers, readMs)
    suspend fun post(url: String, body: String, headers: Map<String, String>): JsonObject =
        JsonParser.parseString(call(url, "POST", body, headers + ("Content-Type" to "application/json"))).asJsonObject

    private suspend fun call(url: String, method: String, body: String?, headers: Map<String, String>, readMs: Int = READ_MS): String = withContext(Dispatchers.IO) {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = CONNECT_MS
            c.readTimeout = readMs
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            // DuckDuckGo answers 202 with a "too many requests" page instead of results.
            if (code !in 200..201) error("HTTP $code")
            c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}

private fun JsonObject.str(name: String): String? = get(name)?.takeIf { !it.isJsonNull }?.asString
private fun host(url: String) = runCatching { URI(url).host.removePrefix("www.") }.getOrDefault(url)
private fun stripTags(s: String) = s.replace(Regex("<[^>]+>"), "")
