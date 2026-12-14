package com.mikeyphw.bkx.android.core.files

import java.io.File
import java.nio.file.Files

object RecoveryDirectorySyncBehaviorCases {
    private val original = RecoveryDirectoryIdentity(1, 2, true)
    private class Io : RecoveryDirectoryIo<Int> {
        var entry = original
        var opened = original
        var openFailure = false
        var syncFailure = false
        var closeFailure = false
        var replaceOnSync = false
        var replaceOnOpen = false
        var opens = 0
        var syncs = 0
        var closes = 0
        override fun entry(path: String) = entry
        override fun open(path: String): Int {
            opens++
            check(!openFailure) { "open refused" }
            if (replaceOnOpen) entry = original.copy(inode = 9)
            return 1
        }
        override fun descriptor(handle: Int) = opened
        override fun sync(handle: Int) {
            syncs++
            check(!syncFailure) { "sync refused" }
            if (replaceOnSync) entry = original.copy(device = 7)
        }
        override fun close(handle: Int) { closes++; check(!closeFailure) { "close refused" } }
    }
    @JvmStatic fun main(args: Array<String>) {
        val parent = Files.createTempDirectory("bkx-dir-sync").toFile().canonicalFile
        try {
            val dir = File(parent, "recovery").apply { check(mkdir()) }
            fun pass(io: Io) = syncRecoveryDirectory(dir, io)
            fun refuse(io: Io, sync: Int, close: Int): Throwable {
                val error = checkNotNull(runCatching { pass(io) }.exceptionOrNull())
                check(io.syncs == sync && io.closes == close)
                return error
            }
            Io().also { pass(it); check(it.opens == 1 && it.syncs == 1 && it.closes == 1) }
            refuse(Io().apply { entry = original.copy(directory = false) }, 0, 0)
            refuse(Io().apply { opened = original.copy(directory = false) }, 0, 1)
            refuse(Io().apply { opened = original.copy(inode = 3) }, 0, 1)
            refuse(Io().apply { replaceOnOpen = true }, 0, 1)
            refuse(Io().apply { replaceOnSync = true }, 1, 1)
            refuse(Io().apply { openFailure = true }, 0, 0)
            refuse(Io().apply { syncFailure = true }, 1, 1)
            refuse(Io().apply { closeFailure = true }, 1, 1)
            val primary = refuse(Io().apply { syncFailure = true; closeFailure = true }, 1, 1)
            check(primary.message == "sync refused" && primary.suppressed.single().message == "close refused")
            val link = File(parent, "alias")
            Files.createSymbolicLink(link.toPath(), dir.toPath())
            Io().also { check(runCatching { syncRecoveryDirectory(link, it) }.isFailure && it.opens == 0) }
            println("HF01 recovery directory behavior: 11 cases PASS")
        } finally { parent.deleteRecursively() }
    }
}
