package com.gamelingo.mobile.translate.local

import com.gamelingo.mobile.core.text.DialogueTextFilter
import com.gamelingo.mobile.translate.SpeakerNameExtractor
import com.gamelingo.mobile.translate.TranslationRequest

/**
 * Makes the local path honour the same terminology the online prompt gets.
 *
 * Root cause from device testing: user/bundled glossary terms only ever
 * reached prompt-capable engines as hints. Marian and ML Kit never see a
 * prompt, so pinned names came out however the model felt, and role
 * speaker labels were translated as ordinary words ("Customer" ->
 * العملاء, "Prison Recording" mangled). This post-pass runs for EVERY
 * local engine result:
 *
 * 1. Speaker label: a role label gets its established Arabic role word;
 *    a person label gets its glossary rendering when one is pinned.
 * 2. Glossary terms present in the source whose rendering is missing from
 *    the output: a leftover Latin occurrence is replaced with the pinned
 *    rendering. (Replacing an unknown Arabic variant would be guessing.)
 *
 * Common English words are never enforced: a user term list containing
 * "And"/"You"/"This" (glossary suggestions gone wrong) must not corrupt
 * every sentence.
 */
object LocalTerminologyEnforcer {

    /** Words that must never be pinned/enforced as terminology. */
    val COMMON_WORDS = setOf(
        "and", "you", "this", "that", "the", "a", "an", "i", "he", "she",
        "we", "they", "it", "is", "are", "was", "were", "to", "of", "in",
        "on", "at", "for", "with", "but", "or", "if", "when", "what",
        "where", "why", "how", "who", "not", "no", "yes", "okay", "ok",
        "my", "your", "his", "her", "our", "their", "me", "him", "them",
        "us", "do", "does", "did", "have", "has", "will", "would", "can",
        "could", "should", "just", "now", "then", "here", "there",
    )

    fun isCommonWord(term: String): Boolean = term.trim().lowercase() in COMMON_WORDS

    /** Returns [output] with speaker label and pinned terms enforced. */
    fun enforce(request: TranslationRequest, output: String): String {
        var out = output.trim()
        if (out.isEmpty()) return output
        out = enforceSpeakerLabel(request, out)
        out = enforceGlossaryTerms(request, out)
        return out
    }

    private fun enforceSpeakerLabel(request: TranslationRequest, output: String): String {
        val source = request.text.trim()
        val colon = source.indexOf(':')
        if (colon <= 0) return output
        val label = source.substring(0, colon).trim()
        if (label.split(' ').size > 3) return output
        // One consistent policy (acceptance pack): role labels are kept
        // exactly as printed ("Customer:", "Waitress:", "Prison
        // Recording:") — never two Arabic variants in one session. Person
        // labels use their pinned glossary rendering when one exists.
        val arabicLabel = if (DialogueTextFilter.roleLabelArabic(label) != null) {
            label
        } else {
            SpeakerNameExtractor.speakerOf(source)?.let { speaker ->
                request.glossary.entries
                    .firstOrNull { it.key.equals(speaker, ignoreCase = true) }?.value
            } ?: return output
        }
        // Replace whatever label the engine produced (text before its
        // first colon, when that prefix is label-sized), else prepend.
        val outColon = output.indexOfFirst { it == ':' || it == '：' }
        return if (outColon in 1..40) {
            arabicLabel + ": " + output.substring(outColon + 1).trim()
        } else {
            "$arabicLabel: $output"
        }
    }

    private fun enforceGlossaryTerms(request: TranslationRequest, output: String): String {
        var out = output
        // Longest first so multi-word terms win over their substrings.
        val terms = request.glossary.entries
            .filter { (en, ar) -> en.isNotBlank() && ar.isNotBlank() && !isCommonWord(en) }
            .sortedByDescending { it.key.length }
        for ((en, ar) in terms) {
            if (out.contains(ar)) continue
            if (!containsWord(request.text, en)) continue
            // Leftover Latin form in the output -> pinned rendering.
            val latin = Regex(
                "(?<![A-Za-z])" + Regex.escape(en) + "(?![A-Za-z])",
                RegexOption.IGNORE_CASE,
            )
            if (latin.containsMatchIn(out)) {
                out = latin.replace(out, ar)
            }
        }
        return out
    }

    private fun containsWord(text: String, term: String): Boolean =
        Regex(
            "(?<![A-Za-z])" + Regex.escape(term.trim()) + "(?![A-Za-z])",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(text)
}
