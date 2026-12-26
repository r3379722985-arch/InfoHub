package com.infohub.app.core

import java.util.Locale

data class OpmlOutline(
    val title: String,
    val xmlUrl: String,
    val htmlUrl: String = "",
    val groupName: String = "默认分组"
)

/**
 * OPML 2.0 importer & exporter:
 * - Enforces 5MB size limit and BOM/encoding sniffing.
 * - Matches xmlUrl / xmlurl / XMLURL case-insensitively.
 * - Exports via XmlSerializer (on Android) / XmlStreamWriter (on JVM).
 */
object OpmlCodec {

    fun parse(bytes: ByteArray): List<OpmlOutline> {
        if (bytes.size.toLong() > BoundedInputStream.LIMIT_OPML_BYTES) {
            throw SizeLimitExceededException(BoundedInputStream.LIMIT_OPML_BYTES)
        }
        val xml = CharsetSniffer.decode(bytes).trim()
        if (xml.isEmpty()) return emptyList()

        val reader = XmlStreamFactory.createReader(xml)
        val results = ArrayList<OpmlOutline>()
        val seenUrls = HashSet<String>()
        val groupStack = ArrayDeque<String>()

        var ev = reader.eventType
        while (ev != XmlStreamReader.END_DOCUMENT) {
            when (ev) {
                XmlStreamReader.START_TAG -> {
                    val tag = reader.name?.lowercase(Locale.ROOT).orEmpty()
                    if (tag == "outline") {
                        val xmlUrl = reader.getAttributeIgnoreCase("xmlUrl")?.trim().orEmpty()
                        val htmlUrl = reader.getAttributeIgnoreCase("htmlUrl")?.trim().orEmpty()
                        val label = reader.getAttributeIgnoreCase("title")?.trim()
                            ?.ifBlank { null }
                            ?: reader.getAttributeIgnoreCase("text")?.trim().orEmpty()

                        if (xmlUrl.isNotEmpty()) {
                            val group = groupStack.lastOrNull()?.ifBlank { null } ?: "默认分组"
                            if (seenUrls.add(xmlUrl)) {
                                results.add(
                                    OpmlOutline(
                                        title = label.ifBlank { xmlUrl },
                                        xmlUrl = xmlUrl,
                                        htmlUrl = htmlUrl,
                                        groupName = group
                                    )
                                )
                            }
                            groupStack.addLast(group)
                        } else {
                            groupStack.addLast(label.ifBlank { groupStack.lastOrNull() ?: "默认分组" })
                        }
                    }
                }
                XmlStreamReader.END_TAG -> {
                    val tag = reader.name?.lowercase(Locale.ROOT).orEmpty()
                    if (tag == "outline" && groupStack.isNotEmpty()) {
                        groupStack.removeLast()
                    }
                }
            }
            ev = reader.next()
        }
        return results
    }

    fun export(outlines: List<OpmlOutline>, title: String = "InfoHub 拾讯订阅导出"): String {
        val writer = XmlStreamFactory.createWriter()
        writer.startDocument("UTF-8", true)
        writer.startTag("opml")
        writer.attribute("version", "2.0")

        writer.startTag("head")
        writer.startTag("title")
        writer.text(title)
        writer.endTag("title")
        writer.endTag("head")

        writer.startTag("body")
        val grouped = outlines.groupBy { it.groupName.ifBlank { "默认分组" } }
        for ((group, list) in grouped) {
            writer.startTag("outline")
            writer.attribute("text", group)
            writer.attribute("title", group)
            for (item in list) {
                writer.startTag("outline")
                writer.attribute("type", "rss")
                writer.attribute("text", item.title)
                writer.attribute("title", item.title)
                writer.attribute("xmlUrl", item.xmlUrl)
                if (item.htmlUrl.isNotBlank()) {
                    writer.attribute("htmlUrl", item.htmlUrl)
                }
                writer.endTag("outline")
            }
            writer.endTag("outline")
        }
        writer.endTag("body")
        writer.endTag("opml")
        writer.endDocument()
        return writer.toXmlString()
    }
}
