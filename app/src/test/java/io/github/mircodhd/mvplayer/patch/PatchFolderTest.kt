// SPDX-FileCopyrightText: 2026 MircoDHD
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.mircodhd.mvplayer.patch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PatchFolderTest {
    @Test
    fun storedNamesStayRunnable() {
        assertEquals("Übersetzung.js", PatchFolder.storedName("Übersetzung.js"))
        assertEquals("a_b.js", PatchFolder.storedName("a/b.js"))
        assertEquals("patch.js", PatchFolder.storedName(null))
        assertEquals("patch.js", PatchFolder.storedName(".."))
        val long = PatchFolder.storedName("x".repeat(200) + ".js")
        assertEquals(80, long.length)
        assertTrue(long.endsWith(".js"))
    }
}
