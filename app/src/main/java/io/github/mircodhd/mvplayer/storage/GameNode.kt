// SPDX-FileCopyrightText: 2026 MircoDHD
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.mircodhd.mvplayer.storage

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * A file or folder inside a game folder. On the device this is a Storage Access Framework
 * document ([DocumentNode]), so the app needs no broad storage permission; unit tests use
 * plain files ([FileNode]).
 */
interface GameNode {
    val name: String
    val isDirectory: Boolean
    /** Size in bytes; 0 for folders. */
    val length: Long

    /** Direct children; empty for files or when the folder cannot be read. */
    fun children(): List<GameNode>

    fun child(name: String): GameNode? = children().firstOrNull { it.name == name }

    /** Opens the file for reading, positioned at [offset]. */
    fun open(offset: Long = 0): InputStream

    /** Opens the file for writing; replaces its content. */
    fun openOutput(): OutputStream

    fun createDirectory(name: String): GameNode?

    /** Creates an empty file named exactly [name]; returns null if that fails. */
    fun createFile(name: String): GameNode?

    fun delete(): Boolean

    /**
     * Deletes a folder with everything in it, children first: not every documents provider
     * deletes a folder that still has content. Returns the number of deleted entries, or -1
     * if something could not be deleted (what was deleted until then stays deleted).
     */
    fun deleteRecursively(): Int {
        var count = 0
        if (isDirectory) {
            for (child in children()) {
                val deleted = child.deleteRecursively()
                if (deleted < 0) return -1
                count += deleted
            }
        }
        return if (delete()) count + 1 else -1
    }

    /** Returns the renamed node, or null if renaming failed. */
    fun renameTo(name: String): GameNode?

    fun readBytes(): ByteArray = open().use { it.readBytes() }

    fun readText(): String = readBytes().toString(Charsets.UTF_8)

    /** Reads at most [maxChars] characters from the start, e.g. to find a version banner. */
    fun readHead(maxChars: Int): String = open().bufferedReader().use { reader ->
        val buffer = CharArray(maxChars)
        String(buffer, 0, reader.read(buffer).coerceAtLeast(0))
    }
}

/** Total size of all files in and below [nodes]; folders are listed level by level, several at once. */
fun totalSize(nodes: List<GameNode>, parallelism: Int = 6): Long {
    // Some providers report a size for folders as well; only files count.
    fun filesIn(list: List<GameNode>) = list.sumOf { if (it.isDirectory) 0L else it.length }
    var total = filesIn(nodes)
    var level = nodes.filter { it.isDirectory }
    if (level.isEmpty()) return total
    val pool = java.util.concurrent.Executors.newFixedThreadPool(parallelism)
    try {
        while (level.isNotEmpty()) {
            val children = pool.invokeAll(level.map { java.util.concurrent.Callable { it.children() } }).flatMap { it.get() }
            total += filesIn(children)
            level = children.filter { it.isDirectory }
        }
    } finally {
        pool.shutdown()
    }
    return total
}

/** [GameNode] backed by java.io.File; used by unit tests. */
class FileNode(val file: File) : GameNode {
    override val name: String get() = file.name
    override val isDirectory: Boolean get() = file.isDirectory
    override val length: Long get() = if (file.isFile) file.length() else 0

    override fun children(): List<GameNode> = file.listFiles()?.map(::FileNode).orEmpty()

    override fun child(name: String): GameNode? = File(file, name).takeIf { it.exists() }?.let(::FileNode)

    override fun open(offset: Long): InputStream = FileInputStream(file).apply { if (offset > 0) channel.position(offset) }

    override fun openOutput(): OutputStream = SyncedOutputStream(java.io.FileOutputStream(file))

    override fun createDirectory(name: String): GameNode? =
        File(file, name).takeIf { it.mkdirs() || it.isDirectory }?.let(::FileNode)

    override fun createFile(name: String): GameNode? = try {
        File(file, name).takeIf { it.createNewFile() }?.let(::FileNode)
    } catch (e: IOException) {
        null
    }

    override fun delete(): Boolean = file.delete()

    override fun renameTo(name: String): GameNode? {
        val target = File(file.parentFile, name)
        return if (file.renameTo(target)) FileNode(target) else null
    }
}

/**
 * Forces the written data onto the storage when closed. Without it a crash or power loss
 * soon after saving can leave an empty file, because Android writes it out later; with
 * the temp-file-then-rename pattern that would replace a good save with an empty one.
 */
class SyncedOutputStream(private val file: java.io.FileOutputStream, private val onClose: () -> Unit = {}) :
    java.io.FilterOutputStream(file) {
    override fun write(b: ByteArray, off: Int, len: Int) = file.write(b, off, len)

    override fun close() {
        try {
            file.flush()
            runCatching { file.fd.sync() } // some providers' descriptors cannot sync
        } finally {
            file.close()
            onClose()
        }
    }
}

/** Writes [bytes] and forces them onto the storage (see [SyncedOutputStream]). */
fun java.io.File.writeSynced(bytes: ByteArray) {
    SyncedOutputStream(java.io.FileOutputStream(this)).use { it.write(bytes) }
}

/** Reads the rest of the stream, or returns null once it holds more than [limit] bytes. */
fun java.io.InputStream.readAtMost(limit: Long): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) return out.toByteArray()
        total += n
        if (total > limit) return null
        out.write(buffer, 0, n)
    }
}
