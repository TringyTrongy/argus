package dev.sago.app.net

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URLEncoder
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A free, keyless source for one kind of fresh fact, tried before general web search: weather from
 * Open-Meteo, officeholders from Wikidata, headlines from Google News, money from Frankfurter and
 * Coinbase. Each answers in one or two requests and returns nothing when the question isn't its kind
 * or it finds nothing, so search goes on to the next. Personal, non-commercial use (their terms).
 */
interface FactSource {
    val name: String
    fun handles(question: String): Boolean
    suspend fun lookup(question: String): List<SearchResult>
}

private fun words(vararg w: String) = Regex("""\b(${w.joinToString("|")})\b""", RegexOption.IGNORE_CASE)
private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
private val TRAILING = Regex("""\s*\b(today|tonight|tomorrow|to day|to night|to morrow|now|right now|this week|this weekend|currently|please)\b.*$""", RegexOption.IGNORE_CASE)
private fun JsonObject.num(name: String): Double? = get(name)?.takeIf { !it.isJsonNull }?.asDouble
private fun JsonObject.text(name: String): String? = get(name)?.takeIf { !it.isJsonNull }?.asString
private fun Double.round0() = Math.round(this).toString()

/** Weather now and for the next two days, for the city in the question or the home city. */
class WeatherSource(private val homeCity: () -> String) : FactSource {
    override val name = "Open-Meteo"

    override fun handles(question: String) = ASKS.containsMatchIn(question)

    override suspend fun lookup(question: String): List<SearchResult> {
        val place = place(question) ?: homeCity().trim().ifEmpty { null } ?: return emptyList()
        // "Chennai to morrow" (Parakeet's spelling) is no place: drop words from the end until one is.
        val hit = candidates(place).firstNotNullOfOrNull { name ->
            JsonParser.parseString(Http.getText("https://geocoding-api.open-meteo.com/v1/search?count=1&language=en&format=json&name=${enc(name)}", HEADERS))
                .asJsonObject.getAsJsonArray("results")?.firstOrNull()?.asJsonObject
        } ?: return emptyList()
        val lat = hit.num("latitude") ?: return emptyList()
        val lon = hit.num("longitude") ?: return emptyList()
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,relative_humidity_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto&forecast_days=3"
        val forecast = JsonParser.parseString(Http.getText(url, HEADERS, readMs = 5000)).asJsonObject
        val where = listOfNotNull(hit.text("name"), hit.text("admin1"), hit.text("country")).distinct().joinToString(", ")
        return listOfNotNull(describe(where, forecast))
    }

    companion object {
        private val ASKS = words("weather", "forecast", "temperature", "rain(ing|y)?", "humid(ity)?", "umbrella", "hot outside", "cold outside", "sunny", "storm", "monsoon")
        private val PLACE = Regex("""\b(?:in|at|for)\s+([A-Za-z][A-Za-z .'-]{1,40})""", RegexOption.IGNORE_CASE)
        private val HEADERS = mapOf("User-Agent" to DuckDuckGoSearch.USER_AGENT, "Accept" to "application/json")

        /** [place], then shorter by a word from the end, at most three tries. */
        fun candidates(place: String): List<String> {
            val words = place.split(' ').filter { it.isNotBlank() }
            return (words.size downTo maxOf(1, words.size - 2)).map { words.take(it).joinToString(" ") }
        }

        fun place(question: String): String? =
            PLACE.findAll(question).map { it.groupValues[1].replace(TRAILING, "").trim(' ', '?', '.', '!', ',') }
                .lastOrNull { it.isNotEmpty() && it.lowercase() !in NOT_PLACES }

        private val NOT_PLACES = setOf("the morning", "the evening", "the afternoon", "the week", "the weekend", "general")

        /** One spoken-ready summary: now, then today and tomorrow. */
        fun describe(where: String, f: JsonObject): SearchResult? {
            val now = f.getAsJsonObject("current") ?: return null
            val daily = f.getAsJsonObject("daily")
            val sb = StringBuilder()
            now.num("temperature_2m")?.let { t ->
                sb.append("Now ${t.round0()}°C")
                now.num("apparent_temperature")?.takeIf { kotlin.math.abs(it - t) >= 2 }?.let { sb.append(", feels like ${it.round0()}°C") }
                sb.append(", ").append(sky(now.num("weather_code")?.toInt()))
                now.num("relative_humidity_2m")?.let { sb.append(", humidity ${it.round0()}%") }
                now.num("wind_speed_10m")?.let { sb.append(", wind ${it.round0()} km/h") }
                sb.append(".")
            }
            if (daily != null) {
                val days = daily.getAsJsonArray("time")?.map { it.asString }.orEmpty()
                for (i in 0 until minOf(2, days.size)) {
                    val label = if (i == 0) "Today" else "Tomorrow"
                    val hi = daily.getAsJsonArray("temperature_2m_max")?.get(i)?.takeIf { !it.isJsonNull }?.asDouble
                    val lo = daily.getAsJsonArray("temperature_2m_min")?.get(i)?.takeIf { !it.isJsonNull }?.asDouble
                    val rain = daily.getAsJsonArray("precipitation_probability_max")?.get(i)?.takeIf { !it.isJsonNull }?.asInt
                    val code = daily.getAsJsonArray("weather_code")?.get(i)?.takeIf { !it.isJsonNull }?.asInt
                    sb.append(" $label: ${sky(code)}")
                    if (hi != null && lo != null) sb.append(", ${lo.round0()} to ${hi.round0()}°C")
                    rain?.let { sb.append(", $it% chance of rain") }
                    sb.append(".")
                }
            }
            return SearchResult("Weather in $where", "open-meteo.com", now.text("time")?.take(10), sb.toString().trim())
        }

        /** WMO weather codes in words. */
        fun sky(code: Int?): String = when (code) {
            0 -> "clear"
            1 -> "mostly clear"
            2 -> "partly cloudy"
            3 -> "overcast"
            45, 48 -> "foggy"
            51, 53, 55, 56, 57 -> "drizzle"
            61, 63, 66 -> "rain"
            65, 67 -> "heavy rain"
            71, 73, 75, 77 -> "snow"
            80, 81 -> "showers"
            82 -> "violent showers"
            85, 86 -> "snow showers"
            95, 96, 99 -> "thunderstorms"
            else -> "unknown sky"
        }
    }
}

/**
 * Who holds an office now, from Wikidata: the place's item, then its current holder (no end date)
 * of head of government, head of state or chief executive. "Who's the Chief Minister of Tamil
 * Nadu?" got "C. Joseph Vijay" (sworn in May 2026) where the model, trained to January 2025, refused.
 */
class OfficeholderSource : FactSource {
    override val name = "Wikidata"

    override fun handles(question: String) = parse(question) != null

    override suspend fun lookup(question: String): List<SearchResult> {
        val (office, property, place) = parse(question) ?: return emptyList()
        val search = JsonParser.parseString(
            Http.getText("https://www.wikidata.org/w/api.php?action=wbsearchentities&language=en&limit=1&format=json&search=${enc(place)}", HEADERS),
        ).asJsonObject
        val item = search.getAsJsonArray("search")?.firstOrNull()?.asJsonObject ?: return emptyList()
        val id = item.text("id") ?: return emptyList()
        val label = item.text("label") ?: place
        val sparql = """
            SELECT ?hLabel ?start WHERE {
              wd:$id p:$property ?st . ?st ps:$property ?h .
              OPTIONAL { ?st pq:P580 ?start }
              FILTER NOT EXISTS { ?st pq:P582 ?end }
              SERVICE wikibase:label { bd:serviceParam wikibase:language "en,mul" }
            } ORDER BY DESC(?start) LIMIT 1
        """.trimIndent()
        val json = JsonParser.parseString(Http.getText("https://query.wikidata.org/sparql?format=json&query=${enc(sparql)}", HEADERS, readMs = 4000)).asJsonObject
        return listOfNotNull(holder(json, "${office.replaceFirstChar(Char::titlecase)} of $label"))
    }

    companion object {
        private val HEADERS = mapOf("User-Agent" to DuckDuckGoSearch.USER_AGENT, "Accept" to "application/sparql-results+json, application/json")

        /** Office words to the Wikidata property for the current holder. */
        private val OFFICES = listOf(
            "chief minister" to "P6", "prime minister" to "P6", "premier" to "P6", "head of government" to "P6",
            "mayor" to "P6", "governor" to "P6", "chancellor" to "P6",
            "president" to "P35", "head of state" to "P35", "king" to "P35", "queen" to "P35", "monarch" to "P35", "emperor" to "P35",
            "ceo" to "P169", "chief executive" to "P169", "chief executive officer" to "P169",
        )
        private val ASK = Regex(
            """\b(?:who(?:'s| is| are)?|name)\b.*?\b(?:the\s+)?(?:current\s+|present\s+|new\s+)?(${OFFICES.joinToString("|") { it.first }})\s+(?:of|for|at)\s+(?:the\s+)?([A-Za-z][A-Za-z .'&-]{1,50})""",
            RegexOption.IGNORE_CASE,
        )

        /** (office, property, place) for questions like "who's the chief minister of Tamil Nadu?". */
        fun parse(question: String): Triple<String, String, String>? {
            val m = ASK.find(question) ?: return null
            val office = m.groupValues[1].lowercase()
            val property = OFFICES.first { it.first == office }.second
            val place = m.groupValues[2].replace(TRAILING, "").trim(' ', '?', '.', '!', ',')
            return if (place.isEmpty()) null else Triple(office, property, place)
        }

        fun holder(json: JsonObject, title: String): SearchResult? {
            val row = json.getAsJsonObject("results")?.getAsJsonArray("bindings")?.firstOrNull()?.asJsonObject ?: return null
            val name = row.getAsJsonObject("hLabel")?.text("value") ?: return null
            // An item with no label comes back as its id ("Q528496"): no use to say aloud.
            if (Regex("""^Q\d+$""").matches(name)) return null
            val since = row.getAsJsonObject("start")?.text("value")?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val snippet = "$name is the current $title" + (since?.let { " (since ${it.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.US))})" } ?: "") + "."
            return SearchResult(title, "wikidata.org", null, snippet)
        }
    }
}

/** The latest headlines on a topic, or the top stories, from Google News's RSS feed. */
class NewsSource(private val locale: () -> Locale = Locale::getDefault) : FactSource {
    override val name = "Google News"

    override fun handles(question: String) = ASKS.containsMatchIn(question)

    override suspend fun lookup(question: String): List<SearchResult> {
        val l = locale()
        val country = l.country.ifEmpty { "US" }
        val edition = "hl=en-$country&gl=$country&ceid=$country:en"
        val topic = topic(question)
        val url = if (topic == null) "https://news.google.com/rss?$edition" else "https://news.google.com/rss/search?q=${enc("$topic when:7d")}&$edition"
        return parse(Http.getText(url, mapOf("User-Agent" to DuckDuckGoSearch.USER_AGENT, "Accept" to "application/rss+xml")))
    }

    companion object {
        private val ASKS = words("news", "headlines?", "what's happening", "what is happening", "latest on", "latest about", "updates? on")
        private val FILLER = Regex(
            """^\s*(what('s| is| are)?|tell me|give me|any|the|latest|top|today's|todays|current|recent|news|headlines?|updates?|on|about|in|for|happening|with|regarding|me)\b\s*""",
            RegexOption.IGNORE_CASE,
        )
        private val ITEM = Regex("""<item>(.*?)</item>""", RegexOption.DOT_MATCHES_ALL)
        private val TITLE = Regex("""<title>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)
        private val DATE = Regex("""<pubDate>(.*?)</pubDate>""")
        private val SOURCE = Regex("""<source[^>]*>(.*?)</source>""")

        /** What the news is about ("Tamil Nadu" in "what's the latest news about Tamil Nadu"), or null for the top stories. */
        fun topic(question: String): String? {
            var q = question.replace(TRAILING, "").trim(' ', '?', '.', '!', ',')
            while (true) {
                val next = q.replaceFirst(FILLER, "").trim(' ', '?', '.', '!', ',')
                if (next == q) break
                q = next
            }
            return q.ifBlank { null }
        }

        fun parse(rss: String): List<SearchResult> = ITEM.findAll(rss).mapNotNull { m ->
            val item = m.groupValues[1]
            val source = SOURCE.find(item)?.groupValues?.get(1)?.let(::unescape)
            val title = TITLE.find(item)?.groupValues?.get(1)?.let(::unescape)?.let { t -> source?.let { t.removeSuffix(" - $it") } ?: t } ?: return@mapNotNull null
            val date = DATE.find(item)?.groupValues?.get(1)?.let { runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toLocalDate().toString() }.getOrNull() }
            SearchResult(title, source ?: "news.google.com", date, title)
        }.take(6).toList()

        private fun unescape(s: String) = s.replace("<![CDATA[", "").replace("]]>", "")
            .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">").trim()
    }
}

private val HOME_CURRENCY: () -> String = { runCatching { java.util.Currency.getInstance(Locale.getDefault()).currencyCode }.getOrDefault("USD") }
private val MONEY_HEADERS = mapOf("User-Agent" to DuckDuckGoSearch.USER_AGENT, "Accept" to "application/json")

/** Crypto spot prices from Coinbase, in the phone's currency. */
class CryptoSource(private val home: () -> String = HOME_CURRENCY) : FactSource {
    override val name = "Coinbase"

    override fun handles(question: String) = MoneySource.crypto(question) != null

    override suspend fun lookup(question: String): List<SearchResult> {
        val coin = MoneySource.crypto(question) ?: return emptyList()
        val cur = home()
        val json = JsonParser.parseString(Http.getText("https://api.coinbase.com/v2/prices/$coin-$cur/spot", MONEY_HEADERS)).asJsonObject
        val amount = json.getAsJsonObject("data")?.text("amount")?.toDoubleOrNull() ?: return emptyList()
        return listOf(SearchResult("$coin price", "coinbase.com", LocalDate.now().toString(), "One $coin is ${MoneySource.spoken(amount, cur)} (Coinbase spot price)."))
    }
}

/**
 * Exchange rates from Frankfurter (the European Central Bank's daily reference rates). Amounts are
 * written as they should be said, whole units and currency names: given "9,528.00 INR", E2B said
 * "nine thousand six hundred rupees" on the phone.
 */
class MoneySource(private val home: () -> String = HOME_CURRENCY) : FactSource {
    override val name = "the European Central Bank"

    override fun handles(question: String) = crypto(question) == null && fx(question, home()) != null

    override suspend fun lookup(question: String): List<SearchResult> {
        val (amount, from, to) = fx(question, home()) ?: return emptyList()
        val json = JsonParser.parseString(Http.getText("https://api.frankfurter.dev/v1/latest?base=$from&symbols=$to", MONEY_HEADERS)).asJsonObject
        val rate = json.getAsJsonObject("rates")?.num(to) ?: return emptyList()
        return listOf(SearchResult("$from to $to", "European Central Bank", json.text("date"),
            "${spoken(amount, from)} is ${spoken(amount * rate, to)} (reference rate of ${json.text("date")})."))
    }

    companion object {
        /** "100 US dollars", "9,528 Indian rupees", "0.89 euros": whole units from 100 up, as a voice reads them. */
        fun spoken(v: Double, code: String): String {
            val number = if (v >= 100) "%,.0f".format(Locale.US, v) else "%,.2f".format(Locale.US, v).removeSuffix(".00")
            val unit = runCatching { java.util.Currency.getInstance(code).getDisplayName(Locale.ENGLISH) }.getOrDefault(code)
            val plural = if (v == 1.0 || unit.endsWith("s") || unit.endsWith("Yen") || unit.endsWith("Yuan")) unit else "${unit}s"
            return "$number ${plural.replace("US Dollar", "US dollar").replace("Rupee", "rupee").replace("Euro", "euro").replace("Pound", "pound").replace("Dollar", "dollar")}"
        }

        private val COINS = mapOf("bitcoin" to "BTC", "btc" to "BTC", "ethereum" to "ETH", "ether" to "ETH", "eth" to "ETH", "solana" to "SOL", "dogecoin" to "DOGE")
        private val CURRENCIES = linkedMapOf(
            "us dollars?" to "USD", "dollars?" to "USD", "usd" to "USD", "euros?" to "EUR", "eur" to "EUR", "pounds?(?: sterling)?" to "GBP", "gbp" to "GBP",
            "rupees?" to "INR", "inr" to "INR", "yen" to "JPY", "jpy" to "JPY", "yuan" to "CNY", "dirhams?" to "AED", "aed" to "AED",
            "singapore dollars?" to "SGD", "sgd" to "SGD", "australian dollars?" to "AUD", "aud" to "AUD", "canadian dollars?" to "CAD", "cad" to "CAD",
            "swiss francs?" to "CHF", "chf" to "CHF",
        )
        private val CUR = CURRENCIES.keys.sortedByDescending { it.length }.joinToString("|")
        private val PAIR = Regex("""(?:(\d+(?:\.\d+)?)\s*)?\b($CUR)\b\s*(?:to|in|into|=|vs\.?|against)\s*\b($CUR)\b""", RegexOption.IGNORE_CASE)
        private val RATE = Regex("""\b($CUR)\b\s*(?:rate|exchange rate|price|value)\b|\b(?:rate|value|price) of (?:the |a |one )?\b($CUR)\b""", RegexOption.IGNORE_CASE)

        fun crypto(question: String): String? =
            if (words("price", "rate", "worth", "value", "cost", "how much").containsMatchIn(question))
                COINS.entries.firstOrNull { (w, _) -> words(w).containsMatchIn(question) }?.value
            else null

        private fun code(word: String) = CURRENCIES.entries.first { (k, _) -> Regex("^($k)$", RegexOption.IGNORE_CASE).matches(word.trim()) }.value

        /** (amount, from, to) for "100 dollars to rupees", "USD to INR", "dollar rate" (to the home currency). */
        fun fx(asked: String, home: String): Triple<Double, String, String>? {
            val question = plain(asked)
            PAIR.find(question)?.let { m ->
                val from = code(m.groupValues[2])
                val to = code(m.groupValues[3])
                // Parakeet writes amounts as words ("What's hundred dollars in rupees").
                val amount = m.groupValues[1].toDoubleOrNull() ?: spokenAmount(question.substring(0, m.range.first + m.groupValues[0].indexOf(m.groupValues[2]))) ?: 1.0
                if (from != to) return Triple(amount, from, to)
            }
            RATE.find(question)?.let { m ->
                val from = code(m.groupValues[1].ifEmpty { m.groupValues[2] })
                val to = if (from == home) "USD" else home
                if (from != to) return Triple(1.0, from, to)
            }
            return null
        }


        private val SYMBOLS = listOf(
            Regex("""\$\s*(\d+(?:\.\d+)?)""") to "dollars", Regex("""₹\s*(\d+(?:\.\d+)?)""") to "rupees",
            Regex("""\b[Rr][Ss]\.?\s*(\d+(?:\.\d+)?)""") to "rupees", Regex("""€\s*(\d+(?:\.\d+)?)""") to "euros",
            Regex("""£\s*(\d+(?:\.\d+)?)""") to "pounds", Regex("""¥\s*(\d+(?:\.\d+)?)""") to "yen",
        )

        /**
         * Amounts as words: "What's$100 in rupees" (how Parakeet wrote it on the phone) becomes
         * "What's 100 dollars in rupees"; "1,00,000" becomes "100000".
         */
        fun plain(question: String): String {
            var q = question.replace(Regex("""(?<=\d),(?=\d)"""), "")
            for ((symbol, word) in SYMBOLS) q = q.replace(symbol) { " ${it.groupValues[1]} $word " }
            return q.replace(Regex("""\s+"""), " ").trim()
        }

        private val UNITS = mapOf(
            "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8,
            "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15, "sixteen" to 16,
            "seventeen" to 17, "eighteen" to 18, "nineteen" to 19, "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50,
            "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90,
        )
        private val SCALES = mapOf("hundred" to 100L, "thousand" to 1_000L, "lakh" to 100_000L, "lakhs" to 100_000L, "million" to 1_000_000L, "crore" to 10_000_000L, "crores" to 10_000_000L, "billion" to 1_000_000_000L)

        /** The number spelt out at the end of [text]: "five hundred" is 500, "hundred" 100, "two thousand" 2,000. */
        fun spokenAmount(text: String): Double? {
            val tokens = text.lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
            var start = tokens.size
            while (start > 0 && (tokens[start - 1] in UNITS || tokens[start - 1] in SCALES || tokens[start - 1] == "and")) start--
            val run = tokens.subList(start, tokens.size).filter { it != "and" }.dropWhile { it == "a" || it == "an" }.let { r ->
                if (r.isEmpty() && start < tokens.size) listOf("one") else r
            }
            if (run.isEmpty()) return null
            var total = 0L
            var current = 0L
            for (t in run) {
                val unit = UNITS[t]
                val scale = SCALES[t]
                when {
                    unit != null -> current += unit
                    scale == 100L -> current = maxOf(current, 1) * 100
                    scale != null -> { total += maxOf(current, 1) * scale; current = 0 }
                }
            }
            return (total + current).toDouble().takeIf { it > 0 }
        }
    }
}
