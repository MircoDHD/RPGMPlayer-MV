// SPDX-FileCopyrightText: 2026 MircoDHD
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.mircodhd.mvplayer.overlay

import io.github.mircodhd.mvplayer.input.InputAction
import io.github.mircodhd.mvplayer.settings.GameSettings
import io.github.mircodhd.mvplayer.settings.GlobalSettings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LayoutJsonTest {
    private val presetDir = File("src/main/assets/gamepad/presets")

    private fun preset(name: String) = LayoutJson.parse(JSONObject(File(presetDir, "$name.json").readText()), builtIn = true)

    @Test
    fun allPresetsParseAndAreUsable() {
        for (name in LayoutRepository.PRESET_ORDER) {
            val layout = preset(name)
            assertEquals(name, layout.id)
            assertTrue("$name needs a name key", layout.nameKey != null)
            assertTrue("$name needs OK", layout.controls.any { it.action == InputAction.OK })
            assertTrue("$name needs Cancel", layout.controls.any { it.action == InputAction.CANCEL })
            assertTrue("$name needs Menu", layout.controls.any { it.action == InputAction.MENU })
            assertTrue("$name needs the quick menu", layout.controls.any { it.action == InputAction.QUICK_MENU })
            assertTrue("$name needs directions", layout.controls.any { it.type == ControlType.DPAD || it.type == ControlType.STICK })
        }
    }

    @Test
    fun presetsStayOnScreenAtCommonAspectRatios() {
        for (name in LayoutRepository.PRESET_ORDER) {
            for (aspect in listOf(16f / 9f, 20f / 9f, 4f / 3f)) {
                val height = 1000f
                val width = height * aspect
                for (c in preset(name).controls) {
                    val (cx, cy) = c.center(width, height)
                    val half = c.size * height / 2
                    assertTrue("$name/${c.id} off screen at $aspect", cx - half >= 0 && cx + half <= width)
                    assertTrue("$name/${c.id} off screen at $aspect", cy - half * c.aspect.second >= 0 && cy + half * c.aspect.second <= height)
                }
            }
        }
    }

    @Test
    fun roundTripKeepsEverything() {
        val layout = preset("dualanalog")
        assertEquals(layout, LayoutJson.parse(JSONObject(LayoutJson.toJson(layout).toString()), builtIn = true))
    }

    @Test
    fun mirroringSwapsSides() {
        val dpad = preset("console16").mirrored().controls.first { it.id == "dpad" }
        assertEquals(Anchor.BOTTOM_END, dpad.anchor)
        val (cx, _) = dpad.center(2000f, 1000f)
        assertTrue(cx > 1000f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun buttonsWithoutActionAreRejected() {
        LayoutJson.parse(
            JSONObject("""{"id":"x","controls":[{"id":"a","type":"button","anchor":"bottom_end","x":0.1,"y":0.1,"size":0.1}]}"""),
            builtIn = false,
        )
    }

    @Test
    fun invalidSizesAreRejected() {
        val json = LayoutJson.toJson(preset("handheld"))
        json.getJSONArray("controls").getJSONObject(0).put("size", 0)
        assertTrue(runCatching { LayoutJson.parse(json, builtIn = false) }.isFailure)
    }

    @Test
    fun draggedControlsStayInsideTheArea() {
        val aspect = 16f / 9
        for (anchor in Anchor.entries) {
            val control = OverlayControl("a", ControlType.PILL, anchor, 9f, -9f, 0.2f, action = InputAction.OK)
            val (cx, cy) = control.keptInside(aspect, 1.5f).center(aspect, 1f)
            assertTrue("$anchor", cx - 0.15f >= -0.001f && cx + 0.15f <= aspect + 0.001f)
            assertTrue("$anchor", cy - 0.063f >= -0.001f && cy + 0.063f <= 1.001f)
        }
        val inside = OverlayControl("b", ControlType.BUTTON, Anchor.BOTTOM_END, 0.3f, 0.3f, 0.2f, action = InputAction.OK)
        assertEquals(inside, inside.keptInside(aspect, 1f))
    }

    @Test
    fun savingForOneGameKeepsSharedLayouts() {
        val custom = preset("handheld").copy(id = "custom-1", builtIn = false)
        val global = GlobalSettings()
        val usesIt = GameSettings(overlayLayoutId = "custom-1")
        assertEquals(false, LayoutSaver.sharedWithOthers(custom, global, listOf(GameSettings())))
        assertEquals(true, LayoutSaver.sharedWithOthers(custom, global, listOf(usesIt)))
        assertEquals(true, LayoutSaver.sharedWithOthers(custom, LayoutSaver.forAll(global, "custom-1"), emptyList()))
        // A left-handed game that saves for all games must not mirror the saved layout again.
        val game = LayoutSaver.followAll(GameSettings(overlayLayoutId = "arcade6", overlayMirror = true, frameRateCap = 30))
        assertEquals(GameSettings(frameRateCap = 30), game)
        val mirrored = global.copy(overlay = global.overlay.copy(mirror = true))
        assertEquals(false, LayoutSaver.forGame(GameSettings(), mirrored, "custom-1").overlayMirror)
    }
}
