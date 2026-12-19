package krazy.books.reader.engine.reflowable

import android.util.Base64
import com.vladsch.flexmark.html.HtmlRenderer
import com.vladsch.flexmark.parser.Parser
import com.vladsch.flexmark.util.data.MutableDataSet
import krazy.books.reader.engine.common.BoundedStreams
import krazy.books.reader.engine.common.SevenZipArchives
import krazy.books.reader.model.BookFormat
import krazy.books.reader.model.BookMetadata
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser as JsoupXmlParser
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.Locale

data class ConvertedBook(
    val metadata: BookMetadata,
    val chapters: List<Pair<String, String>>,
    val resources: Map<String, ByteArray> = emptyMap(),
    val coverKey: String? = null
)

sealed class MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock()
    data class BlockQuote(val text: String) : MarkdownBlock()
    data class Bullet(val text: String) : MarkdownBlock()
    data class Paragraph(val text: String) : MarkdownBlock()
    data class Code(val code: String) : MarkdownBlock()
}

object MarkdownRenderer {
    private val options = MutableDataSet()
    private val parser: Parser by lazy { Parser.builder(options).build() }
    private val renderer: HtmlRenderer by lazy { HtmlRenderer.builder(options).build() }

    fun toHtml(markdown: String): String {
        return runCatching {
            val doc = parser.parse(markdown)
            renderer.render(doc)
        }.getOrElse {
            "<p>${HtmlSplitter.escapeHtml(markdown)}</p>"
        }
    }

    /**
     * Parses Markdown note/document into structured paragraph blocks using Flexmark AST
     * so Compose views render live H1/H2/H3, blockquote (>), and bullet (-) styles cleanly.
     */
    fun parseParagraphBlocks(markdown: String): List<MarkdownBlock> {
        if (markdown.isBlank()) return emptyList()
        val blocks = mutableListOf<MarkdownBlock>()
        val doc = parser.parse(markdown)
        var node = doc.firstChild
        while (node != null) {
            when (node) {
                is com.vladsch.flexmark.ast.Heading -> {
                    blocks.add(MarkdownBlock.Heading(node.level.coerceIn(1, 3), node.text.toString().trim()))
                }
                is com.vladsch.flexmark.ast.BlockQuote -> {
                    val quoteText = node.chars.toString()
                        .lineSequence()
                        .map { it.trim().removePrefix(">").trim() }
                        .filter { it.isNotEmpty() }
                        .joinToString("\n")
                    if (quoteText.isNotEmpty()) {
                        blocks.add(MarkdownBlock.BlockQuote(quoteText))
                    }
                }
                is com.vladsch.flexmark.ast.BulletList -> {
                    var item = node.firstChild
                    while (item != null) {
                        val bulletText = item.chars.toString().trim().removePrefix("-").removePrefix("*").trim()
                        if (bulletText.isNotEmpty()) {
                            blocks.add(MarkdownBlock.Bullet(bulletText))
                        }
                        item = item.next
                    }
                }
                is com.vladsch.flexmark.ast.FencedCodeBlock, is com.vladsch.flexmark.ast.IndentedCodeBlock -> {
                    blocks.add(MarkdownBlock.Code(node.contentChars.toString().trimEnd()))
                }
                else -> {
                    val txt = node.chars.toString().trim()
                    if (txt.isNotEmpty()) blocks.add(MarkdownBlock.Paragraph(txt))
                }
            }
            node = node.next
        }
        return blocks
    }
}

object FormatConverters {

    private fun Element.localTagName(): String =
        tagName().substringAfter(':').lowercase(Locale.ROOT)

    fun convertFb2(input: InputStream, fallbackTitle: String, byteThreshold: Int): ConvertedBook {
        val bytes = BoundedStreams.readUnboundedBytes(input)
        val doc = Jsoup.parse(ByteArrayInputStream(bytes), null, "", JsoupXmlParser.xmlParser())

        val titleInfo = doc.allElements.firstOrNull { it.localTagName() == "title-info" }
        val publishInfo = doc.allElements.firstOrNull { it.localTagName() == "publish-info" }

        val title = titleInfo?.allElements?.firstOrNull { it.localTagName() == "book-title" }
            ?.text()?.trim()?.ifBlank { null } ?: fallbackTitle
        val genre = titleInfo?.allElements?.firstOrNull { it.localTagName() == "genre" }
            ?.text()?.trim().orEmpty()
        val year = (
            titleInfo?.allElements?.firstOrNull { it.localTagName() == "date" }?.text()?.trim()
                ?: publishInfo?.allElements?.firstOrNull { it.localTagName() == "year" }?.text()?.trim()
            )?.let { Regex("\\d{4}").find(it)?.value ?: it.take(4) }.orEmpty()
        val publisher = publishInfo?.allElements?.firstOrNull { it.localTagName() == "publisher" }
            ?.text()?.trim().orEmpty()

        val authors = titleInfo?.allElements
            ?.filter { it.localTagName() == "author" }
            ?.mapNotNull { authorEl ->
                val first = authorEl.allElements.firstOrNull { it.localTagName() == "first-name" }?.text()?.trim().orEmpty()
                val middle = authorEl.allElements.firstOrNull { it.localTagName() == "middle-name" }?.text()?.trim().orEmpty()
                val last = authorEl.allElements.firstOrNull { it.localTagName() == "last-name" }?.text()?.trim().orEmpty()
                listOf(first, middle, last).filter { it.isNotBlank() }.joinToString(" ").ifBlank { null }
            }.orEmpty()
        val author = authors.joinToString(", ").ifBlank { "Unknown Author" }

        var coverId: String? = null
        titleInfo?.allElements?.firstOrNull { it.localTagName() == "coverpage" }?.let { cp ->
            val img = cp.allElements.firstOrNull { it.localTagName() == "image" }
            coverId = img?.attributes()?.asList()
                ?.firstOrNull { it.key.endsWith("href", ignoreCase = true) }
                ?.value?.trimStart('#')
        }

        val binaries = LinkedHashMap<String, ByteArray>()
        doc.allElements.filter { it.localTagName() == "binary" }.forEach { bin ->
            val id = bin.attr("id").trim()
            if (id.isNotBlank()) {
                runCatching {
                    binaries[id] = Base64.decode(bin.text(), Base64.DEFAULT)
                }
            }
        }

        val chapters = mutableListOf<Pair<String, String>>()
        val bodyEl = doc.allElements.firstOrNull { it.localTagName() == "body" }
        fun appendFb2Inline(node: org.jsoup.nodes.Node, out: StringBuilder) {
            when (node) {
                is TextNode -> out.append(HtmlSplitter.escapeHtml(node.wholeText))
                is Element -> {
                    when (val t = node.localTagName()) {
                        "p" -> {
                            out.append("<p>")
                            node.childNodes().forEach { appendFb2Inline(it, out) }
                            out.append("</p>")
                        }
                        "emphasis" -> {
                            out.append("<em>")
                            node.childNodes().forEach { appendFb2Inline(it, out) }
                            out.append("</em>")
                        }
                        "strong" -> {
                            out.append("<strong>")
                            node.childNodes().forEach { appendFb2Inline(it, out) }
                            out.append("</strong>")
                        }
                        "empty-line" -> out.append("<br/>")
                        "image" -> {
                            val href = node.attributes().asList()
                                .firstOrNull { it.key.endsWith("href", ignoreCase = true) }
                                ?.value?.trimStart('#')
                            if (!href.isNullOrBlank()) out.append("<img src=\"$href\" />")
                        }
                        "title", "section" -> Unit
                        else -> node.childNodes().forEach { appendFb2Inline(it, out) }
                    }
                }
            }
        }

        fun collectSections(parent: Element) {
            val childSections = parent.children().filter { it.localTagName() == "section" }
            if (childSections.isEmpty()) {
                val secTitle = parent.children().firstOrNull { it.localTagName() == "title" }
                    ?.text()?.trim()?.takeIf { it.isNotBlank() } ?: "Chapter ${chapters.size + 1}"
                val buf = StringBuilder()
                parent.children().filter { it.localTagName() != "title" }.forEach { appendFb2Inline(it, buf) }
                val secHtml = buf.toString()
                if (secHtml.isNotBlank()) {
                    val wrapped = HtmlSplitter.wrapHtml(secTitle, "", "<h1>${HtmlSplitter.escapeHtml(secTitle)}</h1>$secHtml")
                    chapters.addAll(HtmlSplitter.splitHtmlToChapters(wrapped, secTitle, byteThreshold))
                }
            } else {
                val leadTitle = parent.children().firstOrNull { it.localTagName() == "title" }
                    ?.text()?.trim()?.takeIf { it.isNotBlank() }
                val leadBuf = StringBuilder()
                parent.children().filter { it.localTagName() != "title" && it.localTagName() != "section" }
                    .forEach { appendFb2Inline(it, leadBuf) }
                if (leadBuf.isNotBlank()) {
                    val t = leadTitle ?: "Chapter ${chapters.size + 1}"
                    val wrapped = HtmlSplitter.wrapHtml(t, "", "<h1>${HtmlSplitter.escapeHtml(t)}</h1>$leadBuf")
                    chapters.addAll(HtmlSplitter.splitHtmlToChapters(wrapped, t, byteThreshold))
                }
                childSections.forEach { collectSections(it) }
            }
        }

        if (bodyEl != null) {
            collectSections(bodyEl)
        }

        val meta = BookMetadata(
            title = title,
            author = author,
            genre = genre,
            publisher = publisher,
            year = year,
            format = BookFormat.FB2,
            totalChapters = chapters.size.coerceAtLeast(1)
        )
        return ConvertedBook(
            metadata = meta,
            chapters = chapters.ifEmpty { listOf(title to HtmlSplitter.wrapHtml(title, "", "<p>Empty FB2 document.</p>")) },
            resources = binaries,
            coverKey = coverId
        )
    }

    fun convertDocx(
        input: InputStream,
        fallbackTitle: String,
        byteThreshold: Int,
        cacheDir: File
    ): ConvertedBook {
        val resources = LinkedHashMap<String, ByteArray>()
        var docXml: ByteArray? = null
        SevenZipArchives.openInputStream(input, cacheDir, "docx_").use { zf ->
            for (entry in zf.entries) {
                if (entry.isDirectory) continue
                val name = entry.path
                if (name == "word/document.xml") {
                    docXml = zf.read(entry, Int.MAX_VALUE)
                } else if (name.startsWith("word/media/")) {
                    resources[name] = zf.read(entry, Int.MAX_VALUE)
                }
            }
        }
        val bodyHtml = StringBuilder()
        docXml?.let { xmlBytes ->
            val doc = Jsoup.parse(ByteArrayInputStream(xmlBytes), "UTF-8", "", JsoupXmlParser.xmlParser())
            doc.allElements.filter { it.localTagName() == "p" }.forEach { pEl ->
                val pStyle = pEl.allElements.firstOrNull { it.localTagName() == "pstyle" }
                    ?.attributes()?.asList()
                    ?.firstOrNull { it.key.endsWith("val", ignoreCase = true) }
                    ?.value.orEmpty()
                val isHeading = pStyle.contains("Heading", ignoreCase = true)
                val txt = pEl.text().trim()
                if (txt.isNotEmpty()) {
                    if (isHeading) bodyHtml.append("<h1>${HtmlSplitter.escapeHtml(txt)}</h1>")
                    else bodyHtml.append("<p>${HtmlSplitter.escapeHtml(txt)}</p>")
                }
            }
        }
        val wrapped = HtmlSplitter.wrapHtml(fallbackTitle, "", bodyHtml.toString())
        val chapters = HtmlSplitter.splitHtmlToChapters(wrapped, fallbackTitle, byteThreshold)
        val meta = BookMetadata(title = fallbackTitle, format = BookFormat.DOCX, totalChapters = chapters.size)
        return ConvertedBook(meta, chapters, resources, resources.keys.firstOrNull())
    }

    fun convertOdtOrFodt(
        input: InputStream,
        isFodt: Boolean,
        fallbackTitle: String,
        byteThreshold: Int,
        cacheDir: File
    ): ConvertedBook {
        val resources = LinkedHashMap<String, ByteArray>()
        var contentXml: ByteArray? = null
        if (isFodt) {
            contentXml = BoundedStreams.readUnboundedBytes(input)
        } else {
            SevenZipArchives.openInputStream(input, cacheDir, "odt_").use { zf ->
                for (entry in zf.entries) {
                    if (entry.isDirectory) continue
                    if (entry.path == "content.xml") {
                        contentXml = zf.read(entry, Int.MAX_VALUE)
                    } else if (entry.path.startsWith("Pictures/")) {
                        resources[entry.path] = zf.read(entry, Int.MAX_VALUE)
                    }
                }
            }
        }
        val bodyHtml = StringBuilder()
        contentXml?.let { xmlBytes ->
            val doc = Jsoup.parse(ByteArrayInputStream(xmlBytes), "UTF-8", "", JsoupXmlParser.xmlParser())
            doc.allElements.forEach { el ->
                when (el.localTagName()) {
                    "h" -> {
                        val txt = el.text().trim()
                        if (txt.isNotEmpty()) bodyHtml.append("<h1>${HtmlSplitter.escapeHtml(txt)}</h1>")
                    }
                    "p" -> {
                        val txt = el.text().trim()
                        if (txt.isNotEmpty()) bodyHtml.append("<p>${HtmlSplitter.escapeHtml(txt)}</p>")
                    }
                }
            }
        }
        val wrapped = HtmlSplitter.wrapHtml(fallbackTitle, "", bodyHtml.toString())
        val chapters = HtmlSplitter.splitHtmlToChapters(wrapped, fallbackTitle, byteThreshold)
        val fmt = if (isFodt) BookFormat.FODT else BookFormat.ODT
        return ConvertedBook(
            metadata = BookMetadata(title = fallbackTitle, format = fmt, totalChapters = chapters.size),
            chapters = chapters,
            resources = resources
        )
    }

    fun convertMhtml(input: InputStream, fallbackTitle: String, byteThreshold: Int): ConvertedBook {
        val raw = String(BoundedStreams.readUnboundedBytes(input), Charsets.UTF_8)
        val boundaryMatch = Regex("boundary=\"?([^\"\\r\\n;]+)\"?", RegexOption.IGNORE_CASE).find(raw)
        val resources = LinkedHashMap<String, ByteArray>()
        var mainHtml: String? = null

        if (boundaryMatch != null) {
            val boundary = "--" + boundaryMatch.groupValues[1]
            val parts = raw.split(boundary)
            for (part in parts) {
                val sepIdx = part.indexOf("\r\n\r\n").takeIf { it >= 0 } ?: part.indexOf("\n\n")
                if (sepIdx < 0) continue
                val headers = part.substring(0, sepIdx)
                val body = part.substring(sepIdx).trim()
                val contentType = Regex("Content-Type:\\s*([^;\\r\\n]+)", RegexOption.IGNORE_CASE)
                    .find(headers)?.groupValues?.get(1)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                val location = Regex("Content-Location:\\s*([^\\r\\n]+)", RegexOption.IGNORE_CASE)
                    .find(headers)?.groupValues?.get(1)?.trim().orEmpty()
                val encoding = Regex("Content-Transfer-Encoding:\\s*([^\\r\\n]+)", RegexOption.IGNORE_CASE)
                    .find(headers)?.groupValues?.get(1)?.trim()?.lowercase(Locale.ROOT).orEmpty()

                if (contentType.contains("html") && mainHtml == null) {
                    mainHtml = if (encoding == "quoted-printable") decodeQuotedPrintable(body) else body
                } else if (location.isNotEmpty() && encoding == "base64") {
                    runCatching {
                        val decoded = Base64.decode(body.replace("\\s".toRegex(), ""), Base64.DEFAULT)
                        resources[location.substringAfterLast('/')] = decoded
                    }
                }
            }
        }
        val html = mainHtml ?: raw
        val chapters = HtmlSplitter.splitHtmlToChapters(html, fallbackTitle, byteThreshold)
        val title = HtmlSplitter.extractXhtmlTitle(html) ?: fallbackTitle
        return ConvertedBook(
            metadata = BookMetadata(title = title, format = BookFormat.MHTML, totalChapters = chapters.size),
            chapters = chapters,
            resources = resources
        )
    }

    fun convertRtf(input: InputStream, fallbackTitle: String, byteThreshold: Int): ConvertedBook {
        val raw = String(BoundedStreams.readUnboundedBytes(input), Charsets.ISO_8859_1)
        val textOut = StringBuilder()
        var depth = 0
        var skipGroupDepth = Int.MAX_VALUE
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when (c) {
                '{' -> {
                    depth++
                    i++
                }
                '}' -> {
                    if (depth <= skipGroupDepth) skipGroupDepth = Int.MAX_VALUE
                    depth--
                    i++
                }
                '\\' -> {
                    i++
                    if (i >= raw.length) break
                    val next = raw[i]
                    if (next == '\\' || next == '{' || next == '}') {
                        if (depth < skipGroupDepth) textOut.append(next)
                        i++
                    } else if (next == '\'') {
                        if (i + 2 < raw.length) {
                            val hex = raw.substring(i + 1, i + 3).toIntOrNull(16)
                            if (hex != null && depth < skipGroupDepth) textOut.append(hex.toChar())
                            i += 3
                        } else i++
                    } else if (next == '*') {
                        if (skipGroupDepth == Int.MAX_VALUE) skipGroupDepth = depth
                        i++
                    } else {
                        val start = i
                        while (i < raw.length && raw[i].isLetter()) i++
                        val word = raw.substring(start, i)
                        while (i < raw.length && (raw[i].isDigit() || raw[i] == '-')) i++
                        if (i < raw.length && raw[i] == ' ') i++
                        if (word in setOf("fonttbl", "colortbl", "stylesheet", "info", "pict", "header", "footer")) {
                            if (skipGroupDepth == Int.MAX_VALUE) skipGroupDepth = depth
                        } else if (depth < skipGroupDepth && (word == "par" || word == "line")) {
                            textOut.append('\n')
                        }
                    }
                }
                '\r', '\n' -> i++
                else -> {
                    if (depth < skipGroupDepth) textOut.append(c)
                    i++
                }
            }
        }
        val paragraphs = textOut.toString()
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n") { "<p>${HtmlSplitter.escapeHtml(it)}</p>" }
        val wrapped = HtmlSplitter.wrapHtml(fallbackTitle, "", "<h1>${HtmlSplitter.escapeHtml(fallbackTitle)}</h1>$paragraphs")
        val chapters = HtmlSplitter.splitHtmlToChapters(wrapped, fallbackTitle, byteThreshold)
        return ConvertedBook(BookMetadata(title = fallbackTitle, format = BookFormat.RTF, totalChapters = chapters.size), chapters)
    }

    fun convertPlainText(input: InputStream, fallbackTitle: String, byteThreshold: Int): ConvertedBook {
        val raw = BoundedStreams.readUnboundedBytes(input).toString(Charsets.UTF_8).removePrefix("\uFEFF")
        val body = raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .split(Regex("\n\\s*\n"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("<br/><br/>") { paragraph ->
                HtmlSplitter.escapeHtml(paragraph).replace("\n", "<br/>")
            }
        val html = "<h1>${HtmlSplitter.escapeHtml(fallbackTitle)}</h1><p>$body</p>"
        val wrapped = HtmlSplitter.wrapHtml(fallbackTitle, "", html)
        val chapters = HtmlSplitter.splitHtmlToChapters(wrapped, fallbackTitle, byteThreshold)
        return ConvertedBook(
            BookMetadata(title = fallbackTitle, format = BookFormat.TXT, totalChapters = chapters.size),
            chapters
        )
    }

    fun convertMarkdown(input: InputStream, fallbackTitle: String, byteThreshold: Int): ConvertedBook {
        val raw = BoundedStreams.readUnboundedBytes(input).toString(Charsets.UTF_8)
        val renderedBody = MarkdownRenderer.toHtml(raw)
        val wrapped = HtmlSplitter.wrapHtml(fallbackTitle, "", renderedBody)
        val chapters = HtmlSplitter.splitHtmlToChapters(wrapped, fallbackTitle, byteThreshold)
        val firstH1 = chapters.firstOrNull()?.first ?: fallbackTitle
        return ConvertedBook(BookMetadata(title = firstH1, format = BookFormat.MD, totalChapters = chapters.size), chapters)
    }

    fun convertCsv(input: InputStream, fallbackTitle: String, byteThreshold: Int): ConvertedBook {
        val text = BoundedStreams.readUnboundedBytes(input).toString(Charsets.UTF_8)
        val rows = parseCsvRows(text)
        val sb = StringBuilder("<h1>${HtmlSplitter.escapeHtml(fallbackTitle)}</h1><table style='width:100%;border-collapse:collapse;'>")
        rows.forEachIndexed { rIdx, cols ->
            sb.append("<tr>")
            val cellTag = if (rIdx == 0) "th" else "td"
            for (c in cols) {
                sb.append("<$cellTag style='border:1px solid currentColor;padding:6px;text-align:left;'>")
                    .append(HtmlSplitter.escapeHtml(c))
                    .append("</$cellTag>")
            }
            sb.append("</tr>")
        }
        sb.append("</table>")
        val wrapped = HtmlSplitter.wrapHtml(fallbackTitle, "", sb.toString())
        val chapters = HtmlSplitter.splitHtmlToChapters(wrapped, fallbackTitle, byteThreshold)
        return ConvertedBook(BookMetadata(title = fallbackTitle, format = BookFormat.CSV, totalChapters = chapters.size), chapters)
    }

    private fun parseCsvRows(csv: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < csv.length) {
            val c = csv[i]
            when {
                c == '"' -> {
                    if (inQuotes && i + 1 < csv.length && csv[i + 1] == '"') {
                        cell.append('"')
                        i++
                    } else inQuotes = !inQuotes
                }
                c == ',' && !inQuotes -> {
                    currentRow.add(cell.toString())
                    cell.clear()
                }
                (c == '\n' || c == '\r') && !inQuotes -> {
                    if (c == '\r' && i + 1 < csv.length && csv[i + 1] == '\n') i++
                    currentRow.add(cell.toString())
                    cell.clear()
                    if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow)
                    currentRow = mutableListOf()
                }
                else -> cell.append(c)
            }
            i++
        }
        if (cell.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(cell.toString())
            rows.add(currentRow)
        }
        return rows
    }

    private fun decodeQuotedPrintable(input: String): String {
        val cleaned = input.replace("=\r\n", "").replace("=\n", "")
        val out = StringBuilder(cleaned.length)
        var i = 0
        while (i < cleaned.length) {
            val c = cleaned[i]
            if (c == '=' && i + 2 < cleaned.length) {
                val hex = cleaned.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    out.append(hex.toChar())
                    i += 3
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }
}
