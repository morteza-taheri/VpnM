package kittoku.osc.control

/**
 * Executes every teardown stage in declaration order, even when an earlier stage
 * fails. The caller decides how to log failures and whether they make teardown
 * unsuccessful. Callers that require cancellation immunity must invoke this from
 * a NonCancellable context.
 */
internal suspend fun attemptAllSstpCleanupSteps(
    steps: List<Pair<String, suspend () -> Unit>>,
    onFailure: (name: String, failure: Throwable) -> Unit,
): List<Throwable> {
    val failures = mutableListOf<Throwable>()
    steps.forEach { (name, action) ->
        try {
            action()
        } catch (failure: Throwable) {
            failures += failure
            onFailure(name, failure)
        }
    }
    return failures
}
