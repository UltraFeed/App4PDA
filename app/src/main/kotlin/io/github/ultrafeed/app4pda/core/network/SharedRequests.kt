package io.github.ultrafeed.app4pda.core.network

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class RequestPriority : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RequestPriority>

    @Volatile var manualConsumers = 0
    val interactive
        get() = manualConsumers > 0
}

/** A request lives until its last consumer leaves, independently of the first consumer's Job. */
internal class SharedRequests<K, V> {
    private class Request<V>(
        val owner: Job,
        val result: Deferred<V>,
        val priority: RequestPriority,
        var consumers: Int = 0,
    )

    private val requests = mutableMapOf<K, Request<V>>()

    suspend fun await(key: K, interactive: Boolean = false, fetch: suspend () -> V): V {
        val context = currentCoroutineContext()
        context.ensureActive()
        val request =
            synchronized(requests) {
                requests
                    .getOrPut(key) {
                        val owner = SupervisorJob()
                        val priority = RequestPriority()
                        val result =
                            CoroutineScope(context + owner + priority).async(
                                start = CoroutineStart.LAZY,
                            ) {
                                fetch()
                            }
                        Request(owner, result, priority)
                    }
                    .also {
                        it.consumers++
                        if (interactive) it.priority.manualConsumers++
                    }
            }
        try {
            context.ensureActive()
            request.result.start()
            return request.result.await()
        } finally {
            synchronized(requests) {
                request.consumers--
                if (interactive) request.priority.manualConsumers--
                if (request.consumers == 0) {
                    requests.remove(key)
                    request.owner.cancel()
                }
            }
        }
    }
}
