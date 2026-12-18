package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File

/**
 * Real-root chroot launch: the same prepared guest command as PRoot, run by
 * `chroot(1)` from a root shell instead of traced by `libproot.so`.
 *
 * Why it needs root: `chroot(2)` requires CAP_SYS_CHROOT, which an Android app
 * process does not have. The command therefore goes through `su -c` (Magisk /
 * KernelSU / APatch), the same channel
 * [io.github.ccch1mneyyy.dsh_app.phone.background.RootCommands] already uses.
 *
 * What PRoot did that must now be real:
 * - `-b host:guest` binds become actual mounts ([mountSteps]).
 * - `--link2symlink` fake hard links must be turned into files first
 *   ([L2sMigration], the same migration the Direct launch uses).
 * - `/dev` layout, which PRoot shimmed, must exist in the rootfs.
 *
 * The root shell drops back to the app's uid/gid before exec'ing the guest, so the
 * guest still writes app-owned files. Its SELinux domain stays the root shell's,
 * though, which is why the app's own [RuntimeProcessOwnership] sweep cannot see it:
 * the launch script reaps what an earlier launch left behind instead ([reapSteps]).
 */
object ChrootLaunch {
    /** Fallback reasons, shaped like [TawcrootLaunch]'s constants. */
    const val FAILED = "chrootFailed"
    const val UNSUPPORTED = "chrootUnsupported"
    const val NO_ROOT = "chrootNoRoot"
    const val API_TOO_OLD = "chrootApiTooOld"
    const val MISSING_RUNTIME = "chrootRuntimeMissing"

    /** The `su` binaries Magisk, KernelSU and APatch install. */
    private val SU_PATHS = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
        "/debug_ramdisk/su", "/apex/com.android.adb/bin/su",
    )

    /** Guest pid file, relative to the rootfs; the launch command writes it. */
    const val PID_FILE = "tmp/dsh-web.pid"

    data class Plan(
        /** One `su` argument list: every step below, then the guest command. */
        val argv: List<String>,
        val rootfs: String,
        val guest: List<String>,
    )

    class Unsupported(reason: String) : IllegalArgumentException("chroot: unsupported launch ($reason)")

    /**
     * Availability. Everything here is local file state; an `su` grant is only
     * proven by the launch itself, which falls back to PRoot when it fails.
     */
    fun unavailable(rootfs: File, apiLevel: Int, abi: String, su: String?): String? = when {
        apiLevel < 26 -> API_TOO_OLD
        su == null -> NO_ROOT
        abi !in setOf("arm64-v8a", "x86_64") -> UNSUPPORTED
        // Presence only. The app runs as u0_a353; a chroot(1) binary marked executable
        // by root is meaningful to root, not to the app. `canExecute` is always false
        // for this app, which silently disables chroot even on a rooted phone.
        !File(rootfs, "usr/sbin/chroot").isFile && !File(rootfs, "usr/bin/chroot").isFile -> MISSING_RUNTIME
        !File(rootfs, "usr/bin/setpriv").isFile -> MISSING_RUNTIME
        !File(rootfs, "bin/sh").exists() -> MISSING_RUNTIME
        else -> null
    }

    /**
     * First `su` on this device; null when the phone is not rooted.
     *
     * Presence, not `canExecute`: the app runs in an untrusted SELinux domain, where
     * `access(X_OK)` on the root manager's su is denied under Enforcing even though
     * `su -c` itself is allowed (that is the whole point of a root manager). The launch
     * is what proves su really works, and a failed launch falls back to PRoot.
     */
    fun suPath(probe: (String) -> Boolean = { File(it).exists() }): String? =
        SU_PATHS.firstOrNull(probe)

    /**
     * Lifts the PRoot prefix and its `-b` binds out of the prepared command and
     * reuses the rest (`/usr/bin/env -i`, the guest environment and the guest
     * command) verbatim, so overlays, `--patch` arguments and the pid echo stay
     * identical to a PRoot start.
     */
    fun prepare(rootfs: String, su: String, prootArgv: List<String>, uid: Int, gid: Int): Plan {
        if (!absolutePath(rootfs)) throw Unsupported("rootfs")
        if (!absolutePath(su)) throw Unsupported("su")
        val envAt = prootArgv.indexOf("/usr/bin/env")
        if (envAt < 1 || prootArgv.getOrNull(envAt + 1) != "-i" || envAt + 2 >= prootArgv.size) {
            throw Unsupported("command")
        }
        val binds = mutableListOf<Pair<String, String>>()
        var guestCwd = "/"
        // argv[0] is the PRoot binary itself; everything between it and /usr/bin/env is
        // the PRoot prefix, its flags and its binds.
        var at = 1
        while (at < envAt) {
            val arg = prootArgv[at]
            when {
                arg == "-b" || arg == "--bind" -> {
                    val value = prootArgv.getOrNull(at + 1) ?: throw Unsupported("bind")
                    binds += splitBind(value)
                    at += 2
                }
                arg.startsWith("--bind=") -> {
                    binds += splitBind(arg.substringAfter('='))
                    at++
                }
                arg.startsWith("--cwd=") -> {
                    guestCwd = arg.substringAfter('=').ifEmpty { "/" }
                    at++
                }
                arg.startsWith("--rootfs=") || arg.startsWith("--kill-on-exit") ||
                    arg.startsWith("--link2symlink") || arg.startsWith("--sysvipc") ||
                    arg == "-L" || arg == "-0" || arg == "-l" || arg == "-r" || arg == "-w" -> at++
                // An unknown flag would change what the guest sees; refuse rather than drop it.
                else -> throw Unsupported("flag:$arg")
            }
        }
        if (!absolutePath(guestCwd)) throw Unsupported("cwd")
        val guest = withGuestCwd(prootArgv.drop(envAt), guestCwd)
        val steps = reapSteps(rootfs) + mountSteps(rootfs, binds)
        // The guest command is the same argv chroot(1) gets after the new root.
        // Build the launcher as one string first: `steps + "a" + "b"` would append each
        // piece as its own list element, splitting the command across lines.
        // Drop root after chroot: the guest writes the profile and session state, and a
        // root run leaves root:root 0600 files that break a later PRoot/Direct launch.
        // setpriv is shipped in this Ubuntu rootfs; a missing binary is an unavailable
        // launch, checked before we get here.
        // uid 0 is the opt-in 「以 root 运行」 mode (RootSupport): the caller accepts those
        // root-owned files, and the guest shell is already root, so setpriv is redundant.
        val drop = if (uid == 0 && gid == 0) "" else
            quote("/usr/bin/setpriv") + " --reuid=" + uid + " --regid=" + gid + " --clear-groups "
        val launcher = "exec chroot " + quote(rootfs) + " " + drop +
            guest.joinToString(" ") { quote(it) }
        val script = (steps + launcher).joinToString("\n")
        // `su -c` takes exactly one shell command on Magisk, KernelSU and APatch.
        return Plan(listOf(su, "-c", script), rootfs, guest)
    }

    /**
     * `chroot(1)` chdirs to the new root, while PRoot had `--cwd=/root`. The guest
     * shell is already `/bin/sh -c "<script>"`, so the directory is set there.
     */
    private fun withGuestCwd(guest: List<String>, cwd: String): List<String> {
        if (cwd == "/") return guest
        val shAt = guest.indexOf("/bin/sh")
        if (shAt < 0 || guest.getOrNull(shAt + 1) != "-c" || shAt + 2 != guest.lastIndex) return guest
        val script = guest.last()
        return guest.dropLast(1) + ("cd " + quote(cwd) + " || exit 1; " + script)
    }

    private fun splitBind(value: String): Pair<String, String> {
        val parts = value.split(':')
        require(parts.size in 1..2 && parts.all { File(it).isAbsolute }) { "chroot: unsupported bind" }
        val host = parts[0]
        val guest = parts.getOrElse(1) { parts[0] }.trimEnd('/').ifEmpty { "/" }
        require(guest != "/") { "chroot: root-overriding bind is unsupported" }
        return host to guest
    }

    /**
     * Stop an engine a previous launch left behind before the new guest starts.
     *
     * A chroot guest is `su`'s child, not the app's, so it outlives the app process —
     * an Android kill, a crash, a Stop that only reached the launcher — as a process
     * reparented to init. Its `dsh web` keeps the session write leases it opened, and
     * the next engine then cannot adopt those sessions: `session/writer-held`,
     * 「这个对话正在别处使用」, for every chat the old engine had opened.
     *
     * The app's own /proc sweep cannot name them: the guest runs in the root shell's
     * SELinux domain, not the app's, so the app's uid-level reads of `environ`/`cwd`
     * come back denied. This script already runs as root, where `/proc/PID/root` names
     * exactly the guests of this rootfs — engine, its shells and its tools alike.
     * SIGTERM first, so `dsh web` disposes its sessions and releases the leases.
     */
    private fun reapSteps(rootfs: String): List<String> = listOf(
        // One `ls` names them all: a `readlink` per PID costs ~14 s on a phone.
        "leftover=\$(ls -l /proc/[0-9]*/root 2>/dev/null | awk -v t=" + quote(rootfs) +
            " '\$10 == t { split(\$8, a, \"/\"); print a[3] }')",
        "if [ -n \"\$leftover\" ]; then",
        "  echo \"[dsh-app] stopping an engine an earlier launch left behind: \$(echo \$leftover)\" >&2",
        "  kill -TERM \$leftover 2>/dev/null",
        "  i=0; while [ \$i -lt 3 ]; do sleep 1; kill -0 \$leftover 2>/dev/null || break; i=\$((i+1)); done",
        "  kill -KILL \$leftover 2>/dev/null",
        "fi",
    )

    /**
     * Everything a chroot needs that PRoot only needed `-b` for. Idempotent: a
     * re-launch after a kill finds the mounts already there.
     */
    private fun mountSteps(rootfs: String, binds: List<Pair<String, String>>): List<String> {
        val r = rootfs
        val lines = mutableListOf<String>()
        lines += "mkdir -p ${quote("$r/proc")} ${quote("$r/sys")} ${quote("$r/dev")} ${quote("$r/tmp")} ${quote("$r/run")} 2>/dev/null"
        lines += "mountpoint -q $r/proc 2>/dev/null || mount -t proc proc $r/proc 2>/dev/null"
        lines += "mountpoint -q $r/sys 2>/dev/null || mount -t sysfs sysfs $r/sys 2>/dev/null"
        for (guest in listOf("/dev/pts", "/dev/shm")) {
            lines += "mkdir -p $r$guest 2>/dev/null"
        }
        // Android's /dev, bound like PRoot's `-b /dev`. A node that merely *lives* on
        // /data cannot be opened: the mount is nodev, and a freshly `mknod`ed node is
        // refused by the device cgroup, so `>/dev/null` fails with EACCES for every
        // process in the guest — and Node's `spawn(..., stdio: 'ignore')` with it.
        // The host's own nodes are the only ones that open.
        // `--bind` is not usable here: toybox tries loop setup for a file target.
        lines += "if mountpoint -q $r/dev 2>/dev/null; then : > $r/dev/null 2>/dev/null || umount $r/dev 2>/dev/null; fi"
        lines += "mountpoint -q $r/dev 2>/dev/null || mount -o bind /dev $r/dev 2>/dev/null"
        lines += "mkdir -p $r/dev/pts $r/dev/shm 2>/dev/null"
        lines += "mountpoint -q $r/dev/pts 2>/dev/null || mount -t devpts -o mode=620,ptmxmode=666 devpts $r/dev/pts 2>/dev/null"
        lines += "mountpoint -q $r/dev/shm 2>/dev/null || mount -t tmpfs -o mode=1777 tmpfs $r/dev/shm 2>/dev/null"
        // PRoot masked /sys/fs/selinux with an empty directory; a chroot mounts over it.
        lines += "mkdir -p $r/var/lib/dsh-app/empty 2>/dev/null"
        lines += "mountpoint -q $r/sys/fs/selinux 2>/dev/null || mount --bind $r/var/lib/dsh-app/empty $r/sys/fs/selinux 2>/dev/null"
        // The prepared binds, as real mounts. The rootfs-as-itself alias is not one.
        // /dev's nodes and links, /dev/shm and the pseudo filesystems were set up above;
        // rebinding them is either redundant or follows a live guest /proc link into
        // the host. Everything else resolves its target before mkdir/mount, so a guest
        // symlink can never redirect a mount outside the rootfs.
        val prepared = setOf("/dev/random", "/dev/fd", "/dev/stdin", "/dev/stdout", "/dev/stderr", "/dev/shm")
        for ((host, guest) in binds) {
            if (guest in prepared || guest == "/dev" || guest == "/proc" || guest == "/sys") continue
            if (host.trimEnd('/') == r.trimEnd('/')) continue
            val target = "realpath -m -- $r$guest"
            lines += "target=\$($target) || exit 1"
            lines += "mkdir -p -- \"\$target\" 2>/dev/null || exit 1"
            lines += "mountpoint -q -- \"\$target\" 2>/dev/null || mount --bind -- ${quote(host)} \"\$target\" 2>/dev/null || exit 1"
        }
        return lines
    }

    /**
     * A host path this object may hand to `su -c`: absolute, with no `:` (a bind
     * separator), newline or NUL, and no `.`/`..` components to re-root it.
     */
    private fun absolutePath(value: String): Boolean =
        value.startsWith('/') && value != "/" &&
            value.none { it == ':' || it == '\n' || it == '\u0000' } &&
            value.substring(1).split('/').all { it.isNotEmpty() && it != "." && it != ".." }

    /** One shell word, safe for the `su -c` string every root manager accepts. */
    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
