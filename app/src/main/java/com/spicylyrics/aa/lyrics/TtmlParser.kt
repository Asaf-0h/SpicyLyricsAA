package com.spicylyrics.aa.lyrics

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.zip.GZIPInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Full TTML (Timed Text Markup Language) parser supporting:
 *  - Plain XML (<tt ...>), Base64-encoded TTML, and Base64 + GZIP-encoded TTML.
 *  - Line-level (<p begin="..." end="...">) and word/syllable-level (<span begin="..." end="...">) timing.
 *  - Background vocals (ttm:role="x-bg") and duet alignment (ttm:agent="v2").
 *  - Preserves whitespace between spans so syllables vs whole words render naturally.
 */
object TtmlParser {

    fun decodePayloadIfNeeded(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("<")) return trimmed

        return try {
            val bytes = Base64.getDecoder().decode(trimmed)
            val decodedBytes = if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
            } else {
                bytes
            }
            val text = String(decodedBytes, Charsets.UTF_8).trim()
            text.takeIf { it.startsWith("<") }
        } catch (_: Exception) {
            null
        }
    }

    fun parse(
        rawPayload: String,
        trackKey: String,
        source: LyricsSource,
        sourceDetail: String = "ttml"
    ): SyncedLyrics? {
        val xml = decodePayloadIfNeeded(rawPayload) ?: return null

        val doc = try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isValidating = false
            }
            factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        } catch (_: Exception) {
            return null
        }

        val pNodes = doc.getElementsByTagName("p")
        if (pNodes.length == 0) return null

        val lines = mutableListOf<LyricLine>()
        var anySyllables = false

        for (i in 0 until pNodes.length) {
            val pEl = pNodes.item(i) as? Element ?: continue
            val lineStartMs = parseTtmlTimeMs(pEl.getAttribute("begin")) ?: continue
            val lineEndMs = parseTtmlTimeMs(pEl.getAttribute("end")) ?: (lineStartMs + 4000L)

            val agent = pEl.getAttribute("ttm:agent").ifBlank { pEl.getAttribute("agent") }
            val isOpposite = agent.equals("v2", ignoreCase = true) || agent.equals("v1000", ignoreCase = true)
            val role = pEl.getAttribute("ttm:role").ifBlank { pEl.getAttribute("role") }
            val isBgLine = role.equals("x-bg", ignoreCase = true)

            val leadSyllables = mutableListOf<LyricSyllable>()
            val bgSyllables = mutableListOf<LyricSyllable>()

            collectSpans(pEl, inBackground = isBgLine, leadOut = leadSyllables, bgOut = bgSyllables)

            if (leadSyllables.isNotEmpty()) {
                anySyllables = true
                val fullText = buildString {
                    leadSyllables.forEach { append(it.text) }
                }.trim()
                if (fullText.isNotEmpty()) {
                    lines += LyricLine(
                        text = fullText,
                        startTimeMs = leadSyllables.first().startTimeMs.coerceAtMost(lineStartMs),
                        endTimeMs = maxOf(lineEndMs, leadSyllables.last().endTimeMs),
                        syllables = leadSyllables,
                        isBackground = isBgLine,
                        isOppositeAligned = isOpposite
                    )
                }
            } else {
                val plainText = pEl.textContent?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
                if (plainText.isNotEmpty()) {
                    lines += LyricLine(
                        text = plainText,
                        startTimeMs = lineStartMs,
                        endTimeMs = lineEndMs.coerceAtLeast(lineStartMs + 250L),
                        isBackground = isBgLine,
                        isOppositeAligned = isOpposite
                    )
                }
            }

            if (bgSyllables.isNotEmpty()) {
                anySyllables = true
                val bgText = buildString {
                    bgSyllables.forEach { append(it.text) }
                }.trim()
                if (bgText.isNotEmpty()) {
                    lines += LyricLine(
                        text = bgText,
                        startTimeMs = bgSyllables.first().startTimeMs,
                        endTimeMs = bgSyllables.last().endTimeMs,
                        syllables = bgSyllables,
                        isBackground = true,
                        isOppositeAligned = isOpposite
                    )
                }
            }
        }

        if (lines.isEmpty()) return null

        return SyncedLyrics(
            trackKey = trackKey,
            precision = if (anySyllables) SyncPrecision.SYLLABLE else SyncPrecision.LINE,
            source = source,
            lines = lines.sortedBy { it.startTimeMs },
            sourceDetail = sourceDetail
        )
    }

    private fun collectSpans(
        parent: Element,
        inBackground: Boolean,
        leadOut: MutableList<LyricSyllable>,
        bgOut: MutableList<LyricSyllable>
    ) {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child.nodeType != Node.ELEMENT_NODE) continue
            val el = child as Element
            if (!el.tagName.equals("span", ignoreCase = true)) continue

            val role = el.getAttribute("ttm:role").ifBlank { el.getAttribute("role") }
            if (role.equals("x-translation", ignoreCase = true) || role.equals("x-roman", ignoreCase = true)) {
                continue
            }
            val nowBg = inBackground || role.equals("x-bg", ignoreCase = true)

            val beginMs = parseTtmlTimeMs(el.getAttribute("begin"))
            val endMs = parseTtmlTimeMs(el.getAttribute("end"))

            if (beginMs != null && endMs != null && !hasTimedChildSpan(el)) {
                val rawText = el.textContent ?: ""
                if (rawText.isEmpty()) continue

                // Check if the very next sibling text node starts with whitespace
                val nextSibling = el.nextSibling
                val followedBySpace = nextSibling != null &&
                    nextSibling.nodeType == Node.TEXT_NODE &&
                    (nextSibling.textContent?.any { it.isWhitespace() } == true)

                val displayText = if (followedBySpace && !rawText.endsWith(" ")) "$rawText " else rawText
                val isPartOfWord = !displayText.endsWith(" ")

                val syl = LyricSyllable(
                    text = displayText,
                    startTimeMs = beginMs,
                    endTimeMs = endMs.coerceAtLeast(beginMs + 50L),
                    isPartOfWord = isPartOfWord
                )
                if (nowBg) bgOut += syl else leadOut += syl
            } else {
                collectSpans(el, nowBg, leadOut, bgOut)
            }
        }
    }

    private fun hasTimedChildSpan(el: Element): Boolean {
        val children = el.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) {
                val childEl = n as Element
                if (childEl.tagName.equals("span", ignoreCase = true) && childEl.getAttribute("begin").isNotBlank()) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Parses TTML clock expressions:
     *  - "hh:mm:ss.mmm" (e.g. "00:01:23.450")
     *  - "mm:ss.mmm"    (e.g. "01:23.450")
     *  - "ss.mmm" or "12.34s" or "12340ms"
     */
    internal fun parseTtmlTimeMs(raw: String?): Long? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null

        if (s.endsWith("ms", ignoreCase = true)) {
            return s.dropLast(2).toDoubleOrNull()?.toLong()
        }
        if (s.endsWith("s", ignoreCase = true)) {
            return s.dropLast(1).toDoubleOrNull()?.let { (it * 1000.0).toLong() }
        }

        val parts = s.split(":")
        return when (parts.size) {
            1 -> parts[0].toDoubleOrNull()?.let { (it * 1000.0).toLong() }
            2 -> {
                val m = parts[0].toLongOrNull() ?: return null
                val sec = parts[1].toDoubleOrNull() ?: return null
                m * 60_000L + (sec * 1000.0).toLong()
            }
            3 -> {
                val h = parts[0].toLongOrNull() ?: return null
                val m = parts[1].toLongOrNull() ?: return null
                val sec = parts[2].toDoubleOrNull() ?: return null
                h * 3_600_000L + m * 60_000L + (sec * 1000.0).toLong()
            }
            else -> null
        }
    }
}
