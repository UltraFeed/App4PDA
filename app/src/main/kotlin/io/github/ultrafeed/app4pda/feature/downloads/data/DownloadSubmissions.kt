package io.github.ultrafeed.app4pda.feature.downloads.data

import android.database.SQLException
import co.touchlab.kermit.Logger
import io.github.ultrafeed.app4pda.core.network.StoreReleaseChanged
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class StorePrompt(
    val pack: String,
    val ruStore: Boolean,
    val version: Long? = null,
    val label: String = "",
)

/** Controller-owned accepted work and one-shot outcomes survive screen destruction. */
class DownloadSubmissions
internal constructor(
    private val controller: DownloadController,
    private val locator: DownloadLocator,
    ioDispatcher: CoroutineDispatcher,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val results = Channel<Boolean>(Channel.UNLIMITED)
    val resultsFlow: Flow<Boolean> = results.receiveAsFlow()

    private val pending = MutableStateFlow<List<StorePrompt>>(emptyList())
    internal val prompts: StateFlow<List<StorePrompt>> = pending

    internal fun resolve(prompt: StorePrompt, accepted: Boolean) {
        if (pending.value.firstOrNull() !== prompt) return
        pending.update { it - prompt }
        if (!accepted) return
        if (prompt.version != null) {
            submitStore(prompt.pack, prompt.version, prompt.ruStore)
        } else {
            submitOperation {
                val fresh = locator.refreshRelease(prompt.pack, prompt.ruStore)
                pending.update { it + fresh }
                false
            }
        }
    }

    /** Accepted work belongs to the application, never to the screen that confirmed it. */
    fun submitStore(pack: String, version: Long, ruStore: Boolean) {
        submitOperation {
            val delivery =
                try {
                    locator.prepareStore(pack, ruStore).also {
                        if (it.version != version) throw StoreReleaseChanged()
                    }
                } catch (_: StoreReleaseChanged) {
                    pending.update { it + StorePrompt(pack, ruStore) }
                    return@submitOperation false
                }
            check(delivery.files.isNotEmpty()) { "Empty store delivery" }
            controller.enqueuePlay(
                delivery.packageName,
                delivery.version,
                delivery.files,
                delivery.source,
            )
            true
        }
    }

    fun submitForum(url: String, name: String, topic: Int, post: Int) {
        submitOperation {
            locator.requireForumSession()
            controller.requestDownload(url, name, topic, post)
            true
        }
    }

    fun submitUrl(url: String, name: String, topic: Int = 0, post: Int = 0) {
        submitOperation {
            controller.requestDownload(url, name, topic, post)
            true
        }
    }

    private fun submitOperation(operation: suspend () -> Boolean) {
        scope.launch {
            try {
                if (operation()) results.send(true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IOException) {
                failed(failure)
            } catch (failure: IllegalStateException) {
                failed(failure)
            } catch (failure: IllegalArgumentException) {
                failed(failure)
            } catch (failure: SecurityException) {
                failed(failure)
            } catch (failure: SQLException) {
                failed(failure)
            }
        }
    }

    private fun failed(failure: Exception) {
        Logger.e(
            tag = "Downloads",
            messageString = "Download submission failed",
            throwable = failure,
        )
        results.trySend(false)
    }

    override fun close() {
        scope.cancel()
        results.close()
    }
}
