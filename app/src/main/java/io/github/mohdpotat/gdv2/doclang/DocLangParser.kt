package io.github.mohdpotat.gdv2.doclang

import io.github.mohdpotat.gdv2.doc.BBox
import io.github.mohdpotat.gdv2.doc.Block
import io.github.mohdpotat.gdv2.doc.Code
import io.github.mohdpotat.gdv2.doc.Formula
import io.github.mohdpotat.gdv2.doc.Heading
import io.github.mohdpotat.gdv2.doc.ListBlock
import io.github.mohdpotat.gdv2.doc.ListItem
import io.github.mohdpotat.gdv2.doc.ParaKind
import io.github.mohdpotat.gdv2.doc.Paragraph
import io.github.mohdpotat.gdv2.doc.Picture
import io.github.mohdpotat.gdv2.doc.Run
import io.github.mohdpotat.gdv2.doc.Table
import io.github.mohdpotat.gdv2.doc.TableCell
import io.github.mohdpotat.gdv2.doc.plainText

/**
 * Parses one page of Granite Docling V2 output (DocLang, https://github.com/doclang-project/doclang) into blocks.
 *
 * Model output is not guaranteed to be well-formed XML (a page can be cut off at the token limit, tags can be
 * unbalanced), so this is a tolerant tokenizer plus tree builder instead of an XML parser.
 */
object DocLangParser {

    // ---------------------------------------------------------------- tree

    sealed class Node
    class Element(val name: String, val attrs: Map<String, String>) : Node() {
        val children = mutableListOf<Node>()
        fun attr(k: String): String? = attrs[k]
    }
    class Text(val text: String, val raw: Boolean = false) : Node()  // raw = from CDATA

    /** Tags that never have content, even when the model writes them without "/>". */
    private val EMPTY_TAGS = setOf(
        "location", "layer", "label", "page_break", "thread", "src", "checkbox", "default_resolution",
        "fcel", "ecel", "ched", "rhed", "corn", "srow", "lcel", "ucel", "xcel", "nl", "xref",
    )
    private val OTSL_CELLS = setOf("fcel", "ecel", "ched", "rhed", "corn", "srow", "lcel", "ucel", "xcel")
    private val OTSL_ANCHORS = setOf("fcel", "ecel", "ched", "rhed", "corn", "srow")
    private val HEAD_TAGS = setOf("location", "layer", "label", "thread", "src")

    fun parseTree(s: String): Element {
        val root = Element("#root", emptyMap())
        val stack = ArrayDeque<Element>().apply { addLast(root) }
        var i = 0
        val n = s.length
        val text = StringBuilder()
        fun flushText() {
            if (text.isNotEmpty()) {
                stack.last().children += Text(decodeEntities(text.toString()))
                text.setLength(0)
            }
        }
        while (i < n) {
            val c = s[i]
            if (c != '<') { text.append(c); i++; continue }
            if (s.startsWith("<![CDATA[", i)) {
                flushText()
                val end = s.indexOf("]]>", i + 9).let { if (it < 0) n else it }
                stack.last().children += Text(s.substring(i + 9, end), raw = true)
                i = minOf(n, end + 3)
                continue
            }
            if (s.startsWith("<!--", i)) {
                val end = s.indexOf("-->", i + 4)
                i = if (end < 0) n else end + 3
                continue
            }
            val tag = readTag(s, i)
            if (tag == null) { text.append(c); i++; continue }
            flushText()
            i = tag.end
            if (tag.closing) {
                val idx = stack.indexOfLast { it.name == tag.name }
                if (idx > 0) while (stack.size > idx) stack.removeLast()
            } else {
                val el = Element(tag.name, tag.attrs)
                stack.last().children += el
                if (!tag.selfClosing && tag.name !in EMPTY_TAGS) stack.addLast(el)
            }
        }
        flushText()
        return root
    }

    private class Tag(val name: String, val attrs: Map<String, String>, val closing: Boolean, val selfClosing: Boolean, val end: Int)

    private fun readTag(s: String, start: Int): Tag? {
        var i = start + 1
        val closing = i < s.length && s[i] == '/'
        if (closing) i++
        val nameStart = i
        while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '-' || s[i] == ':')) i++
        if (i == nameStart || !s[nameStart].isLetter()) return null
        val name = s.substring(nameStart, i)
        val attrs = LinkedHashMap<String, String>()
        while (i < s.length) {
            while (i < s.length && s[i].isWhitespace()) i++
            if (i >= s.length) return null
            when (s[i]) {
                '>' -> return Tag(name, attrs, closing, false, i + 1)
                '/' -> return if (i + 1 < s.length && s[i + 1] == '>') Tag(name, attrs, closing, true, i + 2) else null
            }
            val kStart = i
            while (i < s.length && !s[i].isWhitespace() && s[i] != '=' && s[i] != '>' && s[i] != '/') i++
            val key = s.substring(kStart, i)
            if (key.isEmpty()) return null
            while (i < s.length && s[i].isWhitespace()) i++
            if (i < s.length && s[i] == '=') {
                i++
                while (i < s.length && s[i].isWhitespace()) i++
                if (i >= s.length) return null
                val q = s[i]
                if (q == '"' || q == '\'') {
                    val end = s.indexOf(q, i + 1)
                    if (end < 0) return null
                    attrs[key] = decodeEntities(s.substring(i + 1, end))
                    i = end + 1
                } else {
                    val vStart = i
                    while (i < s.length && !s[i].isWhitespace() && s[i] != '>' && s[i] != '/') i++
                    attrs[key] = s.substring(vStart, i)
                }
            } else {
                attrs[key] = ""
            }
        }
        return null
    }

    private fun decodeEntities(s: String): String {
        if ('&' !in s) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '&') {
                val semi = s.indexOf(';', i)
                if (semi in (i + 2)..(i + 10)) {
                    val ent = s.substring(i + 1, semi)
                    val rep: String? = when {
                        ent == "amp" -> "&"; ent == "lt" -> "<"; ent == "gt" -> ">"
                        ent == "quot" -> "\""; ent == "apos" -> "'"
                        ent.startsWith("#x") || ent.startsWith("#X") -> ent.substring(2).toIntOrNull(16)?.let { cp(it) }
                        ent.startsWith("#") -> ent.substring(1).toIntOrNull()?.let { cp(it) }
                        else -> null
                    }
                    if (rep != null) { out.append(rep); i = semi + 1; continue }
                }
            }
            out.append(c); i++
        }
        return out.toString()
    }

    private fun cp(code: Int): String? = if (Character.isValidCodePoint(code)) String(Character.toChars(code)) else null

    // ---------------------------------------------------------------- semantics

    /** Parses one page's DocLang into blocks. */
    fun parsePage(doclang: String): List<Block> {
        val root = parseTree(doclang)
        val top = root.children.filterIsInstance<Element>().firstOrNull { it.name == "doclang" } ?: root
        val res = readResolution(top)
        return blocks(top.children, res)
    }

    private data class Res(val w: Float, val h: Float)

    private fun readResolution(top: Element): Res {
        val dr = top.children.filterIsInstance<Element>().firstOrNull { it.name == "head" }
            ?.children?.filterIsInstance<Element>()?.firstOrNull { it.name == "default_resolution" }
        val w = dr?.attr("width")?.toFloatOrNull()?.takeIf { it > 0 } ?: 512f
        val h = dr?.attr("height")?.toFloatOrNull()?.takeIf { it > 0 } ?: 512f
        return Res(w, h)
    }

    private class Head(val bbox: BBox?, val layer: String?, val label: String?, val thread: String?)

    /** Reads the element head (<location>, <layer>, <label>, <thread>) from direct children. */
    private fun head(el: Element, res: Res): Head {
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        var layer: String? = null
        var label: String? = null
        var thread: String? = null
        var k = 0
        for (ch in el.children) {
            if (ch !is Element) continue
            when (ch.name) {
                "location" -> {
                    val v = ch.attr("value")?.toFloatOrNull() ?: continue
                    val isX = k % 2 == 0
                    val r = ch.attr("resolution")?.toFloatOrNull()?.takeIf { it > 0 } ?: if (isX) res.w else res.h
                    if (isX) xs += v / r else ys += v / r
                    k++
                }
                "layer" -> layer = ch.attr("value")
                "label" -> label = ch.attr("value")
                "thread" -> thread = ch.attr("thread_id")
            }
        }
        val bbox = if (xs.size >= 2 && ys.size >= 2) {
            BBox(xs.min().coerceIn(0f, 1f), ys.min().coerceIn(0f, 1f), xs.max().coerceIn(0f, 1f), ys.max().coerceIn(0f, 1f))
        } else null
        return Head(bbox, layer, label, thread)
    }

    private fun blocks(nodes: List<Node>, res: Res): List<Block> {
        val out = ArrayList<Block>()
        val pendingInline = ArrayList<Node>()  // loose text between blocks becomes a paragraph
        fun flushInline() {
            if (pendingInline.isEmpty()) return
            val runs = runs(pendingInline)
            if (runs.isNotEmpty()) out += Paragraph(runs, ParaKind.TEXT, null)
            pendingInline.clear()
        }
        for (node in nodes) {
            if (node is Text) { pendingInline += node; continue }
            val el = node as Element
            when (el.name) {
                in HEAD_TAGS, "head", "page_break", "default_resolution" -> {}
                "text", "footnote", "page_header", "page_footer", "caption", "heading", "title", "list", "table",
                "picture", "formula", "code", "field_region", "group", "index", "cover", "frame",
                "field_item", "field_heading", "key", "value", "hint", "marker" -> {
                    flushInline()
                    out += block(el, res)
                }
                else -> pendingInline += el  // inline element (<bold>, <href>, ...) at block level
            }
        }
        flushInline()
        return out
    }

    private fun block(el: Element, res: Res): List<Block> {
        val h = head(el, res)
        val furniture = h.layer == "furniture"
        return when (el.name) {
            "text", "key", "value", "hint", "field_heading", "marker" -> listOfNotNull(
                paragraph(el, if (furniture) ParaKind.PAGE_HEADER else ParaKind.TEXT, h)
            )
            "footnote" -> listOfNotNull(paragraph(el, ParaKind.FOOTNOTE, h))
            "page_header" -> listOfNotNull(paragraph(el, ParaKind.PAGE_HEADER, h))
            "page_footer" -> listOfNotNull(paragraph(el, ParaKind.PAGE_FOOTER, h))
            "caption" -> listOfNotNull(paragraph(el, ParaKind.CAPTION, h))
            "heading", "title" -> {
                val r = runs(content(el))
                if (r.isEmpty()) emptyList() else {
                    val level = el.attr("level")?.toIntOrNull() ?: if (el.name == "title") 1 else 1
                    listOf(Heading(level.coerceIn(1, 6), r, h.bbox))
                }
            }
            "list" -> listOf(list(el, res, h))
            "table" -> listOfNotNull(table(el, res, h))
            "picture" -> listOf(picture(el, res, h))
            "formula" -> listOfNotNull(formula(el, res, h))
            "code" -> listOfNotNull(code(el, res, h))
            // containers: keep their content in reading order
            else -> blocks(content(el), res)
        }
    }

    private fun paragraph(el: Element, kind: ParaKind, h: Head): Paragraph? {
        val r = runs(content(el))
        return if (r.isEmpty()) null else Paragraph(r, kind, h.bbox, h.thread)
    }

    /** Children that are not part of the element head. */
    private fun content(el: Element): List<Node> = el.children.filter { !(it is Element && it.name in HEAD_TAGS) }

    // ---------------------------------------------------------------- inline

    private data class Style(
        val bold: Boolean = false, val italic: Boolean = false, val underline: Boolean = false,
        val strike: Boolean = false, val sup: Boolean = false, val sub: Boolean = false,
        val code: Boolean = false, val formula: Boolean = false,
    )

    fun runs(nodes: List<Node>): List<Run> {
        val acc = ArrayList<Run>()
        collect(nodes, Style(), acc)
        return normalize(acc)
    }

    private fun collect(nodes: List<Node>, st: Style, acc: MutableList<Run>) {
        for (node in nodes) {
            when (node) {
                is Text -> acc += Run(node.text, st.bold, st.italic, st.underline, st.strike, st.sup, st.sub, st.code, st.formula)
                is Element -> when (node.name) {
                    in HEAD_TAGS, "page_break", "caption" -> {}
                    "bold" -> collect(node.children, st.copy(bold = true), acc)
                    "italic", "handwriting" -> collect(node.children, st.copy(italic = true), acc)
                    "underline" -> collect(node.children, st.copy(underline = true), acc)
                    "strikethrough" -> collect(node.children, st.copy(strike = true), acc)
                    "superscript" -> collect(node.children, st.copy(sup = true), acc)
                    "subscript" -> collect(node.children, st.copy(sub = true), acc)
                    "code" -> collect(node.children, st.copy(code = true), acc)
                    "formula" -> collect(node.children, st.copy(formula = true), acc)
                    "checkbox" -> acc += Run(if (node.attr("class") == "selected") "☑ " else "☐ ")
                    "nl" -> acc += Run(" ")
                    "ldiv" -> { acc += Run(" "); collect(node.children, st, acc); acc += Run(" ") }
                    // block elements nested in inline context (e.g. a list inside a table cell): keep their text
                    "text", "list", "table", "picture", "heading", "footnote", "group" ->
                        { acc += Run(" "); collect(node.children, st, acc); acc += Run(" ") }
                    in OTSL_CELLS -> acc += Run(" ")
                    else -> collect(node.children, st, acc)
                }
            }
        }
    }

    /** Collapses whitespace (except in code), trims the ends and merges neighbours with the same style. */
    private fun normalize(runs: List<Run>): List<Run> {
        val merged = ArrayList<Run>()
        for (r in runs) {
            val t = if (r.code) r.text else r.text.replace(Regex("\\s+"), " ")
            if (t.isEmpty()) continue
            val last = merged.lastOrNull()
            if (last != null && last.sameStyle(r)) merged[merged.size - 1] = last.copy(text = last.text + t)
            else merged += r.copy(text = t)
        }
        // collapse a space that straddles two runs
        for (i in 1 until merged.size) {
            if (merged[i - 1].text.endsWith(" ") && merged[i].text.startsWith(" ")) {
                merged[i] = merged[i].copy(text = merged[i].text.trimStart())
            }
        }
        if (merged.isNotEmpty()) merged[0] = merged[0].copy(text = merged[0].text.trimStart())
        if (merged.isNotEmpty()) merged[merged.size - 1] = merged.last().copy(text = merged.last().text.trimEnd())
        return merged.filter { it.text.isNotEmpty() }
    }

    // ---------------------------------------------------------------- lists

    private fun list(el: Element, res: Res, h: Head): ListBlock {
        val ordered = el.attr("class") == "ordered"
        val items = ArrayList<ListItem>()
        var marker: String? = null
        var started = false
        val body = ArrayList<Node>()
        fun flush() {
            if (!started && body.isEmpty()) return
            val blocks = blocks(body, res)
            if (blocks.isNotEmpty() || marker != null) items += ListItem(marker, blocks)
            body.clear()
        }
        for (ch in el.children) {
            if (ch is Element && ch.name == "ldiv") {
                flush()
                started = true
                marker = ch.children.filterIsInstance<Element>().firstOrNull { it.name == "marker" }
                    ?.let { runs(content(it)).plainText().ifBlank { null } }
                continue
            }
            if (ch is Element && ch.name in HEAD_TAGS) continue  // item locations
            body += ch
        }
        flush()
        return ListBlock(ordered, items, h.bbox, h.thread)
    }

    // ---------------------------------------------------------------- tables (OTSL)

    private class CellTok(val type: String) { val nodes = ArrayList<Node>() }

    private fun table(el: Element, res: Res, h: Head): Table? {
        var caption: Paragraph? = null
        val rows = ArrayList<ArrayList<CellTok>>()
        var row = ArrayList<CellTok>()
        var cell: CellTok? = null
        for (ch in el.children) {
            if (ch is Element) {
                when (ch.name) {
                    in HEAD_TAGS -> continue
                    "caption" -> { caption = paragraph(ch, ParaKind.CAPTION, head(ch, res)); continue }
                    "nl" -> { rows += row; row = ArrayList(); cell = null; continue }
                    in OTSL_CELLS -> { cell = CellTok(ch.name); row += cell; continue }
                }
            }
            if (cell == null) {  // content before the first cell token
                if (ch is Text && ch.text.isBlank()) continue
                cell = CellTok("fcel"); row += cell
            }
            cell.nodes += ch
        }
        if (row.isNotEmpty()) rows += row
        if (rows.isEmpty()) return null

        val nRows = rows.size
        val nCols = rows.maxOf { it.size }
        val grid = Array(nRows) { r -> Array(nCols) { c -> rows[r].getOrNull(c) ?: CellTok("ecel") } }
        val covered = Array(nRows) { BooleanArray(nCols) }
        val cells = ArrayList<TableCell>()
        for (r in 0 until nRows) {
            for (c in 0 until nCols) {
                if (covered[r][c]) continue
                val tok = grid[r][c]
                // A merge token with nothing to merge into (malformed output) becomes an empty cell.
                val type = if (tok.type in OTSL_ANCHORS) tok.type else "ecel"
                var cs = 1
                while (c + cs < nCols && !covered[r][c + cs] && grid[r][c + cs].type in setOf("lcel", "xcel")) cs++
                var rs = 1
                while (r + rs < nRows && !covered[r + rs][c] && grid[r + rs][c].type in setOf("ucel", "xcel")) rs++
                for (rr in r until r + rs) for (cc in c until c + cs) covered[rr][cc] = true
                cells += TableCell(r, c, rs, cs, runs(tok.nodes), header = type == "ched" || type == "corn")
            }
        }
        return Table(nRows, nCols, cells, caption, h.bbox, h.thread)
    }

    // ---------------------------------------------------------------- pictures, formulas, code

    private fun picture(el: Element, res: Res, h: Head): Picture {
        var caption: Paragraph? = null
        val desc = StringBuilder()
        for (ch in el.children) {
            if (ch !is Element) continue
            when (ch.name) {
                "caption" -> caption = paragraph(ch, ParaKind.CAPTION, head(ch, res))
                "description", "summary" -> desc.append(runs(content(ch)).plainText()).append(' ')
            }
        }
        return Picture(h.label, caption, desc.toString().trim().ifEmpty { null }, h.bbox)
    }

    private fun rawText(nodes: List<Node>): String {
        val sb = StringBuilder()
        for (n in nodes) when (n) {
            is Text -> sb.append(n.text)
            is Element -> if (n.name !in HEAD_TAGS && n.name != "caption") sb.append(rawText(n.children))
        }
        return sb.toString()
    }

    private fun formula(el: Element, res: Res, h: Head): Formula? {
        val caption = el.children.filterIsInstance<Element>().firstOrNull { it.name == "caption" }
            ?.let { paragraph(it, ParaKind.CAPTION, head(it, res)) }
        val latex = rawText(content(el)).trim()
        if (latex.isEmpty() && h.bbox == null) return null
        return Formula(latex, caption, h.bbox)
    }

    private fun code(el: Element, res: Res, h: Head): Code? {
        val caption = el.children.filterIsInstance<Element>().firstOrNull { it.name == "caption" }
            ?.let { paragraph(it, ParaKind.CAPTION, head(it, res)) }
        val text = rawText(content(el)).trim('\n', '\r')
        if (text.isBlank()) return null
        return Code(h.label, text, caption, h.bbox, h.thread)
    }
}
