package kittoku.osc.control

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SstpCleanupRunnerTest {
    @Test
    fun attemptsEveryStageInOrderWhenEachStageFailsIndividually() = runBlocking {
        val names = listOf("observer", "main", "callback", "incoming", "clients", "outgoing", "joins", "terminals")

        names.forEachIndexed { failingIndex, failingName ->
            val attempted = mutableListOf<String>()
            val reported = mutableListOf<String>()
            val failure = IllegalStateException("failure-$failingName")
            val failures = attemptAllSstpCleanupSteps(
                steps = names.mapIndexed { index, name ->
                    name to suspend {
                        attempted += name
                        if (index == failingIndex) throw failure
                    }
                },
                onFailure = { name, _ -> reported += name },
            )

            assertEquals("all stages must run after $failingName fails", names, attempted)
            assertEquals(listOf(failingName), reported)
            assertEquals(1, failures.size)
            assertSame(failure, failures.single())
        }
    }

    @Test
    fun aggregatesMultipleFailuresWithoutSkippingLaterStages() = runBlocking {
        val attempted = mutableListOf<String>()
        val first = IllegalArgumentException("first")
        val second = IllegalStateException("second")
        val failures = attemptAllSstpCleanupSteps(
            steps = listOf(
                "first" to suspend { attempted += "first"; throw first },
                "second" to suspend { attempted += "second"; throw second },
                "last" to suspend { attempted += "last" },
            ),
            onFailure = { _, _ -> },
        )

        assertEquals(listOf("first", "second", "last"), attempted)
        assertEquals(listOf(first, second), failures)
    }

    @Test
    fun successfulStagesReturnNoFailures() = runBlocking {
        val attempted = mutableListOf<String>()
        val failures = attemptAllSstpCleanupSteps(
            steps = listOf(
                "one" to suspend { attempted += "one" },
                "two" to suspend { attempted += "two" },
            ),
            onFailure = { _, _ -> },
        )

        assertEquals(listOf("one", "two"), attempted)
        assertEquals(emptyList<Throwable>(), failures)
    }
    @Test
    fun cleanupJobIsPublishedBeforeStartAndCompletionAlwaysReleasesMutex() {
        val source = java.io.File("src/main/java/kittoku/osc/control/Controller.kt")
            .readText()
            .replace("\\r\\n", "\\n")
        val publication = source.indexOf("destructionJob = cleanupJob")
        val start = source.indexOf("cleanupJob.start()")
        assertTrue("kill must serialize cleanup job publication", source.contains("synchronized(killLock)"))
        assertTrue("completion handler must release the mutex even if the lazy body never starts",
            source.contains("cleanupJob.invokeOnCompletion"))
        assertTrue("publish the lazy job before starting it", publication >= 0 && start > publication)
        assertTrue("cleanup body must be non-cancellable", source.contains("withContext(NonCancellable)"))
    }

}
