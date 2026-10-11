package dev.argus.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.argus.app.settings.SearchProvider
import dev.argus.app.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.temporal.ChronoUnit

data class SearchResult(val title: String, val site: String, val date: String?, val snippet: String)

/** A web search provider. Implementations do one HTTP request and never retry. */
interface SearchBackend {
    val name: String
    suspend fun search(query: String, recency: Recency?): List<SearchResult>
}

/** Exa search with highlights (research/argus-stack.md §7: the default primary). */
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
            SearchResult(r.str("title").orEmpty(), host(url), r.str("publishedDate")?.take(10), snippet.orEmpty())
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
            SearchResult(r.str("title").orEmpty(), host(link), r.str("page_age")?.take(10) ?: r.str("age"), stripTags("${r.str("description").orEmpty()} $extra").trim())
        }.orEmpty()
    }
}

/**
 * The search Argus runs: the chosen provider first, the other as fallback, a short in-memory cache,
 * and every request counted by [NetworkTracker] so the online lamp is lit while it runs.
 */
class SearchService(private val context: Context, private val settings: Settings, private val network: NetworkTracker) {

    sealed interface Outcome {
        data class Found(val results: List<SearchResult>, val provider: String) : Outcome
        data class Unavailable(val reason: String) : Outcome
    }

    private val cache = LinkedHashMap<String, Pair<Long, Outcome.Found>>()

    val configured: Boolean get() = backends().isNotEmpty()

    suspend fun search(query: String, recency: Recency?): Outcome {
        val key = "$query|$recency"
        synchronized(cache) {
            cache[key]?.let { (at, found) -> if (System.currentTimeMillis() - at < CACHE_MS) return found }
        }
        val backends = backends()
        if (backends.isEmpty()) return Outcome.Unavailable("no search provider is set up")
        if (!online()) return Outcome.Unavailable("the phone is offline")
        var last = "search failed"
        for (b in backends) {
            try {
                val results = network.track { b.search(query, recency) }
                val found = Outcome.Found(results, b.name)
                synchronized(cache) {
                    cache[key] = System.currentTimeMillis() to found
                    if (cache.size > 32) cache.remove(cache.keys.first())
                }
                return found
            } catch (t: Throwable) {
                last = "${b.name}: ${t.message ?: t::class.simpleName}"
            }
        }
        return Outcome.Unavailable(last)
    }

    private fun backends(): List<SearchBackend> {
        val exa = settings.exaKey.takeIf { it.isNotBlank() }?.let { ExaSearch(it) }
        val brave = settings.braveKey.takeIf { it.isNotBlank() }?.let { BraveSearch(it) }
        return when (settings.searchProvider.value) {
            SearchProvider.OFF -> emptyList()
            SearchProvider.EXA -> listOfNotNull(exa, brave)
            SearchProvider.BRAVE -> listOfNotNull(brave, exa)
        }
    }

    private fun online(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    companion object {
        private const val CACHE_MS = 10 * 60 * 1000L

        /** Results as the model sees them: "[n] site · date · title: snippet", at most about 1,500 tokens. */
        fun format(results: List<SearchResult>): String = results.take(5).mapIndexed { i, r ->
            "[${i + 1}] ${r.site}${r.date?.let { " · $it" } ?: ""} · ${r.title}: ${r.snippet.take(700)}"
        }.joinToString("\n").take(6000)
    }
}

/** Minimal HTTPS JSON client with tight timeouts; only [SearchService] uses it. */
private object Http {
    private const val CONNECT_MS = 1500
    private const val READ_MS = 2500

    suspend fun get(url: String, headers: Map<String, String>): JsonObject = call(url, "GET", null, headers)
    suspend fun post(url: String, body: String, headers: Map<String, String>): JsonObject =
        call(url, "POST", body, headers + ("Content-Type" to "application/json"))

    private suspend fun call(url: String, method: String, body: String?, headers: Map<String, String>): JsonObject = withContext(Dispatchers.IO) {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = CONNECT_MS
            c.readTimeout = READ_MS
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            if (code !in 200..299) error("HTTP $code")
            JsonParser.parseString(c.inputStream.bufferedReader().use { it.readText() }).asJsonObject
        } finally {
            c.disconnect()
        }
    }
}

private fun JsonObject.str(name: String): String? = get(name)?.takeIf { !it.isJsonNull }?.asString
private fun host(url: String) = runCatching { URI(url).host.removePrefix("www.") }.getOrDefault(url)
private fun stripTags(s: String) = s.replace(Regex("<[^>]+>"), "")
