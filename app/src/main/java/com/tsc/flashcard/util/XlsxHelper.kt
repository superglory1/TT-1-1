package com.tsc.flashcard.util

import android.util.Xml
import com.tsc.flashcard.data.FlashCard
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin .xlsx reader and writer (no heavy Apache POI dependencies).
 * Supports Part, No., Question, Answer, and optional Level (L1..L4, defaults to L1).
 */
object XlsxHelper {

    fun readCards(inputStream: InputStream): List<FlashCard> {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(inputStream).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val baos = ByteArrayOutputStream()
                    zis.copyTo(baos)
                    entries[entry.name] = baos.toByteArray()
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val sharedStrings = entries["xl/sharedStrings.xml"]?.let { parseSharedStrings(it) } ?: emptyList()
        val sheetBytes = entries["xl/worksheets/sheet1.xml"]
            ?: entries.entries.firstOrNull { it.key.startsWith("xl/worksheets/sheet") && it.key.endsWith(".xml") }?.value
            ?: return emptyList()

        val rawRows = parseSheetRows(sheetBytes, sharedStrings)
        if (rawRows.isEmpty()) return emptyList()

        var startRow = 0
        var colPart = 0
        var colNo = 1
        var colQuestion = 2
        var colAnswer = 3
        var colLevel = 4

        val firstRow = rawRows[0]
        val headerLower = firstRow.mapValues { it.value.trim().lowercase() }
        val looksLikeHeader = headerLower.values.any {
            it == "part" || it == "question" || it == "answer" || it.contains("문제") || it.contains("답안")
        }
        if (looksLikeHeader) {
            startRow = 1
            headerLower.forEach { (idx, name) ->
                when {
                    name == "part" || name.contains("파트") -> colPart = idx
                    name == "no." || name == "no" || name.contains("번호") -> colNo = idx
                    name == "question" || name.contains("문제") -> colQuestion = idx
                    name == "answer" || name.contains("답안") -> colAnswer = idx
                    name == "level" || name.contains("레벨") -> colLevel = idx
                }
            }
        }

        val cards = mutableListOf<FlashCard>()
        for (i in startRow until rawRows.size) {
            val row = rawRows[i]
            val q = row[colQuestion]?.trim().orEmpty()
            val a = row[colAnswer]?.trim().orEmpty()
            if (q.isEmpty() && a.isEmpty()) continue

            val part = parseIntFlexible(row[colPart], defaultVal = 3)
            val no = parseIntFlexible(row[colNo], defaultVal = cards.size + 1)
            val level = parseLevel(row[colLevel])

            cards.add(
                FlashCard(
                    part = part,
                    no = no,
                    question = q,
                    answer = a,
                    level = level
                )
            )
        }
        return cards
    }

    private fun parseIntFlexible(raw: String?, defaultVal: Int): Int {
        if (raw.isNullOrBlank()) return defaultVal
        val cleaned = raw.trim().replace(Regex("[^0-9.]"), "")
        return cleaned.toDoubleOrNull()?.toInt() ?: defaultVal
    }

    private fun parseLevel(raw: String?): Int {
        if (raw.isNullOrBlank()) return 1
        val num = raw.trim().uppercase().removePrefix("L").toDoubleOrNull()?.toInt() ?: 1
        return num.coerceIn(1, 4)
    }

    private fun parseSharedStrings(bytes: ByteArray): List<String> {
        val result = mutableListOf<String>()
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
        var inSi = false
        var inT = false
        val sb = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "si" -> {
                            inSi = true
                            sb.setLength(0)
                        }
                        "t" -> if (inSi) inT = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inSi && inT) sb.append(parser.text)
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "t" -> inT = false
                        "si" -> {
                            inSi = false
                            result.add(sb.toString())
                        }
                    }
                }
            }
            event = parser.next()
        }
        return result
    }

    private fun parseSheetRows(bytes: ByteArray, sharedStrings: List<String>): List<Map<Int, String>> {
        val rows = mutableListOf<Map<Int, String>>()
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")

        var currentRow = mutableMapOf<Int, String>()
        var currentColIdx = -1
        var cellType = ""
        var inValue = false
        var inInlineT = false
        val cellText = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "row" -> currentRow = mutableMapOf()
                        "c" -> {
                            val ref = parser.getAttributeValue(null, "r") ?: ""
                            currentColIdx = colRefToIndex(ref)
                            cellType = parser.getAttributeValue(null, "t") ?: ""
                            cellText.setLength(0)
                        }
                        "v" -> inValue = true
                        "t" -> if (cellType == "inlineStr") inInlineT = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inValue || inInlineT) {
                        cellText.append(parser.text)
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "v" -> inValue = false
                        "t" -> inInlineT = false
                        "c" -> {
                            if (currentColIdx >= 0) {
                                val raw = cellText.toString()
                                val resolved = if (cellType == "s") {
                                    val idx = raw.trim().toIntOrNull()
                                    if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
                                } else {
                                    raw
                                }
                                currentRow[currentColIdx] = resolved
                            }
                            currentColIdx = -1
                            cellType = ""
                        }
                        "row" -> {
                            if (currentRow.isNotEmpty()) {
                                rows.add(currentRow)
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }
        return rows
    }

    private fun colRefToIndex(ref: String): Int {
        var col = 0
        for (ch in ref) {
            if (ch in 'A'..'Z') {
                col = col * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                col = col * 26 + (ch - 'a' + 1)
            } else {
                break
            }
        }
        return col - 1
    }

    fun writeCards(outputStream: OutputStream, cards: List<FlashCard>) {
        ZipOutputStream(outputStream).use { zos ->
            putXml(zos, "[Content_Types].xml", CONTENT_TYPES_XML)
            putXml(zos, "_rels/.rels", RELS_XML)
            putXml(zos, "xl/workbook.xml", WORKBOOK_XML)
            putXml(zos, "xl/_rels/workbook.xml.rels", WORKBOOK_RELS_XML)
            putXml(zos, "xl/styles.xml", STYLES_XML)
            putXml(zos, "xl/worksheets/sheet1.xml", buildSheetXml(cards))
        }
    }

    private fun putXml(zos: ZipOutputStream, name: String, xml: String) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(xml.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun escapeXml(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (ch in s) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> if (ch.code >= 0x20 || ch == '\n' || ch == '\r' || ch == '\t') sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun buildSheetXml(cards: List<FlashCard>): String {
        val sb = StringBuilder(cards.size * 220 + 1024)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
        sb.append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">")
        sb.append("<cols>")
        sb.append("<col min=\"1\" max=\"1\" width=\"8\" customWidth=\"1\"/>")
        sb.append("<col min=\"2\" max=\"2\" width=\"8\" customWidth=\"1\"/>")
        sb.append("<col min=\"3\" max=\"3\" width=\"42\" customWidth=\"1\"/>")
        sb.append("<col min=\"4\" max=\"4\" width=\"75\" customWidth=\"1\"/>")
        sb.append("<col min=\"5\" max=\"5\" width=\"10\" customWidth=\"1\"/>")
        sb.append("</cols>")
        sb.append("<sheetData>")

        sb.append("<row r=\"1\">")
        sb.append(inlineCell("A1", "Part", 1))
        sb.append(inlineCell("B1", "No.", 1))
        sb.append(inlineCell("C1", "Question", 1))
        sb.append(inlineCell("D1", "Answer", 1))
        sb.append(inlineCell("E1", "Level", 1))
        sb.append("</row>")

        cards.forEachIndexed { idx, card ->
            val r = idx + 2
            sb.append("<row r=\"$r\">")
            sb.append("<c r=\"A$r\"><v>${card.part}</v></c>")
            sb.append("<c r=\"B$r\"><v>${card.no}</v></c>")
            sb.append(inlineCell("C$r", card.question, 0))
            sb.append(inlineCell("D$r", card.answer, 0))
            sb.append(inlineCell("E$r", card.levelLabel(), 0))
            sb.append("</row>")
        }

        sb.append("</sheetData></worksheet>")
        return sb.toString()
    }

    private fun inlineCell(ref: String, text: String, styleIdx: Int): String {
        val styleAttr = if (styleIdx > 0) " s=\"$styleIdx\"" else ""
        return "<c r=\"$ref\" t=\"inlineStr\"$styleAttr><is><t xml:space=\"preserve\">${escapeXml(text)}</t></is></c>"
    }

    private const val CONTENT_TYPES_XML =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
        "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
        "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
        "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
        "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>" +
        "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
        "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>" +
        "</Types>"

    private const val RELS_XML =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
        "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
        "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>" +
        "</Relationships>"

    private const val WORKBOOK_XML =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
        "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" " +
        "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">" +
        "<sheets><sheet name=\"TSC\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>"

    private const val WORKBOOK_RELS_XML =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
        "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
        "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
        "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>" +
        "</Relationships>"

    private const val STYLES_XML =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
        "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">" +
        "<fonts count=\"2\">" +
        "<font><sz val=\"11\"/><name val=\"Calibri\"/></font>" +
        "<font><b/><sz val=\"11\"/><color rgb=\"FFFFFFFF\"/><name val=\"Calibri\"/></font>" +
        "</fonts>" +
        "<fills count=\"3\">" +
        "<fill><patternFill patternType=\"none\"/></fill>" +
        "<fill><patternFill patternType=\"gray125\"/></fill>" +
        "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF1E3A5F\"/></patternFill></fill>" +
        "</fills>" +
        "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>" +
        "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>" +
        "<cellXfs count=\"2\">" +
        "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"><alignment wrapText=\"1\" vertical=\"top\"/></xf>" +
        "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"0\" xfId=\"0\"><alignment vertical=\"center\"/></xf>" +
        "</cellXfs>" +
        "</styleSheet>"
}
