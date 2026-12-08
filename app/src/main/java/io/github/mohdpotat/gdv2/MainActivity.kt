package io.github.mohdpotat.gdv2

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import io.github.mohdpotat.gdv2.convert.Converter
import io.github.mohdpotat.gdv2.doc.Document
import io.github.mohdpotat.gdv2.engine.EngineHost
import io.github.mohdpotat.gdv2.engine.ModelFiles
import io.github.mohdpotat.gdv2.export.DocxExporter
import io.github.mohdpotat.gdv2.export.MarkdownExporter
import io.github.mohdpotat.gdv2.pdf.PdfPages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var modelStatus: TextView
    private lateinit var modelProgress: LinearProgressIndicator
    private lateinit var btnModel: MaterialButton
    private lateinit var switchGpu: MaterialSwitch
    private lateinit var threadsLabel: TextView
    private lateinit var threads: Slider
    private lateinit var btnPick: MaterialButton
    private lateinit var pdfInfo: TextView
    private lateinit var btnConvert: MaterialButton
    private lateinit var convertProgress: LinearProgressIndicator
    private lateinit var convertStatus: TextView
    private lateinit var btnSaveDocx: MaterialButton
    private lateinit var btnSaveMd: MaterialButton
    private lateinit var btnSaveRaw: MaterialButton
    private lateinit var logView: TextView

    private val converter by lazy { Converter(applicationContext) }
    private var pdfUri: Uri? = null
    private var pdfName: String = "document"
    private var result: Document? = null
    private var job: Job? = null
    private var running = false  // job.isActive is still true inside the job's own finally block

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { setPdf(it) } }
    private val saveDocx = registerForActivityResult(ActivityResultContracts.CreateDocument(MIME_DOCX)) { uri ->
        uri?.let { save(it) { doc -> DocxExporter().export(doc) } }
    }
    private val saveMd = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        uri?.let { save(it) { doc -> MarkdownExporter().export(doc).toZip() } }
    }
    private val saveRaw = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        uri?.let { save(it) { doc -> rawDocLang(doc).toByteArray() } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        modelStatus = findViewById(R.id.modelStatus)
        modelProgress = findViewById(R.id.modelProgress)
        btnModel = findViewById(R.id.btnModel)
        switchGpu = findViewById(R.id.switchGpu)
        threadsLabel = findViewById(R.id.threadsLabel)
        threads = findViewById(R.id.threads)
        btnPick = findViewById(R.id.btnPick)
        pdfInfo = findViewById(R.id.pdfInfo)
        btnConvert = findViewById(R.id.btnConvert)
        convertProgress = findViewById(R.id.convertProgress)
        convertStatus = findViewById(R.id.convertStatus)
        btnSaveDocx = findViewById(R.id.btnSaveDocx)
        btnSaveMd = findViewById(R.id.btnSaveMd)
        btnSaveRaw = findViewById(R.id.btnSaveRaw)
        logView = findViewById(R.id.log)

        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        threads.valueTo = cores.toFloat().coerceAtLeast(2f)
        threads.value = minOf(6, cores).toFloat().coerceAtLeast(1f)
        threadsLabel.text = "CPU threads: ${threads.value.toInt()}"
        threads.addOnChangeListener { _, v, _ -> threadsLabel.text = "CPU threads: ${v.toInt()}" }

        btnModel.setOnClickListener { fetchModel() }
        btnPick.setOnClickListener { pickPdf.launch(arrayOf("application/pdf")) }
        btnConvert.setOnClickListener { if (running) stop() else startConversion(automation = null) }
        btnSaveDocx.setOnClickListener { saveDocx.launch("$pdfName.docx") }
        btnSaveMd.setOnClickListener { saveMd.launch("$pdfName.md.zip") }
        btnSaveRaw.setOnClickListener { saveRaw.launch("$pdfName.doclang.txt") }

        refreshModelStatus()
        lifecycleScope.launch {
            val devices = EngineHost.init(applicationContext)
            log("Devices:\n" + devices.trimEnd())
            switchGpu.isEnabled = EngineHost.hasGpu
            switchGpu.isChecked = EngineHost.hasGpu
            if (!EngineHost.hasGpu) switchGpu.text = "Use GPU (no OpenCL GPU found, CPU only)"
            handleIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    // ------------------------------------------------------------------ model

    private fun refreshModelStatus() {
        val mb = (ModelFiles.totalBytes + 500_000) / 1_000_000
        if (ModelFiles.ready(this)) {
            modelStatus.text = "Granite Docling V2 500M (Q4_K_M + F16 vision), $mb MB, ready."
            btnModel.visibility = View.GONE
        } else {
            val present = ModelFiles.ALL.all { ModelFiles.file(this, it).length() == it.size }
            modelStatus.text = if (present) {
                "Model files found, not yet verified."
            } else {
                "Not downloaded ($mb MB from Hugging Face). Or copy both files with adb into\n" +
                    ModelFiles.dir(this).path
            }
            btnModel.text = if (present) "Verify model" else "Download model ($mb MB)"
            btnModel.visibility = View.VISIBLE
        }
        updateButtons()
    }

    private fun fetchModel() {
        btnModel.isEnabled = false
        modelProgress.visibility = View.VISIBLE
        modelProgress.isIndeterminate = false
        lifecycleScope.launch {
            try {
                ModelFiles.fetch(applicationContext) { done, total, status ->
                    runOnUiThread {
                        modelProgress.setProgressCompat((done * 1000 / total).toInt(), false)
                        modelProgress.max = 1000
                        modelStatus.text = "$status: ${done / 1_000_000} / ${total / 1_000_000} MB"
                    }
                }
            } catch (e: Exception) {
                log("Model download failed: ${e.message}")
                modelStatus.text = "Download failed: ${e.message}"
            } finally {
                btnModel.isEnabled = true
                modelProgress.visibility = View.GONE
                refreshModelStatus()
            }
        }
    }

    // ------------------------------------------------------------------ PDF

    private fun setPdf(uri: Uri) {
        pdfUri = uri
        pdfName = displayName(uri)?.removeSuffix(".pdf")?.removeSuffix(".PDF") ?: "document"
        result = null
        lifecycleScope.launch {
            val pages = withContext(EngineHost.dispatcher) {
                runCatching { PdfPages(applicationContext, uri).use { it.count } }
            }
            pdfInfo.text = pages.fold({ "$pdfName.pdf, $it pages" }, { "Cannot open PDF: ${it.message}" })
            if (pages.isFailure) pdfUri = null
            updateButtons()
        }
    }

    private fun displayName(uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    private fun updateButtons() {
        btnConvert.isEnabled = running || (pdfUri != null && ModelFiles.ready(this))
        btnConvert.text = if (running) "Stop" else "Convert"
        btnPick.isEnabled = !running
        val done = result != null && !running
        btnSaveDocx.isEnabled = done
        btnSaveMd.isEnabled = done
        btnSaveRaw.isEnabled = done
    }

    // ------------------------------------------------------------------ conversion

    private class Automation(val outDir: File, val maxPages: Int, val maxTokens: Int)

    private fun startConversion(automation: Automation?) {
        val uri = pdfUri ?: return
        if (running) return
        running = true
        result = null
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        convertProgress.visibility = View.VISIBLE
        convertProgress.max = 1000
        job = lifecycleScope.launch {
            val t0 = System.currentTimeMillis()
            try {
                val wantGpu = switchGpu.isChecked && EngineHost.hasGpu
                val nThreads = threads.value.toInt()
                convertStatus.text = "Loading model (${if (wantGpu) "GPU" else "CPU"}, $nThreads threads)…"
                var err = EngineHost.load(applicationContext, wantGpu, nThreads)
                if (err != null && wantGpu) {
                    log("GPU load failed ($err), retrying on CPU")
                    err = EngineHost.load(applicationContext, false, nThreads)
                }
                if (err != null) throw IllegalStateException(err)
                val tLoad = System.currentTimeMillis() - t0
                log("Model loaded in $tLoad ms on ${if (EngineHost.loadedWithGpu == true) "GPU" else "CPU"}")

                val opts = Converter.Options(
                    maxPages = automation?.maxPages ?: Int.MAX_VALUE,
                    maxTokens = automation?.maxTokens ?: 8192,
                )
                val (doc, pages) = converter.convert(uri, pdfName, opts) { ev -> runOnUiThread { onEvent(ev) } }
                result = doc
                val total = System.currentTimeMillis() - t0
                val failed = pages.count { it.error != null }
                convertStatus.text = String.format(Locale.US, "Done: %d pages in %.1f s%s", pages.size, total / 1000.0,
                    if (failed > 0) ", $failed failed" else "")
                log(convertStatus.text.toString())
                automation?.let { writeAutomationOutputs(it, doc, pages, tLoad, total) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                convertStatus.text = "Stopped."
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "conversion failed", e)
                convertStatus.text = "Failed: ${e.message}"
                log("Failed: ${e.message}")
                automation?.let { Log.i(TAG, "GDV2_DONE {\"ok\":false,\"error\":\"${e.message?.replace("\"", "'")}\"}") }
            } finally {
                running = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                convertProgress.visibility = View.GONE
                updateButtons()
            }
        }
        updateButtons()
    }

    private fun stop() {
        converter.cancel()
        convertStatus.text = "Stopping after the current token…"
    }

    private fun onEvent(ev: Converter.Event) {
        when (ev) {
            is Converter.Event.Started -> log("Converting ${ev.pages} pages")
            is Converter.Event.PageStarted -> {
                convertStatus.text = "Page ${ev.index + 1}/${ev.total}: reading the page image…"
                convertProgress.setProgressCompat(ev.index * 1000 / ev.total, true)
            }
            is Converter.Event.Tokens -> convertStatus.text = "Page ${ev.index + 1}: ${ev.generated} tokens written"
            is Converter.Event.PageDone -> {
                convertProgress.setProgressCompat((ev.index + 1) * 1000 / ev.total, true)
                val r = ev.result
                val s = r.stats
                val line = if (r.error != null) "p${ev.index + 1}: ERROR ${r.error}" else String.format(
                    Locale.US, "p%d: image+prompt %.1f s (%d img tok) | %d tok in %.1f s (%.1f tok/s)%s",
                    ev.index + 1, s.promptMs / 1000, s.imageTokens, s.generatedTokens, s.generateMs / 1000,
                    s.tokensPerSecond, if (s.truncated) " | TRUNCATED" else "",
                )
                log(line)
                Log.i(TAG, String.format(Locale.US,
                    "GDV2_PAGE {\"page\":%d,\"render_ms\":%d,\"prompt_ms\":%.0f,\"image_tokens\":%d,\"gen_tokens\":%d,\"gen_ms\":%.0f,\"crop_ms\":%d,\"truncated\":%b,\"error\":%s}",
                    ev.index + 1, r.renderMs, s.promptMs, s.imageTokens, s.generatedTokens, s.generateMs, r.cropMs,
                    s.truncated, if (r.error == null) "null" else "\"${r.error.replace("\"", "'")}\""))
            }
        }
    }

    // ------------------------------------------------------------------ saving

    private fun save(uri: Uri, build: (Document) -> ByteArray) {
        val doc = result ?: return
        lifecycleScope.launch {
            try {
                val bytes = withContext(Dispatchers.Default) { build(doc) }
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("cannot write $uri")
                }
                log("Saved ${bytes.size / 1024} KB")
            } catch (e: Exception) {
                log("Save failed: ${e.message}")
            }
        }
    }

    private fun rawDocLang(doc: Document): String =
        doc.pages.joinToString("\n") { "<!-- page ${it.index + 1} -->\n${it.doclang}" }

    // ------------------------------------------------------------------ adb batch mode

    /**
     * Opening a PDF from another app converts it interactively. For benchmarks, adb can drive a whole run:
     *   adb shell am start -n io.github.mohdpotat.gdv2/.MainActivity --es pdf /sdcard/Android/data/io.github.mohdpotat.gdv2/files/in.pdf \
     *       --ez gpu true --ei threads 6 --ei pages 3
     * Results land in files/out/ and per-page timings in logcat (tag gdv2, lines GDV2_PAGE / GDV2_DONE).
     */
    private fun handleIntent(intent: Intent?) {
        intent ?: return
        val path = intent.getStringExtra("pdf")
        if (path != null) {
            if (!ModelFiles.ready(this)) {
                lifecycleScope.launch {
                    log("Batch mode: verifying model files")
                    runCatching { ModelFiles.fetch(applicationContext) { _, _, _ -> } }
                        .onFailure { Log.i(TAG, "GDV2_DONE {\"ok\":false,\"error\":\"model: ${it.message}\"}"); return@launch }
                    refreshModelStatus()
                    runBatch(intent, path)
                }
            } else {
                runBatch(intent, path)
            }
            return
        }
        if (intent.action == Intent.ACTION_VIEW) intent.data?.let { setPdf(it) }
    }

    private fun runBatch(intent: Intent, path: String) {
        if (intent.hasExtra("gpu")) switchGpu.isChecked = intent.getBooleanExtra("gpu", true) && EngineHost.hasGpu
        if (intent.hasExtra("threads")) threads.value = intent.getIntExtra("threads", 6).toFloat().coerceIn(threads.valueFrom, threads.valueTo)
        val file = File(path)
        pdfUri = Uri.fromFile(file)
        pdfName = file.nameWithoutExtension
        pdfInfo.text = file.name
        val out = File(getExternalFilesDir(null), "out").apply { mkdirs() }
        startConversion(Automation(out, intent.getIntExtra("pages", Int.MAX_VALUE), intent.getIntExtra("maxTokens", 8192)))
    }

    private suspend fun writeAutomationOutputs(a: Automation, doc: Document, pages: List<Converter.PageResult>, loadMs: Long, totalMs: Long) {
        withContext(Dispatchers.Default) {
            File(a.outDir, "$pdfName.docx").writeBytes(DocxExporter().export(doc))
            File(a.outDir, "$pdfName.md.zip").writeBytes(MarkdownExporter().export(doc).toZip())
            File(a.outDir, "$pdfName.doclang.txt").writeText(rawDocLang(doc))
        }
        Log.i(TAG, String.format(Locale.US, "GDV2_DONE {\"ok\":true,\"pages\":%d,\"load_ms\":%d,\"total_ms\":%d,\"gpu\":%b,\"out\":\"%s\"}",
            pages.size, loadMs, totalMs, EngineHost.loadedWithGpu == true, a.outDir.path))
    }

    private fun log(s: String) {
        Log.i(TAG, s)
        logView.append(s + "\n")
    }

    companion object {
        private const val TAG = "gdv2"
        private const val MIME_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    }
}
