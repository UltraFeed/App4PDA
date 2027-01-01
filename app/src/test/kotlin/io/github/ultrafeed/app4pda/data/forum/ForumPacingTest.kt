package io.github.ultrafeed.app4pda.data.forum

import io.github.ultrafeed.app4pda.core.network.SharedRequests
import io.github.ultrafeed.app4pda.data.database.ForumDao
import io.github.ultrafeed.app4pda.data.database.ForumQueueState
import io.github.ultrafeed.app4pda.data.database.ForumSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.hamcrest.CoreMatchers.`is`
import org.hamcrest.MatcherAssert.assertThat
import org.junit.Test

class ForumPacingTest {
    private class Queue : ForumDao {
        val state = MutableStateFlow(ForumQueueState())

        override suspend fun queueState() = state.value

        override fun observeQueueState() = state

        override suspend fun saveQueueState(state: ForumQueueState) {
            this.state.value = state
        }

        override suspend fun deleteSnapshot(topic: Int) = error("Unexpected snapshot")

        override suspend fun expireSnapshots(cutoff: Long) = error("Unexpected snapshot")

        override suspend fun candidates(pack: String): List<ForumSnapshot> = emptyList()

        override suspend fun snapshots(topics: List<Int>): List<ForumSnapshot> = emptyList()

        override suspend fun snapshot(topic: Int): ForumSnapshot? = null

        override suspend fun saveSnapshot(row: ForumSnapshot) = error("Unexpected snapshot")
    }

    @Test
    fun interactiveSuccessPreservesServerDeadlineAcrossRestart() = runBlocking {
        val dao = Queue()
        var now = 1000L
        fun queue() = ForumRequests(dao, { now }, { now })
        val first = queue()
        val failure =
            runCatching {
                first.execute<Unit>(userInitiated = false, url = "a") {
                    throw ForumApiException(
                        ForumFailure.HTTP,
                        "limited",
                        429,
                        retryAfterMillis = 60000L,
                    )
                }
            }
                .exceptionOrNull() as ForumApiException
        assertThat(failure.retryAt, `is`(61000L))
        now += 2000
        first.execute(userInitiated = true, url = "b") {}
        val restarted = queue()
        restarted.execute(userInitiated = true, url = "b") {}
        val paused =
            runCatching {
                restarted.execute<Unit>(userInitiated = false, url = "c") {
                    error("Unexpected GET")
                }
            }
                .exceptionOrNull() as ForumApiException
        assertThat(paused.reason, `is`(ForumFailure.PAUSED))
        assertThat(paused.retryAt, `is`(61000L))
        now = 61000L
        restarted.execute(userInitiated = false, url = "c") {}
    }

    @Test
    fun manualConsumerPromotesOnePendingRequest() = runBlocking {
        val dao = Queue()
        dao.saveQueueState(ForumQueueState(retryAt = 5000))
        val queue = ForumRequests(dao, { 0L }, { 0L })
        val requests = SharedRequests<Int, String>()
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val background = async {
            requests.await(1) {
                started.complete(Unit)
                proceed.await()
                queue.execute(userInitiated = false) { "page" }
            }
        }
        started.await()
        val manual =
            async(start = CoroutineStart.UNDISPATCHED) {
                requests.await(1, interactive = true) { error("Duplicate GET") }
            }
        proceed.complete(Unit)
        assertThat(manual.await(), `is`("page"))
        assertThat(background.await(), `is`("page"))
    }

    @Test
    fun lastManualConsumerLeavingRestoresBackgroundPolicy() = runBlocking {
        val dao = Queue()
        dao.saveQueueState(ForumQueueState(retryAt = 5000))
        val queue = ForumRequests(dao, { 0L }, { 0L })
        val requests = SharedRequests<Int, ForumFailure>()
        val proceed = CompletableDeferred<Unit>()
        val manual =
            async(start = CoroutineStart.UNDISPATCHED) {
                requests.await(1, interactive = true) {
                    proceed.await()
                    val failure = runCatching {
                        queue.execute(userInitiated = false) { error("Unexpected GET") }
                    }
                        .exceptionOrNull()
                    (failure as ForumApiException).reason
                }
            }
        val background =
            async(start = CoroutineStart.UNDISPATCHED) {
                requests.await(1) { error("Duplicate GET") }
            }
        manual.cancelAndJoin()
        proceed.complete(Unit)
        assertThat(background.await(), `is`(ForumFailure.PAUSED))
    }

    @Test
    fun sharedPromptSurvivesFirstCallerAndDocumentAloneIsNotClearance() = runBlocking {
        ForumVerification.foreground = true
        try {
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    ForumVerification.verify(ForumUrls.BASE)
                }
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    ForumVerification.verify(ForumUrls.BASE)
                }
            first.cancelAndJoin()
            val request = checkNotNull(ForumVerification.requests.value)
            request.result.complete(ForumVerification.Outcome.DocumentOnly)
            assertThat(second.await(), `is`(false))
            check(ForumVerification.requests.value == null)
        } finally {
            ForumVerification.foreground = false
        }
    }

    @Test
    fun successfulSeriesNeverDropsBelowOneSecond() {
        val pacing = ForumPacing()
        repeat(9) { pacing.succeeded() }
        assertThat(
            pacing.intervalMillis,
            `is`(
                1000,
            ),
        )
        pacing.succeeded()
        assertThat(
            pacing.intervalMillis,
            `is`(
                1000,
            ),
        )
        repeat(100) { pacing.succeeded() }
        assertThat(
            pacing.intervalMillis,
            `is`(
                1000,
            ),
        )
    }

    @Test
    fun failureSlowsDownAndBreaksTheSuccessSeries() {
        val pacing = ForumPacing()
        repeat(9) { pacing.succeeded() }
        pacing.failed()
        pacing.succeeded()
        assertThat(
            pacing.intervalMillis,
            `is`(
                1500,
            ),
        )
        repeat(100) { pacing.failed() }
        assertThat(
            pacing.intervalMillis,
            `is`(
                30000,
            ),
        )
    }
}
