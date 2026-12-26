package com.fc.zippicviewer.data

import android.content.Context
import com.fc.zippicviewer.model.RecentArchive
import com.fc.zippicviewer.model.SortType
import com.fc.zippicviewer.model.ViewMode
import org.json.JSONArray
import org.json.JSONObject

class PrefsStore(context: Context) {

    private val prefs = context.getSharedPreferences("zip_pic_viewer_prefs", Context.MODE_PRIVATE)

    var sortType: SortType
        get() = SortType.fromPref(prefs.getString(KEY_SORT_TYPE, SortType.NAME_ASC.prefValue))
        set(value) {
            prefs.edit().putString(KEY_SORT_TYPE, value.prefValue).apply()
        }

    var volumeKeyPagingEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOLUME_PAGING, true)
        set(value) {
            prefs.edit().putBoolean(KEY_VOLUME_PAGING, value).apply()
        }

    var viewMode: ViewMode
        get() = ViewMode.fromPref(prefs.getString(KEY_VIEW_MODE, ViewMode.SINGLE_PAGE.prefValue))
        set(value) {
            prefs.edit().putString(KEY_VIEW_MODE, value.prefValue).apply()
        }

    // ---- Private Space Security ----

    fun isPrivateSpaceConfigured(): Boolean {
        val salt = prefs.getString(KEY_PRIVATE_SALT, null)
        val hash = prefs.getString(KEY_PRIVATE_HASH, null)
        return !salt.isNullOrBlank() && !hash.isNullOrBlank()
    }

    fun setPrivateSpacePassword(password: String) {
        val (salt, hash) = PrivateSpaceCrypto.hashPassword(password)
        prefs.edit()
            .putString(KEY_PRIVATE_SALT, salt)
            .putString(KEY_PRIVATE_HASH, hash)
            .apply()
    }

    fun verifyPrivateSpacePassword(password: String): Boolean {
        val salt = prefs.getString(KEY_PRIVATE_SALT, null) ?: return false
        val hash = prefs.getString(KEY_PRIVATE_HASH, null) ?: return false
        return PrivateSpaceCrypto.verifyPassword(password, salt, hash)
    }

    var biometricUnlockEnabled: Boolean
        get() = prefs.getBoolean(KEY_PRIVATE_BIOMETRIC, true)
        set(value) {
            prefs.edit().putBoolean(KEY_PRIVATE_BIOMETRIC, value).apply()
        }

    // ---- Dual-Space Recent Archives (strictly isolated) ----

    fun getRecentArchives(isPrivateSpace: Boolean = false): List<RecentArchive> {
        val raw = prefs.getString(recentKey(isPrivateSpace), null) ?: return emptyList()
        return parseRecentList(raw)
    }

    fun upsertRecentArchive(item: RecentArchive, isPrivateSpace: Boolean = false) {
        val list = getRecentArchives(isPrivateSpace)
            .filterNot { it.uriString == item.uriString }
            .toMutableList()
        list.add(0, item)
        saveRecentArchives(list.take(MAX_RECENT), isPrivateSpace)
    }

    fun updateRecentProgress(
        uriString: String,
        imageCount: Int,
        lastPage: Int,
        isPrivateSpace: Boolean = false
    ) {
        val list = getRecentArchives(isPrivateSpace).map {
            if (it.uriString == uriString) {
                it.copy(
                    lastOpened = System.currentTimeMillis(),
                    imageCount = imageCount,
                    lastPage = lastPage
                )
            } else {
                it
            }
        }
        saveRecentArchives(list, isPrivateSpace)
    }

    fun getLastPage(uriString: String, isPrivateSpace: Boolean = false): Int {
        return getRecentArchives(isPrivateSpace)
            .firstOrNull { it.uriString == uriString }?.lastPage ?: 0
    }

    fun removeRecentArchive(uriString: String, isPrivateSpace: Boolean = false) {
        val list = getRecentArchives(isPrivateSpace).filterNot { it.uriString == uriString }
        saveRecentArchives(list, isPrivateSpace)
    }

    fun clearRecentArchives(isPrivateSpace: Boolean = false) {
        prefs.edit().remove(recentKey(isPrivateSpace)).apply()
    }

    /**
     * Move an archive record between normal space and private space so it exists exclusively in the target space.
     */
    fun moveRecentArchive(item: RecentArchive, toPrivateSpace: Boolean) {
        removeRecentArchive(item.uriString, isPrivateSpace = !toPrivateSpace)
        upsertRecentArchive(item, isPrivateSpace = toPrivateSpace)
    }

    fun isInPrivateSpace(uriString: String): Boolean {
        return getRecentArchives(isPrivateSpace = true).any { it.uriString == uriString }
    }

    // ---- Archive Decryption Passwords ----

    fun getSavedPassword(archiveKey: String): String? {
        if (archiveKey.isBlank()) return null
        val raw = prefs.getString(KEY_PASSWORDS, null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            if (obj.has(archiveKey)) obj.getString(archiveKey) else null
        }.getOrNull()
    }

    fun savePassword(archiveKey: String, password: String) {
        if (archiveKey.isBlank()) return
        val obj = runCatching {
            JSONObject(prefs.getString(KEY_PASSWORDS, "{}") ?: "{}")
        }.getOrDefault(JSONObject())
        obj.put(archiveKey, password)
        while (obj.length() > MAX_SAVED_PASSWORDS) {
            val firstKey = obj.keys().next()
            obj.remove(firstKey)
        }
        prefs.edit().putString(KEY_PASSWORDS, obj.toString()).apply()
    }

    fun clearSavedPassword(archiveKey: String) {
        if (archiveKey.isBlank()) return
        val raw = prefs.getString(KEY_PASSWORDS, null) ?: return
        runCatching {
            val obj = JSONObject(raw)
            if (obj.has(archiveKey)) {
                obj.remove(archiveKey)
                prefs.edit().putString(KEY_PASSWORDS, obj.toString()).apply()
            }
        }
    }

    // ---- Common Password Book (密码本) ----

    fun getPasswordBook(): List<String> {
        val raw = prefs.getString(KEY_PASSWORD_BOOK, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val result = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val pwd = arr.optString(i, "")
                if (pwd.isNotEmpty() && pwd !in result) {
                    result.add(pwd)
                }
            }
            result
        }.getOrDefault(emptyList())
    }

    fun addPasswordsToBook(passwords: Collection<String>): Int {
        val list = getPasswordBook().toMutableList()
        var added = 0
        for (raw in passwords) {
            val pwd = raw.trim()
            if (pwd.isEmpty()) continue
            if (pwd !in list) {
                list.add(0, pwd)
                added++
            }
        }
        if (added > 0) {
            savePasswordBook(list.take(MAX_PASSWORD_BOOK))
        }
        return added
    }

    fun removePasswordFromBook(password: String) {
        val list = getPasswordBook().filterNot { it == password }
        savePasswordBook(list)
    }

    fun clearPasswordBook() {
        prefs.edit().remove(KEY_PASSWORD_BOOK).apply()
    }

    private fun savePasswordBook(passwords: List<String>) {
        val arr = JSONArray()
        for (p in passwords) {
            arr.put(p)
        }
        prefs.edit().putString(KEY_PASSWORD_BOOK, arr.toString()).apply()
    }

    private fun recentKey(isPrivateSpace: Boolean): String {
        return if (isPrivateSpace) KEY_PRIVATE_RECENT_LIST else KEY_RECENT_LIST
    }

    private fun parseRecentList(raw: String): List<RecentArchive> {
        return runCatching {
            val arr = JSONArray(raw)
            val result = ArrayList<RecentArchive>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val primaryUri = obj.getString("uri")
                val volArr = obj.optJSONArray("volumeUris")
                val volumeUris = if (volArr != null && volArr.length() > 0) {
                    (0 until volArr.length()).map { idx -> volArr.getString(idx) }
                } else {
                    listOf(primaryUri)
                }
                result.add(
                    RecentArchive(
                        uriString = primaryUri,
                        volumeUriStrings = volumeUris,
                        displayName = obj.getString("name"),
                        lastOpened = obj.optLong("lastOpened", 0L),
                        imageCount = obj.optInt("imageCount", 0),
                        lastPage = obj.optInt("lastPage", 0)
                    )
                )
            }
            result.sortedByDescending { it.lastOpened }
        }.getOrDefault(emptyList())
    }

    private fun saveRecentArchives(items: List<RecentArchive>, isPrivateSpace: Boolean) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject().apply {
                    put("uri", item.uriString)
                    put("volumeUris", JSONArray(item.volumeUriStrings))
                    put("name", item.displayName)
                    put("lastOpened", item.lastOpened)
                    put("imageCount", item.imageCount)
                    put("lastPage", item.lastPage)
                }
            )
        }
        prefs.edit().putString(recentKey(isPrivateSpace), arr.toString()).apply()
    }

    companion object {
        private const val KEY_SORT_TYPE = "sort_type"
        private const val KEY_VOLUME_PAGING = "volume_key_paging"
        private const val KEY_VIEW_MODE = "view_mode"
        private const val KEY_RECENT_LIST = "recent_archives"
        private const val KEY_PRIVATE_RECENT_LIST = "private_recent_archives"
        private const val KEY_PRIVATE_SALT = "private_space_salt"
        private const val KEY_PRIVATE_HASH = "private_space_hash"
        private const val KEY_PRIVATE_BIOMETRIC = "private_space_biometric"
        private const val KEY_PASSWORDS = "saved_passwords"
        private const val KEY_PASSWORD_BOOK = "password_book"
        private const val MAX_RECENT = 30
        private const val MAX_SAVED_PASSWORDS = 50
        private const val MAX_PASSWORD_BOOK = 200
    }
}
