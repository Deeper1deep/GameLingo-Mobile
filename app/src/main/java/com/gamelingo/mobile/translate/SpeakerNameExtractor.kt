package com.gamelingo.mobile.translate

/**
 * Conservative extraction of speaker names from dialogue lines that carry an
 * explicit label, e.g. `Niko: Get in the car.` or `ROMAN BELLIC: Cousin!`.
 *
 * This is the only real source of [TranslationRequest.characterNames]: the
 * OCR/dialogue pipeline records no speaker metadata, so a name is accepted
 * ONLY when a line itself labels its speaker. Anything looser (capitalised
 * words mid-sentence, glossary guesses) invents characters and then teaches
 * the prompt to keep a wrong name consistent, which is worse than none.
 *
 * Rejected on purpose: UI/objective labels ("Objective: ...", "Warning:
 * ..."), times ("12:30"), URLs, single letters, names with digits, and
 * labels whose "dialogue" is empty or letter-free. Results are bounded and
 * de-duplicated case-insensitively, first spelling wins.
 */
object SpeakerNameExtractor {

    /** Most names handed to a prompt; more than this is noise, not context. */
    const val MAX_NAMES = 8

    private const val MAX_NAME_CHARS = 24
    private const val MAX_NAME_WORDS = 3

    /**
     * `Name: dialogue` anchored at the line start. A name word is Titlecase
     * or ALL-CAPS (both common in game subtitles), optionally hyphenated or
     * apostrophised ("Mary-Jane", "O'Brien"). The dialogue must contain a
     * letter so "Niko: 123" or a bare label never counts.
     */
    private val LABELLED_LINE = Regex(
        """^\s*((?:[A-Z][a-z]+(?:[-'][A-Z]?[a-z]+)?|[A-Z]'[A-Z][a-z]+|[A-Z]{2,})(?:\s+(?:[A-Z][a-z]+(?:[-'][A-Z]?[a-z]+)?|[A-Z]'[A-Z][a-z]+|[A-Z]{2,})){0,2})\s*:\s*(\S.*)$""",
    )

    /** Labels games put before a colon that are never a person speaking. */
    private val NON_SPEAKER_LABELS = setOf(
        "objective", "mission", "warning", "note", "hint", "tip", "loading",
        "chapter", "location", "press", "hold", "time", "score", "health",
        "ammo", "money", "level", "quest", "task", "checkpoint", "reward",
        "item", "weapon", "vehicle", "radio", "phone", "message", "system",
        "tutorial", "controls", "settings", "options", "error", "success",
        "failed", "complete", "new", "the", "you", "player", "enemy",
        "narrator", "unknown", "???",
        // Sentence starters a colon can follow without labelling a speaker.
        "wait", "look", "listen", "hey", "well", "now", "then", "yes",
        "okay", "please", "thanks", "sorry", "come", "run", "stop",
    )

    /** The speaker label of one line, or null when the line labels nobody. */
    fun speakerOf(line: String): String? {
        val match = LABELLED_LINE.matchEntire(line.trim()) ?: return null
        val dialogue = match.groupValues[2]
        if (dialogue.none { it.isLetter() }) return null
        // Rebuild the name from the matched label: everything before the
        // first colon (the regex already bounded its shape and word count).
        val name = line.trim().substringBefore(':').trim().replace(Regex("\\s+"), " ")
        if (name.length !in 2..MAX_NAME_CHARS) return null
        if (name.split(' ').size > MAX_NAME_WORDS) return null
        if (name.any { it.isDigit() }) return null
        val words = name.lowercase().split(' ')
        if (words.any { it in NON_SPEAKER_LABELS }) return null
        return name
    }

    /**
     * Names labelled in [lines] (context first, current line last), bounded
     * to [MAX_NAMES] and de-duplicated case-insensitively. Pure: callers pass
     * exactly the lines they are already sending as context, so no name can
     * leak in from a previous scene or session.
     */
    fun extract(lines: List<String>): List<String> {
        val seen = HashSet<String>()
        val names = ArrayList<String>()
        for (line in lines) {
            val name = speakerOf(line) ?: continue
            if (seen.add(name.lowercase())) {
                names.add(name)
                if (names.size >= MAX_NAMES) break
            }
        }
        return names
    }

    /** Names for one request: its context lines plus the line itself. */
    fun forRequest(contextLines: List<String>, text: String): List<String> =
        extract(contextLines + text)
}
