// SPDX-FileCopyrightText: 2026 MircoDHD
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.mircodhd.mvplayer.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamsTest {
    @Test
    fun readAtMostStopsAtTheLimit() {
        val data = ByteArray(200_000) { it.toByte() }
        assertArrayEquals(data, data.inputStream().readAtMost(200_000))
        assertNull(data.inputStream().readAtMost(199_999))
    }

    @Test
    fun totalSizeCountsFilesInAllFolders() {
        val root = java.nio.file.Files.createTempDirectory("size").toFile()
        try {
            java.io.File(root, "a/b/c").mkdirs()
            java.io.File(root, "one").writeText("1")
            java.io.File(root, "a/two").writeText("22")
            java.io.File(root, "a/b/c/three").writeText("333")
            assertEquals(6L, totalSize(FileNode(root).children()))
            assertEquals(0L, totalSize(emptyList()))
        } finally {
            root.deleteRecursively()
        }
    }
}
