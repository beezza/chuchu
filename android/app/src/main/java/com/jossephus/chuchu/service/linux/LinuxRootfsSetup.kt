package com.jossephus.chuchu.service.linux

import java.io.File
import java.util.Locale

/**
 * Host-side edits that make a stock rootfs usable on Android. They are plain file
 * writes, done from the app rather than inside PRoot, so they can run before the
 * guest's own tools are known to work.
 */
object LinuxRootfsSetup {
    /** Public resolvers for when Android reports none (or none the guest can use). */
    private val FALLBACK_DNS = listOf("8.8.8.8", "1.1.1.1")

    /** /proc entries Android's SELinux policy hides from apps that tools still read. */
    val FAKEABLE_PROC_ENTRIES = listOf("loadavg", "stat", "uptime", "version", "vmstat")

    /**
     * Android keeps DNS servers in its own resolver, not /etc/resolv.conf, so the
     * guest (glibc) needs them written out. Rewritten on every shell start because
     * the active network changes.
     *
     * glibc asks the servers in order and waits 5 s on one that does not answer,
     * so IPv4 servers go first: an IPv6 server is useless on the many networks
     * without IPv6 routing. Link-local (fe80::/10) and deprecated site-local
     * (fec0::/10, what the emulator reports) IPv6 servers are dropped outright.
     */
    fun writeResolvConf(rootfs: File, androidServers: List<String>) {
        replaceWithFile(File(rootfs, "etc/resolv.conf"), resolvConfText(androidServers))
    }

    fun resolvConfText(androidServers: List<String>): String {
        val usable = androidServers.filterNot(::isUnroutableIpv6)
        val (ipv4, ipv6) = usable.partition { ':' !in it }
        val servers = (ipv4 + FALLBACK_DNS + ipv6).distinct().take(MAX_NAMESERVERS)
        return buildString {
            append("# Written by Chuchu from Android's DNS settings on every shell start.\n")
            servers.forEach { append("nameserver ").append(it).append('\n') }
        }
    }

    private fun isUnroutableIpv6(server: String): Boolean {
        if (':' !in server) return false
        val firstGroup = server.substringBefore(':').lowercase(Locale.ROOT).toIntOrNull(16) ?: return false
        return firstGroup and 0xffc0 == 0xfe80 || firstGroup and 0xffc0 == 0xfec0
    }

    /** Ubuntu Base ships an empty /etc/hosts; `localhost` must resolve for most servers. */
    fun ensureHosts(rootfs: File) {
        val hosts = File(rootfs, "etc/hosts")
        if (hosts.isFile && hosts.length() > 0) return
        replaceWithFile(
            hosts,
            "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n",
        )
    }

    /**
     * Names the app's Android supplementary groups (inet, everybody, ...) in
     * /etc/group. They show up in `id` inside the guest, and without names tools
     * print "cannot find name for group ID 3003" on every login.
     */
    fun addAndroidGroups(rootfs: File, gids: List<Int>) {
        val groupFile = File(rootfs, "etc/group")
        val existing = if (groupFile.isFile) groupFile.readText() else ""
        groupsWithAndroidGroups(existing, gids)?.let(groupFile::writeText)
    }

    /** [existing] /etc/group plus `aid_<gid>` entries for unnamed [gids], or null if none are missing. */
    fun groupsWithAndroidGroups(existing: String, gids: List<Int>): String? {
        val known = existing.lineSequence().mapNotNull { it.split(':').getOrNull(2)?.toIntOrNull() }.toSet()
        val missing = gids.filter { it !in known }.distinct()
        if (missing.isEmpty()) return null
        val additions = missing.joinToString("") { gid -> "aid_$gid:x:$gid:\n" }
        val separator = if (existing.isEmpty() || existing.endsWith('\n')) "" else "\n"
        return existing + separator + additions
    }

    /** Supplementary group IDs from a /proc/<pid>/status text. */
    fun parseStatusGroups(status: String): List<Int> =
        status.lineSequence()
            .firstOrNull { it.startsWith("Groups:") }
            ?.removePrefix("Groups:")
            ?.trim()
            ?.split(Regex("\\s+"))
            ?.mapNotNull { it.toIntOrNull() }
            .orEmpty()

    /**
     * Writes stand-ins for the [FAKEABLE_PROC_ENTRIES] the app cannot read, and
     * returns the names written so the launch can bind them over /proc. Readable
     * entries are left alone: the real values are better than made-up ones.
     */
    fun writeFakeProc(
        directory: File,
        canRead: (String) -> Boolean,
        cpuCount: Int,
        uptimeSeconds: Double,
        kernelRelease: String,
    ): List<String> {
        val hidden = FAKEABLE_PROC_ENTRIES.filterNot(canRead)
        if (hidden.isEmpty()) return emptyList()
        directory.mkdirs()
        for (name in hidden) {
            val text =
                when (name) {
                    "loadavg" -> "0.00 0.00 0.00 1/1 1\n"
                    "stat" -> fakeStat(cpuCount)
                    "uptime" -> String.format(Locale.ROOT, "%.2f %.2f\n", uptimeSeconds, uptimeSeconds)
                    "version" -> "Linux version $kernelRelease (android) #1 SMP PREEMPT\n"
                    "vmstat" -> "nr_free_pages 0\nnr_inactive_anon 0\nnr_active_anon 0\npgpgin 0\npgpgout 0\n"
                    else -> error("no stand-in for /proc/$name")
                }
            File(directory, name).writeText(text)
        }
        return hidden
    }

    private fun fakeStat(cpuCount: Int): String = buildString {
        append("cpu  0 0 0 0 0 0 0 0 0 0\n")
        repeat(cpuCount.coerceAtLeast(1)) { cpu -> append("cpu$cpu 0 0 0 0 0 0 0 0 0 0\n") }
        append("intr 0\nctxt 0\nbtime 0\nprocesses 1\nprocs_running 1\nprocs_blocked 0\nsoftirq 0\n")
    }

    /** Writes [text] at [file], replacing a symlink there instead of writing through it. */
    private fun replaceWithFile(file: File, text: String) {
        if (OsRootfsWriter.kindOf(file) == RootfsWriter.EntryKind.Symlink) file.delete()
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    /** glibc reads at most three nameserver lines. */
    private const val MAX_NAMESERVERS = 3
}
