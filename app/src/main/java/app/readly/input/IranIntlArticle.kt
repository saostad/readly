package app.readly.input

import java.net.URI
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/** Iran International streams the requested body separately from the shell.
 * The longest visible text in that shell can be an entirely different story.
 * Follow only literal React slot references reachable from this article.
 * No page code runs and no additional resources are requested.
 */
internal object IranIntlArticle {
    private val articlePath = Regex("""/(?:fa/)?([0-9]{12})/?""")
    private val slots = Regex(
        """(?:^|;)\s*\${'$'}R(?:C\("(B:[\da-f]+)","(S:[\da-f]+)"|S\("(S:[\da-f]+)","(P:[\da-f]+)")\)""",
    )
    private val prose = setOf("p", "h2", "h3", "h4", "h5", "h6", "li")
    private val skip = setOf(
        "article", "aside", "nav", "header", "footer", "figure", "video", "iframe", "script",
        "style", "noscript", "form", "button",
    )

    fun articleId(url: String, host: String): String? {
        if (host.lowercase() !in setOf("iranintl.com", "www.iranintl.com")) return null
        return articlePath.matchEntire(URI(url).path)?.groupValues?.get(1)
    }

    private fun incomplete(): Nothing = throw ArticleFetcher.FetchException(
        "Couldn't verify the full Iran International article. Open the link in the browser, " +
            "wait for it to load and choose Read page.",
    )

    fun extract(doc: Document, id: String): ArticleFetcher.Document {
        val body = doc.select("article[itemtype$=NewsArticle] [data-article-id=$id]").singleOrNull()
            ?: incomplete()
        val article = body.closest("article") ?: incomplete()
        val title = article.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() } ?: incomplete()
        val expected = doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?.substringBefore(" | ")?.trim()
        if (!expected.isNullOrBlank() && expected != title) incomplete()

        val links = mutableMapOf<String, String>()
        for (script in doc.select("script")) {
            for (match in slots.findAll(script.data())) {
                val (boundary, segment, fragment, placeholder) = match.destructured
                val key = boundary.ifEmpty { placeholder }
                val value = segment.ifEmpty { fragment }
                if (links.put(key, value)?.let { it != value } == true) incomplete()
            }
        }
        val segments = doc.select("div[hidden][id^=S:]").groupBy { it.id() }
        val used = mutableSetOf<String>()
        val pending = ArrayDeque<Element>()
        val result = Element("article")
        pending.add(body)
        while (pending.isNotEmpty()) {
            val node = pending.removeLast()
            val tag = node.normalName()
            if (tag in skip || node.attr("aria-hidden") == "true") continue
            if (tag == "template") {
                val ref = links[node.id()] ?: incomplete()
                if (!used.add(ref)) incomplete()
                val part = segments[ref]?.singleOrNull() ?: incomplete()
                pending.addAll(part.children().asReversed())
                continue
            }
            if (node.hasAttr("hidden")) continue
            if (tag in prose && node.selectFirst("article, template") == null) {
                val text = node.text()
                if (text.isNotBlank()) result.appendElement(tag).text(text)
            } else {
                pending.addAll(node.children().asReversed())
            }
        }
        if (result.select("p").isEmpty()) incomplete()
        return ArticleFetcher.Document(title, result.html(), app.readly.text.SourceFormat.HTML, null)
    }
}
