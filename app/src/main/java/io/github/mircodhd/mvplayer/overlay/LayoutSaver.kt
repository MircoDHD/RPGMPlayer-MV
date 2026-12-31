// SPDX-FileCopyrightText: 2026 MircoDHD
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.mircodhd.mvplayer.overlay

import io.github.mircodhd.mvplayer.settings.GameSettings
import io.github.mircodhd.mvplayer.settings.GlobalSettings

/** Which settings change when a layout from the editor is saved; used by both editors. */
object LayoutSaver {
    /**
     * True when saving [layout] for one game must not overwrite the file, because the global
     * setting or one of the [otherGames] uses the same custom layout.
     */
    fun sharedWithOthers(layout: GamepadLayout, global: GlobalSettings, otherGames: List<GameSettings>): Boolean =
        !layout.builtIn && (global.overlay.layoutId == layout.id || otherGames.any { it.overlayLayoutId == layout.id })

    /** Settings of a game that gets its own layout. It was saved as shown, so it is not mirrored again. */
    fun forGame(game: GameSettings, global: GlobalSettings, savedId: String): GameSettings =
        game.copy(overlayLayoutId = savedId, overlayMirror = if (global.overlay.mirror) false else null)

    /** Global settings with the layout as the default for all games, not mirrored again either. */
    fun forAll(global: GlobalSettings, savedId: String): GlobalSettings =
        global.copy(overlay = global.overlay.copy(layoutId = savedId, mirror = false))

    /** The game the editor was opened from follows the new default, so the player sees the saved layout. */
    fun followAll(game: GameSettings): GameSettings = game.copy(overlayLayoutId = null, overlayMirror = null)
}
