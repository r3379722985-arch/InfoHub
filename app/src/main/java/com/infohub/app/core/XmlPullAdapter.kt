package com.infohub.app.core

import java.io.StringReader
import java.io.StringWriter
import java.util.Locale

/**
 * Lightweight XML pull parser & serializer abstraction:
 * - On Android runtime: delegates directly to org.xmlpull.v1.XmlPullParser (DOCDECL disabled for XXE defense)
 *   and org.xmlpull.v1.XmlSerializer.
 * - On pure JVM unit tests (where Android stubs are absent): falls back cleanly to a zero-dependency
 *   pure-Kotlin XML pull parser & serializer with identical security semantics.
 */
interface XmlStreamReader {
    val eventType: Int
    val name: String?
    val text: String?
    fun next(): Int
    fun getAttributeCount(): Int
    fun getAttributeName(index: Int): String
    fun getAttributeValue(index: Int): String

    companion object {
        const val START_DOCUMENT = 0
        const val END_DOCUMENT = 1
        const val START_TAG = 2
        const val END_TAG = 3
        const val TEXT = 4
        const val CDSECT = 5
    }
}

interface XmlStreamWriter {
    fun startDocument(encoding: String, standalone: Boolean)
    fun startTag(name: String)
    fun attribute(name: String, value: String)
    fun text(content: String)
    fun endTag(name: String)
    fun endDocument()
    fun toXmlString(): String
}

object XmlStreamFactory {

    fun createReader(xml: String): XmlStreamReader {
        return try {
            AndroidXmlPullReader(xml)
        } catch (_: Throwable) {
            PureJvmXmlPullReader(xml)
        }
    }

    fun createWriter(): XmlStreamWriter {
        return try {
            AndroidXmlStreamWriter()
        } catch (_: Throwable) {
            PureJvmXmlStreamWriter()
        }
    }
}

private class AndroidXmlPullReader(xml: String) : XmlStreamReader {
    private val parser: org.xmlpull.v1.XmlPullParser

    init {
        val factory = org.xmlpull.v1.XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        val p = factory.newPullParser()
        try {
            p.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        } catch (_: Exception) {
            // Some pull parser builds ignore this feature; DOCTYPE entities are never expanded.
        }
        try {
            p.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        } catch (_: Exception) {
            // Optional Xerces feature; safe to ignore on kXML2.
        }
        p.setInput(StringReader(xml))
        parser = p
    }

    override val eventType: Int
        get() = mapEvent(parser.eventType)

    override val name: String?
        get() = parser.name

    override val text: String?
        get() = parser.text

    override fun next(): Int {
        // Use nextToken() when possible or next() so TEXT and CDSECT are handled safely
        return mapEvent(parser.next())
    }

    override fun getAttributeCount(): Int = parser.attributeCount

    override fun getAttributeName(index: Int): String = parser.getAttributeName(index) ?: ""

    override fun getAttributeValue(index: Int): String = parser.getAttributeValue(index) ?: ""

    private fun mapEvent(ev: Int): Int = when (ev) {
        org.xmlpull.v1.XmlPullParser.START_DOCUMENT -> XmlStreamReader.START_DOCUMENT
        org.xmlpull.v1.XmlPullParser.END_DOCUMENT -> XmlStreamReader.END_DOCUMENT
        org.xmlpull.v1.XmlPullParser.START_TAG -> XmlStreamReader.START_TAG
        org.xmlpull.v1.XmlPullParser.END_TAG -> XmlStreamReader.END_TAG
        org.xmlpull.v1.XmlPullParser.TEXT -> XmlStreamReader.TEXT
        org.xmlpull.v1.XmlPullParser.CDSECT -> XmlStreamReader.CDSECT
        else -> ev
    }
}

private class AndroidXmlStreamWriter : XmlStreamWriter {
    private val sw = StringWriter()
    private val serializer: org.xmlpull.v1.XmlSerializer

    init {
        val factory = org.xmlpull.v1.XmlPullParserFactory.newInstance()
        serializer = factory.newSerializer()
        serializer.setOutput(sw)
        try {
            serializer.setFeature("http://xmlpull.org/v1/doc/features.html#indent-output", true)
        } catch (_: Exception) {
            // Indentation is optional
        }
    }

    override fun startDocument(encoding: String, standalone: Boolean) {
        serializer.startDocument(encoding, standalone)
    }

    override fun startTag(name: String) {
        serializer.startTag("", name)
    }

    override fun attribute(name: String, value: String) {
        serializer.attribute("", name, value)
    }

    override fun text(content: String) {
        serializer.text(content)
    }

    override fun endTag(name: String) {
        serializer.endTag("", name)
    }

    override fun endDocument() {
        serializer.endDocument()
        serializer.flush()
    }

    override fun toXmlString(): String = sw.toString()
}

/**
 * Pure Kotlin pull parser fallback (for pure JVM unit tests):
 * - Ignores <!DOCTYPE ...> without expanding entities (anti-XXE).
 * - Preserves CDATA as CDSECT and text nodes as TEXT.
 */
class PureJvmXmlPullReader(private val xml: String) : XmlStreamReader {
    private var pos = 0
    private var pendingEndTag: String? = null
    private var curEvent = XmlStreamReader.START_DOCUMENT
    private var curName: String? = null
    private var curText: String? = null
    private var curAttrs: List<Pair<String, String>> = emptyList()

    override val eventType: Int get() = curEvent
    override val name: String? get() = curName
    override val text: String? get() = curText

    override fun getAttributeCount(): Int = curAttrs.size
    override fun getAttributeName(index: Int): String = curAttrs[index].first
    override fun getAttributeValue(index: Int): String = curAttrs[index].second

    override fun next(): Int {
        if (pendingEndTag != null) {
            curEvent = XmlStreamReader.END_TAG
            curName = pendingEndTag
            curText = null
            curAttrs = emptyList()
            pendingEndTag = null
            return curEvent
        }

        val n = xml.length
        while (pos < n) {
            if (xml[pos] == '<') {
                // Processing instruction <? ... ?>
                if (pos + 1 < n && xml[pos + 1] == '?') {
                    val end = xml.indexOf("?>", pos + 2)
                    pos = if (end >= 0) end + 2 else n
                    continue
                }
                // Comment <!-- ... -->
                if (xml.startsWith("<!--", pos)) {
                    val end = xml.indexOf("-->", pos + 4)
                    pos = if (end >= 0) end + 3 else n
                    continue
                }
                // CDATA <![CDATA[ ... ]]>
                if (xml.startsWith("<![CDATA[", pos)) {
                    val end = xml.indexOf("]]>", pos + 9)
                    val content = if (end >= 0) xml.substring(pos + 9, end) else xml.substring(pos + 9)
                    pos = if (end >= 0) end + 3 else n
                    curEvent = XmlStreamReader.CDSECT
                    curName = null
                    curText = content
                    curAttrs = emptyList()
                    return curEvent
                }
                // DOCTYPE / ENTITY declarations -> skip safely (anti-XXE)
                if (xml.startsWith("<!", pos)) {
                    val end = skipDeclaration(pos)
                    pos = end
                    continue
                }
                // End tag </name>
                if (pos + 1 < n && xml[pos + 1] == '/') {
                    val gt = xml.indexOf('>', pos + 2)
                    val tagName = if (gt >= 0) xml.substring(pos + 2, gt).trim() else ""
                    pos = if (gt >= 0) gt + 1 else n
                    curEvent = XmlStreamReader.END_TAG
                    curName = tagName
                    curText = null
                    curAttrs = emptyList()
                    return curEvent
                }
                // Start tag <name attr="val"> or <name/>
                val gt = findTagClose(pos + 1)
                if (gt < 0) {
                    pos = n
                    break
                }
                val rawTag = xml.substring(pos + 1, gt).trim()
                val selfClosing = rawTag.endsWith('/')
                val body = if (selfClosing) rawTag.dropLast(1).trim() else rawTag
                var nameEnd = 0
                while (nameEnd < body.length && !body[nameEnd].isWhitespace()) nameEnd++
                val tagName = body.substring(0, nameEnd)
                val attrBody = if (nameEnd < body.length) body.substring(nameEnd) else ""
                val attrs = parseXmlAttributes(attrBody)

                pos = gt + 1
                curEvent = XmlStreamReader.START_TAG
                curName = tagName
                curText = null
                curAttrs = attrs
                if (selfClosing) {
                    pendingEndTag = tagName
                }
                return curEvent
            } else {
                val nextLt = xml.indexOf('<', pos)
                val rawText = if (nextLt >= 0) xml.substring(pos, nextLt) else xml.substring(pos)
                pos = if (nextLt >= 0) nextLt else n
                curEvent = XmlStreamReader.TEXT
                curName = null
                curText = HtmlEntityDecoder.decode(rawText)
                curAttrs = emptyList()
                return curEvent
            }
        }

        curEvent = XmlStreamReader.END_DOCUMENT
        curName = null
        curText = null
        curAttrs = emptyList()
        return curEvent
    }

    private fun skipDeclaration(start: Int): Int {
        var i = start + 2
        var bracketDepth = 0
        while (i < xml.length) {
            when (xml[i]) {
                '[' -> bracketDepth++
                ']' -> if (bracketDepth > 0) bracketDepth--
                '>' -> if (bracketDepth == 0) return i + 1
            }
            i++
        }
        return xml.length
    }

    private fun findTagClose(from: Int): Int {
        var i = from
        var quote: Char = 0.toChar()
        while (i < xml.length) {
            val ch = xml[i]
            if (quote != 0.toChar()) {
                if (ch == quote) quote = 0.toChar()
            } else {
                if (ch == '"' || ch == '\'') quote = ch
                else if (ch == '>') return i
            }
            i++
        }
        return -1
    }

    private fun parseXmlAttributes(attrBody: String): List<Pair<String, String>> {
        val result = ArrayList<Pair<String, String>>()
        var i = 0
        val n = attrBody.length
        while (i < n) {
            while (i < n && attrBody[i].isWhitespace()) i++
            if (i >= n) break
            val kStart = i
            while (i < n && !attrBody[i].isWhitespace() && attrBody[i] != '=') i++
            val key = attrBody.substring(kStart, i)
            while (i < n && attrBody[i].isWhitespace()) i++
            if (i < n && attrBody[i] == '=') {
                i++
                while (i < n && attrBody[i].isWhitespace()) i++
                if (i < n) {
                    val q = attrBody[i]
                    val value = if (q == '"' || q == '\'') {
                        val end = attrBody.indexOf(q, i + 1)
                        if (end >= 0) {
                            val v = HtmlEntityDecoder.decode(attrBody.substring(i + 1, end))
                            i = end + 1
                            v
                        } else {
                            i = n
                            ""
                        }
                    } else {
                        val vStart = i
                        while (i < n && !attrBody[i].isWhitespace()) i++
                        HtmlEntityDecoder.decode(attrBody.substring(vStart, i))
                    }
                    if (key.isNotEmpty()) result.add(key to value)
                }
            }
        }
        return result
    }
}

class PureJvmXmlStreamWriter : XmlStreamWriter {
    private val sb = StringBuilder()
    private val openTags = ArrayDeque<String>()
    private var tagOpen = false

    override fun startDocument(encoding: String, standalone: Boolean) {
        sb.append("<?xml version=\"1.0\" encoding=\"$encoding\" standalone=\"${if (standalone) "yes" else "no"}\"?>\n")
    }

    override fun startTag(name: String) {
        closeOpenTagIfNeeded()
        repeat(openTags.size) { sb.append("  ") }
        sb.append('<').append(name)
        openTags.addLast(name)
        tagOpen = true
    }

    override fun attribute(name: String, value: String) {
        sb.append(' ').append(name).append("=\"").append(escapeXml(value)).append('"')
    }

    override fun text(content: String) {
        closeOpenTagIfNeeded()
        sb.append(escapeXml(content))
    }

    override fun endTag(name: String) {
        if (openTags.isNotEmpty()) openTags.removeLast()
        if (tagOpen) {
            sb.append(" />\n")
            tagOpen = false
        } else {
            sb.append("</").append(name).append(">\n")
        }
    }

    override fun endDocument() {
        closeOpenTagIfNeeded()
    }

    override fun toXmlString(): String = sb.toString()

    private fun closeOpenTagIfNeeded() {
        if (tagOpen) {
            sb.append(">\n")
            tagOpen = false
        }
    }

    private fun escapeXml(s: String): String {
        val out = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '"' -> out.append("&quot;")
                '\'' -> out.append("&apos;")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }
}

internal fun XmlStreamReader.getAttributeIgnoreCase(targetName: String): String? {
    val target = targetName.lowercase(Locale.ROOT)
    for (i in 0 until getAttributeCount()) {
        if (getAttributeName(i).lowercase(Locale.ROOT) == target) {
            return getAttributeValue(i)
        }
    }
    return null
}
