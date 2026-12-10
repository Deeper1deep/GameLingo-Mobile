package com.gamelingo.mobile.translate

/**
 * The ONE definition of which languages this build translates between.
 *
 * Everything that depends on the pair reads it from here instead of
 * hard-coding its own copy: the cache key ([CacheContext.LANGUAGE_PAIR]),
 * the OCR script the recogniser must read, and the labels/notices the UI
 * shows. Adding a pair later means adding an entry to [supported] and
 * teaching the engines/OCR to honour it — until then [CURRENT] is the only
 * pair, and nothing in the app may claim another one works.
 *
 * Note the Arabic *style* (Egyptian vs MSA) is a separate user setting
 * (`ArabicTranslationMode`); it does not change the language pair.
 */
data class LanguagePair(
    /** ISO 639-1 code of the language read from the screen. */
    val sourceCode: String,
    /** ISO 639-1 code of the language produced. */
    val targetCode: String,
    /** BCP-47 tag of the default target variety. */
    val targetLocaleTag: String,
    /** Script the OCR engine must recognise for [sourceCode]. */
    val ocrScript: String,
    /** Arabic UI label for the source language. */
    val sourceLabelAr: String,
    /** Arabic UI label for the target language. */
    val targetLabelAr: String,
) {
    /**
     * Stable cache-key fragment. Deliberately the historical "en-ar" shape:
     * changing this string would orphan every cached translation.
     */
    val cacheKey: String get() = "$sourceCode-$targetCode"
}

object TranslationLanguages {

    /** The only pair this build supports: English to (Egyptian) Arabic. */
    val CURRENT = LanguagePair(
        sourceCode = "en",
        targetCode = "ar",
        targetLocaleTag = "ar-EG",
        ocrScript = "Latin",
        sourceLabelAr = "الإنجليزية",
        targetLabelAr = "العربية",
    )

    /** Every pair the UI may offer. One entry today; never claim more. */
    val supported: List<LanguagePair> = listOf(CURRENT)

    /** Cache-key fragment for [CURRENT]; see [LanguagePair.cacheKey]. */
    const val CACHE_KEY = "en-ar"

    /**
     * User-facing scope notice (Arabic, RTL): states the current limit
     * plainly instead of implying other languages are available.
     */
    const val SCOPE_NOTICE_AR =
        "حاليًا التطبيق بيترجم من الإنجليزية إلى العربية بس " +
            "(عامية مصرية أو فصحى حسب إعداد الأسلوب)، " +
            "ومفيش لغات تانية متاحة في الإصدار ده."

    fun isSupported(sourceCode: String, targetCode: String): Boolean =
        supported.any { it.sourceCode == sourceCode && it.targetCode == targetCode }
}
