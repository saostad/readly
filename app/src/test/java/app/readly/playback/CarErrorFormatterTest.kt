package app.readly.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarErrorFormatterTest {

    @Test
    fun carMessage_distillsNestedNytHumanVerificationError() {
        val raw = "Couldn't read aloud: The article engine couldn't open this page " +
            "(Couldn't read this New York Times article: the page shows a human-verification " +
            "challenge this reader cannot solve: \"nytimes.com\".), and the quick reader couldn't " +
            "either (Couldn't read this New York Times article: the page shows a human-verification " +
            "challenge this reader cannot solve: \"nytimes.com\".)."
        val msg = CarErrorFormatter.carMessage(raw)
        assertEquals("Couldn't read: human verification", msg)
        assertTrue(msg.length <= CarErrorFormatter.MAX_CAR_CHARS)
    }

    @Test
    fun carMessage_distillsNytSubscriptionPrompt() {
        val raw = "Couldn't read this New York Times article: the page shows a subscription prompt " +
            "instead of the full article: \"Subscribe to continue reading\"."
        assertEquals("Couldn't read: subscription required", CarErrorFormatter.carMessage(raw))
    }

    @Test
    fun carMessage_distillsSiteGuardAndTransportErrors() {
        assertEquals(
            "Couldn't read: sign-in required",
            CarErrorFormatter.carMessage("Couldn't read this article from wsj.com: the page asks for a login. Sign in using a browser, then try again."),
        )
        assertEquals(
            "Couldn't read: access denied",
            CarErrorFormatter.carMessage("Couldn't read this article from example.com: access was denied (Reference #18.abc)."),
        )
        assertEquals(
            "Couldn't read: page timed out",
            CarErrorFormatter.carMessage("Couldn't read this page: the page didn't finish loading in time."),
        )
        assertEquals(
            "Couldn't read: network error",
            CarErrorFormatter.carMessage("Couldn't open https://example.com/a: java.net.UnknownHostException: Unable to resolve host"),
        )
        assertEquals(
            "Couldn't read: page not found",
            CarErrorFormatter.carMessage("Couldn't open https://example.com/a: HTTP 404 Not Found"),
        )
        assertEquals(
            "Couldn't read: website error",
            CarErrorFormatter.carMessage("Couldn't open https://example.com/a: HTTP 503 Service Unavailable"),
        )
        assertEquals(
            "Couldn't load page",
            CarErrorFormatter.carMessage("Couldn't load nytimes.com (error -1)."),
        )
        assertEquals(
            "Couldn't start article engine",
            CarErrorFormatter.carMessage("The article engine couldn't start: timeout"),
        )
        assertEquals(
            "Couldn't read: no readable article text",
            CarErrorFormatter.carMessage("Read page failed: no readable article text was found on this page."),
        )
        assertEquals(
            "Couldn't read: voice not installed",
            CarErrorFormatter.carMessage("This text looks Spanish, but no voice for it is installed. Open Voices to download one."),
        )
    }

    @Test
    fun carMessage_preservesShortPlainCarMessagesAndTrimsLongFallbacks() {
        val shuffle = "Couldn't shuffle: open the list again so its articles load."
        assertEquals(shuffle, CarErrorFormatter.carMessage(shuffle))

        val stripped = CarErrorFormatter.carMessage(
            "Couldn't read aloud: java.lang.IllegalStateException: Audio output unavailable",
        )
        assertEquals("Audio output unavailable", stripped)

        val veryLong = "Couldn't read aloud: " + "word ".repeat(30)
        val trimmed = CarErrorFormatter.carMessage(veryLong)
        assertTrue("was ${trimmed.length}: $trimmed", trimmed.length <= CarErrorFormatter.MAX_CAR_CHARS)
        assertTrue(trimmed.endsWith("…"))

        assertEquals("Couldn't read article", CarErrorFormatter.carMessage(null))
        assertEquals("Couldn't read article", CarErrorFormatter.carMessage("   "))
    }

    @Test
    fun combinedFailure_deduplicatesMatchingCauses() {
        val nytChallenge = "Couldn't read this New York Times article: the page shows a human-verification challenge this reader cannot solve."
        assertEquals(
            "This page couldn't be opened (human verification).",
            CarErrorFormatter.combinedFailure(nytChallenge, nytChallenge),
        )
        assertEquals(
            "This page couldn't be opened (page timed out; quick reader: human verification).",
            CarErrorFormatter.combinedFailure(
                "Couldn't read this page: the page didn't finish loading in time.",
                nytChallenge,
            ),
        )
    }

    @Test
    fun fallbackNotice_isShortAndSpecific() {
        val notice = CarErrorFormatter.fallbackNotice(
            "Couldn't read this New York Times article: the page shows a subscription prompt instead of the full article.",
        )
        assertEquals("Read with quick reader (subscription required).", notice)
        assertTrue(notice.length <= CarErrorFormatter.MAX_CAR_CHARS)
    }
}
