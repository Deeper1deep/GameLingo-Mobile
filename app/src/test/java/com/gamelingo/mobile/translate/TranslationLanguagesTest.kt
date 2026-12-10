package com.gamelingo.mobile.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationLanguagesTest {

    @Test
    fun `current pair is english to egyptian arabic only`() {
        val pair = TranslationLanguages.CURRENT
        assertEquals("en", pair.sourceCode)
        assertEquals("ar", pair.targetCode)
        assertEquals("ar-EG", pair.targetLocaleTag)
        assertEquals("Latin", pair.ocrScript)
        assertEquals(listOf(pair), TranslationLanguages.supported)
        assertTrue(TranslationLanguages.isSupported("en", "ar"))
        assertFalse(TranslationLanguages.isSupported("ar", "en"))
        assertFalse(TranslationLanguages.isSupported("en", "fr"))
    }

    @Test
    fun `cache key keeps the historical en-ar shape`() {
        // Changing this orphans every cached translation.
        assertEquals("en-ar", TranslationLanguages.CURRENT.cacheKey)
        assertEquals("en-ar", TranslationLanguages.CACHE_KEY)
        assertEquals(TranslationLanguages.CACHE_KEY, CacheContext.LANGUAGE_PAIR)
    }

    @Test
    fun `scope notice states the limit without claiming other languages`() {
        assertTrue(TranslationLanguages.SCOPE_NOTICE_AR.contains("الإنجليزية"))
        assertTrue(TranslationLanguages.SCOPE_NOTICE_AR.contains("العربية"))
        assertTrue(TranslationLanguages.SCOPE_NOTICE_AR.contains("عامية مصرية"))
        assertTrue(TranslationLanguages.SCOPE_NOTICE_AR.contains("فصحى"))
        assertTrue(TranslationLanguages.SCOPE_NOTICE_AR.contains("بس"))
    }
}
