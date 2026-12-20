package com.jossephus.chuchu.service.linux

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.jossephus.chuchu.service.ssh.NativeSshBridge
import com.jossephus.chuchu.service.terminal.LocalShellLaunch
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The in-app Linux environment: an Ubuntu rootfs run through PRoot, installed on
 * request into the app's files directory.
 *
 * Install downloads the pinned tarball, checks its SHA-256, unpacks it into a
 * staging directory and only then moves it into place and writes the `installed`
 * marker, so an interrupted install is never mistaken for a working one: without
 * the marker the next install starts over.
 */
class LinuxEnvironment private constructor(private val context: Context) {
    sealed interface State {
        /** No PRoot build for this device's ABI, or it is missing from the APK. */
        data object Unsupported : State

        data class NotInstalled(val image: RootfsImage) : State

        /** [fraction] is 0..1 within [phase], or null when unknown. */
        data class Installing(val image: RootfsImage, val phase: Phase, val fraction: Float?) : State

        data class Installed(val image: RootfsImage) : State

        data class Failed(val image: RootfsImage, val message: String) : State

        data object Removing : State
    }

    enum class Phase { Downloading, Extracting, Configuring }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val image: RootfsImage? = RootfsImage.forAbi(runtimeAbi())
    private val base = File(context.filesDir, "linux")
    private val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
    private val lock = Any()
    private var job: Job? = null

    private val _state = MutableStateFlow(currentState())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Starts an install unless one is already running or the rootfs is there. */
    fun install() {
        val image = image ?: return
        synchronized(lock) {
            if (job?.isActive == true || isInstalled(image)) return
            _state.value = State.Installing(image, Phase.Downloading, 0f)
            job = scope.launch { runInstall(image) }
        }
    }

    fun cancelInstall() {
        synchronized(lock) { job?.takeIf { _state.value is State.Installing }?.cancel() }
    }

    /** Deletes the rootfs and everything installed in it. */
    fun remove() {
        val image = image ?: return
        synchronized(lock) {
            if (job?.isActive == true) return
            _state.value = State.Removing
            job =
                scope.launch {
                    runCatching { OsRootfsWriter.deleteTree(base) }
                        .onFailure { Log.w(TAG, "Removing the Linux environment failed", it) }
                    _state.value = currentState()
                }
        }
    }

    /**
     * The login shell for a new tab. Refreshes what changes between starts (DNS
     * servers, /proc stand-ins) first, so call it off the main thread.
     */
    fun shellLaunch(): LocalShellLaunch {
        val image = checkNotNull(image) { "No Linux environment for this device" }
        check(isInstalled(image)) { "The Linux environment is not installed" }
        val paths = paths(image)
        val rootfs = File(paths.rootfs)
        LinuxRootfsSetup.writeResolvConf(rootfs, androidDnsServers())
        val fakeProc =
            LinuxRootfsSetup.writeFakeProc(
                directory = File(paths.fakeProc),
                canRead = ::canReadProc,
                cpuCount = Runtime.getRuntime().availableProcessors(),
                uptimeSeconds = SystemClock.elapsedRealtime() / 1000.0,
                kernelRelease = System.getProperty("os.version").orEmpty(),
            )
        val term = if (File(rootfs, GHOSTTY_TERMINFO).isFile) "xterm-ghostty" else "xterm-256color"
        val zone = TimeZone.getDefault().id.takeIf { File(rootfs, "usr/share/zoneinfo/$it").isFile }
        return ProotCommand.shell(paths, term, fakeProc, zone)
    }

    private suspend fun runInstall(image: RootfsImage) {
        val download = File(base, "download/${image.distro}-${image.release}.tar.gz")
        val staging = File(distroDir(image), "rootfs.part")
        try {
            downloadVerified(image, download)
            setPhase(image, Phase.Extracting, 0f)
            extract(image, download, staging)
            setPhase(image, Phase.Configuring, null)
            configure(image, staging)
            download.delete()
            _state.value = State.Installed(image)
        } catch (error: CancellationException) {
            withContext(NonCancellable) { cleanUpAfterFailure(download, staging) }
            _state.value = State.NotInstalled(image)
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Linux install failed", error)
            cleanUpAfterFailure(download, staging)
            _state.value = State.Failed(image, error.message ?: error::class.java.simpleName)
        }
    }

    private suspend fun downloadVerified(image: RootfsImage, target: File) {
        target.parentFile?.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        val connection = URL(image.url).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("Download failed: HTTP $code")
            connection.inputStream.use { input ->
                target.outputStream().use { output -> copyWithDigest(image, input, output, digest) }
            }
        } finally {
            connection.disconnect()
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != image.sha256) {
            target.delete()
            throw IOException("Download checksum mismatch (got $actual)")
        }
    }

    private suspend fun copyWithDigest(
        image: RootfsImage,
        input: InputStream,
        output: java.io.OutputStream,
        digest: MessageDigest,
    ) {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            coroutineContext.ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            // The pinned size is exact; anything longer is not the reviewed file.
            if (total > image.sizeBytes) throw IOException("Download is larger than expected")
            digest.update(buffer, 0, read)
            output.write(buffer, 0, read)
            setPhase(image, Phase.Downloading, total.toFloat() / image.sizeBytes)
        }
    }

    private suspend fun extract(image: RootfsImage, archive: File, staging: File) {
        OsRootfsWriter.deleteTree(staging)
        staging.mkdirs()
        val context = coroutineContext
        val total = archive.length().coerceAtLeast(1)
        CountingInputStream(archive.inputStream().buffered()).use { counted ->
            GZIPInputStream(counted, 64 * 1024).use { tar ->
                TarExtractor(OsRootfsWriter(staging)) {
                    context.ensureActive()
                    setPhase(image, Phase.Extracting, counted.count.toFloat() / total)
                }.extract(tar)
            }
        }
    }

    /** Moves the staged rootfs into place, then the edits a stock rootfs needs here. */
    private fun configure(image: RootfsImage, staging: File) {
        val rootfs = rootfsDir(image)
        OsRootfsWriter.deleteTree(rootfs)
        if (!staging.renameTo(rootfs)) throw IOException("Could not move the rootfs into place")
        LinuxRootfsSetup.ensureHosts(rootfs)
        LinuxRootfsSetup.addAndroidGroups(rootfs, ownGroups())
        LinuxRootfsSetup.writeResolvConf(rootfs, androidDnsServers())
        val paths = paths(image)
        File(paths.prootTmp).mkdirs()
        // Proves PRoot can run the guest on this device before calling it installed.
        val check = runInGuest(paths, "test -x /bin/bash && echo ok", stdin = null)
        if (check.exitCode != 0 || "ok" !in check.output) {
            throw IOException("PRoot could not start Linux: ${check.output.trim().take(300)}")
        }
        installGhosttyTerminfo(paths)
        File(distroDir(image), MARKER).writeText(image.release + "\n")
    }

    /**
     * Compiles Ghostty's terminfo into the guest so TERM=xterm-ghostty works; on
     * failure the shell falls back to xterm-256color, so it is not an install error.
     */
    private fun installGhosttyTerminfo(paths: LinuxPaths) {
        val source =
            runCatching { NativeSshBridge().nativeGhosttyTerminfo() }
                .onFailure { Log.w(TAG, "No Ghostty terminfo source", it) }
                .getOrNull() ?: return
        val result = runInGuest(paths, "tic -x -o /usr/share/terminfo -", stdin = source.toByteArray())
        if (result.exitCode != 0) Log.w(TAG, "tic failed (${result.exitCode}): ${result.output.take(300)}")
    }

    private data class GuestResult(val exitCode: Int, val output: String)

    private fun runInGuest(paths: LinuxPaths, script: String, stdin: ByteArray?): GuestResult {
        val builder = ProcessBuilder(ProotCommand.script(paths, script)).redirectErrorStream(true)
        builder.directory(File(paths.rootfs))
        builder.environment().apply {
            clear()
            ProotCommand.hostEnv(paths).forEach { entry ->
                put(entry.substringBefore('='), entry.substringAfter('='))
            }
        }
        val process = builder.start()
        // Process.waitFor(timeout) is API 26, and reading the output blocks until the
        // guest exits anyway, so a watchdog kills a hung guest to end the read.
        val timedOut = AtomicBoolean(false)
        val watchdog =
            Thread {
                try {
                    Thread.sleep(TimeUnit.SECONDS.toMillis(GUEST_TIMEOUT_S))
                    timedOut.set(true)
                    process.destroy()
                } catch (_: InterruptedException) {
                }
            }.apply {
                isDaemon = true
                start()
            }
        try {
            process.outputStream.use { output -> stdin?.let(output::write) }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            return if (timedOut.get()) GuestResult(-1, "timed out: $output") else GuestResult(exitCode, output)
        } finally {
            watchdog.interrupt()
            process.destroy()
        }
    }

    private fun cleanUpAfterFailure(download: File, staging: File) {
        download.delete()
        // A rootfs moved into place but never marked installed is unusable too.
        val distroDir = staging.parentFile
        val markedInstalled = File(distroDir, MARKER).isFile
        val leftovers = if (markedInstalled) listOf(staging) else listOf(staging, File(distroDir, "rootfs"))
        for (directory in leftovers) {
            runCatching { OsRootfsWriter.deleteTree(directory) }
                .onFailure { Log.w(TAG, "Could not remove the partial rootfs", it) }
        }
    }

    private fun setPhase(image: RootfsImage, phase: Phase, fraction: Float?) {
        val current = _state.value as? State.Installing
        val rounded = fraction?.coerceIn(0f, 1f)?.let { (it * 100).toInt() / 100f }
        if (current?.phase == phase && current.fraction == rounded) return
        _state.value = State.Installing(image, phase, rounded)
    }

    private fun currentState(): State {
        val image = image ?: return State.Unsupported
        if (!File(nativeLibDir, PROOT_LIB).isFile) return State.Unsupported
        return if (isInstalled(image)) State.Installed(image) else State.NotInstalled(image)
    }

    private fun isInstalled(image: RootfsImage): Boolean =
        File(distroDir(image), MARKER).isFile && rootfsDir(image).isDirectory

    private fun distroDir(image: RootfsImage) = File(base, image.distro)

    private fun rootfsDir(image: RootfsImage) = File(distroDir(image), "rootfs")

    private fun paths(image: RootfsImage) =
        LinuxPaths(
            proot = File(nativeLibDir, PROOT_LIB).path,
            loader = File(nativeLibDir, LOADER_LIB).path,
            rootfs = rootfsDir(image).path,
            prootTmp = File(base, "tmp").path,
            fakeProc = File(base, "proc").path,
        )

    /** Empty when Android will not say; resolv.conf then uses public resolvers. */
    private fun androidDnsServers(): List<String> =
        runCatching {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val properties = connectivity?.getLinkProperties(connectivity.activeNetwork)
            properties?.dnsServers.orEmpty()
                .filterNot { it.isLinkLocalAddress }
                .mapNotNull { it.hostAddress?.substringBefore('%') }
        }.getOrDefault(emptyList())

    private fun ownGroups(): List<Int> =
        runCatching { LinuxRootfsSetup.parseStatusGroups(File("/proc/self/status").readText()) }
            .getOrDefault(emptyList())

    private fun canReadProc(name: String): Boolean =
        runCatching { File("/proc/$name").inputStream().use { it.read() >= 0 } }.getOrDefault(false)

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var count = 0L
            private set

        override fun read(): Int = super.read().also { if (it >= 0) count++ }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            super.read(buffer, offset, length).also { if (it > 0) count += it }
    }

    companion object {
        private const val TAG = "LinuxEnvironment"
        private const val PROOT_LIB = "libproot.so"
        private const val LOADER_LIB = "libproot-loader.so"
        private const val MARKER = "installed"
        private const val GHOSTTY_TERMINFO = "usr/share/terminfo/x/xterm-ghostty"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val GUEST_TIMEOUT_S = 60L

        // Holds only the application context, which lives as long as the process.
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: LinuxEnvironment? = null

        fun getInstance(context: Context): LinuxEnvironment =
            instance ?: synchronized(this) {
                instance ?: LinuxEnvironment(context.applicationContext).also { instance = it }
            }

        /** The ABI the app's native code (and so PRoot) runs as. */
        private fun runtimeAbi(): String {
            val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
            return abis.firstOrNull().orEmpty()
        }
    }
}
