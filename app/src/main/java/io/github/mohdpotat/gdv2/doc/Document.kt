package io.github.mohdpotat.gdv2.doc

/** Box on the page as fractions of page width/height, origin top-left. */
data class BBox(val x0: Float, val y0: Float, val x1: Float, val y1: Float) {
    val width: Float get() = x1 - x0
    val height: Float get() = y1 - y0
    val centerX: Float get() = (x0 + x1) / 2f
}

/** A styled piece of inline text. */
data class Run(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val superscript: Boolean = false,
    val subscript: Boolean = false,
    val code: Boolean = false,
    val formula: Boolean = false,
) {
    fun sameStyle(o: Run) = bold == o.bold && italic == o.italic && underline == o.underline && strike == o.strike &&
        superscript == o.superscript && subscript == o.subscript && code == o.code && formula == o.formula
}

fun List<Run>.plainText(): String = joinToString("") { it.text }

/** PNG bytes cropped from the rendered page. */
class Image(val png: ByteArray, val widthPx: Int, val heightPx: Int)

sealed class Block {
    abstract val bbox: BBox?
    /** DocLang <thread thread_id>: fragments of one element split across pages share this id. */
    open val threadId: String? get() = null
}

data class Heading(val level: Int, val runs: List<Run>, override val bbox: BBox?) : Block()

enum class ParaKind { TEXT, CAPTION, FOOTNOTE, PAGE_HEADER, PAGE_FOOTER }

data class Paragraph(
    val runs: List<Run>,
    val kind: ParaKind,
    override val bbox: BBox?,
    override val threadId: String? = null,
) : Block() {
    val isFurniture: Boolean get() = kind == ParaKind.PAGE_HEADER || kind == ParaKind.PAGE_FOOTER
}

data class ListItem(val marker: String?, val blocks: List<Block>)

data class ListBlock(
    val ordered: Boolean,
    val items: List<ListItem>,
    override val bbox: BBox?,
    override val threadId: String? = null,
) : Block()

data class TableCell(
    val row: Int,
    val col: Int,
    val rowSpan: Int,
    val colSpan: Int,
    val runs: List<Run>,
    val header: Boolean,
)

data class Table(
    val rows: Int,
    val cols: Int,
    val cells: List<TableCell>,
    val caption: Paragraph?,
    override val bbox: BBox?,
    override val threadId: String? = null,
) : Block() {
    /** Anchor cell covering (row, col), or null. */
    fun ownerAt(row: Int, col: Int): TableCell? =
        cells.firstOrNull { row >= it.row && row < it.row + it.rowSpan && col >= it.col && col < it.col + it.colSpan }

    /** Leading rows whose cells are all column headers. */
    val headerRows: Int
        get() {
            var n = 0
            for (r in 0 until rows) {
                val anchors = cells.filter { it.row == r }
                if (anchors.isNotEmpty() && anchors.all { it.header }) n++ else break
            }
            return n
        }
}

data class Picture(
    val label: String?,
    val caption: Paragraph?,
    val description: String?,
    override val bbox: BBox?,
    var image: Image? = null,
) : Block()

data class Formula(val latex: String, val caption: Paragraph?, override val bbox: BBox?, var image: Image? = null) : Block()

data class Code(
    val language: String?,
    val text: String,
    val caption: Paragraph?,
    override val bbox: BBox?,
    override val threadId: String? = null,
) : Block()

data class Page(
    val index: Int,
    val widthPt: Float,
    val heightPt: Float,
    val blocks: List<Block>,
    val doclang: String,
)

data class Document(val title: String, val pages: List<Page>) {

    /**
     * Joins elements that DocLang marks as one element split across pages (same thread_id):
     * the continuation is appended to the first fragment and removed from its page.
     */
    fun mergeThreads(): Document {
        val firstById = HashMap<String, Pair<Int, Int>>()  // thread id -> (page, block index) of the first fragment
        val pages = this.pages.map { it.blocks.toMutableList() }
        for ((p, blocks) in pages.withIndex()) {
            var i = 0
            while (i < blocks.size) {
                val id = blocks[i].threadId
                val first = id?.let { firstById[it] }
                if (id == null) { i++; continue }
                if (first == null) { firstById[id] = p to i; i++; continue }
                val merged = merge(pages[first.first][first.second], blocks[i])
                if (merged != null) {
                    pages[first.first][first.second] = merged
                    blocks.removeAt(i)
                } else {
                    i++
                }
            }
        }
        return copy(pages = this.pages.mapIndexed { p, page -> page.copy(blocks = pages[p]) })
    }

    private fun merge(a: Block, b: Block): Block? = when {
        a is Paragraph && b is Paragraph -> a.copy(runs = joinRuns(a.runs, b.runs))
        a is ListBlock && b is ListBlock -> a.copy(items = a.items + b.items)
        a is Code && b is Code -> a.copy(text = a.text + "\n" + b.text)
        a is Table && b is Table && a.cols == b.cols ->
            a.copy(rows = a.rows + b.rows, cells = a.cells + b.cells.map { it.copy(row = it.row + a.rows) })
        else -> null
    }

    private fun joinRuns(a: List<Run>, b: List<Run>): List<Run> {
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val last = a.last().text
        // A word hyphenated at the page end ("docu-" + "ment") joins without a space.
        val glue = if (last.endsWith("-") || last.endsWith(" ")) "" else " "
        return a.dropLast(1) + a.last().copy(text = last + glue) + b
    }
}
