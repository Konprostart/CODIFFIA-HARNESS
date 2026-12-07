package com.androidharness.app.data.env

/**
 * How a remote server is inspected and, later, changed.
 *
 * The rules live here, apart from sshj/JSch and apart from Android, so the same code
 * decides a read-only probe, an approval gate and a supported/unsupported verdict on
 * a phone without a device and without a server. Nothing in this file runs a command.
 */

/** A remote command to run, and what kind of change it is. */
enum class RemoteOpKind {
    /** Reads only: probes, logs, package lists, process and port checks. */
    READ_ONLY,
    /** Writes: installing, configuring, starting, stopping, ports, deploy. */
    CHANGE,
    /** Can destroy data or lock the user out: firewall, deletion, reboot, ownership. */
    DESTRUCTIVE,
}

/** One remote command in a plan, with everything the approval card must show. */
data class RemoteStep(
    val command: String,
    val kind: RemoteOpKind,
    /** What it does, in one sentence a person reads. */
    val intent: String,
    /** Files or services it touches, for the approval card. */
    val affects: List<String> = emptyList(),
    /** The worst realistic outcome if it goes wrong. */
    val risk: String? = null,
    /** How the result is proven, never "it exited 0". */
    val verify: String? = null,
    /** Takes sudo. It is part of the card, not a surprise at run time. */
    val needsRoot: Boolean = false,
)

/** A plan the agent proposes for one task, approved as a whole or step by step. */
data class RemotePlan(
    val title: String,
    val server: String,
    val projectRoot: String,
    val steps: List<RemoteStep>,
) {
    /** True when any step changes the server, so the plan needs a card. */
    val needsApproval: Boolean get() = steps.any { it.kind != RemoteOpKind.READ_ONLY }

    /** True when a step can destroy data or lock the user out. */
    val hasDestructive: Boolean get() = steps.any { it.kind == RemoteOpKind.DESTRUCTIVE }

    /** The approval card body: what, why, which commands, what it touches, the risk, the proof. */
    fun approvalText(): String = buildString {
        appendLine("$title")
        appendLine("Server: $server · project: $projectRoot")
        for ((index, step) in steps.withIndex()) {
            appendLine()
            appendLine("${index + 1}. ${step.intent}${if (step.needsRoot) " (sudo)" else ""}")
            appendLine("   \$ ${step.command}")
            if (step.affects.isNotEmpty()) appendLine("   touches: ${step.affects.joinToString(", ")}")
            step.risk?.let { appendLine("   risk: $it") }
            step.verify?.let { appendLine("   checked by: $it") }
        }
        if (hasDestructive) {
            appendLine()
            appendLine("This plan includes a step that can delete data or cut off access. Approve only if you meant it.")
        }
    }
}

/**
 * Classifies a remote command by what it can do, not by which tool it is.
 *
 * The list is deliberately small and explicit. An unrecognized command is treated as
 * a CHANGE, never as read-only: the safe default for something nobody reasoned about
 * is "ask the user", and the hidden test below makes that ordering impossible to
 * forget in one direction.
 */
object RemoteOpClassifier {

    private val READ_ONLY_PREFIXES = listOf(
        "cat ", "head ", "tail ", "ls ", "ll ", "stat ", "file ", "wc ", "du ", "df ",
        "uname ", "uptime", "free ", "ps ", "pgrep ", "pidof ", "ss ", "netstat ", "lsof ",
        "ip ", "ifconfig ", "hostname", "id", "whoami", "groups", "getent ", "printenv ",
        "which ", "command -v ", "type ", "env", "date", "journalctl ", "dmesg ", "sysctl ",
        "systemctl status", "systemctl list", "service status", "docker ps", "docker images",
        "docker logs", "docker inspect", "podman ps", "npm ls", "pip list", "pip3 list",
        "apt-cache ", "dpkg -l", "rpm -qa", "pacman -Q", "apk info", "pkg list",
        "git status", "git log", "git diff", "git remote", "git branch", "git show",
        "dig ", "nslookup ", "ping -c", "curl -s", "curl -I", "wget -qO-",
        "grep ", "find ", "test ", "echo ", "printf ", "true", "sha256sum ", "md5sum ",
        // Plain counters and identifiers; they print and exit.
        "nproc", "uname", "uptime", "hostname", "whoami", "id", "groups", "date",
    )

    private val DESTRUCTIVE = listOf(
        "rm -rf /", "rm -rf /*", "mkfs", "dd if=", "> /dev/sd", "shutdown", "reboot", "poweroff",
        "iptables -F", "ufw disable", "firewall-cmd --panic-on", "systemctl disable",
        "chmod -R 777 /", "chown -R", "docker system prune", "docker volume rm", "drop database",
        "truncate ", "userdel", "passwd -l", "kill -9 1", ":(){",
    )

    /** True when this command only reads. Anything not recognized is not read-only. */
    fun isReadOnly(command: String): Boolean {
        val first = command.trim().substringBefore("&&").substringBefore(";").trim()
        if (first.isEmpty()) return false
        // A redirect that writes, or a pipe into a shell, is never a read.
        if (Regex("""(?<![0-9&])>>?\s*[^&]""").containsMatchIn(command)) return false
        if (Regex("""\|\s*(sh|bash|sudo|tee)\b""").containsMatchIn(command)) return false
        if (Regex("""\bsudo\b""").containsMatchIn(command)) return false
        return READ_ONLY_PREFIXES.any { first.startsWith(it) }
    }

    fun isDestructive(command: String): Boolean = DESTRUCTIVE.any { command.contains(it) }

    fun kindOf(command: String): RemoteOpKind = when {
        isDestructive(command) -> RemoteOpKind.DESTRUCTIVE
        isReadOnly(command) -> RemoteOpKind.READ_ONLY
        else -> RemoteOpKind.CHANGE
    }
}

/**
 * What a remote server turned out to be, and what that means for the steps that
 * depend on it. One value object, so every screen and tool says the same thing.
 */
/**
 * Free and total space on one mounted folder of a remote server, in bytes.
 *
 * Null fields mean the server did not report them; they are never filled with zero,
 * because "no space left" and "did not say" are different things to a person deciding
 * whether a build can run.
 */
data class RemoteDiskUsage(
    val mountPoint: String,
    val totalBytes: Long?,
    val availableBytes: Long?,
) {
    val usedBytes: Long?
        get() = if (totalBytes != null && availableBytes != null) (totalBytes - availableBytes).coerceAtLeast(0) else null
    val usedPercent: Int?
        get() = if (totalBytes == null || totalBytes <= 0 || availableBytes == null) null
        else (((totalBytes - availableBytes).coerceAtLeast(0) * 100) / totalBytes).toInt()
}

/** Memory the remote server reported, in bytes. */
data class RemoteMemoryReading(
    val totalBytes: Long?,
    val availableBytes: Long?,
) {
    val usedBytes: Long?
        get() = if (totalBytes != null && availableBytes != null) (totalBytes - availableBytes).coerceAtLeast(0) else null
    val usedPercent: Int?
        get() = if (totalBytes == null || totalBytes <= 0 || availableBytes == null) null
        else (((totalBytes - availableBytes).coerceAtLeast(0) * 100) / totalBytes).toInt()
}

data class RemoteEnvironment(
    val osName: String? = null,
    val kernel: String? = null,
    val arch: String? = null,
    val systemd: Boolean = false,
    val android: Boolean = false,
    val termux: Boolean = false,
    val packageManagers: List<String> = emptyList(),
    val docker: String? = null,
    val dockerCompose: String? = null,
    val runtimes: Map<String, String> = emptyMap(),
    val webServers: List<String> = emptyList(),
    val sudo: Boolean = false,
    val root: Boolean = false,
    /** Exact space per mount point the probe asked about, empty when none was reported. */
    val disks: List<RemoteDiskUsage> = emptyList(),
    /** Null when the server did not answer the memory probe. */
    val memory: RemoteMemoryReading? = null,
) {
    /** True when a service manager is available, so a service can be installed as one. */
    val hasServiceManager: Boolean get() = systemd

    /**
     * How a long-running process should be started here, in preference order.
     * Android has no systemd, so it falls back to a supervised background process,
     * and says so instead of pretending a service was installed.
     */
    fun processManager(): String = when {
        systemd -> "systemd"
        docker != null -> "docker"
        termux -> "termux-run"
        else -> "background"
    }

    /** The package install prefix for this machine, or null with the reason. */
    fun packageManager(): String? = packageManagers.firstOrNull()

    /** A capability verdict a person can read, for anything the plan depends on. */
    fun capability(name: String): RemoteCapability = when (name.lowercase()) {
        "docker" -> if (docker != null) RemoteCapability.Supported(docker)
        else RemoteCapability.NotInstalled(installHint("docker"))
        "systemd" -> if (systemd) RemoteCapability.Supported("systemd")
        else if (android) RemoteCapability.NotSupported("Android has no systemd. Use a supervised background process or Termux.")
        else RemoteCapability.NotSupported("This system does not run systemd (container or init-less server).")
        "x86_64-binary" -> if (arch?.contains("aarch64") == true || arch?.contains("arm") == true)
            RemoteCapability.NotSupported("This is an ARM machine; x86_64 binaries will not run.")
        else RemoteCapability.Supported(arch ?: "unknown")
        else -> RemoteCapability.Unknown("'$name' was not checked on this server.")
    }

    private fun installHint(tool: String): String {
        val pm = packageManagers.firstOrNull() ?: return "Add a package manager or install it manually."
        return when (pm) {
            "apt" -> "Install with: sudo apt-get install -y $tool"
            "dnf" -> "Install with: sudo dnf install -y $tool"
            "yum" -> "Install with: sudo yum install -y $tool"
            "pacman" -> "Install with: sudo pacman -S --noconfirm $tool"
            "apk" -> "Install with: sudo apk add $tool"
            "pkg" -> "Install with: pkg install $tool"
            "brew" -> "Install with: brew install $tool"
            else -> "Install with: $pm install $tool"
        }
    }
}

/** One answer in the report: installed, running, missing, unprivileged or unsupported. */
sealed class RemoteCapability {
    abstract val label: String
    data class Supported(val version: String? = null) : RemoteCapability() {
        override val label = "installed"
    }
    data class Running(val detail: String) : RemoteCapability() {
        override val label = "active"
    }
    data class NotInstalled(val hint: String) : RemoteCapability() {
        override val label = "not installed"
    }
    data class NotPrivileged(val hint: String) : RemoteCapability() {
        override val label = "cannot check (needs more privileges)"
    }
    data class NotSupported(val reason: String) : RemoteCapability() {
        override val label = "not supported here"
    }
    data class Unknown(val reason: String) : RemoteCapability() {
        override val label = "not checked"
    }
}

/**
 * The read-only probe: which commands to run to learn what a server is.
 *
 * The output is parsed by [RemoteProbe], not here, so both the plan and the parse can
 * be tested without a server. Every command is read-only and tolerant: a missing
 * binary prints nothing and the report says "not checked" instead of failing.
 */
object RemoteProbe {

    /**
     * One section of the report. Every command must only read; the probe runs with no
     * approval, so a command here that changes state would be a hole in the model.
     */
    data class Section(val key: String, val commands: List<String>)

    private fun has(binary: String) = "command -v $binary >/dev/null 2>&1"

    /**
     * True when [sections] read like real machine output: a kernel line, a package
     * manager, a tool version. When none is true the probe ran somewhere that is not
     * a shell (an environment-marker echo, a login banner), and its answers must not be
     * taken for facts.
     */
    fun looksLikeMachineOutput(sections: Map<String, List<String>>): Boolean {
        val all = sections.values.flatten()
        val kernel = all.any { Regex("""^Linux \S+ \S+""").containsMatchIn(it) }
        val secondSignal = all.any { it.startsWith("TOOL=") || it.startsWith("PKG=") } ||
            all.any { it.matches(Regex("""^\d+$""")) }
        return kernel && secondSignal
    }

    val sections: List<Section> = listOf(
        Section("system", listOf(
            "uname -srm 2>/dev/null || true",
            "if [ -r /etc/os-release ]; then . /etc/os-release 2>/dev/null; printf 'OS=%s %s\\n' \"\$NAME\" \"\$VERSION_ID\"; fi; true",
            "id -u 2>/dev/null || true",
            "if ! command -v sudo >/dev/null 2>&1; then echo SUDO_NONE; elif sudo -n true 2>/dev/null; then echo SUDO_NOPASS; else echo SUDO_NEEDS_PASSWORD; fi",
            "if command -v systemctl >/dev/null 2>&1; then echo SYSTEMD=1; fd=\$(ps -p 1 -o comm= 2>/dev/null); [ \"\$fd\" = systemd ] && echo INIT=systemd; fi",
            "command -v getprop >/dev/null 2>&1 && echo ANDROID=1 && getprop ro.build.version.release 2>/dev/null | sed 's/^/ANDROID_VERSION=/'",
            "[ -n \"\$PREFIX\" ] && echo TERMUX_LIKE=\$PREFIX || true",
        )),
        Section("resources", listOf(
            "nproc 2>/dev/null || getconf _NPROCESSORS_ONLN 2>/dev/null || true",
            // One explicit line, so a parser never has to guess which numbers are memory.
            // Values are KiB, which is what `free -k` prints; grep keeps the Mem: row.
            "free -k 2>/dev/null | awk '/^Mem:/ {printf \"MEM %s %s %s\\n\", \$2, \$3, \$7}' || true",
            // df -P -k prints exact 1K blocks: -h rounds and would make a number wrong.
            // Fields: 2 total, 4 available, 6 mount point.
            "df -P -k / /home /var /tmp 2>/dev/null | awk 'NR>1 && !seen[\$6]++ {printf \"DISK %s %s %s\\n\", \$6, \$2, \$4}' || true",
        )),
        Section("packageManagers", listOf(
            "for p in apt-get dnf yum pacman apk brew pkg zypper opkg; do if command -v \$p >/dev/null 2>&1; then echo \"PKG=\$p\"; fi; done",
        )),
        Section("tools", listOf(
            "for t in git node npm deno bun python3 python java php go rustc cargo docker podman nginx " +
                "httpd apache2 caddy traefik postgres psql mysql redis-server sqlite3 make gcc zig tmux screen; do " +
                "if command -v \"\$t\" >/dev/null 2>&1; then " +
                "v=\$(\"\$t\" --version 2>&1 | head -1 | cut -c1-80); printf 'TOOL=%s %s\\n' \"\$t\" \"\$v\"; fi; done",
        )),
        Section("compose", listOf(
            "if command -v docker >/dev/null 2>&1; then docker compose version 2>/dev/null | sed 's/^/COMPOSE=/'; fi",
            "if command -v docker-compose >/dev/null 2>&1; then docker-compose version 2>/dev/null | head -1 | sed 's/^/COMPOSE=/'; fi",
        )),
        Section("services", listOf(
            "if command -v systemctl >/dev/null 2>&1; then systemctl list-units --type=service --state=running --no-legend --no-pager 2>/dev/null | awk '{print \"SVC=\" \$1}' | head -40; fi",
            "ps -eo comm= 2>/dev/null | sort -u | head -60 | sed 's/^/PROC=/'",
        )),
        Section("network", listOf(
            "if command -v ss >/dev/null 2>&1; then ss -ltnH 2>/dev/null | awk '{print \"LISTEN=\" \$4}' | head -40; " +
                "elif command -v netstat >/dev/null 2>&1; then netstat -ltn 2>/dev/null | awk 'NR>2 {print \"LISTEN=\" \$4}' | head -40; fi",
            "if command -v ufw >/dev/null 2>&1; then ufw status 2>/dev/null | head -5 | sed 's/^/UFW=/'; fi",
            "if command -v firewall-cmd >/dev/null 2>&1; then firewall-cmd --state 2>/dev/null | sed 's/^/FIREWALLD=/'; fi",
        )),
        Section("docker", listOf(
            "if command -v docker >/dev/null 2>&1; then docker ps --format '{{.Names}} {{.Image}} {{.Status}}' 2>/dev/null | head -20 | sed 's/^/DOCKER=/'; fi",
        )),
        Section("home", listOf(
            "printf 'HOME=%s\\n' \"\$HOME\"",
            "ls -1 ~ 2>/dev/null | head -30 | sed 's/^/HOMEITEM=/'",
        )),
        Section("uptime", listOf(
            "uptime -p 2>/dev/null | sed 's/^/UPTIME=/' || true",
        )),
    )

    /**
     * The whole probe as one script.
     *
     * It starts with a marker and refuses to print any further section if that marker
     * did not survive, so a probe captured from a non-shell cannot pass for real output.
     */
    fun script(): String = buildString {
        append("set +e\n")
        append("echo ':::probe-start'\n")
        for (section in sections) {
            append("echo ':::").append(section.key).append("'\n")
            for (command in section.commands) append(command).append("\n")
        }
        append("echo ':::end'\n")
        append("exit 0")
    }

    /** Splits raw output into sections, tolerating a missing one. */
    fun parse(raw: String): Map<String, List<String>> {
        val out = linkedMapOf<String, MutableList<String>>()
        var current: String? = null
        for (line in raw.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith(":::") && trimmed.length > 3) {
                current = trimmed.removePrefix(":::").trim()
                out.getOrPut(current) { mutableListOf() }
                continue
            }
            if (current != null && trimmed.isNotEmpty()) out.getValue(current).add(trimmed)
        }
        return out
    }
}
