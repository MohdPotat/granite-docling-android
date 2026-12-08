package io.github.mohdpotat.gdv2.export

import io.github.mohdpotat.gdv2.doc.Block
import io.github.mohdpotat.gdv2.doc.Code
import io.github.mohdpotat.gdv2.doc.Document
import io.github.mohdpotat.gdv2.doc.Formula
import io.github.mohdpotat.gdv2.doc.Heading
import io.github.mohdpotat.gdv2.doc.ListBlock
import io.github.mohdpotat.gdv2.doc.ParaKind
import io.github.mohdpotat.gdv2.doc.Paragraph
import io.github.mohdpotat.gdv2.doc.Picture
import io.github.mohdpotat.gdv2.doc.Run
import io.github.mohdpotat.gdv2.doc.Table
import io.github.mohdpotat.gdv2.doc.plainText
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Markdown text plus the picture files it links to (relative paths such as images/p1_1.png). */
class MarkdownBundle(val markdown: String, val images: Map<String, ByteArray>) {
    /** document.md and images/ in one zip. */
    fun toZip(): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zip ->
            zip.putNextEntry(ZipEntry("document.md")); zip.write(markdown.toByteArray()); zip.closeEntry()
            for ((path, png) in images) { zip.putNextEntry(ZipEntry(path)); zip.write(png); zip.closeEntry() }
        }
        return bos.toByteArray()
    }
}

/** Page headers and footers are left out, as in Docling's own Markdown export. */
class MarkdownExporter(private val includeFurniture: Boolean = false) {

    fun export(doc: Document): MarkdownBundle {
        val sb = StringBuilder()
        val images = LinkedHashMap<String, ByteArray>()
        for (page in doc.pages) {
            var n = 0
            for (b in page.blocks) {
                block(b, sb, "", images) { "images/p${page.index + 1}_${++n}.png" }
            }
        }
        return MarkdownBundle(sb.toString().trimEnd() + "\n", images)
    }

    private fun block(b: Block, sb: StringBuilder, indent: String, images: MutableMap<String, ByteArray>, nextImage: () -> String) {
        when (b) {
            is Heading -> sb.append(indent).append("#".repeat(b.level)).append(' ').append(inline(b.runs)).append("\n\n")
            is Paragraph -> {
                if (b.isFurniture && !includeFurniture) return
                sb.append(indent).append(inline(b.runs)).append("\n\n")
            }
            is ListBlock -> {
                b.items.forEachIndexed { i, item ->
                    val m = item.marker
                    val bullet = when {
                        m != null && Regex("^\\d+[.)]$").matches(m) -> m
                        // Printed markers Markdown cannot express ("[3]", "(a)") are kept as text after a dash.
                        m != null && m !in BULLETS -> "- " + escape(m)
                        b.ordered -> "${i + 1}."
                        else -> "-"
                    }
                    val first = item.blocks.firstOrNull()
                    val firstText = when (first) {
                        is Paragraph -> inline(first.runs)
                        is Heading -> inline(first.runs)
                        else -> ""
                    }
                    sb.append(indent).append(bullet).append(' ').append(firstText).append('\n')
                    val rest = if (first is Paragraph || first is Heading) item.blocks.drop(1) else item.blocks
                    for (child in rest) {
                        val sub = StringBuilder()
                        block(child, sub, "$indent   ", images, nextImage)
                        sb.append(sub.toString().trimEnd()).append('\n')
                    }
                }
                sb.append('\n')
            }
            is Table -> table(b, sb, indent)
            is Picture -> {
                val alt = b.caption?.runs?.plainText() ?: b.label ?: "picture"
                val img = b.image
                if (img != null) {
                    val path = nextImage()
                    images[path] = img.png
                    sb.append(indent).append("![").append(escape(alt)).append("](").append(path).append(")\n\n")
                } else {
                    sb.append(indent).append("<!-- picture: ").append(b.label ?: "").append(" -->\n\n")
                }
                b.caption?.let { sb.append(indent).append(inline(it.runs)).append("\n\n") }
                b.description?.let { sb.append(indent).append("> ").append(it).append("\n\n") }
            }
            is Formula -> {
                if (b.latex.isNotBlank()) sb.append(indent).append("$$\n").append(b.latex).append("\n$$\n\n")
                b.caption?.let { sb.append(indent).append(inline(it.runs)).append("\n\n") }
            }
            is Code -> {
                b.caption?.let { sb.append(indent).append(inline(it.runs)).append("\n\n") }
                sb.append(indent).append("```").append(b.language?.lowercase() ?: "").append('\n')
                sb.append(b.text).append("\n").append(indent).append("```\n\n")
            }
        }
    }

    private fun table(t: Table, sb: StringBuilder, indent: String) {
        t.caption?.let { sb.append(indent).append(inline(it.runs)).append("\n\n") }
        val grid = Array(t.rows) { Array(t.cols) { "" } }
        for (c in t.cells) grid[c.row][c.col] = inline(c.runs).replace("|", "\\|").replace("\n", " ")
        fun row(cells: Array<String>) = cells.joinToString(" | ", "$indent| ", " |\n")
        sb.append(row(grid[0]))
        sb.append(indent).append("|").append(" --- |".repeat(t.cols)).append('\n')
        for (r in 1 until t.rows) sb.append(row(grid[r]))
        sb.append('\n')
    }

    private fun inline(runs: List<Run>): String = buildString {
        for (r in runs) {
            // Markdown emphasis fails when the marker touches a space ("**word **"), so wrap only the core.
            val lead = r.text.takeWhile { it == ' ' }
            val trail = r.text.takeLastWhile { it == ' ' }
            val core = r.text.trim(' ')
            if (core.isEmpty()) { append(r.text); continue }
            var t = when {
                r.formula -> "$$core$"
                r.code -> "`$core`"
                else -> escape(core)
            }
            if (r.bold) t = "**$t**"
            if (r.italic) t = "*$t*"
            if (r.strike) t = "~~$t~~"
            if (r.underline) t = "<u>$t</u>"
            if (r.superscript) t = "<sup>$t</sup>"
            if (r.subscript) t = "<sub>$t</sub>"
            append(lead).append(t).append(trail)
        }
    }

    private companion object {
        val BULLETS = setOf("•", "-", "*", "–", "◦", "▪", "·", "●", "○", "■")
    }

    private fun escape(s: String): String = s.replace("\\", "\\\\").replace("*", "\\*").replace("_", "\\_")
        .replace("`", "\\`").replace("<", "&lt;")
}
