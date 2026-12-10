package com.gamelingo.mobile.translate

import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The provider answered a batch, but not with exactly one usable translation
 * per input line. Nothing from such an answer is ever shown: the caller
 * translates those lines one by one instead, so a translation can never land
 * on the wrong sentence.
 */
class BatchMisalignedException(message: String) : IOException(message)

/**
 * Pure helpers for translating several subtitle lines in ONE provider request.
 *
 * Why: the free tier limits requests per minute and per day, not tokens, so
 * grouping the lines that are already waiting costs far fewer requests than
 * one request per line, without skipping any line.
 */
object BatchFormat {
    /** Most lines sent in one request. */
    const val MAX_LINES = 8

    /** Most source characters sent in one request. */
    const val MAX_CHARS = 1_200

    /**
     * Output budget proportional to the source: a fixed per-line allowance
     * truncated long lines and wasted budget on short ones. Roughly two
     * tokens per source character (Arabic renders denser than English)
     * plus per-entry JSON overhead, bounded so one batch cannot run away.
     */
    fun maxOutputTokens(lineCount: Int, totalSourceChars: Int = 0): Int =
        (128 + lineCount * 48 + totalSourceChars * 2).coerceIn(256, 2_048)

    /**
     * The batch output contract. The full batch system prompt is composed by
     * [PromptComposer.batchSystemPrompt], which replaces the single-line
     * output rule instead of contradicting it; this alias stays for callers
     * that only need the contract text.
     */
    const val SYSTEM_SUFFIX: String = PromptComposer.BATCH_OUTPUT_MODULE

    /** One physical line: embedded newlines in untrusted text must not fake structure. */
    private fun flat(text: String): String = text.replace(Regex("\\s*\\n\\s*"), " ").trim()

    fun userPrompt(
        lines: List<String>,
        contextLines: List<String>,
        glossary: Map<String, String>,
        /** Meaning hints per line, keyed by the 1-based line number; empty hints are skipped. */
        hints: Map<Int, String> = emptyMap(),
        /**
         * Brief dialogue context per line, same order as [lines]. Lines in one
         * batch were captured back to back, so their contexts overlap; the
         * union (oldest first, capped) is sent once instead of repeating a
         * near-identical block per line.
         */
        lineContexts: List<List<String>> = emptyList(),
        /** Speaker/character names seen in these lines; kept consistent across the batch. */
        characterNames: List<String> = emptyList(),
    ): String {
        val builder = StringBuilder()
        val context = (contextLines + lineContexts.flatten())
            .map { flat(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .takeLast(MAX_CONTEXT_LINES)
        if (context.isNotEmpty()) {
            builder.append("Earlier dialogue context, oldest first (do not translate):\n")
            context.forEach { builder.append("- ").append(it).append('\n') }
            builder.append('\n')
        }
        val names = characterNames.map { flat(it) }.filter { it.isNotEmpty() }.distinct().take(12)
        if (names.isNotEmpty()) {
            builder.append("Character names (keep each name consistent; do not translate names):\n")
            names.forEach { builder.append("- ").append(it).append('\n') }
            builder.append('\n')
        }
        if (glossary.isNotEmpty()) {
            builder.append("Glossary (use these renderings):\n")
            glossary.forEach { (en, ar) ->
                builder.append("- ").append(flat(en)).append(" = ").append(flat(ar)).append('\n')
            }
            builder.append('\n')
        }
        builder.append("Translate these ").append(lines.size)
            .append(" consecutive lines, in dialogue order:\n")
        lines.forEachIndexed { index, line ->
            builder.append(index + 1).append(". ").append(flat(line)).append('\n')
        }
        hints.filterValues { it.isNotBlank() }.forEach { (number, hint) ->
            builder.append("\nMeaning hints for line ").append(number).append(": ")
                .append(flat(hint))
        }
        return builder.toString().trimEnd()
    }

    /** Context lines sent with one batch, however many the per-line contexts held. */
    const val MAX_CONTEXT_LINES = 8

    /** Words of the source line the model must copy back, so every answer can be matched to its line. */
    const val ECHO_WORDS = 3

    private fun tokens(text: String): List<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

    /**
     * Per input line: its translation, or null when that entry cannot be trusted and the line must be
     * translated on its own. The answer is a JSON array of objects {"n": line number, "src": first words
     * of the source line copied back, "t": translation}. An entry is used only when
     * - "n" is an integer between 1 and the number of lines,
     * - that "n" appears exactly once (duplicates reject every copy),
     * - "src" is the start of THAT line's source text (same words, case and punctuation ignored),
     * - "t" is a non-blank string.
     * Entries are placed by their number, so a different order is harmless. A missing number leaves that line
     * null. Returns null when the answer is not a JSON array at all.
     *
     * Limit: this catches shifted, duplicated, dropped and mislabeled entries. It cannot prove that the
     * translation text inside a correctly labeled entry belongs to that line: a model that copies the right
     * echo but writes another line's translation would pass (the quality gate catches only some of those).
     */
    fun parseEntries(raw: String, sources: List<String>): List<String?>? {
        if (sources.isEmpty()) return null
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        val array = runCatching { Json.parseToJsonElement(raw.substring(start, end + 1)) }.getOrNull() as? JsonArray
            ?: return null
        val byNumber = HashMap<Int, MutableList<JsonObject>>()
        for (item in array) {
            val obj = item as? JsonObject ?: continue
            val n = (obj["n"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull() ?: continue
            if (n < 1 || n > sources.size) continue
            byNumber.getOrPut(n) { ArrayList() }.add(obj)
        }
        return sources.mapIndexed { index, source ->
            val entries = byNumber[index + 1] ?: return@mapIndexed null
            if (entries.size != 1) return@mapIndexed null
            val obj = entries.first()
            val echo = tokens((obj["src"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapIndexed null)
            val sourceTokens = tokens(source)
            if (echo.isEmpty() || echo.size > sourceTokens.size) return@mapIndexed null
            if (echo != sourceTokens.take(echo.size)) return@mapIndexed null
            if (echo.size < minOf(ECHO_WORDS, sourceTokens.size)) return@mapIndexed null
            val t = (obj["t"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: return@mapIndexed null
            t.ifEmpty { null }
        }
    }
}
