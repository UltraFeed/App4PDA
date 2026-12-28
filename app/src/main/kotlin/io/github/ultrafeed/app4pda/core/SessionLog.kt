package io.github.ultrafeed.app4pda.core

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import io.github.ultrafeed.app4pda.core.formatting.DisplayFormats
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

internal fun logHttp(tag: String, code: Int, detail: String) {
    val prefix = if (code < 0) "Error" else "HTTP"
    val message = "$prefix $code · $detail"
    if (code >= HttpStatusCode.BadRequest.value || code < 0) Logger.w(message, tag = tag)
    else Logger.d(message, tag = tag)
}

internal data class LogEntry(
    val id: Long,
    val time: String,
    val severity: Severity,
    val tag: String,
    val message: String,
) {
    val issue
        get() = severity >= Severity.Warn

    fun line(): String = "$time  ${severity.name}  $tag  $message"
}

/** Keep only this process's events. Never persist raw exceptions or request arguments. */
internal object SessionLog : LogWriter() {
    private val sensitive =
        Regex(
            """(?i)(cookie|authorization|password|token|auth_key|cf_clearance|sessionid|pass_hash|member_id|api_key|captcha|secret)["']?\s*[:=].*""",
        )
    private val address = Regex("""(?i)https?://\S+""")
    private val buffer = ArrayDeque<LogEntry>()
    private val revision = MutableStateFlow(0L)
    val entries = revision.map { snapshot() }

    fun redact(line: String): String =
        line.replace(sensitive, "[redacted]").replace(address, "[url]")

    fun snapshot(): List<LogEntry> = synchronized(buffer) { buffer.toList() }

    override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
        val reason = throwable?.let {
            generateSequence(it) { cause -> cause.cause }
                .take(8)
                .joinToString(" → ") { cause -> cause.javaClass.simpleName }
        }
        val text = redact(message) + reason?.let { "\n$it" }.orEmpty()
        val time = DisplayFormats.dateTime(System.currentTimeMillis(), "HH:mm:ss.SSS")
        synchronized(buffer) {
            val id = revision.value + 1
            if (buffer.size == AppPolicy.LOG_LINES) buffer.removeLast()
            buffer.addFirst(LogEntry(id, time, severity, tag, text))
            revision.value = id
        }
    }
}
