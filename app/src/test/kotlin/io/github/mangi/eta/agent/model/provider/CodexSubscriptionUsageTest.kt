package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.data.repository.CodexSubscriptionUsageReader
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CodexSubscriptionUsageTest {
    @Test fun unknownQuotaIsNotZeroAndWeeklyAndShortWindowsKeepTheirResetTime() {
        val usage = CodexSubscriptionUsageReader.parse(JSONObject("""{"plan_type":"pro","rate_limit":{"primary_window":{"limit_window_seconds":18000,"used_percent":100,"reset_at":2000},"secondary_window":{"limit_window_seconds":604800,"reset_at":3000}}}"""), 1000)
        assertEquals(0.0, usage.windows[0].remaining)
        assertNull(usage.windows[1].remaining)
        assertEquals(2000000L, usage.windows[0].resetAt)
        assertEquals(2000000L, usage.blockedUntil(1000))
        assertNull(usage.blockedUntil(2000001L))
    }
    @Test fun malformedPercentAndMissingWindowsRemainUnknown() {
        val usage = CodexSubscriptionUsageReader.parse(JSONObject("""{"rate_limit":{"primary_window":{"used_percent":130}}}"""), 1000)
        assertNull(usage.windows.single().remaining)
        assertNull(usage.blockedUntil(1000))
        assertTrue(CodexSubscriptionUsageReader.parse(JSONObject(), 1).windows.isEmpty())
    }
}
