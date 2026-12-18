package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 可选 Root 支持: the single switch that lets this app use `su` for anything beyond
 * the chroot launch it already needed user consent for.
 *
 * Off until the person turns it on in the 「Root 支持」 page of the first-run setup
 * (or later from 设置 › 引擎 › Root 支持). While it is off, [bootStart], [daemon]
 * and [runCommand] do nothing: no `su`, no service, no watchdog.
 *
 * What it gates, each its own switch so nothing is on by accident:
 * - [rootGuest]: the chroot guest runs as uid 0 instead of the app's uid. Commands
 *   inside the container are then real root commands. Files it writes are owned by
 *   root, so a later app-uid launch may not be able to read them.
 * - [bootStart]: start the engine when the phone boots, through `su -c` and the
 *   chroot launch. Android starts the receiver; the app starts the engine.
 * - [daemon]: a foreground service that restarts the engine when it stops on its
 *   own, and runs the same launch again.
 *
 * Transparency: every `su -c` this object runs is appended to
 * `files/root-support.log` (one line: time, what, exit code).
 */
object RootSupport {
    private const val PREFS = "dsh_root_support"
    private const val K_ENABLED = "enabled"
    private const val K_BOOT = "bootStart"
    private const val K_DAEMON = "daemon"
    private const val K_ROOT_GUEST = "rootGuest"

    /** Where the audit trail lives, relative to `filesDir`. */
    const val LOG = "root-support.log"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The master switch. Nothing below returns true while it is off. */
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(K_ENABLED, false)

    fun bootStart(context: Context): Boolean = isEnabled(context) && prefs(context).getBoolean(K_BOOT, false)

    fun daemon(context: Context): Boolean = isEnabled(context) && prefs(context).getBoolean(K_DAEMON, false)

    fun rootGuest(context: Context): Boolean = isEnabled(context) && prefs(context).getBoolean(K_ROOT_GUEST, false)

    /** The root shell this build found, or null when the phone has none. */
    fun suPath(): String? = ChrootLaunch.suPath()

    fun available(): Boolean = suPath() != null

    /**
     * Writes every switch at once. The caller (the 引导 page, or settings) is the
     * only place that decides; turning the master off also clears the three
     * sub-switches, so a later turn-on starts from all-off again.
     */
    fun write(context: Context, enabled: Boolean, bootStart: Boolean, daemon: Boolean, rootGuest: Boolean) {
        val edit = prefs(context).edit().putBoolean(K_ENABLED, enabled)
        if (!enabled) {
            edit.putBoolean(K_BOOT, false).putBoolean(K_DAEMON, false).putBoolean(K_ROOT_GUEST, false)
        } else {
            edit.putBoolean(K_BOOT, bootStart)
                .putBoolean(K_DAEMON, daemon)
                .putBoolean(K_ROOT_GUEST, rootGuest)
        }
        edit.apply()
        if (!daemon(context)) RootWatchdogService.stop(context)
    }

    /** The watchdog's own 停止 action: leaves the master switch alone, turns the daemon off. */
    internal fun setDaemon(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(K_DAEMON, value && isEnabled(context)).apply()
        if (!daemon(context)) RootWatchdogService.stop(context)
    }

    /** Everything the settings page and the 引导 page show. */
    fun status(context: Context): Map<String, Any?> = mapOf(
        "rootSupportEnabled" to isEnabled(context),
        "rootSupportAvailable" to available(),
        "rootSupportSuPath" to suPath(),
        "rootSupportBootStart" to bootStart(context),
        "rootSupportDaemon" to daemon(context),
        "rootSupportRootGuest" to rootGuest(context),
    )

    data class Output(val exitCode: Int, val text: String, val timedOut: Boolean)

    /**
     * `su -c <command>` for this app's own use (the watchdog's launch, or an explicit
     * test from the Root 支持 page). Returns null when root support is off, so a
     * caller that forgot to check cannot run anything as root.
     */
    fun runCommand(context: Context, command: String, timeoutMs: Long = 30_000): Output? {
        if (!isEnabled(context)) return null
        val su = suPath() ?: return null
        val process = try {
            ProcessBuilder(su, "-c", command).redirectErrorStream(true).start()
        } catch (e: Exception) {
            audit(context, command, -1)
            return Output(-1, e.message ?: e::class.java.simpleName, timedOut = false)
        }
        val text = StringBuilder()
        val reader = Thread {
            runCatching { process.inputStream.bufferedReader().use { reader -> text.append(reader.readText()) } }
        }.apply { isDaemon = true; start() }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            reader.join(1_000)
            audit(context, command, -1)
            return Output(-1, text.toString(), timedOut = true)
        }
        reader.join(2_000)
        val code = process.exitValue()
        audit(context, command, code)
        return Output(code, text.toString(), timedOut = false)
    }

    fun startShell(context: Context, command: String): Process? {
        if (!isEnabled(context)) return null
        val su = suPath() ?: return null
        return try {
            ProcessBuilder(su, "-c", command).start()
        } catch (e: Exception) {
            null
        }
    }
    /** One line per run, appended; failures to write are ignored (it is a convenience, not a gate). */
    private fun audit(context: Context, command: String, exitCode: Int) {
        runCatching {
            val file = File(context.applicationContext.filesDir, LOG)
            val at = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            file.appendText("$at exit=$exitCode\n  $command\n")
        }
    }

    /** The tail of the audit trail, for the page that shows what actually ran. */
    fun recentCommands(context: Context, limit: Int = 40): List<String> = runCatching {
        val file = File(context.applicationContext.filesDir, LOG)
        if (!file.isFile) emptyList() else file.readLines().takeLast(limit * 2)
    }.getOrDefault(emptyList())

    private val PROBE_SCRIPT = "u=\$(id -u 2>/dev/null); echo uid=\$u; if command -v ksud >/dev/null 2>&1; then echo manager=KernelSU; echo version=\$(ksud -V 2>/dev/null | head -1); elif command -v magisk >/dev/null 2>&1; then echo manager=Magisk; echo version=\$(magisk -V 2>/dev/null | head -1); elif command -v apd >/dev/null 2>&1; then echo manager=APatch; echo version=\$(apd -V 2>/dev/null | head -1); else echo manager=unknown; fi"

    private val MANAGER_PACKAGES = listOf(
        "me.weishu.kernelsu" to "KernelSU",
        "com.rifsxd.ksunext" to "KernelSU Next",
        "com.sukisu.ultra" to "SukiSU",
        "com.topjohnwu.magisk" to "Magisk",
        "io.github.huskydg.magisk" to "Magisk Kitsune",
        "me.bmax.apatch" to "APatch",
    )

    private fun installedManager(context: Context): String? {
        val pm = context.applicationContext.packageManager
        return MANAGER_PACKAGES.firstOrNull { (pkg, _) ->
            runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
        }?.second
    }

    fun probe(context: Context): Map<String, Any?> = synchronized(this) {
        val su = suPath()
        val result = mutableMapOf<String, Any?>(
            "suPath" to su,
            "available" to (su != null),
            "granted" to false,
            "uid" to -1,
            "manager" to installedManager(context),
            "version" to null,
            "output" to "",
        )
        if (su == null) return result
        val process = try {
            ProcessBuilder(su, "-c", PROBE_SCRIPT).redirectErrorStream(true).start()
        } catch (e: Exception) {
            result["output"] = e.message ?: e::class.java.simpleName
            return result
        }
        val text = StringBuilder()
        val reader = Thread {
            runCatching { process.inputStream.bufferedReader().use { r -> text.append(r.readText()) } }
        }.apply { isDaemon = true; start() }
        val finished = process.waitFor(25_000, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            reader.join(1_000)
            result["output"] = text.toString()
            return result
        }
        reader.join(2_000)
        val out = text.toString()
        result["output"] = out
        var manager: String? = null
        var version: String? = null
        for (line in out.lineSequence()) {
            val at = line.indexOf('=')
            if (at < 0) continue
            val key = line.substring(0, at).trim()
            val value = line.substring(at + 1).trim()
            when (key) {
                "uid" -> result["uid"] = value.toIntOrNull() ?: -1
                "manager" -> manager = value.takeIf { it.isNotBlank() && it != "unknown" }
                "version" -> version = value.takeIf { it.isNotBlank() }
            }
        }
        result["granted"] = (result["uid"] as Int) == 0
        if (manager != null) result["manager"] = manager
        if (version != null) result["version"] = version
        if (result["granted"] == true) audit(context, "probe: $PROBE_SCRIPT", 0)
        result
    }
}
