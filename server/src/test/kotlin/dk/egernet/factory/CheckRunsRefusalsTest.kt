package dk.egernet.factory

import dk.egernet.factory.github.CheckRunsRefusals
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CheckRunsRefusalsTest {
    private val clock = MutableClock()
    private val refusals = CheckRunsRefusals(clock)

    @Test
    fun `a refusal is remembered for an hour`() {
        assertFalse(refusals.refused("fp1", "acme", "app"))
        refusals.remember("fp1", "acme", "app")
        assertTrue(refusals.refused("fp1", "acme", "app"))
        clock.advance(Duration.ofMinutes(59))
        assertTrue(refusals.refused("fp1", "acme", "app"))
        clock.advance(Duration.ofMinutes(1))
        assertFalse(refusals.refused("fp1", "acme", "app"))
        // Renewed by another refusal.
        refusals.remember("fp1", "acme", "app")
        clock.advance(Duration.ofMinutes(30))
        assertTrue(refusals.refused("fp1", "acme", "app"))
    }

    @Test
    fun `keys are per token and repository, repository names case-insensitive`() {
        refusals.remember("fp1", "Acme", "App")
        assertTrue(refusals.refused("fp1", "acme", "app"))
        assertTrue(refusals.refused("fp1", "ACME", "APP"))
        assertFalse(refusals.refused("fp2", "acme", "app"))
        assertFalse(refusals.refused("fp1", "acme", "other"))
        assertFalse(refusals.refused("fp1", "other", "app"))
    }
}
