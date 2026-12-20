package com.jossephus.chuchu.service.linux

/**
 * One downloadable root filesystem: an official Ubuntu Base tarball.
 *
 * Ubuntu Base is Canonical's minimal rootfs (apt, bash, coreutils; ~100 MB
 * unpacked). 24.04 LTS rather than 26.04: 26.04 replaces coreutils and sudo with
 * Rust rewrites that have not been tried under PRoot. The SHA-256 values come from
 * the release's SHA256SUMS; pinning them here means a download is only used if it
 * is exactly the file that was reviewed.
 */
data class RootfsImage(
    /** Directory name under the Linux root; also what the UI shows. */
    val distro: String,
    val label: String,
    val release: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
) {
    companion object {
        private const val UBUNTU_RELEASE = "24.04.5"
        private const val UBUNTU_BASE =
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-$UBUNTU_RELEASE-base"

        private fun ubuntu(arch: String, sha256: String, sizeBytes: Long) =
            RootfsImage(
                distro = "ubuntu",
                label = "Ubuntu 24.04 LTS",
                release = UBUNTU_RELEASE,
                url = "$UBUNTU_BASE-$arch.tar.gz",
                sha256 = sha256,
                sizeBytes = sizeBytes,
            )

        private val byAbi: Map<String, RootfsImage> =
            mapOf(
                "arm64-v8a" to
                    ubuntu("arm64", "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2", 29_936_675),
                "armeabi-v7a" to
                    ubuntu("armhf", "4fcee4d278f1c5232e085a021a85e4c6cef3853557a88d98ff380b5e5d5841bb", 27_120_839),
                "x86_64" to
                    ubuntu("amd64", "e77b6f10c2590cef872b33ee9f635a0e3fd1f57fb074c0e52b5c7f56147a0c86", 30_028_293),
            )

        /**
         * The image matching the ABI the app's native code runs as, which is the
         * ABI PRoot was built for. Null on ABIs with no PRoot build (x86).
         */
        fun forAbi(abi: String): RootfsImage? = byAbi[abi]
    }
}
