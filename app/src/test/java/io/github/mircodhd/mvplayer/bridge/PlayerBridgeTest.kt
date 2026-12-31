// SPDX-FileCopyrightText: 2026 MircoDHD
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.mircodhd.mvplayer.bridge

import io.github.mircodhd.mvplayer.saves.LzString
import io.github.mircodhd.mvplayer.storage.FileNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PlayerBridgeTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val host = object : PlayerBridge.Host {
        override fun exitGame() = Unit
        override fun requestTextInput(current: String, maxLength: Int) = Unit
        override fun onStats(json: String) = Unit
        override fun onGameError(json: String) = Unit
        override fun onAppSaveCreated() = Unit
    }

    @Test
    fun saveWriteReadAndRemove() {
        val bridge = PlayerBridge(FileNode(temp.root), host, null)
        assertTrue(bridge.saveWrite("file1.rpgsave", "one"))
        assertTrue(bridge.saveExists("FILE1.rpgsave"))
        assertEquals("one", bridge.saveRead("file1.rpgsave"))
        assertTrue(bridge.saveWrite("file1.rpgsave", "two"))
        assertEquals("two", File(temp.root, "save/file1.rpgsave").readText())
        assertTrue(bridge.saveRemove("file1.rpgsave"))
        assertFalse(bridge.saveExists("file1.rpgsave"))
        assertFalse(bridge.saveWrite("../outside.rpgsave", "x"))
    }

    @Test
    fun aFailedWriteDoesNotBlockTheSlot() {
        // A folder with the save's name makes the final rename fail and leaves the temp file behind.
        val blocker = File(temp.root, "save/file2.rpgsave").apply { mkdirs() }
        File(blocker, "x").writeText("x")
        val bridge = PlayerBridge(FileNode(temp.root), host, null)
        assertFalse(bridge.saveWrite("file2.rpgsave", "lost"))
        assertTrue(File(temp.root, "save/file2.rpgsave.tmp").exists())

        blocker.deleteRecursively()
        assertTrue(bridge.saveWrite("file2.rpgsave", "saved"))
        assertEquals("saved", File(temp.root, "save/file2.rpgsave").readText())
        assertFalse(File(temp.root, "save/file2.rpgsave.tmp").exists())
    }

    private fun saveFile(name: String) = File(temp.root, "save/$name")

    /** The app ended after the old file was deleted and before the new one got its name. */
    @Test
    fun anInterruptedSaveIsRecovered() {
        val content = LzString.compressToBase64("{\"gold\":100}".repeat(50))
        saveFile("x").apply { parentFile?.mkdirs() }
        saveFile("global.rpgsave.tmp").writeText(content)
        saveFile("file1.rpgsave").writeText("old")
        saveFile("file1.rpgsave.tmp").writeText(content)
        saveFile("file2.rpgsave.tmp").writeText(content.take(content.length / 2))
        val bridge = PlayerBridge(FileNode(temp.root), host, null)
        assertEquals(content, bridge.saveRead("global.rpgsave"))
        assertFalse(saveFile("global.rpgsave.tmp").exists())
        // The old file is still there: the new one was perhaps not finished, so nothing is replaced.
        assertEquals("old", bridge.saveRead("file1.rpgsave"))
        // Cut off while writing: not a save.
        assertFalse(bridge.saveExists("file2.rpgsave"))
    }

    @Test
    fun aRemovedSaveDoesNotComeBackFromItsTempFile() {
        saveFile("x").apply { parentFile?.mkdirs() }
        saveFile("file1.rpgsave").writeText("old")
        saveFile("file1.rpgsave.tmp").writeText(LzString.compressToBase64("new"))
        assertTrue(PlayerBridge(FileNode(temp.root), host, null).saveRemove("file1.rpgsave"))
        assertFalse(PlayerBridge(FileNode(temp.root), host, null).saveExists("file1.rpgsave"))
    }

    @Test
    fun namesOfPluginsWorkAndPathsDoNot() {
        val bridge = PlayerBridge(FileNode(temp.root), host, null)
        for (name in listOf("Save 1.rpgsave", "Spielstand (ä).rpgsave", "セーブ.rpgsave", "_a-b.rpgsave")) {
            assertTrue(name, bridge.saveWrite(name, "x"))
            assertEquals("x", bridge.saveRead(name))
        }
        for (name in listOf("", ".hidden", "..", "a/b", "a\\b", "C:x", "a\u0000b", "x".repeat(129))) {
            assertFalse(name, bridge.saveWrite(name, "x"))
        }
    }
}
