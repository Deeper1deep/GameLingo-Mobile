package com.gamelingo.mobile.translate

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

class AiConnectionTesterTest {

    @Test fun `a provider 400 is its own outcome, not bad key or network`() {
        assertEquals(
            AiTestResult.BadRequest,
            AiConnectionTester.classify(ProviderBadRequestException("Gemini rejected the request (400)")),
        )
    }

    @Test fun `auth quota unavailable and plain io keep their own outcomes`() {
        assertEquals(AiTestResult.BadKey, AiConnectionTester.classify(ApiAuthException("401")))
        assertEquals(AiTestResult.Quota, AiConnectionTester.classify(QuotaExceededException("429")))
        assertEquals(AiTestResult.Unavailable, AiConnectionTester.classify(ProviderUnavailableException("503")))
        assertEquals(AiTestResult.Network, AiConnectionTester.classify(IOException("socket closed")))
        assertEquals(AiTestResult.NoKey, AiConnectionTester.classify(OnlineNotConfiguredException()))
        assertEquals(AiTestResult.Unknown, AiConnectionTester.classify(IllegalStateException("boom")))
    }
}
