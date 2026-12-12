package kittoku.osc.client.ppp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConfigClientRetryBudgetTest {
    @Test
    fun allowsExactlyTheConfiguredNumberOfRequests() {
        var remaining = 10
        repeat(10) {
            remaining = consumePppRequestBudget(remaining)
                ?: throw AssertionError("Request budget exhausted too early")
        }
        assertEquals(0, remaining)
        assertNull(consumePppRequestBudget(remaining))
    }

    @Test
    fun rejectsAnAlreadyExhaustedOrInvalidBudget() {
        assertNull(consumePppRequestBudget(0))
        assertNull(consumePppRequestBudget(-1))
    }
}
