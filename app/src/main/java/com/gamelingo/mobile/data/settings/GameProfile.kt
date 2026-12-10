package com.gamelingo.mobile.data.settings

/**
 * One per-game profile: everything that differs between games, in one
 * switchable bundle. Every override is nullable: null means "inherit the
 * global setting", so a profile only pins what the user set for that game
 * and global changes keep flowing to the rest.
 *
 * Stored locally as JSON in DataStore (no database schema change). Enum
 * overrides are stored by name and parsed safely, so a corrupt or future
 * value degrades to "inherit" instead of crashing.
 *
 * [packageName] is recorded for a future auto-select, but nothing reads
 * the foreground app today: detecting it would need usage-access
 * permission, which is invasive for this feature. Switching is manual
 * and the last used profile is remembered ([AppSettings.activeGameProfileId]
 * is persisted), so reopening the app keeps the game you were playing.
 */
@kotlinx.serialization.Serializable
data class GameProfile(
    val id: String,
    val name: String,
    /** Optional game package the user associates with this profile (not auto-detected). */
    val packageName: String = "",
    /** Capture region preset override ([TextRegionPreset] name), null = inherit. */
    val regionPreset: String? = null,
    val regionTopFraction: Float? = null,
    val regionBottomFraction: Float? = null,
    /** Custom rectangle override, encoded like the global one; null = inherit. */
    val customRegionEnabled: Boolean? = null,
    val linkedRegionEncoded: String? = null,
    /** Glossary additions for this game; they win over global terms and the bundled dictionary. */
    val glossaryTerms: List<UserGlossaryTerm> = emptyList(),
    /** Character names pinned for this game, sent as name hints with every line. */
    val characterNames: List<String> = emptyList(),
    /** Arabic style / dialect override ([ArabicTranslationMode] name), null = inherit. */
    val arabicMode: String? = null,
    /** Engine preference override ([AiMode] name), null = inherit. */
    val aiMode: String? = null,
) {
    val regionPresetOrNull: TextRegionPreset?
        get() = regionPreset?.let { runCatching { enumValueOf<TextRegionPreset>(it) }.getOrNull() }

    val arabicModeOrNull: ArabicTranslationMode?
        get() = arabicMode?.let { runCatching { enumValueOf<ArabicTranslationMode>(it) }.getOrNull() }

    val aiModeOrNull: AiMode?
        get() = aiMode?.let { runCatching { enumValueOf<AiMode>(it) }.getOrNull() }
}

private val gameProfileParser = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

/** Corrupt or legacy payloads degrade to no profiles, never a crash. */
internal fun parseGameProfiles(raw: String?): List<GameProfile> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        gameProfileParser.decodeFromString<List<GameProfile>>(raw)
            .filter { it.id.isNotBlank() && it.name.isNotBlank() }
            .distinctBy { it.id }
    }.getOrDefault(emptyList())
}

internal fun encodeGameProfiles(profiles: List<GameProfile>): String =
    gameProfileParser.encodeToString(profiles)

/**
 * Merges glossary layers for one line: bundled/global terms first, profile
 * terms last so the PROFILE wins on conflict (case-insensitive on the
 * source term). Blank entries are dropped.
 */
fun mergeGlossaryTerms(
    global: List<UserGlossaryTerm>,
    profile: List<UserGlossaryTerm>,
): List<UserGlossaryTerm> {
    if (profile.isEmpty()) return global
    val merged = LinkedHashMap<String, UserGlossaryTerm>()
    for (term in global + profile) {
        val key = term.en.trim().lowercase()
        if (key.isEmpty() || term.ar.isBlank()) continue
        merged[key] = term
    }
    return merged.values.toList()
}

/**
 * The settings a translation/capture request should actually run under:
 * global settings with the active profile's overrides applied. With no
 * active profile this is the settings unchanged.
 *
 * Applied at request time (coordinator, hybrid engine, capture loop),
 * never written back: switching profiles cannot destroy the user's
 * global choices, and the settings UI keeps editing the globals.
 * The profile's glossary is merged into [AppSettings.userGlossaryTerms]
 * (profile wins), so every existing hint/cache path picks it up, and its
 * character names ride along in [AppSettings.profileCharacterNames].
 */
fun AppSettings.withActiveProfile(): AppSettings {
    val profile = activeGameProfile ?: return this
    val region = if (profile.regionTopFraction != null || profile.regionBottomFraction != null) {
        SettingsConstraints.clampRegionFractions(
            top = profile.regionTopFraction ?: regionTopFraction,
            bottom = profile.regionBottomFraction ?: regionBottomFraction,
        )
    } else {
        null
    }
    return copy(
        regionPreset = profile.regionPresetOrNull ?: regionPreset,
        regionTopFraction = region?.top ?: regionTopFraction,
        regionBottomFraction = region?.bottom ?: regionBottomFraction,
        customRegionEnabled = profile.customRegionEnabled ?: customRegionEnabled,
        linkedRegion = profile.linkedRegionEncoded
            ?.let { com.gamelingo.mobile.core.region.NormalizedRegion.decodeOrNull(it) }
            ?: linkedRegion,
        arabicTranslationMode = profile.arabicModeOrNull ?: arabicTranslationMode,
        aiMode = profile.aiModeOrNull ?: aiMode,
        userGlossaryTerms = mergeGlossaryTerms(userGlossaryTerms, profile.glossaryTerms),
        profileCharacterNames = profile.characterNames
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() },
    )
}

/**
 * Character-name hints for one request: the profile's pinned names first
 * (they are the game's cast), then names explicitly labelled in the line
 * or its context. Case-insensitive dedupe, order preserved.
 */
fun mergeCharacterNames(profileNames: List<String>, extracted: List<String>): List<String> {
    if (profileNames.isEmpty()) return extracted
    val seen = HashSet<String>()
    val merged = ArrayList<String>(profileNames.size + extracted.size)
    for (name in profileNames + extracted) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) continue
        if (seen.add(trimmed.lowercase())) merged.add(trimmed)
    }
    return merged
}
