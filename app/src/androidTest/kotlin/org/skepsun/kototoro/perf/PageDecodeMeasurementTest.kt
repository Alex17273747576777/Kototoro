package org.skepsun.kototoro.perf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Measures the one thing the renderer review could not measure without a device: what a page's
 * decode actually costs, with and without a size constraint, using the same image loader the
 * reader uses.
 *
 * **What this measures.** Coil's real decode path (`SingletonImageLoader`, the loader the adapter
 * builds requests against) over HTTP, on pages generated on the device so the input is byte-for-byte
 * the same on every run. For each page it decodes twice — once with `size(w, h)` set, once without —
 * and reports wall time, resulting bitmap dimensions and `allocationByteCount`.
 *
 * **What this does not measure, and why it matters.** It does not go through `PageLoader`: doing so
 * needs the whole Hilt graph (repository factory, source, cache, permits) plus a content source that
 * serves local bytes, and there is no such source in the tree today. So this is the *mechanism*
 * measured on a device, not the production page path. A conclusion of the form "the reader now decodes
 * at target" cannot be drawn from here — only "decoding at target costs X instead of Y, and its
 * bitmap is N times smaller". That distinction is exactly the one this file must not blur.
 *
 * **Why `allocationByteCount` instead of PSS.** It is exact, has no sampling noise, and is the
 * quantity a size constraint controls. PSS across iterations is noisy enough to hide the effect.
 */
@RunWith(AndroidJUnit4::class)
class PageDecodeMeasurementTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Same three sizes the review's tables are built on; each sits on a different planner decision. */
    private val pageSizes = listOf(
        PageSize(name = "1600x2400", width = 1600, height = 2400),
        PageSize(name = "3000x4500", width = 3000, height = 4500),
        PageSize(name = "6000x9000", width = 6000, height = 9000),
    )

    /** The reference viewport: a 1080-wide phone, the width the review's numbers use. */
    private val targetWidth = 1080
    private val targetHeight = 1920

    private val iterations = 5

    @Test
    fun decodeCostWithAndWithoutSizeConstraint() = runBlocking {
        try {
            measureOnce()
        } catch (error: Throwable) {
            reportFailure(error)
        }
    }

    private suspend fun measureOnce() {
        log("start: coil-only control, iterations=$iterations")
        val workDir = File(context.cacheDir, "decode-measurement").apply { mkdirs() }
        val pages = pageSizes.map { size ->
            val file = File(workDir, "page_${size.name}.jpg")
            if (!file.exists() || file.length() == 0L) writePageJpeg(size, file)
            ResolvedPage(size = size, file = file)
        }
        val server = SyntheticLocalImageServer(pages.map { it.file })
        // Same caveat as the production harness: HiltTestApplication is not a SingletonImageLoader.Factory.
        val (loader, loaderOrigin) = runCatching {
            SingletonImageLoader.get(context) to "singleton(app)"
        }.getOrElse {
            ImageLoader.Builder(context).build() to "built_default(coil)"
        }
        val rows = ArrayList<Row>()

        try {
            pages.forEach { page ->
                val url = server.urlFor(page.file.name)
                listOf(true, false).forEach { constrained ->
                    // One warm-up decode per (page, mode): the first request pays class loading,
                    // thread pool creation and codec init, none of which belongs in the number.
                    decode(loader, url, constrained).bitmap().recycle()
                    val times = ArrayList<Long>(iterations)
                    var width = 0
                    var height = 0
                    var bytes = 0L
                    repeat(iterations) {
                        val result = decode(loader, url, constrained)
                        times += result.millis
                        width = result.width
                        height = result.height
                        bytes = result.bytes
                        // free before the next iteration so one decode's peak is not carried into the next
                        if (!result.bitmap.isRecycled) result.bitmap.recycle()
                    }
                    log("${page.size.name} constrained=$constrained ${width}x${height} ${bytes}B median=${median(times)}")
                    rows += Row(
                        page = page.size.name,
                        mode = if (constrained) "constrained_${targetWidth}x$targetHeight" else "unconstrained",
                        medianMillis = median(times),
                        bitmapWidthPx = width,
                        bitmapHeightPx = height,
                        bitmapBytes = bytes,
                    )
                }
            }
        } finally {
            server.close()
        }

        log("image loader: $loaderOrigin")
        val json = toJson(rows, loaderOrigin)
        val out = File(outputDir(), "decode-measurement.json")
        out.writeText(json)
        log("wrote ${out.absolutePath} (${out.length()} bytes)")
    }

    private suspend fun decode(
        loader: coil3.ImageLoader,
        url: String,
        constrained: Boolean,
    ): Decoded {
        val request = ImageRequest.Builder(context)
            .data(url)
            // Both caches off: otherwise the second iteration measures a map lookup, not a decode.
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .apply {
                // This is the mechanism under test: the planner's requestedDecodeSize() ends up here.
                if (constrained) size(targetWidth, targetHeight)
            }
            .build()
        val started = System.nanoTime()
        val result = loader.execute(request)
        val elapsed = System.nanoTime() - started
        val image = (result as? SuccessResult)?.image
            ?: error("decode failed for $url (constrained=$constrained): $result")
        val bitmap = image.toBitmap()
        val decoded = Decoded(
            millis = elapsed / 1_000_000L,
            width = bitmap.width,
            height = bitmap.height,
            bytes = bitmap.allocationByteCount.toLong(),
            bitmap = bitmap,
        )
        return decoded
    }

    /**
     * Deterministic page: mid-frequency blocks plus a dark bar. Compression quality is fixed at 85 so
     * two runs months apart decode the same bytes. A flat colour would compress to nothing and make
     * the decode look far cheaper than a real page.
     */
    /**
     * Everything the harness writes goes to internal storage on purpose.
     *
     * `getExternalFilesDir()` returns null on the ATD image, and when it does not, the directory is
     * deleted together with the package, which is how an earlier run collected nothing at all. Internal
     * files survive until the next uninstall and are readable through `run-as`.
     */
    private fun outputDir(): File = context.filesDir.apply { mkdirs() }

    /** Appends a line to a progress log, so a run that dies mid-way still says how far it got. */
    private fun log(line: String) {
        println(line)
        runCatching { File(outputDir(), "measure-progress.log").appendText(line + "\n") }
    }

    /** Writes a failure where a person can read it, then rethrows so the run is visibly red. */
    private fun reportFailure(error: Throwable) {
        runCatching { File(outputDir(), "measure-error.txt").writeText(error.stackTraceToString()) }
        throw error
    }

    private fun writePageJpeg(size: PageSize, file: File) {
        val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(250, 248, 244))
        val paint = Paint()
        val step = (size.width / 160).coerceAtLeast(8)
        var y = 0
        while (y < size.height) {
            var x = 0
            while (x < size.width) {
                val v = (x * 7 + y * 13) % 40
                paint.color = when {
                    ((x / step) + (y / step)) % 3 == 0 -> Color.rgb(30 + v, 32 + v, 38 + v)
                    (x / step) % 11 == 0 -> Color.rgb(200, 60 + v, 60)
                    else -> Color.rgb(250, 248, 244)
                }
                canvas.drawRect(
                    x.toFloat(),
                    y.toFloat(),
                    (x + step - 2).toFloat(),
                    (y + step - 2).toFloat(),
                    paint,
                )
                x += step
            }
            y += step
        }
        paint.color = Color.rgb(20, 20, 24)
        canvas.drawRect(
            (size.width / 12).toFloat(),
            (size.height / 12).toFloat(),
            (size.width - size.width / 12).toFloat(),
            (size.height / 12 + (size.height / 90).coerceAtLeast(6)).toFloat(),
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
        sb.append("{\n  \"device\": {")
        sb.append("\"model\": \"").append(android.os.Build.MODEL).append("\", ")
        sb.append("\"api\": ").append(android.os.Build.VERSION.SDK_INT).append(", ")
        sb.append("\"abi\": \"").append(android.os.Build.SUPPORTED_ABIS.firstOrNull()).append("\"},\n")
        sb.append("  \"image_loader\": \"").append(loaderOrigin).append("\",\n")
        sb.append("  \"viewport\": {\"width\": ").append(targetWidth)
        sb.append(", \"height\": ").append(targetHeight).append("},\n")
        sb.append("  \"iterations\": ").append(iterations).append(",\n")
        sb.append("  \"rows\": [\n")
        rows.forEachIndexed { index, row ->
            sb.append("    {\"page\": \"").append(row.page).append("\", ")
            sb.append("\"mode\": \"").append(row.mode).append("\", ")
            sb.append("\"median_ms\": ").append(row.medianMillis).append(", ")
            sb.append("\"bitmap\": [").append(row.bitmapWidthPx).append(", ").append(row.bitmapHeightPx).append("], ")
            sb.append("\"bytes\": ").append(row.bitmapBytes).append("}")
            if (index != rows.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ]\n}\n")
        return sb.toString()
    }

    private data class PageSize(
        val name: String,
        val width: Int,
        val height: Int,
    )

    /** A generated page together with the file it was written to. */
    private data class ResolvedPage(
        val size: PageSize,
        val file: File,
    )

    private data class Decoded(
        val millis: Long,
        val width: Int,
        val height: Int,
        val bytes: Long,
        val bitmap: Bitmap,
    ) {
        fun bitmap(): Bitmap = bitmap
    }

    private data class Row(
        val page: String,
        val mode: String,
        val medianMillis: Long,
        val bitmapWidthPx: Int,
        val bitmapHeightPx: Int,
        val bitmapBytes: Long,
    )
}

/**
 * Minimal HTTP/1.1 file server on localhost.
 *
 * Deliberately hand-rolled: the point is to serve bytes the image loader must fetch over the network
 * stack, without adding a test dependency or reaching the internet. A real source would add two
 * variables this measurement cannot afford — availability and variable latency.
 */
private class SyntheticLocalImageServer(files: List<File>) {

    private val socket = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
    private val port = socket.localPort
    private val byName = files.associateBy { it.name }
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
