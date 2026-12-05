package org.skepsun.kototoro.reader.image

/**
 * Which container and which quality an upscaled page is written with.
 *
 * This decision used to be an inline `if` plus a private constant inside `ReaderSuperResolutionManager`
 * — an Android class with an injected constructor — which is why it had no test. Keeping the numbers
 * and the transparency rule here makes both assertable on the JVM and leaves the manager with the I/O.
 *
 * Sizing note (measured in #2): q85 dominated q92 on the 3000x4500 fixture — same encode time, 15 %
 * fewer bytes. The step to q85 is tracked in #7 and must arrive with a pixel-fidelity test, so the
 * value is named here and stays at the current 92 until that test exists.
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
        /** Current production quality. Lowering it requires the fidelity test described in #7. */
        const val DEFAULT_QUALITY = 92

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
