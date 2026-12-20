package com.jossephus.chuchu.service.linux

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/** [RootfsWriter] on the device's filesystem through android.system.Os (API 21+). */
class OsRootfsWriter(private val root: File) : RootfsWriter {
    override fun kind(path: String): RootfsWriter.EntryKind? = kindOf(resolve(path))

    override fun createDirectory(path: String, mode: Int) {
        Os.mkdir(resolve(path).path, mode)
        // mkdir applies the umask; the tar's mode is what the rootfs expects.
        Os.chmod(resolve(path).path, mode)
    }

    override fun openFile(path: String): OutputStream = FileOutputStream(resolve(path))

    override fun setMode(path: String, mode: Int) = Os.chmod(resolve(path).path, mode)

    override fun createSymlink(path: String, target: String) = Os.symlink(target, resolve(path).path)

    override fun copyFile(from: String, to: String) {
        val source = resolve(from)
        source.inputStream().use { input -> openFile(to).use { output -> input.copyTo(output) } }
        Os.chmod(resolve(to).path, Os.lstat(source.path).st_mode and 0xfff)
    }

    override fun removeFile(path: String) = Os.remove(resolve(path).path)

    private fun resolve(path: String): File = File(root, path)

    companion object {
        fun kindOf(file: File): RootfsWriter.EntryKind? {
            val mode =
                try {
                    Os.lstat(file.path).st_mode
                } catch (error: ErrnoException) {
                    if (error.errno == OsConstants.ENOENT) return null
                    throw IOException("lstat ${file.path}: ${error.message}", error)
                }
            return when {
                OsConstants.S_ISLNK(mode) -> RootfsWriter.EntryKind.Symlink
                OsConstants.S_ISDIR(mode) -> RootfsWriter.EntryKind.Directory
                OsConstants.S_ISREG(mode) -> RootfsWriter.EntryKind.File
                else -> RootfsWriter.EntryKind.Other
            }
        }

        /**
         * Deletes [file] and everything under it without following symlinks.
         *
         * A rootfs is full of symlinks with absolute targets (`/usr/lib/...`) that
         * would point into the device's own filesystem from here, and
         * File.deleteRecursively() descends into symlinked directories. Directory
         * modes are widened first because packages create read-only ones.
         */
        fun deleteTree(file: File) {
            when (kindOf(file)) {
                null -> return
                RootfsWriter.EntryKind.Directory -> {
                    Os.chmod(file.path, 0x1c0) // 0700, so children can be listed and removed.
                    file.list()?.forEach { name -> deleteTree(File(file, name)) }
                    Os.remove(file.path) // remove(3) rmdirs a directory.
                }
                else -> Os.remove(file.path)
            }
        }
    }
}
