package io.github.mohdpotat.gdv2

import io.github.mohdpotat.gdv2.doc.Document
import io.github.mohdpotat.gdv2.doc.Formula
import io.github.mohdpotat.gdv2.doc.Heading
import io.github.mohdpotat.gdv2.doc.ListBlock
import io.github.mohdpotat.gdv2.doc.Page
import io.github.mohdpotat.gdv2.doc.ParaKind
import io.github.mohdpotat.gdv2.doc.Paragraph
import io.github.mohdpotat.gdv2.doc.Picture
import io.github.mohdpotat.gdv2.doc.Table
import io.github.mohdpotat.gdv2.doc.plainText
import io.github.mohdpotat.gdv2.doclang.DocLangParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixtures are real Granite Docling V2 500M (Q4_K_M) output for samples/sample.pdf, pages rendered at 144 DPI. */
class DocLangParserTest {

    private fun fixture(name: String) = javaClass.getResource("/fixtures/$name")!!.readText()

    @Test
    fun page1_headingsParagraphsLists() {
        val blocks = DocLangParser.parsePage(fixture("sample_p1.doclang"))
        val headings = blocks.filterIsInstance<Heading>()
        assertEquals(
            listOf("Quarterly Field Report", "1. Summary", "2. Priorities", "3. Orders by region"),
            headings.map { it.runs.plainText() },
        )
        val title = headings[0]
        assertEquals(2, title.level)
        val box = title.bbox!!
        assertEquals(177f / 512, box.x0, 1e-4f)
        assertEquals(25f / 512, box.y0, 1e-4f)
        assertEquals(359f / 512, box.x1, 1e-4f)
        assertEquals(39f / 512, box.y1, 1e-4f)

        val lists = blocks.filterIsInstance<ListBlock>()
        assertEquals(2, lists.size)
        assertTrue(lists[0].ordered)
        assertEquals(listOf("1.", "2.", "3."), lists[0].items.map { it.marker })
        assertEquals(
            "Reopen the coastal loading dock before the spring season.",
            (lists[0].items[0].blocks.single() as Paragraph).runs.plainText(),
        )
        assertTrue(!lists[1].ordered)
        assertEquals(listOf(null, null), lists[1].items.map { it.marker })
        assertEquals(2, lists[1].items.size)

        val summary = blocks.filterIsInstance<Paragraph>().first { it.runs.plainText().startsWith("This report") }
        assertTrue(summary.runs.plainText().endsWith("during the second quarter."))
    }

    @Test
    fun page1_tableWithMergedHeader() {
        val t = DocLangParser.parsePage(fixture("sample_p1.doclang")).filterIsInstance<Table>().single()
        assertEquals(5, t.rows)
        assertEquals(5, t.cols)
        val region = t.ownerAt(1, 0)!!
        assertEquals("Region", region.runs.plainText())
        assertEquals(2, region.rowSpan)
        val firstHalf = t.ownerAt(0, 2)!!
        assertEquals("First half", firstHalf.runs.plainText())
        assertEquals(1, firstHalf.col)
        assertEquals(2, firstHalf.colSpan)
        assertEquals("Second half", t.ownerAt(0, 4)!!.runs.plainText())
        assertEquals("Q3", t.ownerAt(1, 3)!!.runs.plainText())
        assertEquals("15", t.ownerAt(2, 4)!!.runs.plainText())
        assertEquals("Inland", t.ownerAt(4, 0)!!.runs.plainText())
        assertEquals(2, t.headerRows)
        // every grid slot is covered by exactly one cell
        for (r in 0 until t.rows) for (c in 0 until t.cols) {
            assertEquals("slot $r,$c", 1, t.cells.count { r in it.row until it.row + it.rowSpan && c in it.col until it.col + it.colSpan })
        }
    }

    @Test
    fun page2_pictureFormula() {
        val blocks = DocLangParser.parsePage(fixture("sample_p2.doclang"))
        val pic = blocks.filterIsInstance<Picture>().single()
        assertEquals("bar_chart", pic.label)
        assertEquals("Figure 1: Orders per quarter, all regions.", pic.caption!!.runs.plainText())
        assertEquals(ParaKind.CAPTION, pic.caption!!.kind)
        assertEquals(60f / 512, pic.bbox!!.y0, 1e-4f)
        val f = blocks.filterIsInstance<Formula>().single()
        assertEquals("g=(Q4-Q1)/Q1=(24-12)/12=1.0", f.latex)
        // the caption is not repeated as its own paragraph
        assertTrue(blocks.filterIsInstance<Paragraph>().none { it.runs.plainText().startsWith("Figure 1") })
    }

    @Test
    fun inlineStylesEntitiesCdataAndEmoji() {
        val blocks = DocLangParser.parsePage(
            "<doclang><text><location value=\"10\"/><location value=\"10\"/><location value=\"100\"/><location value=\"20\"/>" +
                "A <bold>bold</bold> and <italic>it <bold>both</bold></italic> &amp; x<superscript>2</superscript> " +
                "<![CDATA[a < b]]> 😀 &#x263A;</text></doclang>",
        )
        val runs = (blocks.single() as Paragraph).runs
        assertEquals("A bold and it both & x2 a < b 😀 ☺", runs.plainText())
        assertTrue(runs.first { it.text == "bold" }.bold)
        val both = runs.first { it.text == "both" }
        assertTrue(both.bold && both.italic)
        assertTrue(runs.first { it.text == "2" }.superscript)
    }

    @Test
    fun truncatedAndMalformedOutputDoesNotThrow() {
        val cut = fixture("sample_p1.doclang").let { it.substring(0, it.length * 2 / 3) }
        val blocks = DocLangParser.parsePage(cut)
        assertTrue(blocks.isNotEmpty())
        // stray closing tags, a "<" in text, an unknown element and an orphan table merge token
        val odd = DocLangParser.parsePage(
            "<doclang></bold><text>3 < 4 and <weird>kept</weird></text><table><lcel/>x<fcel/>y<nl/><ucel/><fcel/>z</table>",
        )
        assertEquals("3 < 4 and kept", (odd[0] as Paragraph).runs.plainText())
        val t = odd[1] as Table
        assertEquals(2, t.rows)
        assertEquals(2, t.cols)
        assertEquals("x", t.ownerAt(0, 0)!!.runs.plainText())
        assertEquals("z", t.ownerAt(1, 1)!!.runs.plainText())
        // the orphan <lcel/> becomes a normal cell, and the <ucel/> under it merges into it
        assertEquals(2, t.ownerAt(1, 0)!!.rowSpan)
    }

    @Test
    fun furnitureAndFootnotes() {
        val blocks = DocLangParser.parsePage(
            "<doclang><page_header>Annual report</page_header><text><layer value=\"furniture\"/>p. 3</text>" +
                "<footnote>1 See annex.</footnote><page_footer>3</page_footer></doclang>",
        )
        val kinds = blocks.map { (it as Paragraph).kind }
        assertEquals(listOf(ParaKind.PAGE_HEADER, ParaKind.PAGE_HEADER, ParaKind.FOOTNOTE, ParaKind.PAGE_FOOTER), kinds)
    }

    @Test
    fun threadsMergeAcrossPages() {
        val p1 = DocLangParser.parsePage("<doclang><text><thread thread_id=\"t1\"/>The paragraph conti-</text></doclang>")
        val p2 = DocLangParser.parsePage(
            "<doclang><text><thread thread_id=\"t1\"/>nues here.</text><text>Next.</text></doclang>",
        )
        val doc = Document("d", listOf(Page(0, 595f, 842f, p1, ""), Page(1, 595f, 842f, p2, ""))).mergeThreads()
        assertEquals("The paragraph conti-nues here.", (doc.pages[0].blocks.single() as Paragraph).runs.plainText())
        assertEquals("Next.", (doc.pages[1].blocks.single() as Paragraph).runs.plainText())
    }

    @Test
    fun codeKeepsWhitespace() {
        val blocks = DocLangParser.parsePage(
            "<doclang><code><label value=\"Python\"/><content>def f():\n    return 1</content></code></doclang>",
        )
        val code = blocks.single() as io.github.mohdpotat.gdv2.doc.Code
        assertEquals("Python", code.language)
        assertEquals("def f():\n    return 1", code.text)
        assertNull(code.caption)
    }
}
