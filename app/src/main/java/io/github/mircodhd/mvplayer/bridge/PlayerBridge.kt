// SPDX-FileCopyrightText: 2026 MircoDHD
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.mircodhd.mvplayer.bridge

import android.os.SystemClock
import android.webkit.JavascriptInterface
import android.util.Base64
import io.github.mircodhd.mvplayer.debug.DebugLog
import io.github.mircodhd.mvplayer.saves.LzString
import io.github.mircodhd.mvplayer.saves.ResumePoints
import io.github.mircodhd.mvplayer.storage.GameNode
import java.io.IOException

/**
 * Exposed to the game as `window.MvPlayerHost`. Methods run on WebView's JavaBridge thread
 * and are synchronous, matching MV's synchronous StorageManager API.
 *
 * Saves are stored exactly like the PC version does (www/save/<name>.rpgsave, content as
 * produced by the engine), so save folders can be copied between PC and Android.
 * The save folder is listed once; afterwards only this bridge changes it while the game
 * runs, so lookups use the cached listing instead of asking the documents provider, and
 * file contents are kept after the first read (MV reads global.rpgsave once per save slot
 * when a save menu opens; through the documents provider each read costs ~85 ms).
 */
class PlayerBridge(
    private val webRoot: GameNode,
    private val host: Host,
    /** App saves of this game (mv/resume.js); null without a library id. */
    private val appSaves: ResumePoints?,
) {
    /** Calls into the activity; invoked on the JavaBridge thread. */
    interface Host {
        fun exitGame()
        fun requestTextInput(current: String, maxLength: Int)
        fun onStats(json: String)
        fun onGameError(json: String)
        fun onAppSaveCreated()
    }

    companion object {
        const val JS_NAME = "MvPlayerHost"
        private const val TAG = "Save"
        /** A single file name that Windows allows too: no path separators, no leading dot. */
        private val SAFE_NAME = Regex("""[^\\/:*?"<>|\x00-\x1F.][^\\/:*?"<>|\x00-\x1F]{0,127}""")
        private const val SAVE_DIR = "save"
        private const val TMP = ".tmp"
    }

    private val lock = Any()
    private var saveDir: GameNode? = null
    /** Files in the save folder by lowercase name (Windows saves may differ in case). */
    private val files = HashMap<String, GameNode>()
    /** Contents read or written in this session, by lowercase name. */
    private val contents = HashMap<String, String>()
    private var listed = false

    private fun ensureListed() {
        if (listed) return
        listed = true
        saveDir = webRoot.children().firstOrNull { it.isDirectory && it.name.equals(SAVE_DIR, ignoreCase = true) }
        saveDir?.children()?.filterNot { it.isDirectory }?.forEach { files[it.name.lowercase()] = it }
        recoverSaves()
    }

    /**
     * [saveWrite] deletes the old file only after the new one is complete as "<name>.tmp". If
     * the app ended before the rename, that file is the newest save: finish the rename.
     * One that does not decompress was cut off while writing and stays as it is.
     */
    private fun recoverSaves() {
        for ((key, tmp) in files.filterKeys { it.endsWith(TMP) && it.removeSuffix(TMP) !in files }) {
            val name = tmp.name.dropLast(TMP.length)
            if (!SAFE_NAME.matches(name)) continue
            val complete = runCatching { !LzString.decompressFromBase64(tmp.readText()).isNullOrEmpty() }.getOrDefault(false)
            val saved = (if (complete) tmp.renameTo(name) else null) ?: continue
            files.remove(key)
            files[name.lowercase()] = saved
            DebugLog.w(TAG, "Recovered $name from an interrupted save")
        }
    }

    /** Log sink for MvPlayer.log in the patches. [level] is one of v, d, i, w, e. */
    @JavascriptInterface
    fun log(level: String?, category: String?, message: String?) {
        val lvl = when (level) {
            "v" -> DebugLog.Level.VERBOSE
            "d" -> DebugLog.Level.DEBUG
            "w" -> DebugLog.Level.WARN
            "e" -> DebugLog.Level.ERROR
            else -> DebugLog.Level.INFO
        }
        DebugLog.log(lvl, "JS/${category ?: "?"}", message.orEmpty())
    }

    @JavascriptInterface
    fun saveRead(name: String?): String? {
        if (!isSafe(name)) return null
        val start = SystemClock.elapsedRealtime()
        return synchronized(lock) {
            ensureListed()
            val key = name!!.lowercase()
            contents[key]?.let { cached ->
                DebugLog.v(TAG, "read $name: ${cached.length} chars from memory")
                return@synchronized cached
            }
            try {
                files[key]?.readText()?.also { contents[key] = it }
            } catch (e: Exception) {
                DebugLog.e(TAG, "Reading $name failed", e)
                null
            }.also {
                DebugLog.d(TAG, "read $name: ${it?.length ?: "missing"} chars in ${SystemClock.elapsedRealtime() - start} ms")
            }
        }
    }

    @JavascriptInterface
    fun saveWrite(name: String?, data: String?): Boolean {
        if (!isSafe(name) || data == null) return false
        val start = SystemClock.elapsedRealtime()
        return synchronized(lock) {
            ensureListed()
            val tmpName = "$name$TMP"
            try {
                val dir = saveDir ?: webRoot.createDirectory(SAVE_DIR)?.also { saveDir = it }
                    ?: throw IOException("cannot create the save folder")
                // Write a temp file first so a crash mid-write never destroys an existing save.
                files.remove(tmpName.lowercase())?.delete()
                val tmp = dir.createFile(tmpName) ?: throw IOException("cannot create $tmpName")
                // Known from here on: if anything below fails, the next attempt removes it first.
                files[tmpName.lowercase()] = tmp
                tmp.openOutput().use { it.write(data.toByteArray()) }
                files.remove(name!!.lowercase())?.let { old ->
                    if (!old.delete()) throw IOException("cannot replace ${old.name}")
                }
                val saved = tmp.renameTo(name) ?: throw IOException("cannot rename $tmpName")
                files.remove(tmpName.lowercase())
                files[name.lowercase()] = saved
                contents[name.lowercase()] = data
                DebugLog.i(TAG, "wrote $name: ${data.length} chars in ${SystemClock.elapsedRealtime() - start} ms")
                true
            } catch (e: Exception) {
                // The disk may hold the old, the new (as .tmp) or no file now; list it again next time.
                contents.remove(name!!.lowercase())
                listed = false
                files.clear()
                DebugLog.e(TAG, "Writing $name failed", e)
                false
            }
        }
    }

    @JavascriptInterface
    fun saveExists(name: String?): Boolean {
        if (!isSafe(name)) return false
        return synchronized(lock) {
            ensureListed()
            name!!.lowercase() in files
        }.also { DebugLog.v(TAG, "exists $name: $it") }
    }

    @JavascriptInterface
    fun saveRemove(name: String?): Boolean {
        if (!isSafe(name)) return false
        return synchronized(lock) {
            ensureListed()
            val key = name!!.lowercase()
            contents.remove(key)
            // Also a leftover of an interrupted save, or the deleted save would come back from it.
            files.remove(key + TMP)?.delete()
            files[key]?.let { node -> node.delete().also { if (it) files.remove(key) } } ?: true
        }.also { DebugLog.d(TAG, "remove $name: $it") }
    }

    /** Performance sample for the HUD (mv/perf.js), sent at the HUD's update rate. */
    @JavascriptInterface
    fun reportStats(json: String?) {
        if (json != null) host.onStats(json)
    }

    /** An error MV stopped on, or skipped with "continue after errors" (mv/errors.js). */
    @JavascriptInterface
    fun onGameError(json: String?) {
        if (json != null) host.onGameError(json)
    }

    /** Stores an automatic app save: MV's save JSON, a base64 WebP screenshot or empty. */
    @JavascriptInterface
    fun appSaveWrite(json: String?, thumbnail: String?, playtime: String?, location: String?): Boolean =
        appSaveWrite(json, thumbnail, playtime, location, null)

    /** As above, plus the active mod ids as a JSON array (the WebView picks the overload by argument count). */
    @JavascriptInterface
    fun appSaveWrite(json: String?, thumbnail: String?, playtime: String?, location: String?, mods: String?): Boolean {
        val saves = appSaves ?: return false
        if (json.isNullOrEmpty()) return false
        val image = thumbnail?.takeIf { it.isNotEmpty() }?.let { runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull() }
        val point = saves.add(json, image, playtime.orEmpty(), location.orEmpty(), ResumePoints.parseMods(mods)) ?: return false
        host.onAppSaveCreated()
        return point.id.isNotEmpty()
    }

    @JavascriptInterface
    fun appSaveRead(id: String?): String? = id?.let { appSaves?.read(it) }

    @JavascriptInterface
    fun exitGame() {
        DebugLog.i("Lifecycle", "Game requested exit")
        host.exitGame()
    }

    /** Opens the native text field (soft keyboard) for name input scenes. */
    @JavascriptInterface
    fun requestTextInput(current: String?, maxLength: Int) {
        DebugLog.i("TextInput", "Game requested text input (max $maxLength)")
        host.requestTextInput(current.orEmpty(), maxLength.coerceIn(1, 64))
    }

    // Parameters are nullable because JavaScript can pass null for any of them.
    private fun isSafe(name: String?): Boolean {
        if (name != null && SAFE_NAME.matches(name)) return true
        DebugLog.w(TAG, "Rejected save file name '$name'")
        return false
    }
}
