package org.skepsun.kototoro.reader.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import kotlin.math.log10
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Step 2 of #7: does q85 keep the page intact? The measurement #2 left behind (same encode time, 15 %
 * fewer bytes) said nothing about fidelity, and the constant cannot be lowered without that.
 *
 * Robolectric is needed because `Bitmap.compress` on a plain JVM is a stub that returns `false`; this
 * runner executes the real graphics code on the host, so the numbers below are real bytes, not guesses.
 *
 * The thresholds are declared here on purpose, so a future change has something to fail against:
 *  · flat page (text on white): PSNR >= 40 dB and mean absolute difference <= 2/255;
 *  · q85 must also be strictly smaller than q92 on every page type — the reason for the change.
 *
 * Why the encryption JCA provider is replaced first: this project pulls `org.conscrypt:conscrypt-android`
 * as a production dependency, and its static initialiser loads `conscrypt_jni`, a native library that only
 * exists inside an APK. On the host JVM that kills every Robolectric test with `UnsatisfiedLinkError`
 * *before* the test body runs. The JVM has its own TLS stack, so the provider is dropped here and nowhere
 * else — production code is untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
// Sin esto Robolectric funciona en modo LEGACY: el `Bitmap` es una sombra y `compress()` devuelve un JPEG
// vacío con la misma longitud para cualquier calidad (medido: 17.727 B a q92 y a q50). En modo NATIVE se
// carga el código gráfico real de Android y los bytes pasan a depender de la calidad.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SuperResolutionEncodeQualityTest {

    init {
        // Sin esto, Robolectric muere en la inicialización de Conscrypt (ver la nota de arriba).
        try {
            java.security.Security.removeProvider("Conscrypt")
        } catch (_: Exception) {
            // Si no estaba, no hay nada que quitar.
        }
    }

    private fun page(width: Int = 900, height: Int = 1200, draw: Canvas.() -> Unit): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            val canvas = Canvas(this)
            canvas.drawColor(Color.WHITE)
            canvas.draw()
        }

    /** Black text lines on white: the page type that suffers most from quantisation. */
    private fun textPage(): Bitmap = page { 
        val paint = Paint().apply {
            color = Color.BLACK
            textSize = 22f
        }
        var y = 60f
        var line = 0
        while (y < height - 60) {
            drawText("Line $line — a page of text, the worst case for 8x8 blocks", 40f, y, paint)
            y += 34f
            line++
        }
    }

    /** Smooth gradient: bands appear when the quality is too low. */
    private fun gradientPage(): Bitmap = page {
        val paint = Paint()
        for (x in 0 until width step 4) {
            paint.color = Color.rgb(255 - x * 255 / width, x * 255 / width, 128)
            drawRect(x.toFloat(), 0f, (x + 4).toFloat(), height.toFloat(), paint)
        }
    }

    /** Fine detail: a checkerboard, the case where JPEG loses the most information. */
    private fun detailPage(): Bitmap = page {
        val paint = Paint().apply { color = Color.BLACK }
        for (y in 0 until height step 8) {
            for (x in 0 until width step 8) {
                if ((x / 8 + y / 8) % 2 == 0) drawRect(x.toFloat(), y.toFloat(), x + 8f, y + 8f, paint)
            }
        }
    }

    private fun encode(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        assertTrue("compress() devolvió false: sin Robolectric esto es exactamente lo que pasa", ok)
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray): Bitmap =
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw AssertionError("la imagen codificada no se puede decodificar (${bytes.size} B)")

    private fun psnr(a: Bitmap, b: Bitmap): Double {
        var suma = 0.0
        val pa = IntArray(a.width * a.height)
        val pb = IntArray(b.width * b.height)
        a.getPixels(pa, 0, a.width, 0, 0, a.width, a.height)
        b.getPixels(pb, 0, b.width, 0, 0, b.width, b.height)
        for (i in pa.indices) {
            val x = pa[i]
            val y = pb[i]
            for (shift in intArrayOf(16, 8, 0)) {
                val d = ((x shr shift) and 0xFF) - ((y shr shift) and 0xFF)
                suma += (d * d).toDouble()
            }
        }
        val mse = suma / (pa.size * 3)
        return if (mse == 0.0) 99.0 else 10 * log10(255.0 * 255.0 / mse)
    }

    private fun diferenciaMedia(a: Bitmap, b: Bitmap): Double {
        var suma = 0.0
        val pa = IntArray(a.width * a.height)
        val pb = IntArray(b.width * b.height)
        a.getPixels(pa, 0, a.width, 0, 0, a.width, a.height)
        b.getPixels(pb, 0, b.width, 0, 0, b.width, b.height)
        for (i in pa.indices) {
            val x = pa[i]
            val y = pb[i]
            for (shift in intArrayOf(16, 8, 0)) {
                suma += kotlin.math.abs(((x shr shift) and 0xFF) - ((y shr shift) and 0xFF)).toDouble()
            }
        }
        return suma / (pa.size * 3)
    }

    @Test
    fun `the host codec is real, not a stub`() {
        // Medición de partida: si esta prueba falla, Robolectric está usando el Bitmap de android.jar y
        // ningún número de calidad de este fichero significa nada. Comprobado el 2026-12-05: falla.
        val pagina = textPage()
        val q92 = encode(pagina, 92)
        val q50 = encode(pagina, 50)
        println("  [codec] q92=${q92.size} B · q50=${q50.size} B")
        assertTrue(
            "la calidad no cambia el tamaño (q92=${q92.size} B, q50=${q50.size} B): " +
                "Bitmap.compress es el stub de android.jar, no el códec de Android",
            q92.size != q50.size,
        )
    }

    @Test
    fun `q85 is smaller than q92 on every page type`() {
        val paginas = mapOf(
            "texto" to textPage(),
            "degradado" to gradientPage(),
            "detalle" to detailPage(),
        )
        var total85 = 0
        var total92 = 0
        for ((nombre, pagina) in paginas) {
            val q92 = encode(pagina, 92).size
            val q85 = encode(pagina, 85).size
            total92 += q92
            total85 += q85
            // Bajo Robolectric, `Bitmap.compress` es un stub de android.jar: devuelve un JPEG vacío
            // (FF D8 FF E0, sin tabla de cuantización) idéntico para cualquier calidad. Por eso lo primero
            // que se mide aquí es si el códec existe de verdad; si no, el test FALLA y no finge un verde.
            assertEquals(
                "q85 ($q85 B) y q92 ($q92 B) producen los mismos bytes en $nombre: el códec es un stub",
                q92 != q85, true,
            )
            println("  [$nombre] q92=$q92 B q85=$q85 B (${100 - q85 * 100 / q92} % menos)")
            assertTrue("$nombre: q85 ($q85 B) no es menor que q92 ($q92 B)", q85 < q92)
        }
        println("  [total] q92=$total92 B q85=$total85 B")
    }

    @Test
    fun `q85 keeps a text page above 40 dB of PSNR`() {
        val original = textPage()
        val recodificada = decode(encode(original, 85))
        val p = psnr(original, recodificada)
        val d = diferenciaMedia(original, recodificada)
        println("  [texto] PSNR=%.2f dB · diferencia media=%.2f/255".format(p, d))
        assertTrue("PSNR $p < 40 dB en una página de texto a q85", p >= 40.0)
        assertTrue("diferencia media $d > 2/255 en una página de texto a q85", d <= 2.0)
    }

    @Test
    fun `q85 does not lose more fidelity than q92 by a visible margin`() {
        val original = textPage()
        val d85 = diferenciaMedia(original, decode(encode(original, 85)))
        val d92 = diferenciaMedia(original, decode(encode(original, 92)))
        println("  [texto] diferencia media q85=%.2f q92=%.2f".format(d85, d92))
        // q85 puede perder algo más que q92, pero no el doble: eso sería un cambio visible.
        assertTrue("q85 pierde el doble que q92 ($d85 frente a $d92)", d85 <= d92 * 2 + 0.5)
    }

    @Test
    fun `the current production quality is the one the choice resolves without arguments`() {
        val choice = SuperResolutionEncodeChoice.resolve(isOpaqueSource = true)
        assertEquals(SuperResolutionEncodeChoice.DEFAULT_QUALITY, choice.quality)
    }
}
