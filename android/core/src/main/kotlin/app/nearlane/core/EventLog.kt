package app.nearlane.core

import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors

/** Everything the debug log can say. */
enum class Event {
    APP_STARTED, SERVICE_STARTED, SERVICE_STOPPED, SERVICE_REFUSED, STOPPED_BY_ANDROID,
    CONNECTED, DISCONNECTED, WAITING, STALE, NETWORK_CHANGED, SCREEN, MAC_FOUND, DISCOVERY_FAILED,
    LINK_FAILED,
    PAIRING_STARTED, PAIRED, PAIRING_FAILED, UNPAIRED, NOTIFICATION_ACCESS, TRANSFER_ENDED, VIDEO_STARTED, VIDEO_ENDED,
}

enum class Key { WHY, ATTEMPT, RETRY_SECONDS, LASTED_SECONDS, ONLINE, SAME_NETWORK, ON, STATE, CODE, ERROR, INCOMING, TIMES }

/**
 * One value in the log. It can hold only a number, a yes or no, a constant from this code or the class of an
 * error, so there is no way to pass in text from a notification, the clipboard, a file or a photo.
 */
class Fact private constructor(internal val text: String) {
    companion object {
        infix fun Key.of(number: Number) = Fact("${wire()}=$number")
        infix fun Key.of(yes: Boolean) = Fact("${wire()}=$yes")
        infix fun Key.of(constant: Enum<*>) = Fact("${wire()}=${constant.name.lowercase()}")
        infix fun Key.of(error: Throwable) = Fact("${wire()}=${error.javaClass.simpleName}")
        private fun Key.wire() = name.lowercase()
    }
}

/** What happened to the connection, for people reporting a problem. Kept on this device until someone exports it. */
class EventLog(private val file: File?, private val limit: Int = 2_000) {
    private val lines = ArrayDeque<String>()
    private var written = 0
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "event-log").apply { isDaemon = true } }

    init {
        try { file?.takeIf { it.exists() }?.readLines()?.takeLast(limit)?.let { lines += it; written = it.size } } catch (_: IOException) {}
    }

    @Synchronized fun add(event: Event, vararg facts: Fact) {
        val line = (listOf(Instant.now().truncatedTo(ChronoUnit.MILLIS).toString(), event.name.lowercase()) + facts.map { it.text }).joinToString(" ")
        lines.addLast(line)
        if (lines.size > limit) lines.removeFirst()
        written++
        if (file == null) return
        // Start the file again once it holds twice what is worth keeping.
        val all = if (written > limit * 2) lines.toList().also { written = it.size } else null
        writer.execute {
            try { if (all != null) file.writeText(all.joinToString("\n", postfix = "\n")) else file.appendText("$line\n") } catch (_: IOException) {}
        }
    }

    @Synchronized fun clear() {
        lines.clear(); written = 0
        writer.execute { file?.delete() }
    }

    /** [about] describes the app and system. Never put names people chose in it. */
    @Synchronized fun export(about: List<Pair<String, String>>): String = buildString {
        appendLine("Nearlane debug log")
        appendLine("Contains no notification text, clipboard text, file names, file contents, photos, device names or addresses.")
        appendLine()
        about.forEach { (name, value) -> appendLine("$name: $value") }
        appendLine()
        lines.forEach(::appendLine)
    }
}
