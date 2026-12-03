package org.skepsun.kototoro.perf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * What the cache's re-encode costs, and what a different quality would save.
 *
 * ## Why it exists
 *
 * Reading H4 against the tree turned up two encode decisions that nobody had priced:
 *  - `PageLoader.convertBimap` re-encodes a file page with `compressToPNG`, i.e. PNG at quality 100,
 *    over the page that was already JPEG. A decoded photo written back as PNG is far larger than the
 *    JPEG it replaced, and the write costs CPU on a page the user is waiting for.
 *  - `ReaderSuperResolutionManager` saves its output at `OUTPUT_QUALITY = 92`.
 *
 * Both write into a cache, not into the user's data, so quality can be traded for size and time. This
 * measures that trade on the same generated pages the other harnesses use: encode the same decoded
 * bitmap as PNG 100 (what the code does today) and as JPEG at 92 / 85 / 80, and report bytes and time.
 *
 * ## What it does not decide
 *
 * It reports numbers; which quality is acceptable is a judgement about what the page looks like. The
 * rule applied when quoting these results: the reader draws a page that is itself a lossy JPEG from a
 * source, so re-encoding that at 85 preserves what was already lost - but a page that is a clean
 * vector or a screenshot would show it, so PNG stays for sources with transparency or for crops that
 * need exact edges.
 */
@RunWith(AndroidJUnit4::class)
class EncodeCostMeasurementTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val pages = listOf(
        PageSpec("1600x2400", 1600, 2400),
        PageSpec("3000x4500", 3000, 4500),
        PageSpec("6000x9000", 6000, 9000),
    )

    private val iterations = 5

    @Test
    fun encodeCostPerFormat() = runBlocking {
        try {
            measureOnce()
        } catch (error: Throwable) {
            reportFailure(error)
        }
    }

    private fun measureOnce() {
        log("start: encode cost per format, iterations=$iterations")
        val workDir = File(context.cacheDir, "encode-cost").apply { mkdirs() }
        val rows = ArrayList<Row>()

        pages.forEach { spec ->
            val file = File(workDir, "page_${spec.name}.jpg")
            if (!file.exists() || file.length() == 0L) writePageJpeg(spec, file)
            log("page ${spec.name}: ${file.length()} bytes")

            // Decode once, then encode the same pixels every time: this measures the encoder, not the
            // decoder, and it keeps the comparison fair between formats.
            val bitmap = file.inputStream().use { BitmapFactory.decodeStream(it) }
                ?: error("decode returned null for ${spec.name}")
            log("${spec.name}: decoded ${bitmap.width}x${bitmap.height} ${bitmap.allocationByteCount}B")

            listOf(
                Format("PNG", Bitmap.CompressFormat.PNG, 100),
                Format("JPEG", Bitmap.CompressFormat.JPEG, 92),
                Format("JPEG", Bitmap.CompressFormat.JPEG, 85),
                Format("JPEG", Bitmap.CompressFormat.JPEG, 80),
            ).forEach { format ->
                // Warm-up: the first pass loads the encoder and grows its scratch buffers.
                encode(bitmap, format)

                val times = ArrayList<Long>(iterations)
                var bytes = 0L
                repeat(iterations) {
                    val started = System.nanoTime()
                    val out = encode(bitmap, format)
                    times += (System.nanoTime() - started) / 1_000_000L
                    bytes = out.toLong()
                }
                val row = Row(
                    page = spec.name,
                    format = format.name,
                    quality = format.quality,
                    medianMs = median(times),
                    bytes = bytes,
                )
                log("${spec.name} ${row.format}${row.quality}: ${row.medianMs}ms ${row.bytes}B")
                rows += row
            }
            bitmap.recycle()
        }

        val json = toJson(rows)
        val out = File(outputDir(), "encode-cost.json")
        out.writeText(json)
        log("wrote ${out.absolutePath} (${out.length()} bytes)")
    }

    /** Encodes into memory and returns the size, which is what the cache file would be. */
    private fun encode(bitmap: Bitmap, format: Format): Int = ByteArrayOutputStream(1 shl 20).use { out ->
        check(bitmap.compress(format.compressFormat, format.quality, out)) {
            "compress failed for ${format.name}${format.quality}"
        }
        out.size()
    }

    private fun outputDir(): File = context.filesDir.apply { mkdirs() }

    private fun log(line: String) {
        println(line)
        runCatching { File(outputDir(), "measure-progress.log").appendText(line + "\n") }
    }

    private fun reportFailure(error: Throwable) {
        runCatching { File(outputDir(), "measure-error.txt").writeText(error.stackTraceToString()) }
        throw error
    }

    /** Same generator as the other harnesses, so the numbers can be read next to theirs. */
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
        sb.append("{\n  \"measurement\": \"encode_cost_per_format\",\n")
        sb.append("  \"device\": {\"model\": \"").append(android.os.Build.MODEL)
        sb.append("\", \"api\": ").append(android.os.Build.VERSION.SDK_INT)
        sb.append(", \"abi\": \"").append(android.os.Build.SUPPORTED_ABIS.firstOrNull()).append("\"},\n")
        sb.append("  \"iterations\": ").append(iterations).append(",\n")
        sb.append("  \"rows\": [\n")
        rows.forEachIndexed { index, row ->
            sb.append("    {\"page\": \"").append(row.page).append("\", ")
            sb.append("\"format\": \"").append(row.format).append("\", ")
            sb.append("\"quality\": ").append(row.quality).append(", ")
            sb.append("\"median_ms\": ").append(row.medianMs).append(", ")
            sb.append("\"bytes\": ").append(row.bytes).append("}")
            if (index != rows.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ]\n}\n")
        return sb.toString()
    }

    private data class Format(val name: String, val compressFormat: Bitmap.CompressFormat, val quality: Int)

    private data class PageSpec(val name: String, val width: Int, val height: Int)

    private data class Row(
        val page: String,
        val format: String,
        val quality: Int,
        val medianMs: Long,
        val bytes: Long,
    )
}
