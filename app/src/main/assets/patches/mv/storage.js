// SPDX-FileCopyrightText: 2026 MircoDHD
// SPDX-License-Identifier: GPL-3.0-or-later

/*
 * RPGM Player: save files through the host bridge. Runs after rpg_*.js, before plugins.
 * Patch version: 2
 *
 * MV only writes real files under NW.js (via require('fs')). Here StorageManager runs in
 * "local file" mode and the host stores the files in www/save/, byte-identical to the
 * PC version (LZString base64), so saves can be copied between both.
 */
(function () {
    'use strict';

    var host = MvPlayer.host;

    // Respect plugins that rename save files: take the file name from localFilePath().
    function fileName(savefileId) {
        return String(StorageManager.localFilePath(savefileId)).split(/[\\/]/).pop();
    }

    function read(name) {
        var data = host.saveRead(name);
        return data === undefined ? null : data;
    }

    // DataManager.saveGame answers a failed write by deleting the save and restoring the .bak
    // file, because on PC the write may have damaged the save. The host replaces a file only
    // once the new one is complete, so what is there is intact, and on a full disk there is no
    // .bak: deleting would lose the player's save. MV does this right after the failure, so
    // the mark only lives until the current task ends.
    var writeFailed = false;

    function write(name, data) {
        if (host.saveWrite(name, data)) {
            writeFailed = false;
            return;
        }
        writeFailed = true;
        setTimeout(function () { writeFailed = false; }, 0);
        throw new Error('Failed to write save file ' + name);
    }

    StorageManager.isLocalMode = function () {
        return true;
    };

    StorageManager.localFileDirectoryPath = function () {
        return 'save/';
    };

    StorageManager.saveToLocalFile = function (savefileId, json) {
        write(fileName(savefileId), LZString.compressToBase64(json));
    };

    StorageManager.loadFromLocalFile = function (savefileId) {
        return LZString.decompressFromBase64(read(fileName(savefileId)));
    };

    StorageManager.loadFromLocalBackupFile = function (savefileId) {
        return LZString.decompressFromBase64(read(fileName(savefileId) + '.bak'));
    };

    StorageManager.localFileExists = function (savefileId) {
        return host.saveExists(fileName(savefileId));
    };

    StorageManager.localFileBackupExists = function (savefileId) {
        return host.saveExists(fileName(savefileId) + '.bak');
    };

    StorageManager.removeLocalFile = function (savefileId) {
        if (writeFailed) {
            MvPlayer.log('w', 'Save', 'Keeping ' + fileName(savefileId) + ' after the failed write');
            return;
        }
        host.saveRemove(fileName(savefileId));
    };

    // The vanilla versions of these three call require('fs') directly in local mode.
    StorageManager.backup = function (savefileId) {
        if (this.exists(savefileId)) {
            var name = fileName(savefileId);
            write(name + '.bak', read(name));
        }
    };

    StorageManager.cleanBackup = function (savefileId) {
        if (this.backupExists(savefileId)) {
            host.saveRemove(fileName(savefileId) + '.bak');
        }
    };

    StorageManager.restoreBackup = function (savefileId) {
        // An older .bak must not replace a save that is still there.
        if (writeFailed && this.exists(savefileId)) return;
        if (this.backupExists(savefileId)) {
            var name = fileName(savefileId);
            write(name, read(name + '.bak'));
            host.saveRemove(name + '.bak');
        }
    };
})();
