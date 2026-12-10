package com.gamelingo.mobile

import com.gamelingo.mobile.core.context.GlossarySuggester
import com.gamelingo.mobile.core.diagnostics.PipelineTrace
import com.gamelingo.mobile.core.text.Deduplicator
import com.gamelingo.mobile.core.text.DialogueTextFilter
import com.gamelingo.mobile.data.settings.ArabicTranslationMode
import com.gamelingo.mobile.translate.TranslationRequest
import com.gamelingo.mobile.translate.local.EgyptianDictionary
import com.gamelingo.mobile.translate.local.EgyptianFewShot
import com.gamelingo.mobile.translate.local.LocalPromptBuilder
import com.gamelingo.mobile.translate.local.LocalTerminologyEnforcer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Device findings from the first 0.9.5 local test, as fixtures: credits
 * pollution, OCR near-duplicates, literal MSA, slang traps, terminology
 * and speaker labels.
 */
class DeviceFindingsFixTest {

    private fun keep(raw: String): String =
        (DialogueTextFilter.clean(raw) as DialogueTextFilter.Result.Keep).text

    private fun rejected(raw: String): Boolean =
        DialogueTextFilter.clean(raw) is DialogueTextFilter.Result.Reject

    // ---- C: non-dialogue filtering ----

    @Test
    fun `credits prefix glued to dialogue is stripped`() {
        assertEquals(
            "Jason: We'll go shopping.",
            keep("adam de OLiVeRa daRRen iddon PReshanG KRiShnan Jason: We'll go shopping."),
        )
        assertEquals(
            "Prison Recording: This is a free call from:",
            keep("SaRa FORbes onathan FODt daniel_smith Prison Recording: This is a free call from:"),
        )
    }

    @Test
    fun `whole credits frames and fragments are rejected`() {
        assertTrue(rejected("JacK davidson 2sús cobo banó nat FULLeR"))
        assertTrue(rejected("di POoh JOey henson james GeiXeira"))
        assertTrue(rejected("INMAT)"))
    }

    @Test
    fun `real dialogue is never filtered`() {
        assertEquals("Jason: We'll go shopping.", keep("Jason: We'll go shopping."))
        assertEquals("Lucia: I'll just go out on my own.", keep("Lucia: I'll just go out on my own."))
        assertEquals("Wait, look at that door over there.", keep("Wait, look at that door over there."))
        assertEquals("Run!", keep("Run!"))
        assertEquals(
            "Customer: Make it two and the menu.",
            keep("Customer: Make it two and the menu."),
        )
        // Clean controls from the device log must not regress.
        assertEquals(
            "Jason: Lucia, is that really you?",
            keep("Jason: Lucia, is that really you?"),
        )
        assertEquals(
            "Lucia: Could I have another ice water, please?",
            keep("Lucia: Could I have another ice water, please?"),
        )
        // Stage directions do not derail the line.
        assertEquals(
            "Customer: Bro, I'm telling you, this place is the shit.",
            keep("[bell jingles] Customer: Bro, I'm telling you, this place is the shit."),
        )
    }

    // ---- C: fuzzy near-duplicate suppression ----

    @Test
    fun `interleaved banner variants are suppressed, new lines are not`() {
        var now = 0L
        val dedup = Deduplicator(clock = { now })
        assertTrue(dedup.shouldDeliver("Prison Recording: This is a free call from:"))
        now += 1_000
        assertTrue(dedup.shouldDeliver("Jason: We'll go shopping."))
        now += 1_000
        // OCR variant of the banner, interleaved with real dialogue.
        assertFalse(dedup.shouldDeliver("Prison Recording: This is a free call from"))
        now += 1_000
        assertTrue(dedup.shouldDeliver("Lucia: This is bullshit."))
        now += 1_000
        assertFalse(dedup.shouldDeliver("Prison Recording: This is a free cali from:"))
    }

    @Test
    fun `negation and number changes bypass near-duplicate suppression`() {
        var now = 0L
        val dedup = Deduplicator(clock = { now })
        assertTrue(dedup.shouldDeliver("You have 3 minutes to leave the building now"))
        now += 1_000
        assertTrue(dedup.shouldDeliver("Jason: Hold on a second."))
        now += 1_000
        assertTrue(dedup.shouldDeliver("You have 5 minutes to leave the building now"))
        now += 1_000
        assertTrue(dedup.shouldDeliver("Lucia: Wait for me."))
        now += 1_000
        assertTrue(dedup.shouldDeliver("You do not have 5 minutes to leave the building now"))
    }

    // ---- B: terminology + speaker labels ----

    @Test
    fun `role speaker labels are kept exactly as printed, one consistent policy`() {
        val customer = TranslationRequest(text = "Customer: Make it two and the menu.")
        assertEquals(
            "Customer: خليهم اتنين وهات المنيو.",
            LocalTerminologyEnforcer.enforce(customer, "العملاء: خليهم اتنين وهات المنيو."),
        )
        val waitress = TranslationRequest(text = "Waitress: Another one?")
        assertEquals(
            "Waitress: واحد تاني؟",
            LocalTerminologyEnforcer.enforce(waitress, "نادلة: واحد تاني؟"),
        )
    }

    @Test
    fun `pinned name rendering is enforced on the speaker label`() {
        val request = TranslationRequest(
            text = "Lucia: I'll just go out on my own.",
            glossary = mapOf("Lucia" to "لوسيا"),
        )
        assertEquals(
            "لوسيا: هطلع لوحدي وخلاص.",
            LocalTerminologyEnforcer.enforce(request, "Lucia: هطلع لوحدي وخلاص."),
        )
    }

    @Test
    fun `common words are never enforced as terminology`() {
        assertTrue(LocalTerminologyEnforcer.isCommonWord("And"))
        assertTrue(LocalTerminologyEnforcer.isCommonWord("You"))
        assertTrue(LocalTerminologyEnforcer.isCommonWord("This"))
        assertFalse(LocalTerminologyEnforcer.isCommonWord("Lucia"))
        val request = TranslationRequest(
            text = "And you know this place.",
            glossary = mapOf("And" to "و", "You" to "إنت", "This" to "ده"),
        )
        assertEquals(
            "وإنت عارف المكان ده.",
            LocalTerminologyEnforcer.enforce(request, "وإنت عارف المكان ده."),
        )
    }

    @Test
    fun `common words are not suggested as glossary terms`() {
        val lines = listOf(
            "And then You said This is the place",
            "And again You told me This was it",
            "Lucia told Jason that Lucia left",
        )
        val suggestions = GlossarySuggester.suggest(lines, existing = emptyList())
        assertFalse(suggestions.contains("And"))
        assertFalse(suggestions.contains("You"))
        assertFalse(suggestions.contains("This"))
    }

    // ---- A: settings reach the local prompt; adaptive budget ----

    @Test
    fun `egyptian mode and glossary reach the local prompt`() {
        val request = TranslationRequest(
            text = "Bro, this place is the shit.",
            glossary = mapOf("bro" to "صاحبي"),
            arabicMode = ArabicTranslationMode.EGYPTIAN_ARABIC,
        )
        val prompt = LocalPromptBuilder.build(request)
        assertTrue(prompt.contains("Target: Egyptian Arabic"))
        assertTrue(prompt.contains("bro = صاحبي"))
        assertTrue(prompt.contains("جامد"))
        val msa = LocalPromptBuilder.build(
            request.copy(arabicMode = ArabicTranslationMode.MODERN_STANDARD_ARABIC),
        )
        assertTrue(msa.contains("Target: Modern Standard Arabic"))
        assertFalse(msa.contains("Style examples"))
    }

    @Test
    fun `short plain lines get short anchors first, slang keeps full`() {
        // Round 2: the trimmed set leaked MSA on short lines, so short
        // dialogue now anchors on SHORT examples at full count.
        val plain = EgyptianFewShot.select(
            "Hold on a second.",
            ArabicTranslationMode.EGYPTIAN_ARABIC,
        )
        assertEquals(
            com.gamelingo.mobile.translate.local.FewShotExample.Category.SHORT,
            plain.first().category,
        )
        val slang = EgyptianFewShot.select(
            "Bro, I'm telling you, this place is the shit.",
            ArabicTranslationMode.EGYPTIAN_ARABIC,
        )
        assertTrue(slang.any { it.egyptian.contains("جامد") })
    }

    @Test
    fun `dictionary v7 turns device msa output egyptian`() {
        val stream = javaClass.classLoader?.getResourceAsStream("egyptian_dictionary.json")
            ?: error("test resource missing: egyptian_dictionary.json")
        val dictionary = EgyptianDictionary.load(stream.bufferedReader().use { it.readText() })
        assertEquals(7, dictionary.version)
        assertEquals(
            "هروح لوحدي بس.",
            dictionary.toEgyptian("I'll just go out on my own.", "سأذهب بمفردي فقط."),
        )
        assertEquals(
            "ده كلام فاضي.",
            dictionary.toEgyptian("This is bullshit.", "هذا هراء."),
        )
        val glossary = dictionary.glossaryTerms(
            "Lucia and Jason, bro, this place is the shit",
            ArabicTranslationMode.EGYPTIAN_ARABIC,
        )
        assertEquals("لوسيا", glossary["Lucia"])
        assertEquals("جيسون", glossary["Jason"])
        assertEquals("صاحبي", glossary["bro"])
    }

    // ---- Latency diagnostics per engine ----

    @Test
    fun `latency is grouped per engine for local vs online comparison`() {
        PipelineTrace.clear()
        fun event(engine: String, ms: Long, total: Long) = PipelineTrace.Event(
            atMillis = 0L, subtitleId = 1L, outcome = "accepted", engineId = engine,
            sourceChars = 10, outputChars = 10, issues = emptyList(),
            retried = false, fromCache = false, engineMillis = ms,
            queueWaitMillis = 0L, totalMillis = total,
        )
        PipelineTrace.record(event("translategemma-4b-v1", 900L, 1_100L))
        PipelineTrace.record(event("translategemma-4b-v1+qc", 1_500L, 1_700L))
        PipelineTrace.record(event("gemini", 400L, 600L))
        val byEngine = PipelineTrace.latencyByEngine()
        assertEquals(2, byEngine.size)
        val local = byEngine.first { it.engineId == "translategemma-4b-v1" }
        assertEquals(2, local.events)
        assertEquals(1_500L, local.lastEngineMs)
        val online = byEngine.first { it.engineId == "gemini" }
        assertEquals(400L, online.engineP50Ms)
        assertTrue(PipelineTrace.export().contains("engineLatency translategemma-4b-v1"))
        PipelineTrace.clear()
    }
}
