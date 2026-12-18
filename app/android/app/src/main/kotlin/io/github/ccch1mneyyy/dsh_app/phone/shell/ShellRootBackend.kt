package io.github.ccch1mneyyy.dsh_app.phone.shell
import android.content.Context
import android.os.Bundle
import io.github.ccch1mneyyy.dsh_app.runtime.RootSupport
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
internal class ShellRootBackend(private val context: Context) {
    private val jobs = ConcurrentHashMap<String, RootJob>()
    @Volatile private var alive = false
    fun available(): Boolean = RootSupport.isEnabled(context) && RootSupport.available()
    fun connect(wanted: () -> Boolean): ShellConnection {
        if (!RootSupport.isEnabled(context)) return ShellConnection(errorCode = "rootDisabled")
        val su = RootSupport.suPath() ?: return ShellConnection(errorCode = "rootUnavailable")
        if (!wanted()) return ShellConnection(errorCode = "cancelled")
        alive = true
        val instance = UUID.randomUUID().toString()
        val link = ShellLink("root", { request -> exchange(su, instance, request) }, { alive }, { disconnect() })
        if (!link.probe()) { link.close(); return ShellConnection(errorCode = "identityChanged") }
        return ShellConnection(link)
    }
    fun disconnect() {
        alive = false
        jobs.values.forEach { it.cancel() }
        jobs.clear()
    }
    private fun exchange(su: String, instance: String, request: Bundle): Bundle {
        val values = request.shellMap()
        val op = values["op"] as? String
        val jobId = values["jobId"] as? String
        return when (op) {
            "probe" -> {
                val out = runOnce(su, "id -u", 15_000)?.first?.trim()
                if (out == "0") shellBundle(mapOf(
                    "ok" to true, "uid" to 0,
                    "revision" to ShellProtocol.REVISION, "instance" to instance,
                )) else shellBundle(mapOf("ok" to false))
            }
            "start" -> {
                val command = values["command"] as? String ?: return shellBundle(ShellProtocol.failure("invalidCommand"))
                val timeoutMs = (values["timeoutMs"] as? Number)?.toLong() ?: ShellProtocol.DEFAULT_TIMEOUT_MS
                if (jobId == null) return shellBundle(ShellProtocol.failure("invalidArguments"))
                val job = RootJob(jobId, su, command, timeoutMs)
                jobs[jobId] = job
                job.start()
                shellBundle(job.snapshot())
            }
            "poll" -> shellBundle(jobId?.let { jobs[it] }?.snapshot() ?: ShellProtocol.failure("unknownJob"))
            "cancel" -> {
                jobId?.let { jobs[it] }?.cancel()
                shellBundle(mapOf("ok" to true, "jobId" to jobId, "started" to true, "done" to true,
                    "stdout" to "", "stderr" to "", "exitCode" to null, "timedOut" to false,
                    "cancelled" to true, "truncated" to false, "errorCode" to "cancelled"))
            }
            else -> shellBundle(ShellProtocol.failure("invalidArguments"))
        }
    }
    private fun runOnce(su: String, command: String, timeoutMs: Long): Pair<String, Int?>? {
        val process = runCatching { ProcessBuilder(su, "-c", command).redirectErrorStream(true).start() }.getOrNull() ?: return null
        val text = StringBuilder()
        val reader = Thread {
            runCatching { process.inputStream.bufferedReader().use { r ->
                val buffer = CharArray(2048)
                while (true) {
                    val n = r.read(buffer)
                    if (n <= 0) break
                    if (text.length < 4096) text.append(buffer, 0, n)
                }
            } }
        }.apply { isDaemon = true; start() }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) process.destroyForcibly()
        reader.join(1_000)
        return text.toString() to (if (finished) process.exitValue() else null)
    }
    private inner class RootJob(val id: String, private val su: String, private val command: String, private val timeoutMs: Long) {
        private val stdout = StringBuilder()
        private val stderr = StringBuilder()
        private val stopped = AtomicBoolean(false)
        @Volatile private var started = false
        @Volatile private var done = false
        @Volatile private var exitCode: Int? = null
        @Volatile private var timedOut = false
        @Volatile private var cancelled = false
        @Volatile private var truncated = false
        @Volatile private var errorCode: String? = null
        @Volatile private var process: Process? = null
        fun start() {
            Thread({
                var proc: Process? = null
                try {
                    proc = ProcessBuilder(su, "-c", command).start()
                    process = proc
                    started = true
                    if (stopped.get()) { proc.destroyForcibly(); cancelled = true; done = true; return@Thread }
                    val outReader = reader(proc.inputStream, stdout)
                    val errReader = reader(proc.errorStream, stderr)
                    val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                    if (!finished) {
                        if (stopped.get()) cancelled = true else timedOut = true
                        proc.destroyForcibly()
                        proc.waitFor(2, TimeUnit.SECONDS)
                    } else {
                        exitCode = proc.exitValue()
                    }
                    outReader.join(1_000)
                    errReader.join(1_000)
                } catch (error: Exception) {
                    errorCode = "helperStartFailed"
                    if (stopped.get()) cancelled = true
                } finally {
                    done = true
                }
            }, "dsh-shell-root").apply { isDaemon = true; start() }
        }
        private fun reader(input: java.io.InputStream, sink: StringBuilder): Thread = Thread {
            runCatching { input.use { stream ->
                val buffer = ByteArray(4096)
                val limit = ShellProtocol.MAX_OUTPUT_BYTES
                while (true) {
                    val n = stream.read(buffer)
                    if (n <= 0) break
                    synchronized(sink) {
                        if (sink.length < limit) {
                            val room = limit - sink.length
                            sink.append(String(buffer, 0, minOf(n, room), Charsets.UTF_8))
                            if (n > room) truncated = true
                        } else {
                            truncated = true
                        }
                    }
                }
            } }
        }.apply { isDaemon = true; start() }
        fun cancel() {
            if (!stopped.compareAndSet(false, true)) return
            cancelled = true
            runCatching { process?.destroyForcibly() }
        }
        fun snapshot(): Map<String, Any?> {
            val out = synchronized(stdout) { stdout.toString() }
            val err = synchronized(stderr) { stderr.toString() }
            return mapOf(
                "ok" to (errorCode == null), "jobId" to id, "started" to started,
                "done" to done, "stdout" to out, "stderr" to err,
                "exitCode" to exitCode, "timedOut" to timedOut,
                "cancelled" to cancelled, "truncated" to truncated,
                "errorCode" to errorCode,
            )
        }
    }
}