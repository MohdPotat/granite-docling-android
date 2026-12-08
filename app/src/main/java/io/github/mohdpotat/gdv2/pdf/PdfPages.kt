package io.github.mohdpotat.gdv2.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.mohdpotat.gdv2.doc.BBox
import io.github.mohdpotat.gdv2.doc.Image
import java.io.ByteArrayOutputStream
import java.io.Closeable
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A PDF opened with Android's built-in PdfRenderer (PDFium). Not thread-safe: use from one thread. */
class PdfPages(context: Context, uri: Uri) : Closeable {
    private val pfd: ParcelFileDescriptor =
        context.contentResolver.openFileDescriptor(uri, "r") ?: throw IllegalArgumentException("cannot open $uri")
    private val renderer = try {
        PdfRenderer(pfd)
    } catch (e: Exception) {
        pfd.close()
        throw IllegalArgumentException("not a readable PDF (encrypted or damaged?): ${e.message}", e)
    }

    val count: Int get() = renderer.pageCount

    fun <T> withPage(index: Int, block: (PdfRenderer.Page) -> T): T = renderer.openPage(index).use(block)

    override fun close() {
        renderer.close()
        pfd.close()
    }

    companion object {
        /**
         * Renders a whole page on white at [dpi] (IBM recommends 144 for this model), with the longer side
         * capped at [maxSide] pixels. PdfRenderer leaves the background transparent, hence the white fill.
         */
        fun render(page: PdfRenderer.Page, dpi: Float, maxSide: Int): Bitmap {
            val scale = min(dpi / 72f, maxSide / max(page.width, page.height).toFloat())
            val w = max(1, (page.width * scale).roundToInt())
            val h = max(1, (page.height * scale).roundToInt())
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, Matrix().apply { setScale(scale, scale) }, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bmp
        }

        /** Renders only the [box] region (page fractions) at [dpi] and returns it as PNG, or null if too small. */
        fun crop(page: PdfRenderer.Page, box: BBox, dpi: Float, maxSide: Int = 3000): Image? {
            val pad = 0.004f
            val x0 = (box.x0 - pad).coerceIn(0f, 1f) * page.width
            val y0 = (box.y0 - pad).coerceIn(0f, 1f) * page.height
            val x1 = (box.x1 + pad).coerceIn(0f, 1f) * page.width
            val y1 = (box.y1 + pad).coerceIn(0f, 1f) * page.height
            val wPt = x1 - x0
            val hPt = y1 - y0
            if (wPt < 2f || hPt < 2f) return null
            val scale = min(dpi / 72f, maxSide / max(wPt, hPt))
            val w = max(1, (wPt * scale).roundToInt())
            val h = max(1, (hPt * scale).roundToInt())
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            val m = Matrix().apply { setScale(scale, scale); postTranslate(-x0 * scale, -y0 * scale) }
            page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
            bmp.recycle()
            return Image(bos.toByteArray(), w, h)
        }
    }
}
