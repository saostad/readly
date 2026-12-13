package app.readly.playback

import java.util.Locale

/**
 * Turns verbose fetch/engine errors into short, single-line messages that fit
 * Android Auto and compact player headers without mid-sentence truncation.
 * Pure JVM so it is unit-testable.
 */
object CarErrorFormatter {

    /** Conservative budget for Android Auto error text and Now Playing titles. */
    const val MAX_CAR_CHARS = 64

    private val HTTP_5XX_RE = Regex("""\bhttp\s+5\d\d\b""")
    private val EXCEPTION_PREFIX_RE = Regex("""^(?:[a-z_]\w*\.)+[A-Z]\w*(?:Exception|Error):\s*""")
    private val WHITESPACE_RE = Regex("""\s+""")

    /**
     * Concise cause phrase (lowercase when classified, e.g. `"human verification"`,
     * `"subscription required"`), suitable inside notices and combined errors.
     */
    fun shortReason(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "couldn't open article"
        classify(text)?.let { return it }
        return cleanFallback(text).ifBlank { "couldn't open article" }
    }

    /**
     * Short error headline for Android Auto (both Now Playing title in a car queue
     * and the `STATE_ERROR` message when no queue is active).
     */
    fun carMessage(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "Couldn't read article"
        classify(text)?.let { reason ->
            return if (reason.startsWith("couldn't", ignoreCase = true) ||
                reason.startsWith("can't", ignoreCase = true)
            ) {
                capitalizeFirst(reason)
            } else {
                "Couldn't read: $reason"
            }
        }
        val cleaned = cleanFallback(text)
        return if (cleaned.isBlank()) "Couldn't read article" else capitalizeFirst(cleaned)
    }

    /**
     * Compact notice shown when the car's article engine failed and the quick
     * reader succeeded instead.
     */
    fun fallbackNotice(engineFailure: String): String =
        "Read with quick reader (${shortReason(engineFailure)})."

    /**
     * Concise non-redundant error when both the article engine and the quick
     * reader fail on the same URL. Full causes are logged separately.
     */
    fun combinedFailure(engineFailure: String, quickFailure: String): String {
        val engineShort = shortReason(engineFailure)
        val quickShort = shortReason(quickFailure)
        return if (engineShort.equals(quickShort, ignoreCase = true)) {
            "This page couldn't be opened ($engineShort)."
        } else {
            "This page couldn't be opened ($engineShort; quick reader: $quickShort)."
        }
    }

    private fun classify(text: String): String? {
        val lower = text.lowercase(Locale.US)
        return when {
            "human-verification" in lower ||
                "human verification" in lower ||
                "captcha" in lower ||
                "verify you are human" in lower ||
                "verify you are a human" in lower ||
                "just a moment" in lower -> "human verification"

            "subscription prompt" in lower ||
                "subscription required" in lower ||
                "subscribe to continue" in lower ||
                "reached your limit" in lower ||
                "paywall" in lower -> "subscription required"

            "asks for a login" in lower ||
                "sign-in required" in lower ||
                "sign in using a browser" in lower -> "sign-in required"

            "access was denied" in lower ||
                "access denied" in lower ||
                "http 403" in lower ||
                "http 401" in lower -> "access denied"

            "http 404" in lower -> "page not found"
            "http 429" in lower -> "too many requests"
            HTTP_5XX_RE.containsMatchIn(lower) -> "website error"

            "looks like the homepage" in lower -> "homepage, not an article"
            "download, not an article" in lower || "isn't an article" in lower -> "not an article"
            "no readable article" in lower ||
                "no readable text" in lower ||
                "oembed response has no post text" in lower -> "no readable article text"

            "too large" in lower -> "page too large"
            "too many redirects" in lower -> "too many redirects"
            "pdfs aren't supported" in lower ||
                "can't read this kind of page" in lower -> "unsupported page"

            "no voice for it is installed" in lower ||
                ("download a " in lower && "voice" in lower) -> "voice not installed"

            "article engine couldn't start" in lower -> "couldn't start article engine"

            "didn't finish loading in time" in lower ||
                "timed out" in lower ||
                "sockettimeoutexception" in lower ||
                "timeout" in lower -> "page timed out"

            "unknownhostexception" in lower ||
                "connectexception" in lower ||
                "no route to host" in lower ||
                "network is unreachable" in lower ||
                "failed to connect" in lower ||
                "unable to resolve host" in lower ||
                "sslhandshakeexception" in lower ||
                "certpath" in lower -> "network error"

            "blocked:" in lower || "can't open this page:" in lower -> "page blocked"
            "page failed to load" in lower || "couldn't load " in lower -> "couldn't load page"
            "the reader is shutting down" in lower -> "reader is shutting down"
            else -> null
        }
    }

    private fun cleanFallback(raw: String): String {
        var s = raw.replace(WHITESPACE_RE, " ").trim()
        s = s.removePrefix("Couldn't read aloud:").trim()
        s = s.replace(EXCEPTION_PREFIX_RE, "").trim()
        if (s.length <= MAX_CAR_CHARS) return s
        val cut = s.substring(0, MAX_CAR_CHARS - 1)
        val lastSpace = cut.lastIndexOf(' ')
        val prefix = if (lastSpace >= MAX_CAR_CHARS / 2) cut.substring(0, lastSpace) else cut
        return prefix.trimEnd('.', ',', ';', ':', ' ') + "…"
    }

    private fun capitalizeFirst(s: String): String =
        if (s.isEmpty()) s else s[0].uppercaseChar() + s.substring(1)
}
