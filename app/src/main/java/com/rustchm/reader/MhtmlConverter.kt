package com.rustchm.reader

import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Converts an RFC 2557/MHTML (multipart/related) document into a self-contained
 * UTF-8 HTML document. CHM books often store their chapters as .mht entries;
 * Android WebView cannot render the MIME envelope directly.
 *
 * Embedded Content-Location and cid: resources are converted to data: URLs so
 * images, style sheets and classic JavaScript files remain available without
 * extracting the book to shared storage.
 */
internal object MhtmlConverter {
    private data class Part(
        val headers: Map<String, String>,
        val body: ByteArray,
        val contentType: String,
        val contentId: String?,
        val contentLocation: String?
    )

    private data class Resource(
        val mimeType: String,
        val dataUri: String
    )

    fun toHtml(
        source: ByteArray,
        fallbackCharsetName: String,
        documentUrl: String
    ): String {
        if (source.isEmpty()) return emptyHtml("Tệp MHT rỗng.")

        val separator = findHeaderSeparator(source, 0, source.size)
        if (separator == null) {
            val html = decodeText(source, detectCharset(source) ?: fallbackCharsetName)
            return forceUtf8AndVirtualBase(html, documentUrl)
        }

        val topHeaders = parseHeaders(source, 0, separator.first)
        val topContentType = topHeaders["content-type"].orEmpty()
        val boundary = parameter(topContentType, "boundary")
        if (boundary.isNullOrBlank()) {
            // Some producers save a single HTML MIME entity rather than a
            // multipart/related message. Remove the envelope and render it.
            val rawBody = source.copyOfRange(separator.second, source.size)
            val body = decodeTransferEncoding(rawBody, topHeaders["content-transfer-encoding"])
            val charset = parameter(topContentType, "charset")
                ?: detectCharset(body)
                ?: fallbackCharsetName
            val html = decodeText(body, charset)
            return forceUtf8AndVirtualBase(html, documentUrl)
        }

        val parts = parseParts(source, boundary)
        if (parts.isEmpty()) {
            return emptyHtml("Không đọc được các phần MIME trong tệp MHT.")
        }

        val startId = parameter(topContentType, "start")?.trim()?.trim('<', '>')
        val root = if (!startId.isNullOrBlank()) {
            parts.firstOrNull { it.contentId.equals(startId, ignoreCase = true) }
        } else null
        val htmlPart = root
            ?: parts.firstOrNull { it.contentType.substringBefore(';').trim().equals("text/html", true) }
            ?: parts.firstOrNull { it.contentType.substringBefore(';').trim().equals("application/xhtml+xml", true) }

        if (htmlPart == null) {
            return emptyHtml("Tệp MHT không chứa phần text/html.")
        }

        val htmlBytes = decodeTransferEncoding(htmlPart.body, htmlPart.headers["content-transfer-encoding"])
        val htmlCharset = parameter(htmlPart.contentType, "charset")
            ?: detectCharset(htmlBytes)
            ?: fallbackCharsetName
        var html = decodeText(htmlBytes, htmlCharset)

        val baseLocationRaw = htmlPart.contentLocation?.takeIf { it.isNotBlank() }
            ?: htmlPart.headers["content-base"]?.takeIf { it.isNotBlank() }
            ?: topHeaders["content-base"]?.takeIf { it.isNotBlank() }
            ?: documentUrl
        val baseLocation = locationKey(baseLocationRaw, documentUrl)
        val resources = HashMap<String, Resource>(parts.size * 3)

        for (part in parts) {
            if (part === htmlPart) continue
            val rawBytes = decodeTransferEncoding(part.body, part.headers["content-transfer-encoding"])
            val mime = inferMimeType(part.contentType.substringBefore(';').trim(), part.contentLocation)
            val isText = mime.startsWith("text/") || mime == "application/javascript" ||
                mime == "application/json" || mime == "application/xml" || mime == "image/svg+xml"
            val payload = if (isText) {
                val charset = parameter(part.contentType, "charset")
                    ?: detectCharset(rawBytes)
                    ?: fallbackCharsetName
                decodeText(rawBytes, charset).toByteArray(StandardCharsets.UTF_8)
            } else {
                rawBytes
            }
            val dataUri = "data:$mime;base64,${base64Encode(payload)}"
            val resource = Resource(mime, dataUri)

            part.contentId?.let { id ->
                resources["cid:${id.trim().trim('<', '>') .lowercase(Locale.ROOT)}"] = resource
            }
            part.contentLocation?.let { location ->
                val partBase = part.headers["content-base"] ?: baseLocation
                resources[locationKey(location, partBase)] = resource
                resources[location.trim().lowercase(Locale.ROOT)] = resource
            }
        }

        // CSS parts may refer to resources that appear later in the MIME
        // message. Rebuild CSS data URLs after all parts have been indexed.
        for (part in parts) {
            if (part === htmlPart || normalizeMime(part.contentType.substringBefore(';').trim()) != "text/css") continue
            val partBase = part.headers["content-base"] ?: baseLocation
            val location = part.contentLocation?.let { locationKey(it, partBase) } ?: partBase
            val key = part.contentLocation?.let { locationKey(it, partBase) }
                ?: part.contentId?.let { "cid:${it.trim().trim('<', '>').lowercase(Locale.ROOT)}" }
                ?: continue
            val old = resources[key] ?: continue
            val rawBytes = decodeTransferEncoding(part.body, part.headers["content-transfer-encoding"])
            val charset = parameter(part.contentType, "charset")
                ?: detectCharset(rawBytes)
                ?: fallbackCharsetName
            val css = rewriteCssUrls(decodeText(rawBytes, charset), location, resources)
            val updated = old.copy(dataUri = "data:text/css;base64,${base64Encode(css.toByteArray(StandardCharsets.UTF_8))}")
            resources[key] = updated
            part.contentLocation?.let {
                resources[it.trim().lowercase(Locale.ROOT)] = updated
                resources[locationKey(it, baseLocation)] = updated
            }
            part.contentId?.let { resources["cid:${it.trim().trim('<', '>').lowercase(Locale.ROOT)}"] = updated }
        }

        html = rewriteHtmlResources(html, baseLocation, resources)
        html = forceUtf8AndVirtualBase(html, documentUrl)
        return html
    }

    private fun parseParts(source: ByteArray, boundary: String): List<Part> {
        val marker = ("--" + boundary).toByteArray(StandardCharsets.ISO_8859_1)
        val parts = ArrayList<Part>()
        var markerAt = findBoundary(source, marker, 0)
        while (markerAt >= 0) {
            var cursor = markerAt + marker.size
            if (cursor + 1 < source.size && source[cursor] == '-'.code.toByte() && source[cursor + 1] == '-'.code.toByte()) {
                break
            }
            if (cursor < source.size && source[cursor] == '\r'.code.toByte()) cursor++
            if (cursor < source.size && source[cursor] == '\n'.code.toByte()) cursor++

            val headerSeparator = findHeaderSeparator(source, cursor, source.size) ?: break
            val headers = parseHeaders(source, cursor, headerSeparator.first)
            val bodyStart = headerSeparator.second
            val nextBoundary = findBoundary(source, marker, bodyStart)
            if (nextBoundary < 0) break
            var bodyEnd = nextBoundary
            if (bodyEnd >= 2 && source[bodyEnd - 2] == '\r'.code.toByte() && source[bodyEnd - 1] == '\n'.code.toByte()) {
                bodyEnd -= 2
            } else if (bodyEnd >= 1 && source[bodyEnd - 1] == '\n'.code.toByte()) {
                bodyEnd -= 1
            }

            val contentType = headers["content-type"] ?: "application/octet-stream"
            parts.add(
                Part(
                    headers = headers,
                    body = source.copyOfRange(bodyStart, bodyEnd.coerceAtLeast(bodyStart)),
                    contentType = contentType,
                    contentId = headers["content-id"]?.trim()?.trim('<', '>'),
                    contentLocation = headers["content-location"]?.trim()
                )
            )
            markerAt = nextBoundary
        }
        return parts
    }

    private fun findBoundary(source: ByteArray, marker: ByteArray, from: Int): Int {
        var at = from.coerceAtLeast(0)
        while (at <= source.size - marker.size) {
            val found = indexOf(source, marker, at)
            if (found < 0) return -1
            val atLineStart = found == 0 || source[found - 1] == '\n'.code.toByte()
            val after = found + marker.size
            val validEnd = after + 1 < source.size &&
                ((source[after] == '-'.code.toByte() && source[after + 1] == '-'.code.toByte()) ||
                    (source[after] == '\r'.code.toByte() && source[after + 1] == '\n'.code.toByte())) ||
                (after < source.size && source[after] == '\n'.code.toByte())
            if (atLineStart && validEnd) return found
            at = found + 1
        }
        return -1
    }

    private fun findHeaderSeparator(bytes: ByteArray, from: Int, until: Int): Pair<Int, Int>? {
        var i = from
        while (i + 1 < until) {
            if (bytes[i] == '\r'.code.toByte() && bytes[i + 1] == '\n'.code.toByte()) {
                if (i + 3 < until && bytes[i + 2] == '\r'.code.toByte() && bytes[i + 3] == '\n'.code.toByte()) {
                    return Pair(i, i + 4)
                }
            }
            if (bytes[i] == '\n'.code.toByte() && bytes[i + 1] == '\n'.code.toByte()) {
                return Pair(i, i + 2)
            }
            i++
        }
        return null
    }

    private fun parseHeaders(bytes: ByteArray, start: Int, end: Int): Map<String, String> {
        val raw = String(bytes, start, (end - start).coerceAtLeast(0), StandardCharsets.ISO_8859_1)
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val unfolded = ArrayList<String>()
        for (line in lines) {
            if ((line.startsWith(' ') || line.startsWith('\t')) && unfolded.isNotEmpty()) {
                unfolded[unfolded.lastIndex] = unfolded.last() + " " + line.trim()
            } else {
                unfolded.add(line)
            }
        }
        val out = LinkedHashMap<String, String>()
        for (line in unfolded) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = line.substring(colon + 1).trim()
            if (key.isNotEmpty()) out[key] = value
        }
        return out
    }

    private fun parameter(value: String, name: String): String? {
        val regex = Regex("(?:^|;)\\s*${Regex.escape(name)}\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^;\\s]*))", RegexOption.IGNORE_CASE)
        val match = regex.find(value) ?: return null
        return (match.groups[1]?.value ?: match.groups[2]?.value ?: match.groups[3]?.value)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun decodeTransferEncoding(bytes: ByteArray, transferEncoding: String?): ByteArray {
        return when (transferEncoding?.trim()?.lowercase(Locale.ROOT)) {
            "base64" -> base64Decode(bytes)
            "quoted-printable" -> quotedPrintableDecode(bytes)
            else -> bytes
        }
    }

    private fun base64Decode(bytes: ByteArray): ByteArray {
        val table = IntArray(128) { -1 }
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        for (i in alphabet.indices) table[alphabet[i].code] = i
        val out = ByteArrayOutputStream(bytes.size * 3 / 4)
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            val c = byte.toInt() and 0xff
            if (c == '='.code) break
            if (c >= table.size || table[c] < 0) continue
            buffer = (buffer shl 6) or table[c]
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }

    private fun base64Encode(bytes: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val a = bytes[i].toInt() and 0xff
            val hasB = i + 1 < bytes.size
            val hasC = i + 2 < bytes.size
            val b = if (hasB) bytes[i + 1].toInt() and 0xff else 0
            val c = if (hasC) bytes[i + 2].toInt() and 0xff else 0
            out.append(alphabet[a ushr 2])
            out.append(alphabet[((a and 0x03) shl 4) or (b ushr 4)])
            out.append(if (hasB) alphabet[((b and 0x0f) shl 2) or (c ushr 6)] else '=')
            out.append(if (hasC) alphabet[c and 0x3f] else '=')
            i += 3
        }
        return out.toString()
    }

    private fun quotedPrintableDecode(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(bytes.size)
        var i = 0
        while (i < bytes.size) {
            val c = bytes[i].toInt() and 0xff
            if (c == '='.code && i + 1 < bytes.size) {
                if (bytes[i + 1] == '\n'.code.toByte()) {
                    i += 2
                    continue
                }
                if (i + 2 < bytes.size && bytes[i + 1] == '\r'.code.toByte() && bytes[i + 2] == '\n'.code.toByte()) {
                    i += 3
                    continue
                }
                if (i + 2 < bytes.size) {
                    val high = hex(bytes[i + 1].toInt() and 0xff)
                    val low = hex(bytes[i + 2].toInt() and 0xff)
                    if (high >= 0 && low >= 0) {
                        out.write((high shl 4) or low)
                        i += 3
                        continue
                    }
                }
            }
            out.write(c)
            i++
        }
        return out.toByteArray()
    }

    private fun hex(c: Int): Int = when (c) {
        in '0'.code..'9'.code -> c - '0'.code
        in 'a'.code..'f'.code -> c - 'a'.code + 10
        in 'A'.code..'F'.code -> c - 'A'.code + 10
        else -> -1
    }

    private fun detectCharset(bytes: ByteArray): String? {
        if (bytes.size >= 3 && bytes[0] == 0xef.toByte() && bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte()) return "UTF-8"
        if (bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()) return "UTF-16LE"
        if (bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte()) return "UTF-16BE"
        val head = String(bytes, 0, bytes.size.coerceAtMost(4096), StandardCharsets.ISO_8859_1)
        val meta = Regex("(?is)<meta\\b[^>]*charset\\s*=\\s*[\"']?([a-z0-9._-]+)").find(head)
        if (meta != null) return meta.groupValues[1]
        val contentType = Regex("(?is)<meta\\b[^>]*content\\s*=\\s*[\"'][^\"']*charset=([a-z0-9._-]+)").find(head)
        return contentType?.groupValues?.get(1)
    }

    private fun decodeText(bytes: ByteArray, charsetName: String): String {
        var offset = 0
        var effectiveName = charsetName
        if (bytes.size >= 3 && bytes[0] == 0xef.toByte() && bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte()) {
            offset = 3
            effectiveName = "UTF-8"
        } else if (bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()) {
            offset = 2
            effectiveName = "UTF-16LE"
        } else if (bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte()) {
            offset = 2
            effectiveName = "UTF-16BE"
        }
        val charset = try {
            Charset.forName(effectiveName)
        } catch (_: Exception) {
            try { Charset.forName("windows-1258") } catch (_: Exception) { StandardCharsets.UTF_8 }
        }
        return String(bytes, offset, bytes.size - offset, charset)
    }

    private fun normalizeMime(value: String): String = when (value.lowercase(Locale.ROOT)) {
        "application/x-javascript", "text/javascript", "text/ecmascript", "application/ecmascript" -> "application/javascript"
        "image/jpg" -> "image/jpeg"
        "application/x-css" -> "text/css"
        else -> value.lowercase(Locale.ROOT).ifBlank { "application/octet-stream" }
    }

    private fun inferMimeType(contentType: String, contentLocation: String?): String {
        val declared = normalizeMime(contentType)
        if (declared != "application/octet-stream") return declared
        val path = contentLocation?.substringBefore('?')?.substringBefore('#')?.lowercase(Locale.ROOT).orEmpty()
        return when {
            path.endsWith(".js") || path.endsWith(".mjs") -> "application/javascript"
            path.endsWith(".css") -> "text/css"
            path.endsWith(".html") || path.endsWith(".htm") -> "text/html"
            path.endsWith(".svg") -> "image/svg+xml"
            path.endsWith(".png") -> "image/png"
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            path.endsWith(".gif") -> "image/gif"
            path.endsWith(".webp") -> "image/webp"
            path.endsWith(".json") -> "application/json"
            path.endsWith(".xml") -> "application/xml"
            path.endsWith(".woff2") -> "font/woff2"
            path.endsWith(".woff") -> "font/woff"
            path.endsWith(".ttf") -> "font/ttf"
            else -> declared
        }
    }

    private fun locationKey(raw: String, base: String?): String {
        val value = raw.trim().trim('<', '>')
        if (value.startsWith("cid:", true)) return "cid:${value.substringAfter(':').trim('<', '>').lowercase(Locale.ROOT)}"
        val safe = value.replace('\\', '/').replace(" ", "%20")
        return try {
            val uri = URI(safe)
            val resolved = if (!uri.isAbsolute && !base.isNullOrBlank()) URI(base.replace(" ", "%20")).resolve(uri) else uri
            val normalized = resolved.normalize()
            val normalizedText = if (normalized.scheme.equals("file", true) && normalized.rawAuthority == null) {
                "file://${normalized.rawPath}"
            } else {
                normalized.toString()
            }
            normalizedText.lowercase(Locale.ROOT)
        } catch (_: Exception) {
            value.lowercase(Locale.ROOT)
        }
    }

    private fun findResource(reference: String, base: String, resources: Map<String, Resource>): Resource? {
        val ref = reference.trim().trim('"', '\'')
        if (ref.isEmpty() || ref.startsWith("data:", true) || ref.startsWith("javascript:", true) ||
            ref.startsWith("#") || ref.startsWith("mailto:", true)) return null
        if (ref.startsWith("cid:", true)) {
            val key = "cid:${ref.substringAfter(':').trim('<', '>').lowercase(Locale.ROOT)}"
            return resources[key]
        }
        resources[ref.lowercase(Locale.ROOT)]?.let { return it }
        resources[locationKey(ref, base)]?.let { return it }
        val noQuery = ref.substringBefore('#').substringBefore('?')
        if (noQuery != ref) {
            resources[noQuery.lowercase(Locale.ROOT)]?.let { return it }
            return resources[locationKey(noQuery, base)]
        }
        return null
    }

    private fun rewriteHtmlResources(html: String, base: String, resources: Map<String, Resource>): String {
        val attributeRegex = Regex("(?is)(\\b(?:src|href|poster|background|data|xlink:href)\\s*=\\s*)(?:([\"'])(.*?)\\2|([^\\s>]+))")
        val styleAttribute = Regex("(?is)(\\bstyle\\s*=\\s*)([\"'])(.*?)\\2")
        val tagRegex = Regex("(?is)<[a-z][^<>]*>")
        var result = tagRegex.replace(html) { tagMatch ->
            var tag = attributeRegex.replace(tagMatch.value) { match ->
                val reference = if (match.groupValues[2].isNotEmpty()) match.groupValues[3] else match.groupValues[4]
                val resource = findResource(reference, base, resources)
                if (resource == null) match.value
                else if (match.groupValues[2].isNotEmpty()) {
                    match.groupValues[1] + match.groupValues[2] + resource.dataUri + match.groupValues[2]
                } else {
                    match.groupValues[1] + resource.dataUri
                }
            }
            tag = styleAttribute.replace(tag) { match ->
                val css = rewriteCssUrls(match.groupValues[3], base, resources)
                match.groupValues[1] + match.groupValues[2] + css + match.groupValues[2]
            }
            tag
        }

        val styleBlocks = Regex("(?is)(<style\\b[^>]*>)(.*?)(</style\\s*>)")
        result = styleBlocks.replace(result) { match ->
            match.groupValues[1] + rewriteCssUrls(match.groupValues[2], base, resources) + match.groupValues[3]
        }
        return result
    }

    private fun rewriteCssUrls(css: String, base: String, resources: Map<String, Resource>): String {
        val urlRegex = Regex("(?is)url\\(\\s*([\"']?)(.*?)\\1\\s*\\)")
        var result = urlRegex.replace(css) { match ->
            val resource = findResource(match.groupValues[2], base, resources)
            if (resource == null) match.value else "url(\"${resource.dataUri}\")"
        }
        val importRegex = Regex("(?is)(@import\\s+)([\"'])(.*?)\\2")
        result = importRegex.replace(result) { match ->
            val resource = findResource(match.groupValues[3], base, resources)
            if (resource == null) match.value else match.groupValues[1] + match.groupValues[2] + resource.dataUri + match.groupValues[2]
        }
        return result
    }

    private fun forceUtf8AndVirtualBase(html: String, documentUrl: String): String {
        var result = html
        result = Regex("(?is)<base\\b[^>]*>").replace(result, "")
        result = Regex("(?is)<meta\\s+[^>]*charset\\s*=\\s*[^>]*>").replace(result, "<meta charset=\"utf-8\">")
        val baseTag = "<meta charset=\"utf-8\"><base href=\"${documentUrl.replace("&", "&amp;").replace("\"", "&quot;")}\">"
        val head = Regex("(?i)<head\\b[^>]*>")
        val match = head.find(result)
        return if (match != null) {
            val insertAt = match.range.last + 1
            result.substring(0, insertAt) + baseTag + result.substring(insertAt)
        } else {
            "<!doctype html><html><head>$baseTag</head><body>$result</body></html>"
        }
    }

    private fun emptyHtml(message: String): String =
        "<!doctype html><html><head><meta charset=\"utf-8\"></head><body><p>${message}</p></body></html>"

    private fun indexOf(source: ByteArray, target: ByteArray, from: Int): Int {
        if (target.isEmpty()) return from.coerceIn(0, source.size)
        var i = from.coerceAtLeast(0)
        while (i <= source.size - target.size) {
            var j = 0
            while (j < target.size && source[i + j] == target[j]) j++
            if (j == target.size) return i
            i++
        }
        return -1
    }
}
