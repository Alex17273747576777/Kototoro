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
import androidx.compose.ui.unit.IntSize
import org.skepsun.kototoro.reader.ui.compose.ReaderAuxiliaryDecodeSize
import java.io.BufferedOutputStream
import java.io.File

/**
 * What the auxiliary views were paying before the H1 fix, in the same terms as the other harnesses.
 *
 * ## The question this answers
 *
 * `ReaderPreviewImage`, `ZoomableReaderImage`, `NovelComposeImage` and the quote-card thumbnail built
 * an `ImageRequest` with no `size()`, so Coil decoded at the source resolution and the composable
 * shrank the bitmap into a small box. The other harnesses priced the *reader page* path; nobody had
 * priced these four, which is why the audit found them still open.
 *
 * ## What is measured
 *
 * For each (page, viewport) pair, the same page is decoded twice:
 *  - **unconstrained**: `inSampleSize = 1`, which is what an unbounded request degrades to;
 *  - **bounded**: `inSampleSize` computed by the production rule in `ReaderAuxiliaryDecodeSize`,
 *    which is what the views now ask for.
 *
 * The rule is not reimplemented here. It is the same object the composables call, so a change in the
 * rule changes this bench in the same commit.
 *
 * Note the `IntSize`: this file uses `androidx.compose.ui.unit.IntSize`, the same one
 * `ReaderAuxiliaryDecodeSize` takes, and not `reader.core.IntSize`, which is a different type with the
 * same name. Mixing them is a compile error, which is exactly how the first run of this bench failed.
 *
 * ## Honesty about what this is not
 *
 * This does not run Compose or Coil's pipeline: it measures the decoder, which is where the waste
 * lands. It also does not claim the bounded path is free - sampling still reads the whole JPEG, so
 * the time saved is the allocation and the filter, not the file read. The bytes are the number that
 * matters here, and `allocationByteCount` is the platform's own figure for them.
 */
@RunWith(AndroidJUnit4::class)
class AuxiliaryViewDecodeMeasurementTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val pages = listOf(
        PageSpec("1600x2400", 1600, 2400),
        PageSpec("3000x4500", 3000, 4500),
        PageSpec("6000x9000", 6000, 9000),
    )

    /** The four view sizes the fix targets: preview, zoom-to-fit, chapter illustration, quote card. */
    private val viewports = listOf(
        ViewSpec("preview", IntSize(1080, 1920)),
        ViewSpec("zoom_fit", IntSize(1080, 1800)),
        ViewSpec("chapter_illustration", IntSize(720, 1280)),
        ViewSpec("excerpt_card", IntSize(1080, 1080)),
    )

    private val iterations = 5

    @Test
    fun boundedAgainstUnconstrained() = runBlocking {
        try {
            measureOnce()
        } catch (error: Throwable) {
            reportFailure(error)
            throw error
        }
    }

    private fun measureOnce() {
        log("start: auxiliary view decode, iterations=$iterations")
        val workDir = File(context.cacheDir, "auxiliary-decode").apply { mkdirs() }
        pages.forEach { spec ->
            val file = File(workDir, "page_${spec.name}.jpg")
            if (!file.exists() || file.length() == 0L) writePageJpeg(spec, file)
            spec.file = file
            log("page ${spec.name}: ${file.length()} bytes")
        }

        val rows = ArrayList<Row>()
        pages.forEach { page ->
            val file = page.file!!
            val source = IntSize(page.width, page.height)

            viewports.forEach { view ->
                // Unbounded: what the view asked for before the fix.
                val unconstrained = decodeTimes(file, sampleSize = 1)
                log(
                    "${page.name} ${view.name}: unconstrained ${unconstrained.size.width}"
                        + "x${unconstrained.size.height} ${unconstrained.medianMs}ms "
                        + "${unconstrained.bytes}B",
                )

                // Bounded: the production rule, applied to the same source and the same viewport.
                val target = ReaderAuxiliaryDecodeSize.resolve(source, view.viewport)
                    ?: error("resolve returned null for a measured viewport")
                val sampleSize = sampleSizeFor(source, target)
                val bounded = decodeTimes(file, sampleSize = sampleSize)
                log(
                    "${page.name} ${view.name}: bounded ${bounded.size.width}x${bounded.size.height}"
                        + " sample=$sampleSize ${bounded.medianMs}ms ${bounded.bytes}B "
                        + "(target ${target.width}x${target.height})",
                )

                rows += Row(
                    page = page.name,
                    view = view.name,
                    unconstrained = "${unconstrained.size.width}x${unconstrained.size.height}",
                    unconstrainedMs = unconstrained.medianMs,
                    unconstrainedBytes = unconstrained.bytes,
                    target = "${target.width}x${target.height}",
                    boundedSampleSize = sampleSize,
                    bounded = "${bounded.size.width}x${bounded.size.height}",
                    boundedMs = bounded.medianMs,
                    boundedBytes = bounded.bytes,
                )
            }
        }

        val out = File(outputDir(), "auxiliary-decode.json")
        out.writeText(toJson(rows))
        log("wrote ${out.absolutePath} (${out.length()} bytes)")
    }

    /**
     * The power-of-two sample size whose result still covers the target on both axes.
     *
     * Power-of-two because that is the only sampling `BitmapFactory` does exactly; a target that
     * falls between two steps is rounded down (more pixels, never fewer) so the image can never come
     * out softer than the rule asked for. This is deliberately the conservative side of the rule.
     */
    private fun sampleSizeFor(source: IntSize, target: IntSize): Int {
        var sample = 1
        while (source.width / (sample * 2) >= target.width && source.height / (sample * 2) >= target.height) {
            sample *= 2
        }
        return sample
    }

    private data class Decoded(val size: IntSize, val medianMs: Long, val bytes: Long)

    private fun decodeTimes(file: File, sampleSize: Int): Decoded {
        val times = ArrayList<Long>(iterations)
        var size = IntSize(0, 0)
        var bytes = 0L
        repeat(iterations) {
            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            // Decoded as the views decode: software bitmap, since all four read pixels on the CPU or
            // hand the bitmap to a transformation.
            options.inPreferredConfig = Bitmap.Config.ARGB_8888
            val started = System.nanoTime()
            val bitmap = file.inputStream().use { BitmapFactory.decodeStream(it, null, options) }
                ?: error("decode returned null for ${file.name}")
            times += (System.nanoTime() - started) / 1_000_000L
            size = IntSize(bitmap.width, bitmap.height)
            bytes = bitmap.allocationByteCount.toLong()
            bitmap.recycle()
        }
        return Decoded(size, median(times), bytes)
    }

    private fun outputDir(): File = context.filesDir.apply { mkdirs() }

    private fun log(line: String) {
        println(line)
        runCatching { File(outputDir(), "auxiliary-measure-progress.log").appendText(line + "\n") }
    }

    private fun reportFailure(error: Throwable) {
        runCatching { File(outputDir(), "auxiliary-measure-error.txt").writeText(error.stackTraceToString()) }
    }

    /** Same generator as the other harnesses, so these numbers can be read next to theirs. */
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
        sb.append("{\n  \"measurement\": \"auxiliary_view_decode\",\n")
        sb.append("  \"device\": {\"model\": \"").append(android.os.Build.MODEL)
        sb.append("\", \"api\": ").append(android.os.Build.VERSION.SDK_INT)
        sb.append(", \"abi\": \"").append(android.os.Build.SUPPORTED_ABIS.firstOrNull()).append("\"},\n")
        sb.append("  \"iterations\": ").append(iterations).append(",\n")
        sb.append("  \"rows\": [\n")
        rows.forEachIndexed { index, row ->
            sb.append("    {\"page\": \"").append(row.page).append("\", ")
            sb.append("\"view\": \"").append(row.view).append("\", ")
            sb.append("\"unconstrained\": \"").append(row.unconstrained).append("\", ")
            sb.append("\"unconstrained_ms\": ").append(row.unconstrainedMs).append(", ")
            sb.append("\"unconstrained_bytes\": ").append(row.unconstrainedBytes).append(", ")
            sb.append("\"target\": \"").append(row.target).append("\", ")
            sb.append("\"bounded_sample_size\": ").append(row.boundedSampleSize).append(", ")
            sb.append("\"bounded\": \"").append(row.bounded).append("\", ")
            sb.append("\"bounded_ms\": ").append(row.boundedMs).append(", ")
            sb.append("\"bounded_bytes\": ").append(row.boundedBytes).append("}")
            if (index != rows.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ]\n}\n")
        return sb.toString()
    }

    private data class PageSpec(val name: String, val width: Int, val height: Int) {
        var file: File? = null
    }

    private data class ViewSpec(val name: String, val viewport: IntSize)

    private data class Row(
        val page: String,
        val view: String,
        val unconstrained: String,
        val unconstrainedMs: Long,
        val unconstrainedBytes: Long,
        val target: String,
        val boundedSampleSize: Int,
        val bounded: String,
        val boundedMs: Long,
        val boundedBytes: Long,
    )
}
