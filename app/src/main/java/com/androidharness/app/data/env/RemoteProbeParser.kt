package com.androidharness.app.data.env

/**
 * Turns the probe's raw output into a [RemoteEnvironment] and a human report.
 *
 * Every field is optional on purpose. A server that answers none of the probe is
 * reported as "the probe did not return machine output", never as "absent", so a
 * missing answer is never mistaken for a missing tool. Parsing is pure: same text
 * in, same verdict out.
 */
object RemoteProbeParser {

    /** One parsed answer, plus whether the probe actually produced machine output. */
    data class Result(val environment: RemoteEnvironment, val trustworthy: Boolean)

    fun parse(raw: String): RemoteEnvironment = parseResult(raw).environment

    fun parseResult(raw: String): Result {
        val sections = RemoteProbe.parse(raw)
        if (!RemoteProbe.looksLikeMachineOutput(sections)) {
            // Nothing was learned, and saying so beats inventing a server profile.
            return Result(RemoteEnvironment(), false)
        }
        return Result(readEnvironment(sections), true)
    }

    private fun readEnvironment(sections: Map<String, List<String>>): RemoteEnvironment {
        val system = sections["system"].orEmpty()
        val kernel = system.firstOrNull { Regex("""^Linux \S+ \S+""").containsMatchIn(it) }?.trim()
        val arch = kernel?.split(' ')?.getOrNull(2)
        val os = system.firstOrNull { it.startsWith("OS=") }?.removePrefix("OS=")?.trim()?.takeIf { it.isNotBlank() }
        val uid = system.firstOrNull { it.matches(Regex("""^\d+$""")) }?.toIntOrNull()
        val systemd = system.any { it == "SYSTEMD=1" } && system.any { it == "INIT=systemd" }
        val android = system.any { it == "ANDROID=1" }
        val androidVersion = system.firstOrNull { it.startsWith("ANDROID_VERSION=") }?.removePrefix("ANDROID_VERSION=")?.trim()
        val termux = system.any { it.startsWith("TERMUX_LIKE=") }
        val sudo = system.any { it == "SUDO_NOPASS" }

        val packageManagers = sections["packageManagers"].orEmpty()
            .mapNotNull { it.removePrefix("PKG=").takeIf { v -> v.length in 2..12 && v.all { c -> c.isLetterOrDigit() || c == '-' } } }
            .distinct()

        val toolVersions = linkedMapOf<String, String>()
        for (line in sections["tools"].orEmpty()) {
            if (!line.startsWith("TOOL=")) continue
            val rest = line.removePrefix("TOOL=")
            val name = rest.takeWhile { !it.isWhitespace() }
            if (name.isNotEmpty()) toolVersions[name] = rest.removePrefix(name).trim()
        }
        val docker = toolVersions["docker"]
        val compose = sections["compose"].orEmpty().firstOrNull { it.startsWith("COMPOSE=") }
            ?.removePrefix("COMPOSE=")?.trim()?.takeIf { it.isNotBlank() }
        val webServers = listOf("nginx", "httpd", "apache2", "caddy", "traefik").filter { toolVersions.containsKey(it) }
        val runtimes = toolVersions.filterKeys {
            it in setOf(
                "git", "node", "npm", "bun", "deno", "python3", "python", "java", "php", "go",
                "rustc", "cargo", "sqlite3", "psql", "mysql", "redis-server", "make", "gcc", "zig", "tmux", "screen",
            )
        }

        return RemoteEnvironment(
            disks = readDisks(sections["resources"].orEmpty()),
            memory = readMemory(sections["resources"].orEmpty()),
            osName = os ?: if (android) "Android" + (androidVersion?.let { " $it" } ?: "") else null,
            kernel = kernel,
            arch = arch,
            systemd = systemd,
            android = android,
            termux = termux,
            packageManagers = packageManagers,
            docker = docker,
            dockerCompose = compose,
            runtimes = runtimes,
            webServers = webServers,
            sudo = sudo,
            root = uid == 0,
        )
    }

    /**
     * `DISK <mount> <totalKiB> <availKiB>` lines, in the order the probe asked.
     *
     * A line without two plain numbers is dropped: a partial answer must not become a
     * number on screen, and an empty result is what the card renders as "unknown".
     */
    internal fun readDisks(lines: List<String>): List<RemoteDiskUsage> = lines
        .filter { it.startsWith("DISK ") }
        .mapNotNull { line ->
            val parts = line.removePrefix("DISK ").trim().split(' ').filter { it.isNotEmpty() }
            if (parts.size < 3) return@mapNotNull null
            val total = parts[1].toLongOrNull() ?: return@mapNotNull null
            val available = parts[2].toLongOrNull() ?: return@mapNotNull null
            if (total < 0 || available < 0) return@mapNotNull null
            RemoteDiskUsage(mountPoint = parts[0], totalBytes = total * 1024, availableBytes = available * 1024)
        }
        .distinctBy { it.mountPoint }

    /**
     * `MEM <totalKiB> <usedKiB> <availKiB>` from `free -k`.
     *
     * The total and the available number must be present; a partial line is treated as
     * missing rather than reported as zero used memory.
     */
    internal fun readMemory(lines: List<String>): RemoteMemoryReading? {
        val line = lines.firstOrNull { it.startsWith("MEM ") } ?: return null
        val parts = line.removePrefix("MEM ").trim().split(' ').filter { it.isNotEmpty() }
        if (parts.size < 3) return null
        val total = parts[0].toLongOrNull() ?: return null
        val available = parts[2].toLongOrNull() ?: return null
        if (total <= 0 || available < 0) return null
        return RemoteMemoryReading(totalBytes = total * 1024, availableBytes = available * 1024)
    }

    /**
     * A report a person reads, in the five buckets the task asks for: installed, active,
     * not installed, cannot check, not supported. Every section says what it knows and
     * never turns a missing answer into "absent".
     */
    fun report(raw: String, result: Result = parseResult(raw)): String {
        val out = StringBuilder()
        val sections = RemoteProbe.parse(raw)

        if (!result.trustworthy) {
            out.append("### Server\n")
            out.append("- The probe did not return machine output, so nothing here is a fact about the server.\n")
            out.append("- Next step: check that the SSH account can start a login shell, then run the probe again.\n")
            out.append("\nRaw output: ").append(raw.take(600).ifBlank { "(empty)" })
            return out.toString().trimEnd()
        }

        val env = result.environment
        fun line(label: String, value: String?) {
            if (!value.isNullOrBlank()) out.append("- ").append(label).append(": ").append(value).append('\n')
        }

        out.append("### Server\n")
        line("OS", env.osName)
        line("Kernel", env.kernel)
        line("Architecture", env.arch)
        line("User", if (env.root) "root" else "not root")
        line("sudo", if (env.sudo) "available without a password" else "needs a password or is unavailable")
        line("Service manager", if (env.systemd) "systemd" else "no systemd")
        if (env.android) out.append("- Android device: systemd and Docker are normally absent; Termux provides the userland.\n")
        line("Package managers", env.packageManagers.joinToString(", ").ifBlank { null })

        val resources = sections["resources"].orEmpty()
        line("CPU cores", resources.firstOrNull { it.matches(Regex("""^\d+$""")) })
        resources.firstOrNull { it.startsWith("Mem:") }?.let { out.append("- Memory: ").append(it.removePrefix("Mem:").trim()).append('\n') }
        resources.filter { it.startsWith("DISK ") }.forEach {
            out.append("- Disk: ").append(it.removePrefix("DISK ")).append('\n')
        }
        sections["uptime"].orEmpty().firstOrNull()?.let { line("Uptime", it.removePrefix("UPTIME=")) }

        out.append("\n### Installed\n")
        if (env.runtimes.isEmpty() && env.docker == null) {
            out.append("- None of git, node, python, java, php, go, rust, docker was found on PATH.\n")
        } else {
            env.runtimes.forEach { (name, version) ->
                out.append("- ").append(name).append(": ").append(version.ifBlank { "installed" }).append('\n')
            }
            env.docker?.let { out.append("- docker: ").append(it).append('\n') }
            env.dockerCompose?.let { out.append("- docker compose: ").append(it).append('\n') }
        }
        if (env.webServers.isNotEmpty()) {
            out.append("- web servers: ").append(env.webServers.joinToString(", ")).append('\n')
        }

        out.append("\n### Active\n")
        val services = sections["services"].orEmpty().filter { it.startsWith("SVC=") }
        if (services.isEmpty()) {
            out.append("- No systemd services running (or no systemd).\n")
        } else {
            out.append("- services: ").append(services.joinToString(", ") { it.removePrefix("SVC=") }).append('\n')
        }
        val interesting = setOf("node", "python3", "java", "nginx", "httpd", "caddy", "dockerd", "postgres", "mysqld", "redis-server")
        val processes = sections["services"].orEmpty().filter { it.startsWith("PROC=") }
            .filter { it.removePrefix("PROC=") in interesting }
        if (processes.isNotEmpty()) {
            out.append("- processes: ").append(processes.joinToString(", ") { it.removePrefix("PROC=") }).append('\n')
        }
        val containers = sections["docker"].orEmpty().filter { it.startsWith("DOCKER=") }
        if (containers.isNotEmpty()) {
            out.append("- containers:\n")
            containers.forEach { out.append("  - ").append(it.removePrefix("DOCKER=")).append('\n') }
        }
        val ports = sections["network"].orEmpty().filter { it.startsWith("LISTEN=") }
        if (ports.isNotEmpty()) {
            out.append("- listening: ").append(ports.joinToString(", ") { it.removePrefix("LISTEN=") }).append('\n')
        }
        val firewall = sections["network"].orEmpty().firstOrNull { it.startsWith("UFW=") || it.startsWith("FIREWALLD=") }
        line("firewall", firewall?.substringAfter('=')?.take(120))

        out.append("\n### Not installed\n")
        val missing = listOf("git", "node", "python3", "docker", "nginx").filter {
            if (it == "docker") env.docker == null else env.runtimes[it] == null
        }
        if (missing.isEmpty()) {
            out.append("- The common tools checked are present.\n")
        } else {
            out.append("- not found: ").append(missing.joinToString(", ")).append('\n')
            env.packageManager()?.let { pm ->
                out.append("- this server installs with ").append(pm)
                    .append("; every install is a change and waits for your approval.\n")
            } ?: out.append("- no known package manager; installs need a manual step.\n")
        }

        out.append("\n### Not supported here\n")
        if (!env.systemd) {
            out.append("- systemd units: ").append(if (env.android) "Android has no systemd" else "this system runs no systemd").append('\n')
        }
        if (env.android) {
            out.append("- Docker: not assumed on Android; a Termux userland or a background process is used instead.\n")
        }
        if (env.arch?.contains("aarch64") == true || env.arch?.contains("arm") == true) {
            out.append("- x86_64 binaries: this is an ARM machine.\n")
        }

        out.append("\n### Cannot check without more privileges\n")
        if (!env.root && !env.sudo) {
            out.append("- Package installs, service management and firewall changes need sudo with a password.\n")
        }
        if (sections["network"].orEmpty().isEmpty()) {
            out.append("- Ports and firewall returned nothing; the read may be blocked.\n")
        }
        if (sections["docker"].orEmpty().isEmpty() && env.docker != null) {
            out.append("- Containers: docker is installed but the daemon may need privileges.\n")
        }

        return out.toString().trimEnd()
    }
}
