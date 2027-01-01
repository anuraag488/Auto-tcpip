package anu.autotcpip

import android.os.SystemClock
import android.util.Log
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

sealed class ShellExecOutcome {
    data class Completed(val exitCode: Int, val output: String) : ShellExecOutcome()
    data class ShellDied(val partialOutput: String) : ShellExecOutcome()
    data class TimedOut(val partialOutput: String) : ShellExecOutcome()
}

/**
 * Unified persistent `exec:sh -s` session over an [AdbStream] with bounded line buffering.
 * Shared by [LocalAdbCommandRunner] (exit-code heredoc execution) and [AdbPackageInstaller]
 * (token-delimited commands and binary stdin streaming with inactivity watchdog).
 */
class AdbShellSession(
    private val stream: AdbStream,
    val endpoint: String = ""
) : Closeable {

    private val out = stream.openOutputStream()
    private val linesChannel = Channel<String>(capacity = CHANNEL_LINE_CAPACITY)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val alive = AtomicBoolean(true)

    init {
        ioScope.launch {
            val input = stream.openInputStream()
            val lineBuf = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var lineTruncated = false
            try {
                while (isActive && !stream.isClosed) {
                    val read = try {
                        input.read(buf)
                    } catch (e: IOException) {
                        val msg = e.message.orEmpty()
                        if (stream.isClosed || msg.contains("Stream closed", ignoreCase = true)) {
                            break
                        }
                        throw e
                    }
                    if (read < 0) break
                    for (i in 0 until read) {
                        val b = buf[i].toInt() and 0xFF
                        if (b == '\n'.code) {
                            val raw = lineBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
                            val line = if (lineTruncated) "$raw ... [line truncated]" else raw
                            lineBuf.reset()
                            lineTruncated = false
                            linesChannel.send(line)
                        } else if (lineBuf.size() < MAX_LINE_BYTES) {
                            lineBuf.write(b)
                        } else {
                            lineTruncated = true
                        }
                    }
                }
                if (lineBuf.size() > 0) {
                    val raw = lineBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
                    linesChannel.send(if (lineTruncated) "$raw ... [line truncated]" else raw)
                }
            } catch (_: Throwable) {
                // Closing linesChannel in finally unblocks active receivers immediately
            } finally {
                alive.set(false)
                linesChannel.close()
            }
        }
    }

    fun isAlive(): Boolean = alive.get() && !stream.isClosed

    suspend fun executeWithExitCode(
        command: String,
        timeoutMs: Long,
        maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS
    ): ShellExecOutcome {
        val id = cmdSeq.getAndIncrement()
        val nonce = UUID.randomUUID().toString().substring(0, 6)
        val eofTag = "__ADB_EOF_${id}_${nonce}__"
        val donePrefix = "__ADB_DONE_${id}__:"

        while (linesChannel.tryReceive().getOrNull() != null) {
            // drain any stray buffered lines
        }

        val payload = buildString {
            append("sh -s <<'")
            append(eofTag)
            append("' 2>&1\n")
            append(command)
            append('\n')
            append(eofTag)
            append('\n')
            append("__rc=\$?\n")
            append("printf '\\n__ADB_DONE_''")
            append(id)
            append("__:%d\\n' \"\$__rc\"\n")
        }

        withContext(Dispatchers.IO) {
            out.write(payload.toByteArray(Charsets.UTF_8))
            out.flush()
        }

        val collected = ArrayList<String>()
        var totalChars = 0
        var truncated = false
        var shellClosedEarly = false

        val exitCode: Int? = withTimeoutOrNull(timeoutMs) {
            while (true) {
                val line = linesChannel.receiveCatching().getOrNull()
                if (line == null) {
                    shellClosedEarly = true
                    return@withTimeoutOrNull null
                }
                if (line.startsWith(donePrefix)) {
                    return@withTimeoutOrNull line.removePrefix(donePrefix).trim().toIntOrNull() ?: 0
                }
                if (line.contains("__ADB_DONE_''${id}__:")) {
                    continue
                }
                if (totalChars < maxOutputChars) {
                    collected.add(line)
                    totalChars += line.length + 1
                } else {
                    truncated = true
                }
            }
            null
        }

        while (collected.isNotEmpty() && collected.last().isEmpty()) {
            collected.removeAt(collected.size - 1)
        }
        if (truncated) {
            collected.add("... [output truncated at ${maxOutputChars / 1024} KB]")
        }
        val output = collected.joinToString("\n")

        return when {
            exitCode != null -> ShellExecOutcome.Completed(exitCode, output)
            shellClosedEarly -> ShellExecOutcome.ShellDied(output)
            else -> ShellExecOutcome.TimedOut(output)
        }
    }

    suspend fun runCommand(
        command: String,
        timeoutMs: Long = DEFAULT_STEP_TIMEOUT_MS,
        maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS
    ): String {
        val id = cmdSeq.getAndIncrement()
        val doneToken = "__ADB_D_${id}__"
        val cmdLine = "$command 2>&1; echo \"\"; echo \"__ADB_D_\"\"${id}__\"\n"
        withContext(Dispatchers.IO) {
            out.write(cmdLine.toByteArray(Charsets.UTF_8))
            out.flush()
        }

        val collected = ArrayList<String>()
        var totalChars = 0
        var truncated = false
        val result = withTimeoutOrNull(timeoutMs) {
            while (true) {
                val line = linesChannel.receiveCatching().getOrNull()
                    ?: throw IOException("ADB shell closed while running: $command")
                val trimmed = line.trim()
                if (trimmed == doneToken) break
                if (trimmed.contains("__ADB_D_") || trimmed.contains("__ADB_R_")) continue
                if (trimmed.isNotEmpty()) {
                    if (totalChars < maxOutputChars) {
                        collected.add(trimmed)
                        totalChars += trimmed.length + 1
                    } else {
                        truncated = true
                    }
                }
            }
            if (truncated) {
                collected.add("... [output truncated at ${maxOutputChars / 1024} KB]")
            }
            collected.joinToString("\n").trim()
        }
        if (result == null) {
            close()
            throw IOException("Timed out after ${timeoutMs / 1000}s waiting for: $command")
        }
        return result
    }

    suspend fun runStreamCommand(
        command: String,
        expectedSize: Long,
        openInputStream: () -> InputStream,
        stepTimeoutMs: Long = DEFAULT_STEP_TIMEOUT_MS,
        inactivityTimeoutMs: Long = DEFAULT_STREAM_INACTIVITY_TIMEOUT_MS,
        onBytesWritten: (Int) -> Unit
    ): String {
        val id = cmdSeq.getAndIncrement()
        val readyToken = "__ADB_R_${id}__"
        val doneToken = "__ADB_D_${id}__"

        val cmdLine =
            "echo \"__ADB_R_\"\"${id}__\"; $command 2>&1; echo \"\"; echo \"__ADB_D_\"\"${id}__\"\n"
        withContext(Dispatchers.IO) {
            out.write(cmdLine.toByteArray(Charsets.UTF_8))
            out.flush()
        }

        val readySeen = withTimeoutOrNull(stepTimeoutMs) {
            while (true) {
                val line = linesChannel.receiveCatching().getOrNull()
                    ?: throw IOException("ADB shell closed before starting: $command")
                if (line.trim() == readyToken) return@withTimeoutOrNull true
            }
            false
        }
        if (readySeen != true) {
            close()
            throw IOException("Timed out waiting for shell ready before: $command")
        }

        val collected = ArrayList<String>()
        var doneSeenEarly = false
        val lastProgressAt = AtomicLong(SystemClock.elapsedRealtime())

        val watchdog: Job = ioScope.launch {
            while (isActive) {
                val elapsed = SystemClock.elapsedRealtime() - lastProgressAt.get()
                val remaining = inactivityTimeoutMs - elapsed
                if (remaining <= 0L) {
                    Log.w(TAG, "Stream write watchdog triggered for: $command")
                    close()
                    break
                }
                delay(remaining.coerceAtLeast(250L))
            }
        }

        try {
            withContext(Dispatchers.IO) {
                val buf = ByteArray(WRITE_CHUNK_SIZE)
                var remaining = expectedSize
                openInputStream().use { input ->
                    while (remaining > 0L) {
                        coroutineContext.ensureActive()

                        while (true) {
                            val polled = linesChannel.tryReceive().getOrNull() ?: break
                            val t = polled.trim()
                            if (t == doneToken) {
                                doneSeenEarly = true
                                break
                            } else if (t.isNotEmpty() && !t.contains("__ADB_D_") && !t.contains("__ADB_R_")) {
                                collected.add(t)
                            }
                        }
                        if (doneSeenEarly) {
                            throw IOException(
                                "Installer stopped early ($remaining bytes left): " +
                                    collected.joinToString("\n").ifEmpty { "no output" }
                            )
                        }

                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val read = input.read(buf, 0, toRead)
                        if (read < 0) break
                        if (read == 0) continue

                        out.write(buf, 0, read)
                        lastProgressAt.set(SystemClock.elapsedRealtime())
                        remaining -= read
                        onBytesWritten(read)
                    }
                }
                out.flush()
                lastProgressAt.set(SystemClock.elapsedRealtime())
                if (remaining > 0L) {
                    throw IOException("Unexpected EOF while streaming ($remaining bytes short).")
                }
            }
        } finally {
            watchdog.cancel()
        }

        val output = withTimeoutOrNull(stepTimeoutMs) {
            if (!doneSeenEarly) {
                while (true) {
                    val line = linesChannel.receiveCatching().getOrNull()
                        ?: throw IOException("ADB shell closed waiting for result of: $command")
                    val trimmed = line.trim()
                    if (trimmed == doneToken) break
                    if (trimmed.isNotEmpty() && !trimmed.contains("__ADB_D_") && !trimmed.contains("__ADB_R_")) {
                        collected.add(trimmed)
                    }
                }
            }
            collected.joinToString("\n").trim()
        }
        if (output == null) {
            close()
            throw IOException("Timed out waiting for completion of: $command")
        }
        return output
    }

    override fun close() {
        alive.set(false)
        runCatching { stream.close() }
        linesChannel.close()
        ioScope.cancel()
    }

    companion object {
        private const val TAG = "AdbShellSession"
        private const val WRITE_CHUNK_SIZE = 32 * 1024
        private const val MAX_LINE_BYTES = 64 * 1024
        private const val CHANNEL_LINE_CAPACITY = 512
        private const val DEFAULT_MAX_OUTPUT_CHARS = 512 * 1024
        private const val DEFAULT_STEP_TIMEOUT_MS = 30_000L
        private const val DEFAULT_STREAM_INACTIVITY_TIMEOUT_MS = 45_000L

        private val cmdSeq = AtomicInteger(0)
    }
}
