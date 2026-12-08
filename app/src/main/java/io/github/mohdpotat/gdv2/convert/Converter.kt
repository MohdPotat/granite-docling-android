package io.github.mohdpotat.gdv2.convert

import android.content.Context
import android.net.Uri
import io.github.mohdpotat.gdv2.doc.Document
import io.github.mohdpotat.gdv2.doc.Formula
import io.github.mohdpotat.gdv2.doc.Page
import io.github.mohdpotat.gdv2.doc.Picture
import io.github.mohdpotat.gdv2.doclang.DocLangParser
import io.github.mohdpotat.gdv2.engine.EngineHost
import io.github.mohdpotat.gdv2.engine.NativeEngine
import io.github.mohdpotat.gdv2.pdf.PdfPages
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** PDF -> rendered pages -> Granite Docling V2 -> DocLang -> Document (with cropped pictures). */
class Converter(private val context: Context) {

    data class Options(
        val maxTokens: Int = 8192,
        val renderDpi: Float = 144f,   // the resolution IBM recommends for this model
        val maxRenderSide: Int = 2400,
        val cropDpi: Float = 200f,     // pictures copied into the DOCX
        val prompt: String = "<doclang>",
        val maxPages: Int = Int.MAX_VALUE,
    )

    class PageResult(val index: Int, val stats: NativeEngine.Stats, val renderMs: Long, val cropMs: Long, val error: String?)

    sealed interface Event {
        data class Started(val pages: Int) : Event
        data class PageStarted(val index: Int, val total: Int) : Event
        data class Tokens(val index: Int, val generated: Int) : Event
        data class PageDone(val index: Int, val total: Int, val result: PageResult) : Event
    }

    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        NativeEngine.cancel()
    }

    suspend fun convert(uri: Uri, title: String, options: Options, onEvent: (Event) -> Unit): Pair<Document, List<PageResult>> =
        withContext(EngineHost.dispatcher) {
            cancelled = false
            val job = coroutineContext[kotlinx.coroutines.Job]
            val pages = ArrayList<Page>()
            val results = ArrayList<PageResult>()
            PdfPages(context, uri).use { pdf ->
                val total = minOf(pdf.count, options.maxPages)
                onEvent(Event.Started(total))
                for (i in 0 until total) {
                    coroutineContext.ensureActive()
                    if (cancelled) break
                    onEvent(Event.PageStarted(i, total))
                    val (page, result) = pdf.withPage(i) { p ->
                        val t0 = System.nanoTime()
                        val bmp = PdfPages.render(p, options.renderDpi, options.maxRenderSide)
                        val renderMs = (System.nanoTime() - t0) / 1_000_000
                        val doclang = try {
                            NativeEngine.convert(bmp, options.maxTokens, options.prompt) { n ->
                                onEvent(Event.Tokens(i, n))
                                !cancelled && job?.isActive != false
                            }
                        } finally {
                            bmp.recycle()
                        }
                        val stats = NativeEngine.lastStats()
                        val error = if (doclang == null) NativeEngine.lastError() else null
                        val blocks = if (doclang != null) DocLangParser.parsePage(doclang) else emptyList()

                        // Copy pictures (and formulas, which Word can't show as LaTeX) from the PDF at higher DPI.
                        val t1 = System.nanoTime()
                        for (b in blocks) {
                            val box = b.bbox ?: continue
                            when (b) {
                                is Picture -> b.image = PdfPages.crop(p, box, options.cropDpi)
                                is Formula -> b.image = PdfPages.crop(p, box, options.cropDpi)
                                else -> {}
                            }
                        }
                        val cropMs = (System.nanoTime() - t1) / 1_000_000
                        Page(i, p.width.toFloat(), p.height.toFloat(), blocks, doclang ?: "") to
                            PageResult(i, stats, renderMs, cropMs, error)
                    }
                    pages += page
                    results += result
                    onEvent(Event.PageDone(i, total, result))
                }
            }
            Document(title, pages).mergeThreads() to results
        }
}
