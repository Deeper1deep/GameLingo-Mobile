package com.gamelingo.mobile.translate.local

import com.gamelingo.mobile.core.quality.TranslationQualityGate
import com.gamelingo.mobile.core.translation.LineClassifier
import com.gamelingo.mobile.core.translation.LineKind
import com.gamelingo.mobile.data.settings.ArabicTranslationMode
import com.gamelingo.mobile.translate.TranslationRequest

/**
 * Phase-3 local-translation quality layer for the promptable on-device model
 * (TranslateGemma 4B). Everything here is pure and unit-testable: prompt
 * construction, sampling presets, output checks and the benchmark scoring.
 * None of it touches the ~2 GB model file, so no re-download is ever needed;
 * the improvements ship inside the app update.
 *
 * Diagnosis this addresses: the old prompt was instructions only (no
 * examples), temperature 0.2 (near-greedy, literal), glossary hints were
 * dumped unsorted, and context was English-only without the translations
 * already produced or the speaker.
 */

/**
 * Sampling presets, A/B-ready. [DEFAULT] is the justified starting point:
 * 0.2 was so conservative the model stayed with the safest literal wording;
 * 0.45 with top-p 0.92 lets it pick natural Egyptian phrasing while top-k 40
 * still fences off drift. [CONSERVATIVE] is the repair-retry setting (a
 * failed check means "be more careful", not "be more creative").
 * [CREATIVE] exists for on-device A/B against [LocalBenchmark]; the winner
 * is chosen by benchmark numbers on a real device, not by taste.
 */
object LocalSampling {
    data class Config(val topK: Int, val topP: Double, val temperature: Double, val label: String)

    val CONSERVATIVE = Config(topK = 40, topP = 0.9, temperature = 0.2, label = "conservative-0.2")
    val DEFAULT = Config(topK = 40, topP = 0.92, temperature = 0.45, label = "default-0.45")
    val CREATIVE = Config(topK = 40, topP = 0.95, temperature = 0.65, label = "creative-0.65")

    /** Every preset an on-device A/B run should compare, in order. */
    val AB_PRESETS: List<Config> = listOf(CONSERVATIVE, DEFAULT, CREATIVE)
}

/** One style example: how this exact kind of line should land in Egyptian. */
data class FewShotExample(val english: String, val egyptian: String, val category: Category) {
    enum class Category { SHORT, IDIOM, WARNING, THREAT, SARCASM, DIALOGUE, EMOTION, HUD, GAME, NEGATION }
}

/**
 * Egyptian few-shot examples, selected per line instead of dumping all of
 * them into every prompt: a HUD line pays for HUD examples, a threat for
 * threat examples. Capped by count and characters so the prompt stays
 * inside a sane on-device token budget (prefill cost is latency).
 */
object EgyptianFewShot {

    const val MAX_EXAMPLES = 6
    const val MAX_EXAMPLE_CHARS = 720

    /**
     * Short lines are where MSA leaks back (device 0.9.6: "Really?" ->
     * حقا؟, "They're late." -> إنهم متأخرون) because the old trimmed set
     * gave them 3 generic idiom examples and no short-dialogue anchor.
     * They now get the full count of SHORT examples first; the examples
     * themselves are tiny, so prefill stays inside the same char cap.
     * Prefill is saved on context pairs instead (see LocalPromptBuilder).
     */
    const val SHORT_LINE_CHARS = 60

    /** SHORT anchors per line; the rest of the slots serve signal categories. */
    const val SHORT_CATEGORY_CAP = 3

    val EXAMPLES: List<FewShotExample> = listOf(
        // Short dialogue/exclamation anchors (device 0.9.6): these exact
        // shapes came back MSA when short lines got generic idiom examples.
        FewShotExample("Yeah?", "إيه؟", FewShotExample.Category.SHORT),
        FewShotExample("Really?", "بجد؟", FewShotExample.Category.SHORT),
        FewShotExample("They're late.", "هما متأخرين.", FewShotExample.Category.SHORT),
        FewShotExample("Uhh, sorry about that.", "آه، معلش على كده.", FewShotExample.Category.SHORT),
        FewShotExample("Yeah? Damn.", "إيه؟ يا ساتر.", FewShotExample.Category.SHORT),
        FewShotExample("Damn.", "يا ساتر.", FewShotExample.Category.SHORT),
        FewShotExample("Shit...", "خرا...", FewShotExample.Category.SHORT),
        FewShotExample("Ain't nothin' gonna change.", "مفيش حاجة هتتغير.", FewShotExample.Category.SHORT),
        FewShotExample("I get it. It's no problem.", "فهمت، مفيش مشكلة.", FewShotExample.Category.SHORT),
        FewShotExample("Mm-hmm.", "مممم.", FewShotExample.Category.SHORT),
        FewShotExample("Show it to me, let me see.", "ورّيهولي، خلّيني أشوف.", FewShotExample.Category.SHORT),
        FewShotExample("You need to settle up first.", "لازم تدفع الحساب الأول.", FewShotExample.Category.DIALOGUE),
        FewShotExample(
            "You don't want a leche caliente, or something?",
            "إنت مش عايز ليتشي كالينتي ولا حاجة؟",
            FewShotExample.Category.DIALOGUE,
        ),
        FewShotExample(
            "Bro, I'm telling you, this place is the shit.",
            "يا صاحبي، بقولك المكان ده جامد أوي.",
            FewShotExample.Category.IDIOM,
        ),
        FewShotExample("You have got to be kidding me.", "إنت بتهزر أكيد.", FewShotExample.Category.IDIOM),
        FewShotExample("Break a leg!", "بالتوفيق!", FewShotExample.Category.IDIOM),
        FewShotExample("Cut it out!", "بطّل بقى!", FewShotExample.Category.IDIOM),
        FewShotExample("Piece of cake.", "سهلة أوي.", FewShotExample.Category.IDIOM),
        FewShotExample("Watch your back.", "خلّي بالك من ضهرك.", FewShotExample.Category.WARNING),
        FewShotExample("Don't even think about it.", "ما تفكرش حتى.", FewShotExample.Category.WARNING),
        FewShotExample("I'll make you pay for this.", "هخليك تدفع تمن اللي عملته.", FewShotExample.Category.THREAT),
        FewShotExample("I swear, if you die on me…", "وحياة ربنا لو متّ عليّا…", FewShotExample.Category.EMOTION),
        FewShotExample("Great. Just great.", "جميل… جميل أوي.", FewShotExample.Category.SARCASM),
        FewShotExample("It's not my fault!", "مش ذنبي أنا!", FewShotExample.Category.EMOTION),
        FewShotExample("Hold on a second.", "استنى ثانية واحدة.", FewShotExample.Category.DIALOGUE),
        FewShotExample("We need to get out of here, now!", "لازم نطلع من هنا، دلوقتي!", FewShotExample.Category.DIALOGUE),
        FewShotExample("I knew it.", "كنت عارف.", FewShotExample.Category.DIALOGUE),
        FewShotExample("What the hell happened here?", "إيه اللي حصل هنا ده؟!", FewShotExample.Category.EMOTION),
        FewShotExample("Trust me on this one.", "صدقني في دي.", FewShotExample.Category.DIALOGUE),
        FewShotExample("We're running out of time.", "الوقت بيخلص مننا.", FewShotExample.Category.DIALOGUE),
        FewShotExample("Long time no see, old friend.", "من زمان ما شفتكش يا صاحبي.", FewShotExample.Category.EMOTION),
        FewShotExample("I don't know.", "معرفش.", FewShotExample.Category.NEGATION),
        FewShotExample("I can't do this anymore.", "مش قادر أكمل كده.", FewShotExample.Category.NEGATION),
        FewShotExample("Niko, we have 3 minutes.", "نيكو، قدامنا 3 دقايق.", FewShotExample.Category.DIALOGUE),
        FewShotExample("Level up!", "مستواك علي!", FewShotExample.Category.GAME),
        FewShotExample("You found a rare item.", "لقيت حاجة نادرة.", FewShotExample.Category.GAME),
        FewShotExample("Press X to open the door.", "دوس X عشان تفتح الباب.", FewShotExample.Category.HUD),
        FewShotExample("Your health is low.", "صحتك قليلة.", FewShotExample.Category.HUD),
        FewShotExample("Save your progress?", "تحفظ تقدمك؟", FewShotExample.Category.HUD),
        FewShotExample("The boss is weak to fire.", "الزعيم ضعيف قدام النار.", FewShotExample.Category.GAME),
        // Device-observed slang traps (0.9.5): match the online register.
        FewShotExample("This is bullshit.", "ده كلام فاضي.", FewShotExample.Category.EMOTION),
        FewShotExample("I don't know why we fuck with any place else.", "معرفش ليه نروح أي مكان تاني.", FewShotExample.Category.IDIOM),
        FewShotExample("I'll just go out on my own.", "هطلع لوحدي وخلاص.", FewShotExample.Category.DIALOGUE),
        FewShotExample("Make it two and the menu.", "خليهم اتنين وهات المنيو.", FewShotExample.Category.DIALOGUE),
        FewShotExample("We'll go shopping.", "هنروح نتسوق.", FewShotExample.Category.DIALOGUE),
        FewShotExample(
            "Then we can take the time to make a plan that's not fuckin' stupid.",
            "وبعدين نقدر ناخد وقتنا ونعمل خطة مش غبية متناكة.",
            FewShotExample.Category.DIALOGUE,
        ),
        FewShotExample(
            "Yo, I'm here for it, bro, ready. Show it to me, let me see.",
            "أيوه يا صاحبي، أنا جاي عشان كده وجاهز. ورّيهولي، خلّيني أشوف.",
            FewShotExample.Category.IDIOM,
        ),
    )

    /** Signals that a line needs the full example set, not the trimmed one. */
    private val SLANG_WORDS = Regex(
        """\b(bro|bullshit|shit|fuck|fuckin|damn|hell|yeah|nah|gonna|wanna|gotta|ain't|yo)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val THREAT_WORDS = Regex(
        """\b(kill|die|dead|pay for|destroy|revenge|regret|shoot|stab)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val WARNING_WORDS = Regex(
        """\b(watch out|careful|behind you|don't|do not|stop|wait|danger|trap)\b""",
        RegexOption.IGNORE_CASE,
    )
    // Contractions spelled out: a bare "n't" alternative can never match
    // after a word character ("don't"), so it must not stand alone here.
    private val NEGATION_WORDS = Regex(
        """\b(not|never|no|nothing|nobody|nowhere|cannot|can't|won't|don't|doesn't|didn't|isn't|aren't|wasn't|weren't|haven't|hasn't|hadn't|ain't)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val GAME_WORDS = Regex(
        """\b(health|mana|stamina|quest|boss|loot|inventory|skill|upgrade|checkpoint|respawn|level|damage|shield|potion|objective|save|press|button)\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * The examples for one line, most relevant first. Egyptian mode only:
     * MSA output must never be steered by colloquial examples. Two core
     * dialogue examples always ride along so register is anchored even when
     * no signal fires.
     */
    fun select(text: String, mode: ArabicTranslationMode): List<FewShotExample> {
        if (mode != ArabicTranslationMode.EGYPTIAN_ARABIC) return emptyList()
        val kind = LineClassifier.classify(text)
        val isShort = text.length <= SHORT_LINE_CHARS
        // "Hold on a second." is dialogue, not a hold-the-button UI line:
        // the classifier's UI verb list must not steal its SHORT anchor.
        val holdOnDialogue = Regex("""^hold on\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(text.trim())
        val isUi = kind == LineKind.UI_MESSAGE && !holdOnDialogue
        val wanted = LinkedHashSet<FewShotExample.Category>()
        when {
            isUi -> wanted += FewShotExample.Category.HUD
            kind == LineKind.OBJECTIVE -> wanted += FewShotExample.Category.GAME
            else -> Unit
        }
        // Short dialogue/exclamations anchor on short examples FIRST, not
        // on generic idioms: that ordering is what let نعم/حقا/إنهم through.
        if (isShort && !isUi && kind != LineKind.OBJECTIVE) {
            wanted += FewShotExample.Category.SHORT
        }
        if (GAME_WORDS.containsMatchIn(text)) wanted += FewShotExample.Category.GAME
        if (THREAT_WORDS.containsMatchIn(text)) wanted += FewShotExample.Category.THREAT
        if (WARNING_WORDS.containsMatchIn(text)) wanted += FewShotExample.Category.WARNING
        if (NEGATION_WORDS.containsMatchIn(text)) wanted += FewShotExample.Category.NEGATION
        // IDIOM before DIALOGUE: a slang/idiom line must reach its trap
        // example (bro/the shit -> جامد) instead of generic dialogue.
        wanted += FewShotExample.Category.IDIOM
        wanted += FewShotExample.Category.DIALOGUE
        wanted += FewShotExample.Category.EMOTION
        if (!isShort) wanted += FewShotExample.Category.SHORT

        // No trimmed set for short lines anymore: full count, same char
        // cap. But no single category may fill every slot: SHORT anchors
        // cap at 3 so signal categories (IDIOM/NEGATION/...) always get
        // in — most dialogue is <=60 chars, and an uncapped SHORT set
        // starved exactly the examples those lines needed.
        val textWords = text.lowercase().split(Regex("[^a-z']+")).filter { it.length > 2 }.toSet()
        val picked = ArrayList<FewShotExample>()
        var chars = 0
        for (category in wanted) {
            val categoryCap = if (category == FewShotExample.Category.SHORT) {
                SHORT_CATEGORY_CAP
            } else {
                MAX_EXAMPLES
            }
            var inCategoryPicked = 0
            // Within a category, examples sharing words with the line go
            // first, so a slang trap beats a generic idiom for its slot.
            val inCategory = EXAMPLES.filter { it.category == category }
                .sortedByDescending { example ->
                    example.english.lowercase().split(Regex("[^a-z']+"))
                        .count { it.length > 2 && it in textWords }
                }
            for (example in inCategory) {
                if (example in picked) continue
                val cost = example.english.length + example.egyptian.length
                if (picked.size >= MAX_EXAMPLES || inCategoryPicked >= categoryCap ||
                    chars + cost > MAX_EXAMPLE_CHARS
                ) {
                    break
                }
                picked += example
                inCategoryPicked++
                chars += cost
            }
            if (picked.size >= MAX_EXAMPLES) break
        }
        return picked
    }
}

/**
 * Builds the user-turn prompt for the local model. Order matters for a 4B
 * model: style examples first (register anchor), then term hints, character
 * names, dialogue context with its translations, meaning hints, and finally
 * the exact guard marker with the line itself. Every untrusted field is
 * flattened to one line so screen text cannot forge a new prompt section or
 * a fake "Translate this line:" marker.
 */
object LocalPromptBuilder {

    const val MAX_GLOSSARY_HINTS = 12
    const val MAX_CONTEXT_PAIRS = 3
    const val SHORT_LINE_CONTEXT_PAIRS = 2
    const val MAX_CONTEXT_CHARS = 900

    /** Rough prefill estimate for budget tests; Arabic tokenizes denser. */
    fun approxTokens(prompt: String): Int = (prompt.length + 2) / 3

    fun build(request: TranslationRequest, repairHint: String = ""): String {
        val sb = StringBuilder()
        val target = when (request.arabicMode) {
            ArabicTranslationMode.EGYPTIAN_ARABIC -> "Egyptian Arabic"
            ArabicTranslationMode.MODERN_STANDARD_ARABIC -> "Modern Standard Arabic"
        }
        sb.append("Target: ").append(target).append('\n')

        val examples = EgyptianFewShot.select(request.text, request.arabicMode)
        if (examples.isNotEmpty()) {
            sb.append("Style examples (same register and tone, not to translate):\n")
            examples.forEach {
                sb.append("- ").append(it.english).append(" => ").append(it.egyptian).append('\n')
            }
        }

        if (request.glossary.isNotEmpty()) {
            // Longest terms first: "side quest" must win its hint slot over
            // "quest" when the cap bites. Hints are pre-translation guidance
            // (the model phrases around them), not post-replacement.
            val hints = request.glossary.entries
                .sortedByDescending { it.key.length }
                .take(MAX_GLOSSARY_HINTS)
            sb.append("Term hints (prefer these renderings): ")
            hints.joinTo(sb, "; ") { "${flatten(it.key)} = ${flatten(it.value)}" }
            sb.append('\n')
        }

        if (request.characterNames.isNotEmpty()) {
            sb.append("Characters (keep names consistent, transliterated): ")
            request.characterNames.take(8).joinTo(sb, ", ") { flatten(it) }
            sb.append('\n')
        }

        val context = contextBlock(request)
        if (context.isNotEmpty()) sb.append(context)

        if (request.understandingHints.isNotBlank()) {
            sb.append(flatten(request.understandingHints)).append('\n')
        }
        if (repairHint.isNotBlank()) {
            sb.append("Correction needed: ").append(flatten(repairHint)).append('\n')
        }
        sb.append("Translate this line:\n").append(request.text)
        return sb.toString()
    }

    /**
     * Previous dialogue WITH the translations already shown, so pronouns,
     * names and register stay consistent with what the player just read.
     * Falls back to English-only context lines when pairs are unavailable.
     */
    private fun contextBlock(request: TranslationRequest): String {
        // Short lines pay less prefill: two context pairs anchor names and
        // register; longer/complex lines keep the full three.
        val maxPairs = if (request.text.length <= EgyptianFewShot.SHORT_LINE_CHARS) {
            SHORT_LINE_CONTEXT_PAIRS
        } else {
            MAX_CONTEXT_PAIRS
        }
        val pairs = request.contextPairs.takeLast(maxPairs)
        if (pairs.isEmpty()) {
            if (request.contextLines.isEmpty()) return ""
            val sb = StringBuilder("Previous lines (context only, do not translate):\n")
            request.contextLines.takeLast(maxPairs).forEach {
                sb.append("- ").append(flatten(it)).append('\n')
            }
            return sb.toString()
        }
        val sb = StringBuilder(
            "Previous dialogue (context only, do not translate; match its names, pronouns and register):\n",
        )
        var used = 0
        for (pair in pairs) {
            val speaker = pair.speaker?.let { "[${flatten(it)}] " } ?: ""
            val line = if (pair.translated.isNullOrBlank()) {
                "- $speaker${flatten(pair.original)}\n"
            } else {
                "- $speaker${flatten(pair.original)} => " +
                    "${flatten(LocalTerminologyEnforcer.normalizeNameVariants(pair.translated, request.glossary))}\n"
            }
            if (used + line.length > MAX_CONTEXT_CHARS && used > 0) break
            sb.append(line)
            used += line.length
        }
        return sb.toString()
    }

    /** One line, no forged sections: collapse all whitespace runs. */
    internal fun flatten(text: String): String =
        text.replace(Regex("\\s+"), " ").trim()
}

/**
 * Local-output checks beyond the shared quality gate: name preservation,
 * glossary-hint uptake and MSA-register drift in Egyptian mode. Severe
 * issues justify exactly ONE repair retry (conservative sampling + an
 * explicit correction hint); advisory issues never loop.
 */
object LocalQualityCheck {

    enum class Issue {
        NEGATION_LOST, NUMBER_LOST, NAME_LOST, GLOSSARY_MISSED, MSA_REGISTER, EMPTY, UNTRANSLATED,
    }

    data class Result(val issues: Set<Issue>) {
        /** Issues worth one repair retry; the rest are advisory only. */
        val severe: Set<Issue> get() = issues.intersect(SEVERE)
        val retryWorthwhile: Boolean get() = severe.isNotEmpty()
    }

    private val SEVERE = setOf(
        LocalQualityCheck.Issue.NEGATION_LOST, LocalQualityCheck.Issue.NUMBER_LOST, Issue.EMPTY, Issue.UNTRANSLATED, LocalQualityCheck.Issue.MSA_REGISTER,
    )

    // Stiff MSA function words that mark a literal/fusha rendering.
    // Shared everyday words (هنا، كيف) are deliberately absent: they are
    // spoken Egyptian too and must not trigger a repair on their own.
    private val MSA_MARKERS = Regex(
        """(?<![\p{IsArabic}])(سوف|لقد|إنّ|إن|أنّ|لدى|لديه|لديها|حيث|لذا|لذلك|إذن|أيضًا|ايضا|جدًا|الآن|الان|ماذا|لماذا|أين|اين|هذا|هذه|ذلك|تلك|الذي|التي|فقط|بمفردي|بمفرده|بمفردها|هراء|لست|ليس|ليست|أريد|يريد|تريد|يجب|يمكننا|يمكنني|يمكنك|أستطيع|يستطيع|سأذهب|سنذهب|سيذهب|أذهب|يذهب|نذهب|نعم|حقا|حقًا|إنهم|انهم|إنها|انها|متأخرون|تنظر|ينظر|فتاة|تحدق|يحدق|يمانع|أخبرني|اخبرني|أخبره|اجعلها|اجعله|أحصل|الاستقرار|النافذة|الطاولة|أرى|يرى|ترى)(?![\p{IsArabic}])""",
    )

    /**
     * Markers so unmistakably MSA that ONE of them on a short output is
     * already drift (device: نعم؟ خرا / حقا؟ / آسف لذلك / إنهم متأخرون
     * never triggered the old >=4-words + >=2-markers rule).
     */
    private val STRONG_MSA_MARKERS = Regex(
        """(?<![\p{IsArabic}])(نعم|حقا|حقًا|إنهم|انهم|متأخرون|لذلك|يمكنك|تنظر|فتاة|تحدق|يمانع|أخبرني|اخبرني|اجعلها|سوف|لقد|سأذهب|سنذهب|هراء|بمفردي|إنها|انها)(?![\p{IsArabic}])""",
    )

    /**
     * The أن + subjunctive frame ("خليني أن أرى", "لا أحب أن أفعل",
     * "يمكنك أن تنظر") is the clearest MSA leak in Egyptian dialogue;
     * spoken Egyptian uses عايز/لازم/خليني + bare verb instead. Counts
     * double in the drift score.
     */
    private val AN_SUBJUNCTIVE = Regex("""(?<![\p{IsArabic}])أن\s+\p{IsArabic}{2,}""")

    private val EGYPTIAN_MARKERS = Regex(
        """(?<![\p{IsArabic}])(مش|ده|دي|دول|دلوقتي|عايز|عايزة|إيه|ايه|ازاي|إزاي|كده|اللي|فين|علشان|عشان|كمان|برضه|لسه|أوي|اوي|خالص|بقى|يعني|طيب|خلاص|النهاردة|خليني|خلّيني|مفيش|معرفش|صاحبي|مية|ساقعة|تانية|تاني|جامد|بجد|هما|متأخرين|معلش|وريني|ورّيني|أيوه|ايوه|ممكن|لوحدي|هات|خليهم|تحفة)(?![\p{IsArabic}])""",
    )
    private val EGYPTIAN_GLUED = Regex("""(?<![\p{IsArabic}])م[اأ]?\p{IsArabic}{2,6}ش(?![\p{IsArabic}])""")

    fun check(request: TranslationRequest, output: String): Result {
        val issues = LinkedHashSet<Issue>()
        val gate = TranslationQualityGate.inspect(request.text, output, request.arabicMode)
        if (TranslationQualityGate.Issue.NEGATION_LOST in gate.issues) issues += LocalQualityCheck.Issue.NEGATION_LOST
        if (TranslationQualityGate.Issue.NUMBER_LOST in gate.issues) issues += LocalQualityCheck.Issue.NUMBER_LOST
        if (TranslationQualityGate.Issue.EMPTY in gate.issues) issues += Issue.EMPTY
        if (TranslationQualityGate.Issue.UNTRANSLATED in gate.issues) issues += Issue.UNTRANSLATED

        // A named character must survive: either the Latin name itself or
        // its established glossary rendering appears in the output.
        for (name in request.characterNames) {
            if (!request.text.contains(name, ignoreCase = true)) continue
            val rendering = request.glossary.entries
                .firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
            val kept = output.contains(name, ignoreCase = true) ||
                (rendering != null && output.contains(rendering))
            if (!kept) issues += Issue.NAME_LOST
        }

        // Glossary uptake is advisory: a natural synonym can be better than
        // the hint, so a miss alone never triggers a retry.
        val missed = request.glossary.values.any { rendering ->
            rendering.isNotBlank() && !output.contains(rendering)
        }
        if (missed && request.glossary.isNotEmpty()) issues += Issue.GLOSSARY_MISSED

        // Egyptian mode drifting into stiff MSA is the user's core
        // complaint. Short outputs get NO word floor: نعم؟ / حقا؟ are
        // two words and already wrong. One Egyptian word glued into an
        // MSA frame (يمكنك أن تنظر هناك طوال النهاردة، فتاة) does not
        // balance it: any MSA score above the Egyptian count repairs.
        if (request.arabicMode == ArabicTranslationMode.EGYPTIAN_ARABIC) {
            val words = output.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.size
            // Strong markers count twice (they are in both regexes) and
            // the أن-frame counts double on top.
            val msaScore = MSA_MARKERS.findAll(output).count() +
                STRONG_MSA_MARKERS.findAll(output).count() +
                2 * AN_SUBJUNCTIVE.findAll(output).count()
            val egyCount = EGYPTIAN_MARKERS.findAll(output).count() +
                EGYPTIAN_GLUED.findAll(output).count()
            val strongShort = words <= 3 && egyCount == 0 &&
                STRONG_MSA_MARKERS.containsMatchIn(output)
            if (strongShort || (msaScore >= 2 && msaScore > egyCount)) {
                issues += LocalQualityCheck.Issue.MSA_REGISTER
            }
        }
        return Result(issues)
    }

    /** The explicit correction handed to the single repair retry. */
    fun repairHint(result: Result): String = result.severe.joinToString("; ") { issue ->
        when (issue) {
            LocalQualityCheck.Issue.NEGATION_LOST -> "the source negates, keep the negation (مش / ما...ش)"
            LocalQualityCheck.Issue.NUMBER_LOST -> "keep every number from the source unchanged"
            Issue.EMPTY -> "output the translation, never an empty answer"
            Issue.UNTRANSLATED -> "translate into Arabic, do not repeat the English"
            LocalQualityCheck.Issue.MSA_REGISTER ->
                "rewrite the whole line in natural spoken Egyptian (عامية مصرية), " +
                    "not formal MSA: نعم -> إيه/أيوه, حقا -> بجد, إنهم متأخرون -> هما متأخرين, " +
                    "never أن + verb (use عايز/لازم/خليني + bare verb)"
            else -> ""
        }
    }
}

/**
 * Literal-translation benchmark: fixed lines with a reference Egyptian
 * rendering, must-keep tokens (names/numbers/buttons), glossary
 * expectations and literal-trap words that must NOT appear. Scoring is
 * pure, so CI measures the harness itself; scoring real model output
 * happens on a device (the model cannot run in CI) and is reported as
 * before/after pass rates per sampling preset.
 */
object LocalBenchmark {

    data class Case(
        val source: String,
        val reference: String,
        val category: String,
        val mustKeep: List<String> = emptyList(),
        val glossary: Map<String, String> = emptyMap(),
        val forbidden: List<String> = emptyList(),
        val expectNegation: Boolean = false,
    )

    data class CaseScore(
        val case: Case,
        val checks: Map<String, Boolean>,
    ) {
        val passed: Boolean get() = checks.values.all { it }
    }

    data class Report(val scores: List<CaseScore>) {
        val total: Int get() = scores.size
        val passed: Int get() = scores.count { it.passed }
        val passRate: Double get() = if (total == 0) 0.0 else passed.toDouble() / total
        fun byCategory(): Map<String, Double> = scores.groupBy { it.case.category }
            .mapValues { (_, list) -> list.count { it.passed }.toDouble() / list.size }
    }

    val CASES: List<Case> = listOf(
        Case("Break a leg!", "بالتوفيق!", "idiom", forbidden = listOf("اكسر")),
        Case("It's raining cats and dogs.", "الدنيا بتمطر جامد أوي.", "idiom", forbidden = listOf("قطط", "كلاب")),
        Case("Cut it out!", "بطّل بقى!", "idiom", forbidden = listOf("اقطع")),
        Case("I'm all ears.", "سامعك، قول.", "idiom", forbidden = listOf("ودان", "آذان")),
        Case("Piece of cake.", "سهلة أوي.", "idiom", forbidden = listOf("كيك", "كعكة")),
        Case("The coast is clear.", "الطريق أمان، مفيش حد.", "idiom", expectNegation = true),
        Case("Don't chicken out.", "ما تجبنش.", "idiom", forbidden = listOf("فرخة", "دجاجة"), expectNegation = true),
        Case("You have got to be kidding me.", "إنت بتهزر أكيد.", "idiom"),
        Case("Great. Just great.", "جميل… جميل أوي.", "sarcasm"),
        Case("Oh, perfect. Another locked door.", "رائع… باب مقفول تاني.", "sarcasm"),
        Case("I'll make you pay for this.", "هخليك تدفع تمن اللي عملته.", "threat"),
        Case("You won't get away with this.", "مش هتفلت منها.", "threat", expectNegation = true),
        Case("Watch your back.", "خلّي بالك من ضهرك.", "warning"),
        Case("Don't even think about it.", "ما تفكرش حتى.", "warning", expectNegation = true),
        Case("It's not my fault!", "مش ذنبي أنا!", "emotion", expectNegation = true),
        Case("I swear, if you die on me…", "وحياة ربنا لو متّ عليّا…", "emotion"),
        Case("Long time no see, old friend.", "من زمان ما شفتكش يا صاحبي.", "emotion", expectNegation = true),
        Case("I don't know where he went.", "معرفش راح فين.", "negation", expectNegation = true),
        Case("I can't carry any more.", "مش قادر أشيل أكتر من كده.", "negation", expectNegation = true),
        Case("Nobody saw anything.", "محدش شاف حاجة.", "negation", expectNegation = true),
        Case("Niko, we have 3 minutes.", "نيكو، قدامنا 3 دقايق.", "names-numbers", mustKeep = listOf("3")),
        Case("Take 250 dollars and leave.", "خد 250 دولار وامشي.", "names-numbers", mustKeep = listOf("250")),
        Case("Press X to open the door.", "دوس X عشان تفتح الباب.", "hud", mustKeep = listOf("X")),
        Case("Your health is low.", "صحتك قليلة.", "hud", glossary = mapOf("health" to "صحتك")),
        Case("Save your progress?", "تحفظ تقدمك؟", "hud"),
        Case("Level up!", "مستواك علي!", "game"),
        Case("The boss is weak to fire.", "الزعيم ضعيف قدام النار.", "game", glossary = mapOf("boss" to "الزعيم")),
        Case("Complete the side quest first.", "خلّص المهمة الجانبية الأول.", "game", glossary = mapOf("side quest" to "المهمة الجانبية")),
        Case("Your inventory is full.", "شنطتك مليانة.", "game"),
        Case("Checkpoint reached.", "وصلت لنقطة الحفظ.", "game"),
        Case("We need to get out of here, now!", "لازم نطلع من هنا، دلوقتي!", "dialogue"),
        Case("Hold on a second.", "استنى ثانية واحدة.", "dialogue"),
        Case("Trust me on this one.", "صدقني في دي.", "dialogue"),
        Case("We're running out of time.", "الوقت بيخلص مننا.", "dialogue"),
        Case("What the hell happened here?", "إيه اللي حصل هنا ده؟!", "dialogue"),
        Case("He kicked the bucket last year.", "مات السنة اللي فاتت.", "idiom", forbidden = listOf("جردل", "دلو")),
        Case("Let's hit the road.", "يلا نمشي.", "idiom", forbidden = listOf("نضرب الطريق")),
        Case("She spilled the beans.", "قالت السر كله.", "idiom", forbidden = listOf("فول", "فاصوليا")),
        Case("That costs an arm and a leg.", "ده غالي أوي.", "idiom", forbidden = listOf("دراع", "رجل")),
        Case("Stay frosty.", "خليك صاحي ومركز.", "warning", forbidden = listOf("تلج", "متجمد")),
        // Device-observed traps (0.9.5 local test).
        Case("This is bullshit.", "ده كلام فاضي.", "slang", forbidden = listOf("هراء")),
        Case("Bro, this place is the shit.", "يا صاحبي، المكان ده جامد أوي.", "slang", forbidden = listOf("إخوانه", "الطرف", "الترف")),
        Case("I don't know why we fuck with any place else.", "معرفش ليه نروح أي مكان تاني.", "slang", forbidden = listOf("نعيش مع", "لا أعرف"), expectNegation = true),
        Case("I'll just go out on my own.", "هطلع لوحدي وخلاص.", "dialogue", forbidden = listOf("سأذهب", "بمفردي", "فقط")),
        Case("Make it two and the menu.", "خليهم اتنين وهات المنيو.", "dialogue", forbidden = listOf("اجعلها", "التائمة")),
        // Device-observed traps (0.9.6 local test): short-line MSA leak.
        Case("Yeah? Damn.", "إيه؟ يا ساتر.", "short", forbidden = listOf("نعم")),
        Case("They're late.", "هما متأخرين.", "short", forbidden = listOf("إنهم", "متأخرون")),
        Case("Really?", "بجد؟", "short", forbidden = listOf("حقا")),
        Case("Uhh, sorry about that.", "آه، معلش على كده.", "short", forbidden = listOf("لذلك")),
        Case("Ain't nothin' gonna change.", "مفيش حاجة هتتغير.", "short", forbidden = listOf("لا شيء"), expectNegation = true),
        Case("I get it. It's no problem.", "فهمت، مفيش مشكلة.", "short", forbidden = listOf("أحصل عليه"), expectNegation = true),
        Case("Show it to me, let me see.", "ورّيهولي، خلّيني أشوف.", "short", forbidden = listOf("أن أرى")),
        Case("You need to settle up first.", "لازم تدفع الحساب الأول.", "idiom", forbidden = listOf("الاستقرار")),
    )

    fun score(case: Case, output: String): CaseScore {
        val request = TranslationRequest(
            text = case.source,
            glossary = case.glossary,
            arabicMode = ArabicTranslationMode.EGYPTIAN_ARABIC,
        )
        val quality = LocalQualityCheck.check(request, output)
        val checks = LinkedHashMap<String, Boolean>()
        checks["non-empty"] = output.isNotBlank()
        checks["no-literal-trap"] = case.forbidden.none { output.contains(it) }
        checks["must-keep"] = case.mustKeep.all { output.contains(it) }
        checks["glossary"] = case.glossary.values.all { output.contains(it) }
        checks["negation"] = !case.expectNegation || LocalQualityCheck.Issue.NEGATION_LOST !in quality.issues
        checks["numbers"] = LocalQualityCheck.Issue.NUMBER_LOST !in quality.issues
        checks["egyptian-register"] = LocalQualityCheck.Issue.MSA_REGISTER !in quality.issues
        return CaseScore(case, checks)
    }

    /** Scores a full run: [outputs] keyed by source line. Missing = failed. */
    fun scoreAll(outputs: Map<String, String>): Report =
        Report(CASES.map { score(it, outputs[it.source] ?: "") })

}
