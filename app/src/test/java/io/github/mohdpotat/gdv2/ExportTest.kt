package io.github.mohdpotat.gdv2

import io.github.mohdpotat.gdv2.doc.Document
import io.github.mohdpotat.gdv2.doc.Image
import io.github.mohdpotat.gdv2.doc.Page
import io.github.mohdpotat.gdv2.doc.Picture
import io.github.mohdpotat.gdv2.doclang.DocLangParser
import io.github.mohdpotat.gdv2.export.DocxExporter
import io.github.mohdpotat.gdv2.export.MarkdownExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

class ExportTest {

    private fun fixture(name: String) = javaClass.getResource("/fixtures/$name")!!.readText()

    /** The sample document as the app would build it: A4 pages, the chart attached as the picture's image. */
    private fun sampleDoc(): Document {
        val pages = listOf("sample_p1.doclang", "sample_p2.doclang").mapIndexed { i, f ->
            val text = fixture(f)
            Page(i, 595.3f, 841.9f, DocLangParser.parsePage(text), text)
        }
        val chart = File("../samples/chart.png")
        val png = chart.readBytes()
        // width and height sit big-endian at bytes 16..23 of the PNG IHDR chunk
        fun be32(o: Int) = (0 until 4).fold(0) { acc, k -> (acc shl 8) or (png[o + k].toInt() and 0xff) }
        pages[1].blocks.filterIsInstance<Picture>().single().image = Image(png, be32(16), be32(20))
        return Document("Quarterly Field Report", pages).mergeThreads()
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                out[e.name] = z.readBytes()
            }
        }
        return out
    }

    private fun outDir() = File("build/test-output").apply { mkdirs() }

    @Test
    fun docxIsWellFormedAndKeepsStructure() {
        val bytes = DocxExporter().export(sampleDoc())
        File(outDir(), "sample.docx").writeBytes(bytes)
        val parts = unzip(bytes)
        for (name in listOf(
            "[Content_Types].xml", "_rels/.rels", "word/document.xml", "word/styles.xml",
            "word/_rels/document.xml.rels", "word/settings.xml", "docProps/core.xml", "docProps/app.xml", "word/media/image1.png",
        )) assertTrue("missing $name", name in parts)

        // every XML part parses
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        for ((name, data) in parts) if (name.endsWith(".xml") || name.endsWith(".rels")) {
            dbf.newDocumentBuilder().parse(ByteArrayInputStream(data))
        }

        val xml = parts["word/document.xml"]!!.toString(Charsets.UTF_8)
        assertTrue("A4 page size", "<w:pgSz w:w=\"11906\" w:h=\"16838\"/>" in xml)
        assertEquals("one page break between the two PDF pages", 1, Regex("w:type=\"page\"").findAll(xml).count())
        assertEquals(4 + 2, Regex("<w:pStyle w:val=\"Heading2\"/>").findAll(xml).count())
        assertTrue("column merge", "<w:gridSpan w:val=\"2\"/>" in xml)
        assertTrue("row merge", "<w:vMerge w:val=\"restart\"/>" in xml)
        assertTrue("header row repeats", "<w:tblHeader/>" in xml)
        // The PDF title is 20 pt (samples/sample.html); its box height gives 40 half-points.
        assertTrue(
            "title centred, 20 pt",
            "Heading2\"/><w:jc w:val=\"center\"/></w:pPr><w:r><w:rPr><w:sz w:val=\"40\"/><w:szCs w:val=\"40\"/></w:rPr><w:t xml:space=\"preserve\">Quarterly" in xml,
        )
        assertTrue("picture embedded", "r:embed=\"rIdImg1\"" in xml)
        assertTrue("list marker kept", ">1.</w:t></w:r>" in xml || ">1.</w:t><w:tab/>" in xml || "1.</w:t><w:tab/>" in xml)
        assertTrue(parts["word/_rels/document.xml.rels"]!!.toString(Charsets.UTF_8).contains("Target=\"media/image1.png\""))
    }

    @Test
    fun markdownExport() {
        val bundle = MarkdownExporter().export(sampleDoc())
        File(outDir(), "sample.md").writeText(bundle.markdown)
        val md = bundle.markdown
        assertTrue(md.contains("## Quarterly Field Report\n"))
        assertTrue(md.contains("1. Reopen the coastal loading dock before the spring season.\n"))
        assertTrue(md.contains("- Fuel prices may rise again.\n"))
        assertTrue(md.contains("| Region | First half |  | Second half |  |\n| --- | --- | --- | --- | --- |\n"))
        assertTrue(md.contains("| North | 7 | 11 | 9 | 15 |"))
        assertTrue(md.contains("![Figure 1: Orders per quarter, all regions.](images/p2_1.png)"))
        assertTrue(md.contains("$$\ng=(Q4-Q1)/Q1=(24-12)/12=1.0\n$$"))
        val zip = unzip(bundle.toZip())
        assertEquals(setOf("document.md", "images/p2_1.png"), zip.keys)
    }

    @Test
    fun xmlEscapingDropsInvalidCharacters() {
        assertEquals("a &lt;b&gt; &amp; &quot;c&quot; 😀 d", DocxExporter.esc("a <b> & \"c\" 😀\u0001 d\uD800"))
    }
}
