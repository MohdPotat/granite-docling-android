package io.github.mohdpotat.gdv2.export

import io.github.mohdpotat.gdv2.doc.BBox
import io.github.mohdpotat.gdv2.doc.Block
import io.github.mohdpotat.gdv2.doc.Code
import io.github.mohdpotat.gdv2.doc.Document
import io.github.mohdpotat.gdv2.doc.Formula
import io.github.mohdpotat.gdv2.doc.Heading
import io.github.mohdpotat.gdv2.doc.Image
import io.github.mohdpotat.gdv2.doc.ListBlock
import io.github.mohdpotat.gdv2.doc.ParaKind
import io.github.mohdpotat.gdv2.doc.Paragraph
import io.github.mohdpotat.gdv2.doc.Picture
import io.github.mohdpotat.gdv2.doc.Run
import io.github.mohdpotat.gdv2.doc.Table
import io.github.mohdpotat.gdv2.doc.plainText
import java.io.ByteArrayOutputStream
import java.util.IdentityHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

/**
 * Writes a Word document (Office Open XML) from the parsed pages.
 *
 * Layout taken from the PDF: page size and orientation, margins (from where the content sits on the page),
 * one Word page per PDF page (page breaks), centred lines, picture sizes, caption above/below,
 * table cell merges and column widths. DocLang has no font information, so font sizes for body text
 * and headings are estimated from the height of their boxes on the page, and the typeface is Calibri.
 */
class DocxExporter(
    private val pageBreaks: Boolean = true,
    private val includeFurniture: Boolean = false,
) {
    private class Media(val name: String, val relId: String, val png: ByteArray)

    private val media = ArrayList<Media>()
    private var drawingId = 0

    // page geometry in twips (1/20 pt) of the section being written
    private var pageW = 12240
    private var pageH = 15840
    private var marginL = 1440
    private var marginR = 1440
    private var marginT = 1440
    private var marginB = 1440
    private val textW get() = pageW - marginL - marginR
    private var contentCenter = 0.5f   // centre of the text column, as a fraction of page width
    private var bodyHalfPt = 21        // body font size in half-points (Word's unit)
    private val headingHalfPt = IdentityHashMap<Heading, Int>()

    fun export(doc: Document): ByteArray {
        media.clear()
        drawingId = 0
        setupPage(doc)

        val body = StringBuilder()
        var pendingBreak = false
        for ((pi, page) in doc.pages.withIndex()) {
            if (pi > 0 && pageBreaks) pendingBreak = true
            for (b in page.blocks) {
                if (b is Paragraph && b.isFurniture && !includeFurniture) continue
                val sb = StringBuilder()
                block(b, sb, listLevel = -1)
                if (sb.isEmpty()) continue
                if (pendingBreak) {
                    // Word starts a page at a paragraph; a table or picture can't carry pageBreakBefore itself.
                    body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
                    pendingBreak = false
                }
                body.append(sb)
            }
        }
        if (body.isEmpty()) body.append("<w:p/>")
        val orient = if (pageW > pageH) " w:orient=\"landscape\"" else ""
        val sect = "<w:sectPr><w:pgSz w:w=\"$pageW\" w:h=\"$pageH\"$orient/>" +
            "<w:pgMar w:top=\"$marginT\" w:right=\"$marginR\" w:bottom=\"$marginB\" w:left=\"$marginL\" " +
            "w:header=\"708\" w:footer=\"708\" w:gutter=\"0\"/></w:sectPr>"
        val documentXml = XML_HEAD +
            "<w:document xmlns:w=\"$NS_W\" xmlns:r=\"$NS_R\" xmlns:wp=\"$NS_WP\" xmlns:a=\"$NS_A\" xmlns:pic=\"$NS_PIC\">" +
            "<w:body>$body$sect</w:body></w:document>"
        return zip(documentXml, doc.title)
    }

    // ---------------------------------------------------------------- page setup

    private fun setupPage(doc: Document) {
        val first = doc.pages.firstOrNull()
        if (first != null && first.widthPt > 0 && first.heightPt > 0) {
            pageW = (first.widthPt * 20).roundToInt()
            pageH = (first.heightPt * 20).roundToInt()
        }
        // Margins: where the body content starts and ends on the page, clamped to sane values.
        val boxes = doc.pages.flatMap { p -> p.blocks.filter { !(it is Paragraph && it.isFurniture) }.mapNotNull { it.bbox } }
        if (boxes.size >= 3) {
            val left = percentile(boxes.map { it.x0 }, 0.05f)
            val right = percentile(boxes.map { it.x1 }, 0.95f)
            val top = percentile(boxes.map { it.y0 }, 0.05f)
            val bottom = percentile(boxes.map { it.y1 }, 0.95f)
            marginL = (left * pageW).roundToInt().coerceIn(MIN_MARGIN, MAX_MARGIN)
            marginR = ((1 - right) * pageW).roundToInt().coerceIn(MIN_MARGIN, MAX_MARGIN)
            marginT = (top * pageH).roundToInt().coerceIn(MIN_MARGIN, MAX_MARGIN)
            marginB = ((1 - bottom) * pageH).roundToInt().coerceIn(MIN_MARGIN, MAX_MARGIN)
        }
        contentCenter = (marginL + textW / 2f) / pageW
        estimateFontSizes(doc)
    }

    /**
     * A one-line box is about [LINE_RATIO] times the font size. Body size: the median of the shortest text boxes
     * (one-line paragraphs). Heading size: from each heading's own box, skipped when the box is much taller than
     * the smallest heading (it probably wraps).
     */
    private fun estimateFontSizes(doc: Document) {
        bodyHalfPt = 21
        headingHalfPt.clear()
        val textH = doc.pages.flatMap { p ->
            p.blocks.filterIsInstance<Paragraph>().filter { it.kind == ParaKind.TEXT }
                .mapNotNull { it.bbox?.height?.times(p.heightPt) }.filter { it > 0f }
        }
        if (textH.size >= 3) {
            val limit = percentile(textH, 0.2f) * 1.5f
            val oneLine = textH.filter { it <= limit }.sorted()
            bodyHalfPt = (oneLine[oneLine.size / 2] / LINE_RATIO * 2).roundToInt().coerceIn(16, 28)
        }
        val hs = doc.pages.flatMap { p ->
            p.blocks.filterIsInstance<Heading>().mapNotNull { h -> h.bbox?.let { h to it.height * p.heightPt } }
        }.filter { it.second > 0f }
        if (hs.isEmpty()) return
        val minH = hs.minOf { it.second }
        // Boxes snap to a 512-step grid (1.6 pt on A4), so headings of one size measure a little differently.
        // Sizes within 15% of their neighbour form one group, and the group shares its median size.
        val oneLine = hs.filter { it.second <= minH * 1.8f }.sortedBy { it.second }
        var group = ArrayList<Pair<Heading, Float>>()
        fun flush() {
            if (group.isEmpty()) return
            val size = (group[group.size / 2].second / LINE_RATIO * 2).roundToInt().coerceIn(bodyHalfPt + 2, 56)
            for ((h, _) in group) headingHalfPt[h] = size
            group = ArrayList()
        }
        for (e in oneLine) {
            if (group.isNotEmpty() && e.second > group.last().second * 1.15f) flush()
            group += e
        }
        flush()
    }

    private fun percentile(v: List<Float>, p: Float): Float {
        val s = v.sorted()
        return s[((s.size - 1) * p).roundToInt().coerceIn(0, s.size - 1)]
    }

    /** True when a block sits centred in the text column and is clearly narrower than it (titles, author lines). */
    private fun centred(b: BBox?): Boolean {
        if (b == null) return false
        val colFrac = textW.toFloat() / pageW
        return kotlin.math.abs(b.centerX - contentCenter) < 0.02f && b.width < colFrac * 0.8f
    }

    // ---------------------------------------------------------------- blocks

    private fun block(b: Block, sb: StringBuilder, listLevel: Int) {
        when (b) {
            is Heading -> para(sb, b.runs, style = "Heading${b.level}", center = centred(b.bbox), sizeHalfPt = headingHalfPt[b])
            is Paragraph -> {
                if (b.isFurniture && !includeFurniture) return
                val style = when (b.kind) {
                    ParaKind.CAPTION -> "Caption"
                    ParaKind.FOOTNOTE -> "FootnoteText"
                    ParaKind.PAGE_HEADER, ParaKind.PAGE_FOOTER -> "Header"
                    ParaKind.TEXT -> null
                }
                para(sb, b.runs, style = style, center = centred(b.bbox), indentLevel = listLevel)
            }
            is ListBlock -> list(b, sb, listLevel + 1)
            is Table -> table(b, sb)
            is Picture -> {
                val cap = b.caption
                val capAbove = cap?.bbox != null && b.bbox != null && cap.bbox.y1 <= b.bbox.y0 + 0.005f
                if (cap != null && capAbove) para(sb, cap.runs, style = "Caption", center = centred(cap.bbox))
                val img = b.image
                if (img != null) picture(sb, img, b.bbox, b.caption?.runs?.joinToString("") { it.text } ?: b.label ?: "")
                if (cap != null && !capAbove) para(sb, cap.runs, style = "Caption", center = centred(cap.bbox))
            }
            is Formula -> {
                val img = b.image
                if (img != null) picture(sb, img, b.bbox, b.latex)
                else if (b.latex.isNotBlank()) para(sb, listOf(Run(b.latex, formula = true)), center = true)
                b.caption?.let { para(sb, it.runs, style = "Caption", center = centred(it.bbox)) }
            }
            is Code -> {
                b.caption?.let { para(sb, it.runs, style = "Caption") }
                for (line in b.text.split('\n')) para(sb, listOf(Run(line, code = true)), style = "Code")
            }
        }
    }

    private fun list(l: ListBlock, sb: StringBuilder, level: Int) {
        l.items.forEachIndexed { i, item ->
            // The marker printed in the PDF is kept as text ("[3]", "a)", "•") instead of Word auto-numbering,
            // so the numbering matches the source exactly.
            val marker = item.marker ?: if (l.ordered) "${i + 1}." else "•"
            val first = item.blocks.firstOrNull()
            val firstRuns = when (first) {
                is Paragraph -> first.runs
                is Heading -> first.runs
                else -> emptyList()
            }
            para(sb, listOf(Run("$marker\t")) + firstRuns, style = "ListParagraph", indentLevel = level, hanging = true)
            val rest = if (first is Paragraph || first is Heading) item.blocks.drop(1) else item.blocks
            for (child in rest) block(child, sb, level)
        }
    }

    private fun para(
        sb: StringBuilder,
        runs: List<Run>,
        style: String? = null,
        center: Boolean = false,
        indentLevel: Int = -1,
        hanging: Boolean = false,
        sizeHalfPt: Int? = null,
    ) {
        sb.append("<w:p><w:pPr>")
        if (style != null) sb.append("<w:pStyle w:val=\"").append(style).append("\"/>")
        if (indentLevel >= 0) {
            val left = 360 * (indentLevel + 1)
            sb.append("<w:ind w:left=\"").append(left).append("\"")
            if (hanging) sb.append(" w:hanging=\"360\"")
            sb.append("/>")
        }
        if (center) sb.append("<w:jc w:val=\"center\"/>")
        sb.append("</w:pPr>")
        for (r in runs) run(sb, r, sizeHalfPt)
        sb.append("</w:p>")
    }

    private fun run(sb: StringBuilder, r: Run, sizeHalfPt: Int? = null) {
        sb.append("<w:r>")
        val props = StringBuilder()
        if (r.code) props.append("<w:rFonts w:ascii=\"Consolas\" w:hAnsi=\"Consolas\" w:cs=\"Consolas\"/>")
        if (r.formula) props.append("<w:rFonts w:ascii=\"Cambria Math\" w:hAnsi=\"Cambria Math\"/>")
        if (r.bold) props.append("<w:b/>")
        if (r.italic || r.formula) props.append("<w:i/>")
        if (r.strike) props.append("<w:strike/>")
        if (r.underline) props.append("<w:u w:val=\"single\"/>")
        if (r.superscript) props.append("<w:vertAlign w:val=\"superscript\"/>")
        else if (r.subscript) props.append("<w:vertAlign w:val=\"subscript\"/>")
        if (sizeHalfPt != null) props.append("<w:sz w:val=\"").append(sizeHalfPt).append("\"/><w:szCs w:val=\"").append(sizeHalfPt).append("\"/>")
        if (props.isNotEmpty()) sb.append("<w:rPr>").append(props).append("</w:rPr>")
        // Tabs inside text must be <w:tab/> elements.
        val parts = r.text.split('\t')
        parts.forEachIndexed { i, part ->
            if (i > 0) sb.append("<w:tab/>")
            if (part.isNotEmpty()) sb.append("<w:t xml:space=\"preserve\">").append(esc(part)).append("</w:t>")
        }
        sb.append("</w:r>")
    }

    // ---------------------------------------------------------------- tables

    private fun table(t: Table, sb: StringBuilder) {
        val cap = t.caption
        val capAbove = cap == null || cap.bbox == null || t.bbox == null || cap.bbox.y1 <= t.bbox.y0 + 0.005f
        if (cap != null && capAbove) para(sb, cap.runs, style = "Caption", center = centred(cap.bbox))

        // Table width from its box on the page; columns share it by content, never narrower than their longest word.
        val target = t.bbox?.let { (it.width * pageW).roundToInt() }?.coerceIn(textW * 3 / 10, textW) ?: textW
        val colW = columnWidths(t, target)
        val tblW = colW.sum()
        val box = t.bbox
        val align = when {
            box == null -> ""
            centred(box) -> "<w:jc w:val=\"center\"/>"
            else -> {
                val ind = (box.x0 * pageW - marginL).roundToInt().coerceIn(0, (textW - tblW).coerceAtLeast(0))
                if (ind > 100) "<w:tblInd w:w=\"$ind\" w:type=\"dxa\"/>" else ""
            }
        }
        sb.append("<w:tbl><w:tblPr><w:tblStyle w:val=\"TableGrid\"/><w:tblW w:w=\"").append(tblW)
            .append("\" w:type=\"dxa\"/>").append(align).append("<w:tblLayout w:type=\"fixed\"/></w:tblPr><w:tblGrid>")
        for (w in colW) sb.append("<w:gridCol w:w=\"").append(w).append("\"/>")
        sb.append("</w:tblGrid>")

        val headerRows = t.headerRows
        for (r in 0 until t.rows) {
            sb.append("<w:tr>")
            if (r < headerRows) sb.append("<w:trPr><w:tblHeader/></w:trPr>")
            var c = 0
            while (c < t.cols) {
                val owner = t.ownerAt(r, c)
                if (owner == null || owner.col != c) {
                    // Irregular merge: fill the slot with an empty cell.
                    sb.append("<w:tc><w:tcPr><w:tcW w:w=\"").append(colW[c]).append("\" w:type=\"dxa\"/></w:tcPr><w:p/></w:tc>")
                    c++
                    continue
                }
                val spanW = (c until minOf(t.cols, c + owner.colSpan)).sumOf { colW[it] }
                sb.append("<w:tc><w:tcPr><w:tcW w:w=\"").append(spanW).append("\" w:type=\"dxa\"/>")
                if (owner.colSpan > 1) sb.append("<w:gridSpan w:val=\"").append(owner.colSpan).append("\"/>")
                if (owner.rowSpan > 1) {
                    sb.append(if (owner.row == r) "<w:vMerge w:val=\"restart\"/>" else "<w:vMerge/>")
                }
                if (owner.header) sb.append("<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"F2F2F2\"/>")
                sb.append("</w:tcPr>")
                if (owner.row == r) {
                    val runs = if (owner.header) owner.runs.map { it.copy(bold = true) } else owner.runs
                    para(sb, runs, style = "TableText")
                } else {
                    sb.append("<w:p/>")
                }
                sb.append("</w:tc>")
                c += owner.colSpan
            }
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl>")
        if (cap != null && !capAbove) para(sb, cap.runs, style = "Caption", center = centred(cap.bbox))
        // Word merges two tables that touch; an empty paragraph keeps them apart.
        sb.append("<w:p><w:pPr><w:spacing w:after=\"0\"/></w:pPr></w:p>")
    }

    private fun columnWidths(t: Table, target: Int): IntArray {
        val longestWord = IntArray(t.cols) { 1 }
        val chars = IntArray(t.cols) { 3 }
        for (cell in t.cells) {
            if (cell.colSpan != 1) continue
            val text = cell.runs.plainText()
            longestWord[cell.col] = maxOf(longestWord[cell.col], text.split(' ').maxOf { it.length })
            chars[cell.col] = maxOf(chars[cell.col], minOf(text.length, 40))
        }
        val charTw = (bodyHalfPt - 2) * 6   // average glyph width of the table font, bold, in twips
        val sum = chars.sum().toFloat()
        val w = IntArray(t.cols) { maxOf(longestWord[it] * charTw + CELL_PAD, (target * chars[it] / sum).roundToInt()) }
        val total = w.sum()
        if (total > textW) for (i in w.indices) w[i] = (w[i].toLong() * textW / total).toInt().coerceAtLeast(200)
        return w
    }

    // ---------------------------------------------------------------- pictures

    private fun picture(sb: StringBuilder, img: Image, bbox: BBox?, descr: String) {
        val id = ++drawingId
        val name = "image$id.png"
        val rel = "rIdImg$id"
        media += Media(name, rel, img.png)
        // Size: the picture's width on the PDF page, limited to the text column.
        val widthTw = bbox?.let { (it.width * pageW).roundToInt() } ?: textW
        val wTw = widthTw.coerceIn(200, textW)
        val cx = wTw.toLong() * EMU_PER_TWIP
        val cy = if (img.widthPx > 0) cx * img.heightPx / img.widthPx else cx
        sb.append("<w:p><w:pPr><w:jc w:val=\"center\"/></w:pPr><w:r><w:drawing>")
            .append("<wp:inline distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\">")
            .append("<wp:extent cx=\"").append(cx).append("\" cy=\"").append(cy).append("\"/>")
            .append("<wp:docPr id=\"").append(id).append("\" name=\"Picture ").append(id).append("\" descr=\"")
            .append(esc(descr.take(500))).append("\"/>")
            .append("<wp:cNvGraphicFramePr><a:graphicFrameLocks noChangeAspect=\"1\"/></wp:cNvGraphicFramePr>")
            .append("<a:graphic><a:graphicData uri=\"$NS_PIC\"><pic:pic>")
            .append("<pic:nvPicPr><pic:cNvPr id=\"").append(id).append("\" name=\"").append(name).append("\"/><pic:cNvPicPr/></pic:nvPicPr>")
            .append("<pic:blipFill><a:blip r:embed=\"").append(rel).append("\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>")
            .append("<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"").append(cx).append("\" cy=\"").append(cy)
            .append("\"/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr>")
            .append("</pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>")
    }

    // ---------------------------------------------------------------- package

    private fun zip(documentXml: String, title: String): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            fun put(path: String, data: ByteArray) { z.putNextEntry(ZipEntry(path)); z.write(data); z.closeEntry() }
            fun put(path: String, text: String) = put(path, text.toByteArray(Charsets.UTF_8))
            put("[Content_Types].xml", CONTENT_TYPES)
            put("_rels/.rels", ROOT_RELS)
            put("docProps/core.xml", coreXml(title))
            put("docProps/app.xml", APP_XML)
            put("word/document.xml", documentXml)
            put("word/styles.xml", styles(bodyHalfPt))
            put("word/settings.xml", SETTINGS)
            val rels = StringBuilder(XML_HEAD).append("<Relationships xmlns=\"$NS_PKG_REL\">")
                .append("<Relationship Id=\"rIdStyles\" Type=\"$REL_BASE/styles\" Target=\"styles.xml\"/>")
                .append("<Relationship Id=\"rIdSettings\" Type=\"$REL_BASE/settings\" Target=\"settings.xml\"/>")
            for (m in media) {
                rels.append("<Relationship Id=\"").append(m.relId).append("\" Type=\"$REL_BASE/image\" Target=\"media/")
                    .append(m.name).append("\"/>")
            }
            rels.append("</Relationships>")
            put("word/_rels/document.xml.rels", rels.toString())
            for (m in media) put("word/media/${m.name}", m.png)
        }
        return bos.toByteArray()
    }

    private fun coreXml(title: String) = XML_HEAD +
        "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" " +
        "xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>${esc(title)}</dc:title>" +
        "<dc:creator>Granite Docling V2 (on-device)</dc:creator></cp:coreProperties>"

    companion object {
        private const val EMU_PER_TWIP = 635L
        private const val MIN_MARGIN = 567   // 1 cm
        private const val MAX_MARGIN = 2880  // 2 in
        private const val LINE_RATIO = 1.15f // one-line box height / font size
        private const val CELL_PAD = 2 * 108 + 40

        private const val XML_HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
        private const val NS_W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        private const val NS_R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        private const val NS_WP = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
        private const val NS_A = "http://schemas.openxmlformats.org/drawingml/2006/main"
        private const val NS_PIC = "http://schemas.openxmlformats.org/drawingml/2006/picture"
        private const val NS_PKG_REL = "http://schemas.openxmlformats.org/package/2006/relationships"
        private const val REL_BASE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

        /** Escapes XML text and drops characters XML 1.0 does not allow. */
        fun esc(s: String): String {
            val out = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '&' -> out.append("&amp;")
                    c == '<' -> out.append("&lt;")
                    c == '>' -> out.append("&gt;")
                    c == '"' -> out.append("&quot;")
                    c == '\t' || c == '\n' || c == '\r' -> out.append(' ')
                    c < ' ' || c == '￾' || c == '￿' -> {}
                    Character.isHighSurrogate(c) -> {
                        if (i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) { out.append(c).append(s[i + 1]); i++ }
                    }
                    Character.isLowSurrogate(c) -> {}
                    else -> out.append(c)
                }
                i++
            }
            return out.toString()
        }

        private val CONTENT_TYPES = XML_HEAD +
            "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
            "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            "<Default Extension=\"png\" ContentType=\"image/png\"/>" +
            "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>" +
            "<Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/>" +
            "<Override PartName=\"/word/settings.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.settings+xml\"/>" +
            "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>" +
            "<Override PartName=\"/docProps/app.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.extended-properties+xml\"/>" +
            "</Types>"

        private val ROOT_RELS = XML_HEAD + "<Relationships xmlns=\"$NS_PKG_REL\">" +
            "<Relationship Id=\"rId1\" Type=\"$REL_BASE/officeDocument\" Target=\"word/document.xml\"/>" +
            "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties\" Target=\"docProps/core.xml\"/>" +
            "<Relationship Id=\"rId3\" Type=\"$REL_BASE/extended-properties\" Target=\"docProps/app.xml\"/>" +
            "</Relationships>"

        private val APP_XML = XML_HEAD +
            "<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\">" +
            "<Application>granite-docling-android</Application></Properties>"

        private val SETTINGS = XML_HEAD + "<w:settings xmlns:w=\"$NS_W\"><w:defaultTabStop w:val=\"360\"/>" +
            "<w:compat><w:compatSetting w:name=\"compatibilityMode\" w:uri=\"http://schemas.microsoft.com/office/word\" w:val=\"15\"/></w:compat></w:settings>"

        private fun heading(level: Int, sizeHalfPt: Int) =
            "<w:style w:type=\"paragraph\" w:styleId=\"Heading$level\"><w:name w:val=\"heading $level\"/>" +
                "<w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/><w:qFormat/>" +
                "<w:pPr><w:keepNext/><w:spacing w:before=\"240\" w:after=\"80\"/><w:outlineLvl w:val=\"${level - 1}\"/></w:pPr>" +
                "<w:rPr><w:b/><w:sz w:val=\"$sizeHalfPt\"/><w:szCs w:val=\"$sizeHalfPt\"/></w:rPr></w:style>"

        private fun styles(body: Int) = XML_HEAD + "<w:styles xmlns:w=\"$NS_W\">" +
            "<w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:eastAsia=\"Calibri\" w:cs=\"Arial\"/>" +
            "<w:sz w:val=\"$body\"/><w:szCs w:val=\"$body\"/><w:lang w:val=\"en-US\"/></w:rPr></w:rPrDefault>" +
            "<w:pPrDefault><w:pPr><w:spacing w:after=\"120\" w:line=\"259\" w:lineRule=\"auto\"/></w:pPr></w:pPrDefault></w:docDefaults>" +
            "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/><w:qFormat/></w:style>" +
            heading(1, body + 11) + heading(2, body + 5) + heading(3, body + 3) + heading(4, body + 1) + heading(5, body) + heading(6, body) +
            "<w:style w:type=\"paragraph\" w:styleId=\"Caption\"><w:name w:val=\"caption\"/><w:basedOn w:val=\"Normal\"/>" +
            "<w:qFormat/><w:pPr><w:spacing w:before=\"60\" w:after=\"160\"/></w:pPr><w:rPr><w:i/><w:sz w:val=\"${body - 2}\"/><w:szCs w:val=\"${body - 2}\"/></w:rPr></w:style>" +
            "<w:style w:type=\"paragraph\" w:styleId=\"FootnoteText\"><w:name w:val=\"footnote text\"/><w:basedOn w:val=\"Normal\"/>" +
            "<w:rPr><w:sz w:val=\"${body - 4}\"/><w:szCs w:val=\"${body - 4}\"/></w:rPr></w:style>" +
            "<w:style w:type=\"paragraph\" w:styleId=\"Header\"><w:name w:val=\"header\"/><w:basedOn w:val=\"Normal\"/>" +
            "<w:rPr><w:color w:val=\"808080\"/><w:sz w:val=\"16\"/></w:rPr></w:style>" +
            "<w:style w:type=\"paragraph\" w:styleId=\"ListParagraph\"><w:name w:val=\"List Paragraph\"/><w:basedOn w:val=\"Normal\"/>" +
            "<w:qFormat/><w:pPr><w:spacing w:after=\"60\"/></w:pPr></w:style>" +
            "<w:style w:type=\"paragraph\" w:styleId=\"Code\"><w:name w:val=\"Code\"/><w:basedOn w:val=\"Normal\"/>" +
            "<w:pPr><w:spacing w:after=\"0\" w:line=\"240\" w:lineRule=\"auto\"/><w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"F4F4F4\"/></w:pPr>" +
            "<w:rPr><w:rFonts w:ascii=\"Consolas\" w:hAnsi=\"Consolas\" w:cs=\"Consolas\"/><w:sz w:val=\"${body - 2}\"/></w:rPr></w:style>" +
            "<w:style w:type=\"paragraph\" w:styleId=\"TableText\"><w:name w:val=\"Table Text\"/><w:basedOn w:val=\"Normal\"/>" +
            "<w:pPr><w:spacing w:before=\"20\" w:after=\"20\"/></w:pPr><w:rPr><w:sz w:val=\"${body - 2}\"/><w:szCs w:val=\"${body - 2}\"/></w:rPr></w:style>" +
            "<w:style w:type=\"table\" w:default=\"1\" w:styleId=\"TableNormal\"><w:name w:val=\"Normal Table\"/>" +
            "<w:tblPr><w:tblInd w:w=\"0\" w:type=\"dxa\"/><w:tblCellMar><w:top w:w=\"0\" w:type=\"dxa\"/>" +
            "<w:left w:w=\"108\" w:type=\"dxa\"/><w:bottom w:w=\"0\" w:type=\"dxa\"/><w:right w:w=\"108\" w:type=\"dxa\"/></w:tblCellMar></w:tblPr></w:style>" +
            "<w:style w:type=\"table\" w:styleId=\"TableGrid\"><w:name w:val=\"Table Grid\"/><w:basedOn w:val=\"TableNormal\"/>" +
            "<w:tblPr><w:tblBorders><w:top w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"auto\"/>" +
            "<w:left w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"auto\"/><w:bottom w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"auto\"/>" +
            "<w:right w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"auto\"/><w:insideH w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"auto\"/>" +
            "<w:insideV w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"auto\"/></w:tblBorders></w:tblPr></w:style>" +
            "</w:styles>"
    }
}
