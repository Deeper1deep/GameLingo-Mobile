package com.gamelingo.mobile.data.settings

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Per-game profiles: storage, merge/conflict rules, request application. */
class GameProfileTest {

    private val profile = GameProfile(
        id = "p1",
        name = "Game One",
        packageName = "com.example.game",
        regionPreset = TextRegionPreset.CUSTOM.name,
        regionTopFraction = 0.70f,
        regionBottomFraction = 0.95f,
        customRegionEnabled = true,
        linkedRegionEncoded = "0.1,0.7,0.9,0.95",
        glossaryTerms = listOf(UserGlossaryTerm("Joel", "جويل-اللعبة")),
        characterNames = listOf("Joel", "Ellie"),
        arabicMode = ArabicTranslationMode.MODERN_STANDARD_ARABIC.name,
        aiMode = AiMode.LOCAL.name,
    )

    @Test
    fun `profiles survive encode-parse round trip`() {
        val parsed = parseGameProfiles(encodeGameProfiles(listOf(profile)))
        assertEquals(listOf(profile), parsed)
    }

    @Test
    fun `corrupt payload degrades to no profiles`() {
        assertTrue(parseGameProfiles("not json").isEmpty())
        assertTrue(parseGameProfiles(null).isEmpty())
        assertTrue(parseGameProfiles("").isEmpty())
    }

    @Test
    fun `blank and duplicate profiles are dropped on parse`() {
        val raw = encodeGameProfiles(
            listOf(profile, profile, profile.copy(id = "", name = "x"), profile.copy(id = "p2", name = " ")),
        )
        assertEquals(listOf(profile), parseGameProfiles(raw))
    }

    @Test
    fun `profile glossary wins over global on conflict`() {
        val merged = mergeGlossaryTerms(
            global = listOf(
                UserGlossaryTerm("Joel", "جويل-عام"),
                UserGlossaryTerm("ammo", "ذخيرة"),
            ),
            profile = listOf(UserGlossaryTerm("joel", "جويل-اللعبة")),
        )
        assertEquals(2, merged.size)
        assertEquals(
            "جويل-اللعبة",
            merged.first { it.en.equals("joel", ignoreCase = true) }.ar,
        )
        assertEquals("ذخيرة", merged.first { it.en == "ammo" }.ar)
    }

    @Test
    fun `active profile overrides region dialect engine and hints`() {
        val settings = AppSettings(
            aiMode = AiMode.AUTO,
            arabicTranslationMode = ArabicTranslationMode.EGYPTIAN_ARABIC,
            regionPreset = TextRegionPreset.LOWER_THIRD,
            userGlossaryTerms = listOf(UserGlossaryTerm("Joel", "جويل-عام")),
            gameProfiles = listOf(profile),
            activeGameProfileId = "p1",
        )
        val effective = settings.withActiveProfile()
        assertEquals(AiMode.LOCAL, effective.aiMode)
        assertEquals(ArabicTranslationMode.MODERN_STANDARD_ARABIC, effective.arabicTranslationMode)
        assertEquals(TextRegionPreset.CUSTOM, effective.regionPreset)
        assertEquals(0.70f, effective.regionTopFraction, 0.0001f)
        assertEquals(0.95f, effective.regionBottomFraction, 0.0001f)
        assertTrue(effective.customRegionEnabled)
        assertEquals(0.1f, effective.linkedRegion?.left ?: -1f, 0.0001f)
        assertEquals(
            "جويل-اللعبة",
            effective.userGlossaryTerms.first { it.en == "Joel" }.ar,
        )
        assertEquals(listOf("Joel", "Ellie"), effective.profileCharacterNames)
        // Globals are untouched: overrides apply at request time only.
        assertEquals(AiMode.AUTO, settings.aiMode)
    }

    @Test
    fun `no active profile means settings unchanged`() {
        val settings = AppSettings(gameProfiles = listOf(profile), activeGameProfileId = null)
        assertEquals(settings, settings.withActiveProfile())
        val dangling = settings.copy(activeGameProfileId = "deleted")
        assertEquals(dangling, dangling.withActiveProfile())
        assertNull(dangling.activeGameProfile)
    }

    @Test
    fun `null overrides inherit globals and bad enum names degrade`() {
        val sparse = GameProfile(
            id = "p9",
            name = "Sparse",
            arabicMode = "NOT_A_MODE",
            aiMode = null,
        )
        val settings = AppSettings(
            aiMode = AiMode.ONLINE,
            gameProfiles = listOf(sparse),
            activeGameProfileId = "p9",
        )
        val effective = settings.withActiveProfile()
        assertEquals(AiMode.ONLINE, effective.aiMode)
        assertEquals(ArabicTranslationMode.EGYPTIAN_ARABIC, effective.arabicTranslationMode)
    }

    @Test
    fun `character name hints put profile names first and dedupe`() {
        val merged = mergeCharacterNames(
            profileNames = listOf("Joel", "Ellie"),
            extracted = listOf("joel", "Tommy"),
        )
        assertEquals(listOf("Joel", "Ellie", "Tommy"), merged)
        assertEquals(listOf("Tommy"), mergeCharacterNames(emptyList(), listOf("Tommy")))
    }

    @Test
    fun `repository remembers last active profile and clears it on delete`() = runTest {
        val repo = com.gamelingo.mobile.translate.FakeSettingsRepository()
        repo.setGameProfiles(listOf(profile))
        repo.setActiveGameProfileId("p1")
        assertEquals("p1", repo.settings.first().activeGameProfileId)
        repo.setGameProfiles(emptyList())
        assertNull(repo.settings.first().activeGameProfileId)
    }
}
