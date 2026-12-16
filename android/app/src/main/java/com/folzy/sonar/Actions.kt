package com.folzy.sonar

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Only fixed identifiers reach disk. Never pass a route, URL or exception message. */
internal enum class Action {
    START, BACKGROUND, FOREGROUND, OPEN, SCREEN, PLAYER_OPEN, PLAYER_CLOSE,
    HOME, SEARCH, LIBRARY, PROFILE, SETTINGS, SERVICES, STORAGE, UPDATES, TASTE,
    PRIVACY, ICON, STATS, EQUALIZER, SOURCE, SUBSCRIPTION, ALBUM, ARTIST, PLAYLIST, SOCIAL, OTHER,
    PLAY, PAUSE, NEXT, OFFLINE, ONLINE, FILE, HLS, LOAD, READY, CANCEL, ERROR,
}

internal class ActionRing(private val clock: () -> Long = System::nanoTime) {
    private val start = clock()
    private val lines = ArrayDeque<String>()
    private var serial = 0L
    private var last = ""

    fun add(action: Action, target: Action? = null, op: Long = 0): Long {
        val label = action.name + (target?.let { " " + it.name } ?: "") + if (op > 0) " #$op" else ""
        if (label == last && action != Action.LOAD) return serial
        last = label
        serial++
        if (lines.size == 50) lines.removeFirst()
        lines.addLast("$serial +${(clock() - start) / 1_000_000}ms $label\n")
        return serial
    }

    fun clear() { lines.clear(); last = "" }

    fun text() = lines.joinToString("")
}

internal enum class ExitCause { CRASH, NATIVE_CRASH, ANR }

internal object Actions {
    private val ring = ActionRing()
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "Sonar actions").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardOldestPolicy())
    private var path: File? = null
    private val pending = MutableStateFlow(false)
    val hasCrash = pending.asStateFlow()
    private var previous = ""
    private var generation = 0L
    private val crashLock = Any()
    private var crashing = false
    private var version = ""
    private var process = ""

    @Synchronized fun start(
        dir: File, build: Int, pid: Int = 0, exit: (Int, Long) -> ExitCause? = { _, _ -> null },
    ) {
        if (path != null) return
        val file = File(dir, "actions.txt")
        path = file
        version = "Android build $build"
        process = "$pid ${System.currentTimeMillis()}\n"
        val crash = File(dir, "actions-crash.txt")
        // The first task starts the single worker. Only redundant snapshot writes may be replaced.
        worker.execute {
            val saved = readComplete(crash).ifEmpty {
                recoverExit(file, exit).also { if (it.isNotEmpty()) atomic(crash, it) }
            }
            synchronized(this) {
                if (generation == 0L) {
                    previous = saved
                    pending.value = saved.isNotEmpty()
                }
            }
        }
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        if (handler != null) Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                // Crash path only. No exception message or argument values.
                val stack = error.stackTrace.take(16).joinToString("\n") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                val report = synchronized(this) { current() } + error.javaClass.name.take(160) + "\n" + stack.take(2000) + "\n"
                synchronized(crashLock) {
                    crashing = true
                    atomic(crash, report)
                }
            } finally {
                handler.uncaughtException(thread, error)
            }
        }
        note(Action.START)
    }

    internal fun readComplete(file: File): String = runCatching {
        if (file.length() !in 1..16384L) return ""
        val text = file.readText()
        text.take(text.lastIndexOf('\n') + 1).takeIf { it.startsWith("Android build ") }.orEmpty()
    }.getOrDefault("")

    /** Process identity is local metadata, never included in an upload. */
    internal fun recoverExit(file: File, exit: (Int, Long) -> ExitCause?): String = runCatching {
        if (file.length() !in 1..16384L) return ""
        val raw = file.readText()
        val meta = raw.substringBefore('\n').split(' ')
        if (meta.size != 2) return ""
        val cause = exit(meta[0].toInt(), meta[1].toLong()) ?: return ""
        val body = raw.substringAfter('\n', "").substringBeforeLast('\n', "")
        if (!body.startsWith("Android build ")) return ""
        "$body\n${cause.name}\n"
    }.getOrDefault("")

    private fun atomic(file: File, text: String) {
        runCatching {
            val tmp = File(file.parentFile, file.name + ".tmp")
            try {
                tmp.writeText(text)
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
    }

    private fun current() = "$version ACTIONS\n" + ring.text()

    @Synchronized fun note(action: Action, target: Action? = null, op: Long = 0): Long {
        val file = path ?: return 0
        val id = ring.add(action, target, op)
        worker.execute { persist(file) }
        return id
    }

    @Synchronized fun snapshot(crash: Boolean): Pair<Long, String> {
        if (crash) check(previous.isNotEmpty())
        return generation to if (crash) previous else current()
    }

    @Synchronized fun isCurrent(id: Long) = generation == id

    @Synchronized fun clear(expected: Long? = null, crash: Boolean? = null) {
        if (expected != null && generation != expected) return
        generation++
        if (crash != false) {
            previous = ""
            pending.value = false
        }
        if (crash != true) ring.clear()
        path?.let { file -> worker.execute { persist(file) } }
    }

    private fun persist(file: File) {
        val (body, discard) = synchronized(this) {
            (if (ring.text().isEmpty()) "" else process + current()) to (generation > 0 && previous.isEmpty())
        }
        if (discard) synchronized(crashLock) {
            if (!crashing) runCatching { File(file.parentFile, "actions-crash.txt").delete() }
        }
        if (body.isEmpty()) runCatching { file.delete() } else atomic(file, body)
    }
}
