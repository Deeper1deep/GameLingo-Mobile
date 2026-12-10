package com.gamelingo.mobile.core.text

/**
 * Rejects/strips non-dialogue OCR text before it can pollute translation,
 * context and history. Device evidence (0.9.5, GTA-style credits over
 * dialogue): name runs glued to real lines ("adam de OLiVeRa daRRen iddon
 * PReshanG KRiShnan Jason: We'll go shopping."), whole credits frames
 * ("JacK davidson 2sús cobo banó nat FULLeR"), banner prefixes
 * ("SaRa FORbes onathan FODt daniel_smith Prison Recording: ...") and
 * fragments ("INMAT)").
 *
 * Conservative by design: a line with ordinary sentence words is always
 * kept untouched. Only (a) a long name-like prefix before a real
 * "Speaker: dialogue" tail is stripped, (b) a whole line that is almost
 * entirely name-like tokens with OCR case garbage is rejected, and
 * (c) bracket fragments with no sentence shape are rejected.
 */
object DialogueTextFilter {

    sealed interface Result {
        /** Line to translate (possibly with a credits prefix stripped). */
        data class Keep(val text: String, val strippedPrefix: Boolean = false) : Result

        /** Non-dialogue reading; [kind] is for diagnostics/tests. */
        data class Reject(val kind: Kind) : Result
    }

    enum class Kind { CREDITS_NAME_RUN, FRAGMENT }

    /** Words that mark a real sentence; their presence vetoes name-run rejection. */
    private val SENTENCE_WORDS = setOf(
        "the", "a", "an", "i", "you", "he", "she", "we", "they", "it",
        "is", "are", "was", "were", "am", "be", "been", "do", "does", "did",
        "have", "has", "had", "will", "would", "can", "could", "should",
        "to", "of", "in", "on", "at", "for", "with", "and", "but", "or",
        "if", "when", "what", "where", "why", "how", "who", "not", "no",
        "yes", "okay", "ok", "please", "thanks", "sorry", "come", "go",
        "get", "got", "let", "lets", "want", "need", "know", "think",
        "this", "that", "here", "there", "now", "then", "just", "really",
    )

    /** Lowercase name particles that legitimately appear inside credits. */
    private val NAME_PARTICLES = setOf("de", "del", "la", "le", "van", "von", "der", "di", "da", "dos", "das")

    /**
     * Role/system labels games print before a colon. These are labels, not
     * people: the translation layer renders them with the established
     * Arabic role word (or keeps them), never as a mangled plural/verb.
     */
    val ROLE_LABELS: Map<String, String> = mapOf(
        "customer" to "العميل",
        "waitress" to "النادلة",
        "waiter" to "النادل",
        "prison recording" to "تسجيل السجن",
        "recording" to "تسجيل",
        "radio" to "الراديو",
        "phone" to "الهاتف",
        "narrator" to "الراوي",
        "unknown" to "مجهول",
        "man" to "رجل",
        "woman" to "امرأة",
        "boy" to "ولد",
        "girl" to "بنت",
        "guard" to "الحارس",
        "officer" to "الضابط",
        "doctor" to "الدكتور",
        "driver" to "السائق",
        "bartender" to "الساقي",
        "clerk" to "الموظف",
        "announcer" to "المذيع",
        "system" to "النظام",
    )

    /** The established Arabic rendering for a role label, or null. */
    fun roleLabelArabic(label: String): String? =
        ROLE_LABELS[label.trim().lowercase().replace(Regex("\\s+"), " ")]

    fun clean(raw: String): Result {
        var text = raw.replace(Regex("\\s+"), " ").trim()
        if (text.isEmpty()) return Result.Reject(Kind.FRAGMENT)
        // Stage directions are not dialogue wherever they sit: leading
        // ("[bell jingles] Customer: ..."), trailing ("ATE [toilet
        // flushes]"), mid-line, and UNCLOSED leading ones from OCR
        // ("[bell jingles Customer: ..." became the label عميل جينجلز).
        text = stripStageDirections(text)
        if (text.isEmpty() || isFragment(text)) return Result.Reject(Kind.FRAGMENT)

        stripCreditsPrefix(text)?.let { return Result.Keep(it, strippedPrefix = true) }

        if (isNameRun(text)) return Result.Reject(Kind.CREDITS_NAME_RUN)
        return Result.Keep(text)
    }


    /** Words that mark a bracketed span as a stage direction, not UI text. */
    private val STAGE_WORDS = setOf(
        "bell", "jingles", "jingle", "toilet", "flushes", "flush", "sighs",
        "sigh", "laughs", "laughing", "chuckles", "door", "slams", "phone",
        "rings", "ringing", "music", "plays", "gunshot", "gunshots", "siren",
        "sirens", "engine", "revving", "tires", "screech", "knocking",
        "knock", "coughs", "coughing", "breathing", "panting", "sobbing",
        "crying", "screaming", "shouting", "whispering", "murmuring",
        "applause", "cheering", "static", "beep", "beeping", "alarm",
        "thunder", "rain", "wind", "birds", "chirping", "dog", "barking",
        "indistinct", "unintelligible", "inaudible", "muffled", "distant",
        "overlapping", "chatter", "crowd", "gasps", "gasp", "groans",
        "grunts", "snoring", "yawning", "sneezes", "hiccups", "vomiting",
        "splash", "splashing", "footsteps", "creaking", "buzzing", "humming",
    )

    private fun isStageSpan(span: String): Boolean {
        val words = span.lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        if (words.isEmpty() || words.size > 5) return false
        if (words.any { it in setOf("press", "button", "hold", "tap", "click") }) return false
        return words.any { it in STAGE_WORDS }
    }

    /**
     * Removes bracketed stage directions (closed anywhere, unclosed at
     * the start before a speaker label). Bracketed UI ("[Press X]") and
     * bracketed dialogue survive: only spans containing a direction word
     * are dropped.
     */
    internal fun stripStageDirections(text: String): String {
        var out = Regex("""\[([^\]]{1,60})\]""").replace(text) { match ->
            if (isStageSpan(match.groupValues[1])) " " else match.value
        }
        // Unclosed leading direction: "[bell jingles Customer: ..." — the
        // closing bracket was lost to OCR and the direction words would
        // otherwise be absorbed into the speaker label.
        val unclosed = Regex("""^\[([A-Za-z][A-Za-z ]{1,40}?)\s+(?=[A-Z][A-Za-z ]{0,30}:)""")
            .find(out)
        if (unclosed != null && isStageSpan(unclosed.groupValues[1])) {
            out = out.substring(unclosed.range.last + 1)
        }
        // A lone unclosed direction with nothing after it.
        val lone = Regex("""^\[([^\]]{1,60})$""").find(out.trim())
        if (lone != null && isStageSpan(lone.groupValues[1])) return ""
        return out.replace(Regex("\\s+"), " ").trim()
            .trimStart(',', ';').trim()
    }

    /** Short all-caps tokens that ARE real one-word dialogue. */
    private val SHORT_DIALOGUE_WORDS = setOf(
        "ok", "no", "yes", "run", "go", "stop", "wait", "help", "damn",
        "shit", "wow", "hey", "bye", "die", "fire", "down", "back", "now",
        "why", "what", "who", "how", "oh", "ah", "ow", "ha",
    )

    /**
     * "INMAT)" shape: a single token with an unbalanced closing bracket, or
     * a token run with almost no letters. Real one-word dialogue ("Run!",
     * "Lucia.") has balanced punctuation and a pronounceable shape.
     */
    private fun isFragment(text: String): Boolean {
        val letters = text.count { it.isLetter() }
        if (letters < 2) return true
        val tokens = text.split(' ')
        if (tokens.size == 1) {
            val token = tokens[0]
            val opens = token.count { it in "([{" }
            val closes = token.count { it in ")]}" }
            if (closes > opens) return true
            // All-caps gibberish with digits/underscores is a UI fragment,
            // not a shouted word ("STOP!" stays: pure letters + '!').
            if (token.any { it.isDigit() || it == '_' } && token.none { it.isLowerCase() }) return true
        }
        // Minimum-meaningful-token rule (device: bare "TE" and
        // "ATE [toilet flushes]" became log entries): a line whose every
        // token is a tiny all-caps fragment with no sentence word is OCR
        // debris, not dialogue. Real shouted words are allowlisted.
        val wordTokens = tokens.map { it.trim('.', ',', '!', '?', '"', '(', ')', '[', ']') }
            .filter { it.isNotEmpty() }
        if (wordTokens.isNotEmpty() && wordTokens.size <= 2 &&
            wordTokens.all { token ->
                token.length <= 3 && token.none { it.isLowerCase() } &&
                    token.lowercase() !in SHORT_DIALOGUE_WORDS &&
                    token.lowercase() !in SENTENCE_WORDS
            }
        ) {
            return true
        }
        return false
    }

    /**
     * Finds a real "Speaker: dialogue" tail preceded by a long name-like
     * prefix and returns only the tail. The speaker may be a person
     * ("Jason:") or a role label ("Prison Recording:"); the prefix must be
     * at least four tokens and overwhelmingly name-like, so ordinary
     * sentences containing a colon are never touched.
     */
    private fun stripCreditsPrefix(text: String): String? {
        // Candidate label starts: try the last colon first (credits glue
        // several names before the one real label).
        var colon = text.lastIndexOf(':')
        while (colon > 0) {
            val dialogue = text.substring(colon + 1).trim()
            if (dialogue.count { it.isLetter() } >= 3) {
                val before = text.substring(0, colon).trim()
                val words = before.split(' ')
                // Label is the last 1-3 words before the colon. Role labels
                // match longest-first ("Prison Recording", not "Recording");
                // person labels shortest-first so credits names are not
                // absorbed into the speaker name.
                val labelSizes = (3 downTo 1).filter { size ->
                    words.size > size &&
                        roleLabelArabic(words.takeLast(size).joinToString(" ")) != null
                } + (1..3)
                for (labelWords in labelSizes.distinct()) {
                    if (words.size <= labelWords) continue
                    val label = words.takeLast(labelWords).joinToString(" ")
                    val prefix = words.dropLast(labelWords)
                    if (prefix.size < 4) continue
                    if (!isPlausibleLabel(label)) continue
                    if (nameLikeRatio(prefix) >= 0.8f && prefix.none { it.lowercase().trim('.', ',') in SENTENCE_WORDS }) {
                        return "$label: $dialogue"
                    }
                }
            }
            colon = text.lastIndexOf(':', colon - 1)
        }
        return null
    }

    private fun isPlausibleLabel(label: String): Boolean {
        if (roleLabelArabic(label) != null) return true
        // Person label: Titlecase / ALL-CAPS words, no digits/underscores.
        return label.split(' ').all { word ->
            word.length >= 2 && word.all { it.isLetter() || it == '-' || it == '\'' } &&
                (word.first().isUpperCase())
        }
    }

    /**
     * Whole-line credits: many tokens, almost all name-like, several with
     * OCR case garbage (mixed internal capitals, digits inside words,
     * underscores), and no sentence words. A normal subtitle always has
     * sentence words or clean casing, so it survives.
     */
    private fun isNameRun(text: String): Boolean {
        val tokens = text.split(' ').map { it.trim('.', ',', '!', '?', '"') }.filter { it.isNotEmpty() }
        if (tokens.size < 5) return false
        if (tokens.any { it.lowercase() in SENTENCE_WORDS }) return false
        if (nameLikeRatio(tokens) < 0.8f) return false
        val garbage = tokens.count { hasCaseGarbage(it) }
        // Clean Titlecase credits ("John Smith Jane Doe ...") also count:
        // five-plus capitalised tokens and not one sentence word is not
        // dialogue anyone speaks.
        val capitalised = tokens.count { it.firstOrNull()?.isUpperCase() == true }
        return garbage >= 2 || capitalised >= tokens.size - 1
    }

    private fun nameLikeRatio(tokens: List<String>): Float {
        if (tokens.isEmpty()) return 0f
        val nameLike = tokens.count { token ->
            val clean = token.trim('.', ',', '!', '?', '"', '(', ')')
            clean.isNotEmpty() && (
                clean.lowercase() in NAME_PARTICLES ||
                    clean.first().isUpperCase() ||
                    hasCaseGarbage(clean) ||
                    // Lowercase surname OCR ("davidson", "henson"): still a
                    // name token when it is not a sentence word.
                    (clean.all { it.isLowerCase() || it == '-' || it == '\'' } &&
                        clean.lowercase() !in SENTENCE_WORDS && clean.length >= 3)
                )
        }
        return nameLike.toFloat() / tokens.size
    }

    /** OCR case garbage: "OLiVeRa", "PReshanG", "2sús", "daniel_smith", "JO2y". */
    private fun hasCaseGarbage(token: String): Boolean {
        if (token.any { it == '_' }) return true
        if (token.any { it.isDigit() } && token.any { it.isLetter() }) return true
        val letters = token.filter { it.isLetter() }
        if (letters.length < 3) return false
        // Two initial capitals collapsing into lowercase ("POoh", "JOey"):
        // OCR case flicker on a name, not real casing (acronyms stay all-caps,
        // Titlecase has exactly one initial capital).
        if (letters[0].isUpperCase() && letters[1].isUpperCase() && letters[2].isLowerCase()) {
            return true
        }
        // Uppercase after a lowercase, or alternating case: not real casing.
        var seenLower = false
        var transitions = 0
        var prevUpper: Boolean? = null
        for (ch in letters) {
            val upper = ch.isUpperCase()
            if (!upper) seenLower = true
            if (upper && seenLower) return true
            if (prevUpper != null && prevUpper != upper) transitions++
            prevUpper = upper
        }
        return transitions >= 3
    }
}
