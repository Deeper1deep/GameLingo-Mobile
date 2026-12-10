package com.gamelingo.mobile.translate

import com.gamelingo.mobile.core.diagnostics.LostLineReason
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

/** Engine failures classify into the diagnostics reason the user will see. */
class LostReasonClassificationTest {

    @Test
    fun `quota classifies as quota`() {
        assertEquals(
            LostLineReason.QUOTA,
            TranslationCoordinator.lostReasonFor(
                QuotaExceededException("quota", retryAfterMs = 1_000L),
            ),
        )
    }

    @Test
    fun `offline and unconfigured classify as offline no local`() {
        assertEquals(
            LostLineReason.OFFLINE_NO_LOCAL,
            TranslationCoordinator.lostReasonFor(IOException("no network connection")),
        )
        assertEquals(
            LostLineReason.OFFLINE_NO_LOCAL,
            TranslationCoordinator.lostReasonFor(OnlineNotConfiguredException()),
        )
    }

    @Test
    fun `quality rejection and generic failures classify apart`() {
        assertEquals(
            LostLineReason.QUALITY_REJECTED,
            TranslationCoordinator.lostReasonFor(RejectedOutputException()),
        )
        assertEquals(
            LostLineReason.ENGINE_ERROR,
            TranslationCoordinator.lostReasonFor(IOException("socket reset")),
        )
        assertEquals(
            LostLineReason.ENGINE_ERROR,
            TranslationCoordinator.lostReasonFor(ApiAuthException("bad key")),
        )
    }
}
