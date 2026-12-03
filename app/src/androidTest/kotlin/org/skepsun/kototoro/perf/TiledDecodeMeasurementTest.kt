package org.skepsun.kototoro.perf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.skepsun.kototoro.reader.core.IntRect
import org.skepsun.kototoro.reader.core.IntSize
import org.skepsun.kototoro.reader.image.AndroidRegionDecoderFactory
import java.io.BufferedOutputStream
import java.io.File

/**
 * The tiled path against the full-file decoder, on the same regions of the same page.
 *
 * ## The question this answers
 *
 * The production measurement showed that a 6000x9000 page is served as one sampled bitmap in 62 ms,
 * and that the cost barely depends on the requested size: the JPEG is read and decoded whole either
 * way, so the floor is the decoder, not the destination. Tiling is the mechanism that can break that
 * floor - a region decoder reads only the scanlines it needs - and it is already in the tree
 * (`AndroidRegionDecoderFactory`, `BitmapRegionDecoder`) but had never been measured.
 *
 * ## What is measured
 *
 * For each (page, region) pair, the same pixels are produced two ways:
 *  - **region**: `BitmapRegionDecoder.decodeRegion` through the production factory, at the same
 *    sample size and over the same rectangle;
 *  - **full**: `BitmapFactory.decodeStream` with `inSampleSize` - what the sampled path does, only
 *    reading the whole page.
 *
 * ## Honesty about what this is not
 *
 * This does not run the renderer. It answers "is a region cheaper than the whole page for the same
 * pixels", which is the question that decides whether the tiled path can ever win. The first call
 * into `decodeRegion` also pays the decoder's own initialisation; that is reported separately rather
 * than mixed into the steady-state number.
 */
@RunWith(AndroidJUnit4::class)
class TiledDecodeMeasurementTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val pages = listOf(
        PageSpec("1600x2400", 1600, 2400),
        PageSpec("3000x4500", 3000, 4500),
        PageSpec("6000x9000", 6000, 9000),
    )

    /** The viewport the reader would draw, and therefore the region that actually has to be decoded. */
    private val viewport = IntSize(1080, 1920)

    private val iterations = 5

    @Test
    fun regionDecodeAgainstFullDecode() = runBlocking {
        try {
            measureOnce()
        } catch (error: Throwable) {
            reportFailure(error)
        }
    }

    private suspend fun measureOnce() {
        log("start: tiled path vs full-file decode, iterations=$iterations")
        val workDir = File(context.cacheDir, "tiled-decode").apply { mkdirs() }
        pages.forEach { spec ->
            val file = File(workDir, "page_${spec.name}.jpg")
            if (!file.exists() || file.length() == 0L) writePageJpeg(spec, file)
            spec.file = file
            log("page ${spec.name}: ${file.length()} bytes")
        }

        // The production factory, not a hand-rolled decoder: this is the code the reader uses.
        val factory = AndroidRegionDecoderFactory(context)
        val rows = ArrayList<Row>()

        try {
            pages.forEach { spec ->
                val file = spec.file!!
                val uri = Uri.fromFile(file)
                val source = factory.create(uri, isAnimatedHint = false)
                log("${spec.name}: probed ${source.metadata.size}")

                // The region a 1080x1920 viewport shows at the top of the page, in encoded space.
                val regionWidth = minOf(viewport.width, spec.width)
                val regionHeight = minOf(viewport.height, spec.height)
                val region = IntRect.fromLtwh(0, 0, regionWidth, regionHeight)

                // Sample sizes worth comparing: 1 (full resolution, what zoom needs) and the LOD the
                // planner would pick for a page this wide on a 1080-wide viewport.
                val lodSample = maxOf(1, Integer.highestOneBit(spec.width / viewport.width))

                listOf(1, lodSample).distinct().forEach { sampleSize ->
                    val session = source.openSession()
                    try {
                        // First decode pays BitmapRegionDecoder's own initialisation and the file's
                        // header parsing. It is reported, not averaged in.
                        val firstStart = System.nanoTime()
                        val first = session.decodeRegion(region, sampleSize) as Bitmap
                        val firstMs = (System.nanoTime() - firstStart) / 1_000_000L
                        first.recycle()

                        val regionTimes = ArrayList<Long>(iterations)
                        repeat(iterations) {
                            val started = System.nanoTime()
                            val bitmap = session.decodeRegion(region, sampleSize) as Bitmap
                            regionTimes += (System.nanoTime() - started) / 1_000_000L
                            // Recycled straight away: this is not about resident memory here, it is
                            // about how long one region costs. Memory is reported from a fresh decode.
                        }

                        val fullTimes = ArrayList<Long>(iterations)
                        var fullBytes = 0L
                        var fullWidth = 0
                        var fullHeight = 0
                        repeat(iterations) {
                            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                            val started = System.nanoTime()
                            val bitmap = file.inputStream().use { BitmapFactory.decodeStream(it, null, options) }
                                ?: error("full decode returned null for ${spec.name}")
                            fullTimes += (System.nanoTime() - started) / 1_000_000L
                            fullWidth = bitmap.width
                            fullHeight = bitmap.height
                            fullBytes = bitmap.allocationByteCount.toLong()
                            bitmap.recycle()
                        }

                        // One more region decode, kept, to report its real allocation.
                        val held = session.decodeRegion(region, sampleSize) as Bitmap
                        val regionBytes = held.allocationByteCount.toLong()
                        val regionW = held.width
                        val regionH = held.height
                        held.recycle()

                        val row = Row(
                            page = spec.name,
                            sampleSize = sampleSize,
                            region = "${regionW}x${regionH}",
                            regionMedianMs = median(regionTimes),
                            regionFirstMs = firstMs,
                            regionBytes = regionBytes,
                            full = "${fullWidth}x${fullHeight}",
                            fullMedianMs = median(fullTimes),
                            fullBytes = fullBytes,
                        )
                        log(
                            "${spec.name} sample=$sampleSize: region ${row.region} ${row.regionMedianMs}ms "
                                + "${row.regionBytes}B | full ${row.full} ${row.fullMedianMs}ms ${row.fullBytes}B",
                        )
                        rows += row
                    } finally {
                        session.close()
                    }
                }
            }
        } finally {
            // Sessions are closed per iteration above; nothing else here owns a native decoder.
        }

        val json = toJson(rows)
        val out = File(outputDir(), "tiled-decode.json")
        out.writeText(json)
        log("wrote ${out.absolutePath} (${out.length()} bytes)")
    }

    /** Everything the harness writes goes to internal storage: readable through `run-as`, and it survives. */
    private fun outputDir(): File = context.filesDir.apply { mkdirs() }

    private fun log(line: String) {
        println(line)
        runCatching { File(outputDir(), "measure-progress.log").appendText(line + "\n") }
    }

    private fun reportFailure(error: Throwable) {
        runCatching { File(outputDir(), "measure-error.txt").writeText(error.stackTraceToString()) }
        throw error
    }

    /**
     * Deterministic page: mid-frequency blocks plus a dark bar, JPEG quality fixed at 85 so two runs
     * months apart decode identical bytes. Deliberately the same generator as the other harnesses, so
     * the numbers here can be read next to theirs.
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
            (spec.width / 12).toFloat(), (spec.height / 12).toFloat(),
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

    private fun toJson(rows: List<Row>): String {
        val sb = StringBuilder()
        sb.append("{\n  \"measurement\": \"tiled_vs_full_decode\",\n")
        sb.append("  \"device\": {\"model\": \"").append(android.os.Build.MODEL)
        sb.append("\", \"api\": ").append(android.os.Build.VERSION.SDK_INT)
        sb.append(", \"abi\": \"").append(android.os.Build.SUPPORTED_ABIS.firstOrNull()).append("\"},\n")
        sb.append("  \"viewport\": {\"width\": ").append(viewport.width)
        sb.append(", \"height\": ").append(viewport.height).append("},\n")
        sb.append("  \"iterations\": ").append(iterations).append(",\n")
        sb.append("  \"rows\": [\n")
        rows.forEachIndexed { index, row ->
            sb.append("    {\"page\": \"").append(row.page).append("\", ")
            sb.append("\"sample_size\": ").append(row.sampleSize).append(", ")
            sb.append("\"region\": \"").append(row.region).append("\", ")
            sb.append("\"region_median_ms\": ").append(row.regionMedianMs).append(", ")
            sb.append("\"region_first_ms\": ").append(row.regionFirstMs).append(", ")
            sb.append("\"region_bytes\": ").append(row.regionBytes).append(", ")
            sb.append("\"full\": \"").append(row.full).append("\", ")
            sb.append("\"full_median_ms\": ").append(row.fullMedianMs).append(", ")
            sb.append("\"full_bytes\": ").append(row.fullBytes).append("}")
            if (index != rows.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ]\n}\n")
        return sb.toString()
    }

    private data class PageSpec(val name: String, val width: Int, val height: Int) {
        var file: File? = null
    }

    private data class Row(
        val page: String,
        val sampleSize: Int,
        val region: String,
        val regionMedianMs: Long,
        val regionFirstMs: Long,
        val regionBytes: Long,
        val full: String,
        val fullMedianMs: Long,
        val fullBytes: Long,
    )
}
