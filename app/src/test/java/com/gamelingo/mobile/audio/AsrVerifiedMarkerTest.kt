package com.gamelingo.mobile.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure tests for the ASR `.verified` marker format and decisions. */
class AsrVerifiedMarkerTest {

    private val sha = "a".repeat(64)
    private val tree = "b".repeat(64)

    @Test
    fun `format and parse round trip`() {
        val parsed = AsrVerifiedMarker.parse(
            AsrVerifiedMarker.format("vosk-small-en-us-0.15", sha, tree, 30),
        )
        assertEquals("vosk-small-en-us-0.15", parsed?.modelId)
        assertEquals(sha, parsed?.archiveSha256)
        assertEquals(tree, parsed?.treeDigest)
        assertEquals(30, parsed?.appVersionCode)
        assertNull(AsrVerifiedMarker.parse("nonsense"))
    }

    @Test
    fun `same app version trusts, app update rehashes the tree`() {
        val marker = AsrVerifiedMarker.format("m1", sha, tree, 30)
        assertEquals(
            AsrVerifiedMarker.Decision.TRUST,
            AsrVerifiedMarker.decide(marker, "m1", sha, appVersionCode = 30),
        )
        assertEquals(
            AsrVerifiedMarker.Decision.REHASH_TREE,
            AsrVerifiedMarker.decide(marker, "m1", sha, appVersionCode = 31),
        )
    }

    @Test
    fun `legacy marker migrates and foreign markers are rejected`() {
        assertEquals(
            AsrVerifiedMarker.Decision.MIGRATE_LEGACY,
            AsrVerifiedMarker.decide(AsrVerifiedMarker.LEGACY_TEXT, "m1", sha, 30),
        )
        val foreign = AsrVerifiedMarker.format("other-model", sha, tree, 30)
        assertEquals(
            AsrVerifiedMarker.Decision.REJECT,
            AsrVerifiedMarker.decide(foreign, "m1", sha, 30),
        )
        val wrongSha = AsrVerifiedMarker.format("m1", "c".repeat(64), tree, 30)
        assertEquals(
            AsrVerifiedMarker.Decision.REJECT,
            AsrVerifiedMarker.decide(wrongSha, "m1", sha, 30),
        )
        assertEquals(
            AsrVerifiedMarker.Decision.REJECT,
            AsrVerifiedMarker.decide("garbage", "m1", sha, 30),
        )
    }
}
