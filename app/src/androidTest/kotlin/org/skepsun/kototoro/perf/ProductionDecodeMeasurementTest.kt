package org.skepsun.kototoro.perf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.IntRect
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.SingletonImageLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.reader.core.IntSize
import org.skepsun.kototoro.reader.core.PageId
import org.skepsun.kototoro.reader.image.KototoroImagePipelineAdapter
import org.skepsun.kototoro.reader.image.ReaderImageAsset
import org.skepsun.kototoro.reader.image.ReaderImageLoadState
import org.skepsun.kototoro.reader.ui.compose.ComposeReaderImagePipeline
import org.skepsun.kototoro.reader.ui.compose.ComposeReaderImageState
import org.skepsun.kototoro.reader.ui.pager.ReaderPage
import java.io.BufferedOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Measures the **production decode path** on a device, not a stand-in for it.
 *
 * ## What is real here and what is substituted
 *
 * Real: `KototoroImagePipelineAdapter` itself, the class the reader builds every page through. That
 * means `DecodePlanner` runs and its LOD decision is exercised, `ImageRequest.size(...)` is applied
 * through the same code, Coil's real loader decodes, and the published asset is the same
 * `ReaderImageAsset.ComposeImage` a reader would draw.
 *
 * Substituted, and why it is honest to substitute them:
 *  - `composePipeline` — normally the `PageLoader`-backed implementation. Here a stub that reports
 *    "original ready" with the local URL and records `onImageDecoded(width, height)`. This is the
 *    *download* half, which this measurement deliberately does not touch: what is under test is what
 *    happens after a page has a URL.
 *  - `pageLookup` — normally the reader's page list. Here it returns one `ReaderPage` per generated
 *    page, with a localhost URL. `ReaderPage` is a plain data class, so nothing is faked.
 *
 * Not covered, stated so it cannot be over-read: fetching from a real source, the disk cache, the
 * super-resolution controller, and tile-mode pages (these pages take the single-bitmap path because
 * their decoded size fits the working set).
 *
 * ## Why the bitmap size is exact
 *
 * The adapter publishes a software bitmap (the request never asks for `HARDWARE`, and Coil's default
 * is not used because the plan's verdict is only acted on when the renderer has reported its limits).
 * `allocationByteCount` on a software bitmap is exact, which makes "did the decode honour the target
 * size" a yes/no question rather than an estimate. If a future change starts publishing hardware
 * bitmaps, `asAndroidBitmap()` + `allocationByteCount` will throw or return 0 — that failure is
 * visible on purpose, because a hardware bitmap's cost lives in GPU memory and cannot be read here.
 */
@RunWith(AndroidJUnit4::class)
class ProductionDecodeMeasurementTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val pages = listOf(
        PageSpec("1600x2400", 1600, 2400),
        PageSpec("3000x4500", 3000, 4500),
        PageSpec("6000x9000", 6000, 9000),
    )

    private val iterations = 5

    @Test
    fun productionDecodePathCostPerPage() = runBlocking {
        try {
            measureOnce()
        } catch (error: Throwable) {
            reportFailure(error)
        }
    }

    private suspend fun measureOnce() {
        log("start: production decode path, iterations=$iterations")
        val workDir = File(context.cacheDir, "production-decode").apply { mkdirs() }
        pages.forEach { spec ->
            val file = File(workDir, "page_${spec.name}.jpg")
            if (!file.exists() || file.length() == 0L) writePageJpeg(spec, file)
            spec.file = file
            log("page ${spec.name}: ${file.length()} bytes")
        }
        // The test application is HiltTestApplication, which is NOT a SingletonImageLoader.Factory, so
        // SingletonImageLoader.get() throws here. Try it anyway - if a future Hilt test setup installs the
        // app's loader, that is the more faithful configuration - and otherwise build a real one. Which was
        // used is written into the JSON, because a measurement has to say what it measured.
        val loaderSelection = imageLoaderOrNull()
        log("image loader: ${loaderSelection.origin}")
        val server = ProductionLocalImageServer(pages.map { it.file!! })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val recorded = HashMap<Long, Pair<Int, Int>>()
        val rows = ArrayList<Row>()

        try {
            pages.forEachIndexed { index, spec ->
                val url = server.urlFor(spec.file!!.name)
                val pageId = PageId(index + 1L)
                val page = readerPage(pageId, url, index)
                val stub = StubPipeline(MeasurementContentProvider.uriFor(spec.file!!)) { w, h ->
                    recorded[pageId.value] = w to h
                }
                val adapter = KototoroImagePipelineAdapter(
                    context = context,
                    composePipeline = stub,
                    imageLoader = loaderSelection.loader,
                    scope = scope,
                    // 1080x1920 is the viewport the review's numbers are quoted against; the planner
                    // turns it into the requested decode size, so this is the variable under test.
                    viewportSizeProvider = { IntSize(1080, 1920) },
                    pageLookup = { id -> if (id == pageId) page else null },
                )

                // Warm-up: first acquisition pays class loading, codec init and thread-pool creation.
                // Its bitmap is NOT recycled: the adapter keeps it in the memory cache, and recycling a
                // cached bitmap is how an earlier version of this harness measured 1-2 ms recoveries
                // that were never decodes, and reported bytes = 0 for a recycled allocation.
                val warm = adapter.retryAsset(pageId)
                if (warm == null) {
                    // The adapter never throws for a page it cannot load: it records Failed(cause) and
                    // returns null, so "no asset" on its own says nothing. The cause is the finding.
                    val failure = adapter.loadStates.value[pageId]
                    log("warm-up ${spec.name}: null, load state = $failure")
                    throw IllegalStateException(
                        "${spec.name}: the production adapter could not load the page: $failure",
                        (failure as? ReaderImageLoadState.Failed)?.cause,
                    )
                }
                log("warm-up ${spec.name}: ${describe(warm)}")

                val times = ArrayList<Long>(iterations)
                var width = 0
                var height = 0
                var bytes = 0L
                var kind = ""
                var cacheHits = 0
                repeat(iterations) {
                    val started = System.nanoTime()
                    val asset = adapter.retryAsset(pageId) ?: error("no asset for ${spec.name}")
                    val elapsed = System.nanoTime() - started
                    // A warm asset that comes back in well under a millisecond is a cache hit, not a
                    // decode. Counting them keeps "median delay" from being quoted as "decode cost".
                    if (elapsed < 1_000_000L) cacheHits++
                    times += elapsed / 1_000_000L
                    val measured = measure(asset)
                    width = measured.width
                    height = measured.height
                    bytes = measured.bytes
                    kind = measured.kind
                }
                log(
                    "${spec.name}: ${kind} ${width}x${height} ${bytes}B " +
                        "median=${median(times)}ms decoded_reported=${recorded[pageId.value]}",
                )
                rows += Row(
                    page = spec.name,
                    assetKind = kind,
                    medianMillis = median(times),
                    width = width,
                    height = height,
                    bytes = bytes,
                    decodedReportedWidth = recorded[pageId.value]?.first ?: 0,
                    decodedReportedHeight = recorded[pageId.value]?.second ?: 0,
                    cacheHits = cacheHits,
                )
                adapter.close()
            }
        } finally {
            server.close()
            scope.cancel()
        }

        val json = toJson(rows, loaderSelection.origin)
        val out = File(outputDir(), "production-decode.json")
        out.writeText(json)
        log("wrote ${out.absolutePath} (${out.length()} bytes)")
    }

    /**
     * The app's own loader when the test graph exposes it, otherwise a default Coil loader.
     *
     * The default is a real loader: same decoders, same size logic, same memory policy. What it lacks is
     * the app's custom components (region decoder, interceptors), so a measurement taken with it answers
     * "does the planner's size reach the decoder" and not "does the app's full pipeline cost X". The
     * selection is recorded so the two can never be confused after the fact.
     */
    /**
     * Everything the harness writes goes to internal storage on purpose.
     *
     * `getExternalFilesDir()` returns null on the ATD image, and when it does not, the directory is
     * deleted together with the package, which is how an earlier run collected nothing at all. Internal
     * files survive until the next uninstall and are readable through `run-as`, which is all a CI job
     * needs.
     */
    private fun outputDir(): File = context.filesDir.apply { mkdirs() }

    /** Appends a line to a progress log, so a run that dies mid-way still says how far it got. */
    private fun log(line: String) {
        println(line)
        runCatching {
            File(outputDir(), "measure-progress.log").appendText(line + "\n")
        }
    }

    /** Writes a failure where a person can read it, then rethrows so the run is visibly red. */
    private fun reportFailure(error: Throwable) {
        runCatching {
            File(outputDir(), "measure-error.txt").writeText(
                error.stackTraceToString(),
            )
        }
        throw error
    }

    private fun imageLoaderOrNull(): LoaderSelection = runCatching {
        LoaderSelection(SingletonImageLoader.get(context), "singleton(app)")
    }.getOrElse {
        LoaderSelection(ImageLoader.Builder(context).build(), "built_default(coil)")
    }

    private data class LoaderSelection(val loader: ImageLoader, val origin: String)

    /** Releases what the asset holds, so one iteration's peak is not carried into the next. */
    private fun releaseAsset(asset: ReaderImageAsset) {
        when (asset) {
            is ReaderImageAsset.ComposeImage -> {
                val bitmap = asset.imageBitmap.asAndroidBitmap()
                if (!bitmap.isRecycled) bitmap.recycle()
            }
            is ReaderImageAsset.AndroidBitmap -> if (!asset.bitmap.isRecycled) asset.bitmap.recycle()
            else -> Unit
        }
    }

    private fun describe(asset: ReaderImageAsset): String =
        measure(asset).let { "${it.kind} ${it.width}x${it.height} ${it.bytes}B" }

    private fun measure(asset: ReaderImageAsset): Measured = when (asset) {
        is ReaderImageAsset.ComposeImage -> {
            val bitmap = asset.imageBitmap.asAndroidBitmap()
            Measured("ComposeImage", bitmap.width, bitmap.height, bitmap.allocationByteCount.toLong())
        }
        is ReaderImageAsset.AndroidBitmap -> {
            val bitmap = asset.bitmap
            Measured("AndroidBitmap", bitmap.width, bitmap.height, bitmap.allocationByteCount.toLong())
        }
        is ReaderImageAsset.Preview -> {
            val bitmap = asset.imageBitmap.asAndroidBitmap()
            Measured("Preview", bitmap.width, bitmap.height, bitmap.allocationByteCount.toLong())
        }
        is ReaderImageAsset.Animated -> Measured("Animated", asset.width, asset.height, 0L)
        is ReaderImageAsset.Encoded -> Measured("Encoded", 0, 0, 0L)
        else -> Measured(asset::class.java.simpleName, 0, 0, 0L)
    }

    private fun readerPage(pageId: PageId, url: String, index: Int): ReaderPage = ReaderPage(
        id = pageId.value,
        url = url,
        preview = null,
        headers = null,
        chapterId = 1L,
        index = index,
        source = MeasurementContentSource,
    )

    /**
     * Stands in for the `PageLoader`-backed pipeline: hands over the URL, reports the size, and does
     * nothing else. `observe` emits `OriginalReady` immediately so the adapter proceeds to decode.
     */
    private class StubPipeline(
        private val contentUri: Uri,
        private val onDecoded: (Int, Int) -> Unit,
    ) : ComposeReaderImagePipeline {

        // A content:// URI, not the server's http:// URL, and that is the whole point. The adapter
        // probes the page with AndroidRegionDecoderFactory, which opens the source through
        // ContentResolver (openInputStream) - and ContentResolver knows nothing about http://, so with
        // a URL the probe throws, the plan is never computed (plannedDecodeSize stays null) and Coil
        // then decodes at the original resolution with no size constraint at all. The first run of this
        // harness showed exactly that: 1600x2400 arriving as 1600x2400 on a 1080-wide viewport.
        override fun observe(page: ReaderPage, force: Boolean): Flow<ComposeReaderImageState> =
            flowOf(ComposeReaderImageState.OriginalReady(contentUri, isAnimated = false))

        override suspend fun getTrimmedBounds(uri: Uri): IntRect? = null

        override fun onImageDecoded(page: ReaderPage, width: Int, height: Int) = onDecoded(width, height)
    }

    /**
     * Deterministic page: mid-frequency blocks plus a dark bar, JPEG quality fixed at 85 so two runs
     * months apart decode identical bytes. A flat colour would compress to almost nothing and make the
     * decode look far cheaper than a real page.
     */
    private fun writePageJpeg(spec: PageSpec, file: File) {
        val bitmap = Bitmap.createBitmap(spec.width, spec.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(250, 248, 244))
        val paint = Paint()
        val step = (spec.width / 160).coerceAtLeast(8)
        var y = 0
        while (y < spec.height) {
            var x = 0
            while (x < spec.width) {
                val v = (x * 7 + y * 13) % 40
                paint.color = when {
                    ((x / step) + (y / step)) % 3 == 0 -> Color.rgb(30 + v, 32 + v, 38 + v)
                    (x / step) % 11 == 0 -> Color.rgb(200, 60 + v, 60)
                    else -> Color.rgb(250, 248, 244)
                }
                canvas.drawRect(
                    x.toFloat(), y.toFloat(),
                    (x + step - 2).toFloat(), (y + step - 2).toFloat(),
                    paint,
                )
                x += step
            }
            y += step
        }
        paint.color = Color.rgb(20, 20, 24)
        canvas.drawRect(
            (spec.width / 12).toFloat(),
            (spec.height / 12).toFloat(),
            (spec.width - spec.width / 12).toFloat(),
            (spec.height / 12 + (spec.height / 90).coerceAtLeast(6)).toFloat(),
            paint,
        )
        file.outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 85, BufferedOutputStream(out))
        }
        bitmap.recycle()
    }

    private fun median(values: List<Long>): Long {
        val sorted = values.sorted()
        return if (sorted.size % 2 == 1) {
            sorted[sorted.size / 2]
        } else {
            (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2
        }
    }

    private fun toJson(rows: List<Row>, loaderOrigin: String): String {
        val sb = StringBuilder()
        sb.append("{\n  \"measurement\": \"production_decode_path\",\n")
        sb.append("  \"device\": {\"model\": \"").append(android.os.Build.MODEL)
        sb.append("\", \"api\": ").append(android.os.Build.VERSION.SDK_INT)
        sb.append(", \"abi\": \"").append(android.os.Build.SUPPORTED_ABIS.firstOrNull()).append("\"},\n")
        sb.append("  \"image_loader\": \"").append(loaderOrigin).append("\",\n")
        sb.append("  \"viewport\": {\"width\": 1080, \"height\": 1920},\n")
        sb.append("  \"iterations\": ").append(iterations).append(",\n")
        sb.append("  \"rows\": [\n")
        rows.forEachIndexed { index, row ->
            sb.append("    {\"page\": \"").append(row.page).append("\", ")
            sb.append("\"asset_kind\": \"").append(row.assetKind).append("\", ")
            sb.append("\"median_ms\": ").append(row.medianMillis).append(", ")
            sb.append("\"bitmap\": [").append(row.width).append(", ").append(row.height).append("], ")
            sb.append("\"bytes\": ").append(row.bytes).append(", ")
            sb.append("\"decoded_reported\": [").append(row.decodedReportedWidth).append(", ")
            sb.append(row.decodedReportedHeight).append("], ")
            sb.append("\"cache_hits\": ").append(row.cacheHits).append("}")
            if (index != rows.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ]\n}\n")
        return sb.toString()
    }

    private data class PageSpec(val name: String, val width: Int, val height: Int) {
        var file: File? = null
    }

    private data class Measured(val kind: String, val width: Int, val height: Int, val bytes: Long)

    private data class Row(
        val page: String,
        val assetKind: String,
        val medianMillis: Long,
        val width: Int,
        val height: Int,
        val bytes: Long,
        val decodedReportedWidth: Int,
        val decodedReportedHeight: Int,
        val cacheHits: Int,
    )
}

/** Minimal HTTP/1.1 file server on loopback, so the bytes travel the real network stack. */
private class ProductionLocalImageServer(files: List<File>) {

    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val port = socket.localPort
    private val byName = files.associateBy { it.name }
    @Volatile
    private var running = true

    init {
        thread(isDaemon = true, name = "local-image-server") {
            while (running) {
                val client = try {
                    socket.accept()
                } catch (e: Exception) {
                    break
                }
                client.use { serve(it) }
            }
        }
    }

    fun urlFor(name: String): String = "http://127.0.0.1:$port/$name"

    private fun serve(client: Socket) {
        val request = client.getInputStream().bufferedReader().readLine() ?: return
        val path = request.split(' ').getOrNull(1)?.trimStart('/') ?: ""
        val file = byName[path]
        val out = client.getOutputStream()
        if (file == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
            out.flush()
            return
        }
        val bytes = file.readBytes()
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: image/jpeg\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray())
        out.write(bytes)
        out.flush()
    }

    fun close() {
        running = false
        runCatching { socket.close() }
    }
}

private object MeasurementContentSource : ContentSource {
    override val name: String = "Measurement"
    override val locale: String = "en"
    override val contentType: ContentType = ContentType.MANGA
}
