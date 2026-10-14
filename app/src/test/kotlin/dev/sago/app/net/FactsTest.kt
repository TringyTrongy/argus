package dev.sago.app.net

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parsing for the keyless sources, on responses captured from the real services on 2026-10-14. */
class FactsTest {

    @Test fun officeholderQuestions() {
        assertEquals(Triple("chief minister", "P6", "Tamil Nadu"), OfficeholderSource.parse("Who's the Chief Minister of Tamil Nadu?"))
        assertEquals(Triple("president", "P35", "France"), OfficeholderSource.parse("who is the current president of France right now"))
        assertEquals(Triple("ceo", "P169", "Google"), OfficeholderSource.parse("Who is the CEO of Google?"))
        assertNull(OfficeholderSource.parse("What does a chief minister do?"))
        assertNull(OfficeholderSource.parse("How old is the president?"))
    }

    @Test fun officeholderAnswer() {
        val sparql = """{"head":{"vars":["hLabel","start"]},"results":{"bindings":[{"hLabel":{"xml:lang":"mul","type":"literal","value":"C. Joseph Vijay"},
            "start":{"datatype":"http://www.w3.org/2001/XMLSchema#dateTime","type":"literal","value":"2026-05-10T00:00:00Z"}}]}}"""
        val r = OfficeholderSource.holder(JsonParser.parseString(sparql).asJsonObject, "Chief minister of Tamil Nadu")!!
        assertEquals("C. Joseph Vijay is the current Chief minister of Tamil Nadu (since 10 May 2026).", r.snippet)
        val unlabeled = """{"results":{"bindings":[{"hLabel":{"type":"literal","value":"Q528496"}}]}}"""
        assertNull(OfficeholderSource.holder(JsonParser.parseString(unlabeled).asJsonObject, "x"))
    }

    @Test fun weatherPlaces() {
        assertEquals("Chennai", WeatherSource.place("What's the weather in Chennai today?"))
        assertEquals("New York", WeatherSource.place("will it rain in New York tomorrow"))
        assertNull(WeatherSource.place("What's the weather like?"))
        assertEquals("Chennai", WeatherSource.place("what's the weather in Chennai to morrow?"))
        assertEquals(listOf("Chennai to morrow", "Chennai to", "Chennai"), WeatherSource.candidates("Chennai to morrow"))
        assertTrue(WeatherSource(homeCity = { "" }).handles("Do I need an umbrella?"))
        assertFalse(WeatherSource(homeCity = { "" }).handles("Who won the match?"))
    }

    @Test fun weatherSummary() {
        val json = """{"current":{"time":"2026-10-14T17:45","temperature_2m":26.9,"relative_humidity_2m":88,"apparent_temperature":32.4,"weather_code":2,"wind_speed_10m":6.5},
            "daily":{"time":["2026-10-14","2026-10-15","2026-10-16"],"weather_code":[95,61,3],"temperature_2m_max":[31.2,30.1,30.8],"temperature_2m_min":[25.4,25.0,24.9],"precipitation_probability_max":[78,64,20]}}"""
        val r = WeatherSource.describe("Chennai, Tamil Nadu, India", JsonParser.parseString(json).asJsonObject)!!
        assertEquals("Weather in Chennai, Tamil Nadu, India", r.title)
        assertEquals(
            "Now 27°C, feels like 32°C, partly cloudy, humidity 88%, wind 7 km/h. Today: thunderstorms, 25 to 31°C, 78% chance of rain. " +
                "Tomorrow: rain, 25 to 30°C, 64% chance of rain.",
            r.snippet,
        )
    }

    @Test fun newsTopics() {
        assertEquals("Tamil Nadu", NewsSource.topic("What's the latest news about Tamil Nadu?"))
        assertEquals("cricket", NewsSource.topic("any news on cricket today"))
        assertNull(NewsSource.topic("What's the news?"))
        assertNull(NewsSource.topic("Tell me the top headlines"))
    }

    @Test fun newsFeed() {
        val rss = """<rss><channel><title>Google News</title>
            <item><title>Inflation and price rise uncontrolled in Tamil Nadu, says M.K. Stalin - The Hindu</title><link>https://news.google.com/x</link>
            <pubDate>Tue, 13 Oct 2026 14:36:15 GMT</pubDate><source url="https://www.thehindu.com">The Hindu</source></item>
            <item><title>Stalin slams ruling party on price rise &amp; more - The New Indian Express</title>
            <pubDate>Wed, 14 Oct 2026 01:41:10 GMT</pubDate><source url="https://www.newindianexpress.com">The New Indian Express</source></item>
            </channel></rss>"""
        val items = NewsSource.parse(rss)
        assertEquals(2, items.size)
        assertEquals("Inflation and price rise uncontrolled in Tamil Nadu, says M.K. Stalin", items[0].title)
        assertEquals("The Hindu", items[0].site)
        assertEquals("2026-10-13", items[0].date)
        assertEquals("Stalin slams ruling party on price rise & more", items[1].title)
    }

    @Test fun money() {
        assertEquals(Triple(100.0, "USD", "INR"), MoneySource.fx("What's 100 dollars in rupees?", "INR"))
        assertEquals(Triple(1.0, "EUR", "INR"), MoneySource.fx("euro to inr", "INR"))
        // How Parakeet wrote it on the phone.
        assertEquals(Triple(100.0, "USD", "INR"), MoneySource.fx("What's hundred dollars in rupees", "INR"))
        assertEquals(Triple(2500.0, "EUR", "INR"), MoneySource.fx("convert two thousand five hundred euros to rupees", "INR"))
        assertEquals(Triple(1.0, "USD", "INR"), MoneySource.fx("what is a dollar in rupees", "INR"))
        assertEquals(Triple(100.0, "USD", "INR"), MoneySource.fx("What's$100 in rupees", "INR"))
        // The whole question as Parakeet wrote it on the phone, which answered "Zero US dollars".
        assertEquals(Triple(100.0, "USD", "INR"), MoneySource.fx("What's$100 in rupees and is that more expensive than last week?", "INR"))
        assertEquals(Triple(500.0, "INR", "USD"), MoneySource.fx("₹500 to dollars", "INR"))
        assertEquals(Triple(100000.0, "INR", "EUR"), MoneySource.fx("Rs. 1,00,000 in euros", "INR"))
        assertEquals(Triple(1.0, "USD", "INR"), MoneySource.fx("What's the dollar rate today?", "INR"))
        assertEquals(Triple(1.0, "INR", "USD"), MoneySource.fx("rupee exchange rate", "INR"))
        assertNull(MoneySource.fx("How much is a coffee?", "INR"))
        assertEquals("BTC", MoneySource.crypto("What's the bitcoin price?"))
        assertEquals("9,528 Indian rupees", MoneySource.spoken(9528.0, "INR"))
        assertEquals("100 US dollars", MoneySource.spoken(100.0, "USD"))
        assertEquals("1 euro", MoneySource.spoken(1.0, "EUR"))
        assertEquals("0.89 euros", MoneySource.spoken(0.894, "EUR"))
        assertNull(MoneySource.crypto("What is bitcoin?"))
    }
}
