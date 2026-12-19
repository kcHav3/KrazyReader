package krazy.books.reader.model

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.InputStream
import java.util.Locale

enum class ViewerCategory {
    COMIC,
    REFLOWABLE,
    FXL,
    AUDIO
}

enum class BookFormat(
    val extensions: List<String>,
    val mimeTypes: List<String>,
    val category: ViewerCategory,
    val displayLabel: String
) {
    // Comic archives (ComicViewer)
    CBZ(listOf("cbz"), listOf("application/x-cbz", "application/vnd.comicbook+zip"), ViewerCategory.COMIC, "CBZ"),
    CBR(listOf("cbr"), listOf("application/x-cbr", "application/vnd.comicbook-rar"), ViewerCategory.COMIC, "CBR"),
    CBT(listOf("cbt"), listOf("application/x-cbt"), ViewerCategory.COMIC, "CBT"),
    CB7(listOf("cb7"), listOf("application/x-cb7", "application/x-7z-compressed"), ViewerCategory.COMIC, "CB7"),

    // Reflowable formats (ReflowableViewer)
    EPUB(listOf("epub"), listOf("application/epub+zip"), ViewerCategory.REFLOWABLE, "EPUB"),
    FB2(listOf("fb2"), listOf("application/x-fictionbook+xml"), ViewerCategory.REFLOWABLE, "FB2"),
    MOBI(listOf("mobi", "azw", "azw3", "prc"), listOf("application/x-mobipocket-ebook"), ViewerCategory.REFLOWABLE, "MOBI"),
    DOCX(listOf("docx"), listOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document"), ViewerCategory.REFLOWABLE, "DOCX"),
    HTML(listOf("html", "htm"), listOf("text/html"), ViewerCategory.REFLOWABLE, "HTML"),
    MHTML(listOf("mhtml", "mht"), listOf("multipart/related", "message/rfc822"), ViewerCategory.REFLOWABLE, "MHTML"),
    XHTML(listOf("xhtml", "xht"), listOf("application/xhtml+xml"), ViewerCategory.REFLOWABLE, "XHTML"),
    RTF(listOf("rtf"), listOf("application/rtf", "text/rtf"), ViewerCategory.REFLOWABLE, "RTF"),
    MD(listOf("md", "mdown", "markdown"), listOf("text/markdown", "text/x-markdown"), ViewerCategory.REFLOWABLE, "MD"),
    TXT(listOf("txt"), listOf("text/plain"), ViewerCategory.REFLOWABLE, "TXT"),
    CSV(listOf("csv"), listOf("text/csv", "text/comma-separated-values"), ViewerCategory.REFLOWABLE, "CSV"),
    ODT(listOf("odt"), listOf("application/vnd.oasis.opendocument.text"), ViewerCategory.REFLOWABLE, "ODT"),
    FODT(listOf("fodt"), listOf("application/vnd.oasis.opendocument.text-flat-xml"), ViewerCategory.REFLOWABLE, "FODT"),
    CHM(listOf("chm"), listOf("application/vnd.ms-htmlhelp", "application/x-chm"), ViewerCategory.REFLOWABLE, "CHM"),

    // Fixed-layout formats (FxlViewer)
    PDF(listOf("pdf"), listOf("application/pdf"), ViewerCategory.FXL, "PDF"),
    SVG(listOf("svg"), listOf("image/svg+xml"), ViewerCategory.FXL, "SVG"),
    XPS(listOf("xps", "oxps"), listOf("application/vnd.ms-xpsdocument", "application/oxps"), ViewerCategory.FXL, "XPS"),
    DJVU(listOf("djvu", "djv"), listOf("image/vnd.djvu", "image/x-djvu"), ViewerCategory.FXL, "DJVU"),

    // Audiobooks (AudioViewer)
    AUDIO(
        listOf("mp3", "m4b", "m4a", "ogg", "opus", "flac", "wav", "aac", "m3u", "m3u8"),
        listOf(
            "audio/mpeg", "audio/mp4", "audio/ogg", "audio/flac",
            "audio/wav", "audio/aac", "audio/x-mpegurl", "application/vnd.apple.mpegurl", "audio/*"
        ),
        ViewerCategory.AUDIO,
        "AUDIO"
    );

    companion object {
        fun fromExtension(ext: String?): BookFormat? {
            if (ext.isNullOrBlank()) return null
            val clean = ext.lowercase(Locale.ROOT).trimStart('.')
            return entries.firstOrNull { clean in it.extensions }
        }

        fun fromMime(mime: String?): BookFormat? {
            if (mime.isNullOrBlank()) return null
            val clean = mime.lowercase(Locale.ROOT).substringBefore(';').trim()
            if (clean.startsWith("audio/") || clean == "application/vnd.apple.mpegurl") return AUDIO
            entries.firstOrNull { clean in it.mimeTypes }?.let { return it }
            if (clean.startsWith("text/")) return TXT
            return null
        }

        val allSupportedExtensions: Set<String> by lazy {
            entries.flatMap { it.extensions }.toSet()
        }
    }
}

object FormatSniffer {
    fun sniff(
        resolver: ContentResolver,
        uri: Uri,
        explicitMime: String? = null,
        displayNameOverride: String? = null
    ): BookFormat? {
        val fileName = displayNameOverride ?: resolveDisplayName(resolver, uri)
        val ext = fileName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        if (ext == "m3u" || ext == "m3u8") return BookFormat.AUDIO
        val header = readHeaderBytes(resolver, uri, 512)

        if (header != null && header.isNotEmpty()) {
            sniffMagicBytes(header, ext)?.let { return it }
        }

        BookFormat.fromExtension(ext)?.let { return it }
        val mime = explicitMime ?: runCatching { resolver.getType(uri) }.getOrNull()
        return BookFormat.fromMime(mime)
    }

    fun sniffMagicBytes(header: ByteArray, extHint: String? = null): BookFormat? {
        if (header.size >= 4) {
            if (header[0] == 0x25.toByte() && header[1] == 0x50.toByte() &&
                header[2] == 0x44.toByte() && header[3] == 0x46.toByte()
            ) return BookFormat.PDF

            if (header[0] == 0x49.toByte() && header[1] == 0x54.toByte() &&
                header[2] == 0x53.toByte() && header[3] == 0x46.toByte()
            ) return BookFormat.CHM

            if (header.size >= 8 &&
                header[0] == 0x41.toByte() && header[1] == 0x54.toByte() &&
                header[2] == 0x26.toByte() && header[3] == 0x54.toByte() &&
                header[4] == 0x46.toByte() && header[5] == 0x4F.toByte() &&
                header[6] == 0x52.toByte() && header[7] == 0x4D.toByte()
            ) return BookFormat.DJVU

            if (header.size >= 6 &&
                header[0] == 0x37.toByte() && header[1] == 0x7A.toByte() &&
                header[2] == 0xBC.toByte() && header[3] == 0xAF.toByte() &&
                header[4] == 0x27.toByte() && header[5] == 0x1C.toByte()
            ) return BookFormat.CB7

            if (header[0] == 0x52.toByte() && header[1] == 0x61.toByte() &&
                header[2] == 0x72.toByte() && header[3] == 0x21.toByte()
            ) return BookFormat.CBR

            if (header.size >= 5 &&
                header[0] == 0x7B.toByte() && header[1] == 0x5C.toByte() &&
                header[2] == 0x72.toByte() && header[3] == 0x74.toByte() &&
                header[4] == 0x66.toByte()
            ) return BookFormat.RTF

            if (header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() && header[3] == 0x04.toByte()
            ) {
                val ascii = String(header, Charsets.ISO_8859_1)
                return when {
                    ascii.contains("application/epub+zip") -> BookFormat.EPUB
                    ascii.contains("application/vnd.oasis.opendocument.text") -> BookFormat.ODT
                    extHint == "epub" -> BookFormat.EPUB
                    extHint == "docx" -> BookFormat.DOCX
                    extHint == "odt" -> BookFormat.ODT
                    extHint == "xps" || extHint == "oxps" -> BookFormat.XPS
                    extHint == "cbz" -> BookFormat.CBZ
                    else -> BookFormat.fromExtension(extHint) ?: BookFormat.CBZ
                }
            }

            if ((header[0] == 0x49.toByte() && header[1] == 0x44.toByte() && header[2] == 0x33.toByte()) ||
                (header[0] == 0x4F.toByte() && header[1] == 0x67.toByte() && header[2] == 0x67.toByte() && header[3] == 0x53.toByte()) ||
                (header[0] == 0x66.toByte() && header[1] == 0x4C.toByte() && header[2] == 0x61.toByte() && header[3] == 0x43.toByte()) ||
                (header.size >= 8 && header[4] == 0x66.toByte() && header[5] == 0x74.toByte() && header[6] == 0x79.toByte() && header[7] == 0x70.toByte())
            ) return BookFormat.AUDIO
        }

        if (header.size >= 68) {
            val palmType = String(header, 60, 8, Charsets.US_ASCII)
            if (palmType == "BOOKMOBI" || palmType == "TEXtREAd") return BookFormat.MOBI
        }

        if (header.size >= 263) {
            val ustar = String(header, 257, 5, Charsets.US_ASCII)
            if (ustar == "ustar") return BookFormat.CBT
        }

        val textPreview = String(header, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        val lower = textPreview.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("#extm3u") -> BookFormat.AUDIO
            lower.contains("<fictionbook") -> BookFormat.FB2
            lower.contains("<svg") -> BookFormat.SVG
            lower.contains("office:document") && (extHint == "fodt" || lower.contains("opendocument")) -> BookFormat.FODT
            lower.contains("content-type: multipart/related") || lower.contains("mime-version:") -> BookFormat.MHTML
            lower.contains("<!doctype html") || lower.contains("<html") -> {
                if (extHint == "xhtml" || lower.contains("xmlns=\"http://www.w3.org/1999/xhtml\"")) BookFormat.XHTML
                else BookFormat.HTML
            }
            else -> null
        }
    }

    fun resolveDisplayName(resolver: ContentResolver, uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            }
        }.getOrNull() ?: uri.lastPathSegment
    }

    private fun readHeaderBytes(resolver: ContentResolver, uri: Uri, maxBytes: Int): ByteArray? {
        return runCatching {
            resolver.openInputStream(uri)?.use { stream: InputStream ->
                val buf = ByteArray(maxBytes)
                var total = 0
                while (total < maxBytes) {
                    val read = stream.read(buf, total, maxBytes - total)
                    if (read <= 0) break
                    total += read
                }
                if (total == maxBytes) buf else buf.copyOf(total)
            }
        }.getOrNull()
    }
}
