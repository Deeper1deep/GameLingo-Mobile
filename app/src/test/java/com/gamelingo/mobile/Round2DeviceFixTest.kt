package com.gamelingo.mobile

import com.gamelingo.mobile.core.text.Deduplicator
import com.gamelingo.mobile.core.text.DialogueTextFilter
import com.gamelingo.mobile.data.settings.ArabicTranslationMode
import com.gamelingo.mobile.translate.DialogueContextLine
import com.gamelingo.mobile.translate.TranslationRequest
import com.gamelingo.mobile.translate.local.EgyptianDictionary
import com.gamelingo.mobile.translate.local.EgyptianFewShot
import com.gamelingo.mobile.translate.local.FewShotExample
import com.gamelingo.mobile.translate.local.LocalPromptBuilder
import com.gamelingo.mobile.translate.local.LocalQualityCheck
import com.gamelingo.mobile.translate.local.LocalTerminologyEnforcer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Device findings from the 0.9.6 local test (round 2), as fixtures:
 * MSA leaking back on SHORT lines/exclamations while longer lines came
 * out Egyptian, idioms still literal, name/label instability, OCR
 * fragments in the log, and an exact duplicate inside one minute.
 */
class Round2DeviceFixTest {

    private val egy = ArabicTranslationMode.EGYPTIAN_ARABIC

    private fun keep(raw: String): String =
        (DialogueTextFilter.clean(raw) as DialogueTextFilter.Result.Keep).text

    private fun rejected(raw: String): Boolean =
        DialogueTextFilter.clean(raw) is DialogueTextFilter.Result.Reject

    private fun dictionary(): EgyptianDictionary {
        val stream = javaClass.classLoader?.getResourceAsStream("egyptian_dictionary.json")
            ?: error("test resource missing: egyptian_dictionary.json")
        return EgyptianDictionary.load(stream.bufferedReader().use { it.readText() })
    }

    // ---- 1: short lines anchor on short Egyptian examples first ----

    @Test
    fun `short lines get short anchors first at full count`() {
        val really = EgyptianFewShot.select("Really?", egy)
        assertEquals(FewShotExample.Category.SHORT, really.first().category)
        assertTrue(really.any { it.egyptian.contains("بجد") })
        assertTrue(really.size > 3)

        val late = EgyptianFewShot.select("They're late.", egy)
        assertTrue(late.any { it.egyptian.contains("هما متأخرين") })

        val yeah = EgyptianFewShot.select("Yeah? Damn.", egy)
        assertTrue(yeah.any { it.egyptian.contains("إيه؟") })

        val sorry = EgyptianFewShot.select("Uhh, sorry about that.", egy)
        assertTrue(sorry.any { it.egyptian.contains("معلش") })

        val change = EgyptianFewShot.select("Ain't nothin' gonna change.", egy)
        assertTrue(change.any { it.egyptian.contains("مفيش حاجة هتتغير") })

        // Char budget still sane: short examples are tiny.
        assertTrue(
            really.sumOf { it.english.length + it.egyptian.length } <=
                EgyptianFewShot.MAX_EXAMPLE_CHARS,
        )
        // HUD lines still anchor on HUD, not short dialogue.
        val hud = EgyptianFewShot.select("Press X to open the door.", egy)
        assertEquals(FewShotExample.Category.HUD, hud.first().category)
    }

    // ---- 2: MSA drift fires on short outputs and أن-frames ----

    @Test
    fun `msa drift triggers repair on device short lines`() {
        val drifted = listOf(
            "Yeah? Damn." to "نعم؟ خرا.",
            "They're late." to "إنهم متأخرون.",
            "Really?" to "حقا؟",
            "Uhh, sorry about that." to "أه، آسف لذلك.",
            "You can look out there all day, girl." to "يمكنك أن تنظر هناك طوال النهاردة، فتاة.",
            "Lu, you staring at that window again?" to "لو، أنت تحدق في دي النافذة مرة تانية؟",
            "He doesn't mind you taking the table, but you know..." to
                "لا يمانع في أخذ الطاولة، لكنك تعرف ...",
            "I don't like to do this, but my boss told me..." to
                "لا أحب أن أفعل ده، لكن رئيسي أخبرني ...",
            "Show it to me, let me see." to "خليني أن أرى.",
            "Make it two and the menu." to "اجعلها التائمة.",
            "I get it. It's no problem." to "أحصل عليه. انها مش مشكلة.",
        )
        for ((source, output) in drifted) {
            val result = LocalQualityCheck.check(
                TranslationRequest(text = source, arabicMode = egy),
                output,
            )
            assertTrue(
                "expected MSA_REGISTER for: $output",
                LocalQualityCheck.Issue.MSA_REGISTER in result.issues,
            )
            assertTrue(result.retryWorthwhile)
        }
        // The repair instruction names the Egyptian replacements.
        val hint = LocalQualityCheck.repairHint(
            LocalQualityCheck.check(TranslationRequest(text = "Really?", arabicMode = egy), "حقا؟"),
        )
        assertTrue(hint.contains("بجد"))
        assertTrue(hint.contains("أن"))
    }

    @Test
    fun `good egyptian output does not trigger msa repair`() {
        val good = listOf(
            "Bro, I'm telling you, this place is the shit." to
                "يا صاحبي، أنا أقول لك، ده المكان جامد أوي.",
            "Could I have another ice water, please?" to "ممكن آخد مية ساقعة تانية، لو سمحت؟",
            "One coffee, please." to "قهوة واحدة لو سمحت.",
            "I get it. It's no problem." to "فهمت، مفيش مشكلة.",
            "They're late." to "هما متأخرين.",
            "Yeah? Damn." to "إيه؟ يا ساتر.",
            "Really?" to "بجد؟",
            "Show it to me, let me see." to "ورّيهولي، خلّيني أشوف.",
        )
        for ((source, output) in good) {
            val result = LocalQualityCheck.check(
                TranslationRequest(text = source, arabicMode = egy),
                output,
            )
            assertFalse(
                "unexpected MSA_REGISTER for: $output",
                LocalQualityCheck.Issue.MSA_REGISTER in result.issues,
            )
        }
    }

    // ---- 3: idiom overrides / dictionary v7 ----

    @Test
    fun `dictionary v7 covers round two idiom traps`() {
        val dictionary = dictionary()
        assertEquals(7, dictionary.version)
        assertEquals("بجد؟", dictionary.overrideFor("Really?"))
        assertEquals("هما متأخرين.", dictionary.overrideFor("They're late."))
        assertEquals("إيه؟ يا ساتر.", dictionary.overrideFor("Yeah? Damn."))
        assertEquals("فهمت، مفيش مشكلة.", dictionary.overrideFor("I get it. It's no problem."))
        assertEquals("مفيش حاجة هتتغير.", dictionary.overrideFor("Ain't nothin' gonna change."))
        assertEquals("خليهم اتنين وهات المنيو.", dictionary.overrideFor("Make it two and the menu."))
        assertEquals(
            "إنت مش عايز ليتشي كالينتي ولا حاجة؟",
            dictionary.overrideFor("You don't want a leche caliente, or something?"),
        )
        // Literal nonsense renderings are mapped out, never served.
        val shit = dictionary.toEgyptian(
            "Bro, I'm telling you, this place is the shit.",
            "يا صاحبي، أنا أقول لك، ده المكان هو الترف.",
        )
        assertTrue(shit.contains("جامد"))
        assertFalse(shit.contains("الترف"))
        val change = dictionary.toEgyptian(
            "Ain't nothin' gonna change.",
            "لا تتغير \"لا شيء\".",
        )
        assertFalse(change.contains("لا شيء"))
        // Hints reach the prompt for the partial-line idioms.
        val glossary = dictionary.glossaryTerms(
            "I have to ask you to settle up, bro",
            egy,
        )
        assertEquals("يدفع الحساب", glossary["settle up"])
        val leche = dictionary.glossaryTerms("a leche caliente, please", egy)
        assertEquals("ليتشي كالينتي", leche["leche caliente"])
    }

    // ---- 4: names, labels, stage directions, interjections ----

    @Test
    fun `pinned name variant is normalized in output and context`() {
        val request = TranslationRequest(
            text = "Jason: Lucia, is that really you?",
            glossary = mapOf("Lucia" to "لوسيا", "Jason" to "جيسون"),
            arabicMode = egy,
        )
        val out = LocalTerminologyEnforcer.enforce(request, "جيسون: لويسا، ده إنت بجد؟")
        assertTrue(out.contains("لوسيا"))
        assertFalse(out.contains("لويسا"))

        val prompt = LocalPromptBuilder.build(
            request.copy(
                contextPairs = listOf(
                    DialogueContextLine("Lucia: Really?", "لويسا: بجد؟", "Lucia"),
                ),
            ),
        )
        assertTrue(prompt.contains("لوسيا: بجد؟"))
        assertFalse(prompt.contains("لويسا"))
    }

    @Test
    fun `stage directions closed unclosed and mid line are stripped`() {
        assertEquals(
            "Customer: Bro, I'm telling you, this place is the shit.",
            keep("[bell jingles] Customer: Bro, I'm telling you, this place is the shit."),
        )
        // Unclosed bracket: direction must not bleed into the label.
        assertEquals(
            "Customer: Bro, I'm telling you, this place is the shit.",
            keep("[bell jingles Customer: Bro, I'm telling you, this place is the shit."),
        )
        assertEquals(
            "Customer: Make it two and the menu.",
            keep("Customer: [bell jingles] Make it two and the menu."),
        )
        // Bracketed UI is not a stage direction and survives.
        assertTrue(keep("[Press X] to open the door.").contains("Press X"))
    }

    @Test
    fun `mm-hmm maps cleanly and stray quotes are stripped`() {
        val request = TranslationRequest(
            text = "Lucia: MM-HMM.",
            glossary = mapOf("Lucia" to "لوسيا"),
            arabicMode = egy,
        )
        assertEquals(
            "لوسيا: مممم.",
            LocalTerminologyEnforcer.enforce(request, ".MM-HMM"),
        )
        val quoted = LocalTerminologyEnforcer.enforce(
            TranslationRequest(text = "Ain't nothin' gonna change.", arabicMode = egy),
            "لا تتغير \"لا شيء\".",
        )
        assertFalse(quoted.contains('"'))
    }

    // ---- 5: fragments never become entries ----

    @Test
    fun `bare fragments are rejected, real short dialogue kept`() {
        assertTrue(rejected("TE"))
        assertTrue(rejected("ATE [toilet flushes]"))
        assertTrue(rejected("[toilet flushes]"))
        assertTrue(rejected("INMAT)"))
        assertEquals("Run!", keep("Run!"))
        assertEquals("No!", keep("No!"))
        assertEquals("Damn.", keep("Damn."))
        assertEquals("Really?", keep("Really?"))
    }

    // ---- 6: exact duplicate inside one minute ----

    @Test
    fun `exact repeat interleaved inside a minute is suppressed, later repeat delivers`() {
        var now = 0L
        val dedup = Deduplicator(clock = { now })
        assertTrue(dedup.shouldDeliver("Lucia: I get it. It's no problem."))
        now += 5_000
        assertTrue(dedup.shouldDeliver("Jason: We'll go shopping."))
        // Identical line 45s after first delivery, other line in between:
        // same on-screen text re-read, not a genuine repeat.
        now = 45_000
        assertFalse(dedup.shouldDeliver("Lucia: I get it. It's no problem."))
        // Past the exact-duplicate window it is a genuine repeat again.
        now = 95_000
        assertTrue(dedup.shouldDeliver("Lucia: I get it. It's no problem."))
    }
}
