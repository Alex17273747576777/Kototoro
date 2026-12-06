package org.skepsun.kototoro.reader.image

/**
 * Which container and which quality an upscaled page is written with.
 *
 * This decision used to be an inline `if` plus a private constant inside `ReaderSuperResolutionManager`
 * — an Android class with an injected constructor — which is why it had no test. Keeping the numbers
 * and the transparency rule here makes both assertable on the JVM and leaves the manager with the I/O.
 *
 * Sizing note (measured in #2): q85 dominated q92 on the 3000x4500 fixture — same encode time, 15 %
 * fewer bytes. The step to q85 landed with the fidelity test #7 asked for, and the numbers are in
 * `app/src/test/.../SuperResolutionEncodeQualityTest` (Robolectric, Native graphics mode):
 * text page 235.521 -> 194.718 B (18 % less), PSNR 40,63 dB, mean difference 0,81/255; gradient 10 %,
 * checkerboard 6 %. Nothing of that is visible, so the constant is now 85.
 */
enum class SuperResolutionEncodeFormat(val extension: String) {
    JPEG("jpg"),
    WEBP("webp"),
}

data class SuperResolutionEncodeChoice(
    val format: SuperResolutionEncodeFormat,
    val quality: Int,
) {
    init {
        require(quality in 1..100) { "quality must be within 1..100: $quality" }
    }

    companion object {
        /**
         * Production quality. 85 rather than 92 because the fidelity test (#7) measures a 16 % smaller
         * file at 40,63 dB of PSNR on the worst page type; lowering it further still requires that test
         * to stay green, not a new guess.
         */
        const val DEFAULT_QUALITY = 85

        /** Formats the pipeline may write; anything else (notably PNG) is deliberately absent. */
        val SUPPORTED_FORMATS: List<SuperResolutionEncodeFormat> =
            listOf(SuperResolutionEncodeFormat.JPEG, SuperResolutionEncodeFormat.WEBP)

        /**
         * JPEG when the source has no transparency (several times faster to write and to decode),
         * WEBP when it does, because JPEG would fill the transparent area with black.
         */
        fun resolve(
            isOpaqueSource: Boolean,
            quality: Int = DEFAULT_QUALITY,
        ): SuperResolutionEncodeChoice = SuperResolutionEncodeChoice(
            format = if (isOpaqueSource) SuperResolutionEncodeFormat.JPEG else SuperResolutionEncodeFormat.WEBP,
            quality = quality,
        )
    }
}
