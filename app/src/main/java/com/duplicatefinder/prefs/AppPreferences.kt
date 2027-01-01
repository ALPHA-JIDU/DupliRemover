package com.duplicatefinder.prefs

import android.content.Context
import android.content.SharedPreferences
import com.duplicatefinder.model.FavoriteFile
import com.duplicatefinder.model.FileCategory
import org.json.JSONArray
import org.json.JSONObject

class AppPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "duplicate_finder_prefs"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_EXCLUDED = "excluded_folders"
        private const val KEY_SELECTED_FOLDERS = "selected_folders"
        private const val KEY_FAVORITE_FILES = "favorite_files_json"
        private const val KEY_FAVORITE_FOLDERS = "favorite_folders"
        const val THEME_SYSTEM = "system"
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"
    }

    fun getThemeMode(): String {
        val value = prefs.getString(KEY_THEME, THEME_SYSTEM) ?: THEME_SYSTEM
        return if (value == THEME_LIGHT || value == THEME_DARK) value else THEME_SYSTEM
    }

    fun setThemeMode(mode: String) {
        val safe = when (mode) {
            THEME_LIGHT -> THEME_LIGHT
            THEME_DARK -> THEME_DARK
            else -> THEME_SYSTEM
        }
        prefs.edit().putString(KEY_THEME, safe).apply()
    }

    fun getExcludedFolders(): List<String> {
        val set = prefs.getStringSet(KEY_EXCLUDED, emptySet()) ?: emptySet()
        return set.toList().sorted()
    }

    fun addExcludedFolder(path: String): List<String> {
        val clean = path.trim().trimEnd('/')
        if (clean.isEmpty()) return getExcludedFolders()
        val updated = (prefs.getStringSet(KEY_EXCLUDED, emptySet()) ?: emptySet()).toMutableSet()
        updated.add(clean)
        prefs.edit().putStringSet(KEY_EXCLUDED, updated).apply()
        return updated.toList().sorted()
    }

    fun removeExcludedFolder(path: String): List<String> {
        val clean = path.trim().trimEnd('/')
        val updated = (prefs.getStringSet(KEY_EXCLUDED, emptySet()) ?: emptySet()).toMutableSet()
        updated.remove(clean)
        prefs.edit().putStringSet(KEY_EXCLUDED, updated).apply()
        return updated.toList().sorted()
    }

    fun getSelectedFolders(): List<String> {
        val set = prefs.getStringSet(KEY_SELECTED_FOLDERS, emptySet()) ?: emptySet()
        return set.toList().sorted()
    }

    fun setSelectedFolders(paths: List<String>) {
        val clean = paths.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.toSet()
        prefs.edit().putStringSet(KEY_SELECTED_FOLDERS, clean).apply()
    }

    fun getFavoriteFolders(): List<String> {
        val set = prefs.getStringSet(KEY_FAVORITE_FOLDERS, emptySet()) ?: emptySet()
        return set.toList().sorted()
    }

    fun toggleFavoriteFolder(path: String): List<String> {
        val clean = path.trim().trimEnd('/')
        if (clean.isEmpty()) return getFavoriteFolders()
        val updated = (prefs.getStringSet(KEY_FAVORITE_FOLDERS, emptySet()) ?: emptySet()).toMutableSet()
        if (!updated.add(clean)) {
            updated.remove(clean)
        }
        prefs.edit().putStringSet(KEY_FAVORITE_FOLDERS, updated).apply()
        return updated.toList().sorted()
    }

    fun getFavoriteFiles(): List<FavoriteFile> {
        val raw = prefs.getString(KEY_FAVORITE_FILES, "[]") ?: "[]"
        val list = mutableListOf<FavoriteFile>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val cat = FileCategory.entries.firstOrNull { it.id == obj.optString("category") }
                    ?: FileCategory.OTHERS
                list.add(
                    FavoriteFile(
                        path = obj.getString("path"),
                        name = obj.optString("name", obj.getString("path").substringAfterLast('/')),
                        parentPath = obj.optString("parentPath", ""),
                        size = obj.optLong("size", 0L),
                        lastModified = obj.optLong("lastModified", 0L),
                        category = cat,
                        mimeType = obj.optString("mimeType", "application/octet-stream"),
                        savedAt = obj.optLong("savedAt", 0L)
                    )
                )
            }
        }
        return list.sortedByDescending { it.savedAt }
    }

    fun getFavoriteFilePaths(): Set<String> = getFavoriteFiles().map { it.path }.toSet()

    fun toggleFavoriteFile(item: FavoriteFile): Boolean {
        val current = getFavoriteFiles().toMutableList()
        val existingIdx = current.indexOfFirst { it.path == item.path }
        val added = if (existingIdx >= 0) {
            current.removeAt(existingIdx)
            false
        } else {
            current.add(item.copy(savedAt = System.currentTimeMillis()))
            true
        }
        saveFavoriteFiles(current)
        return added
    }

    fun removeFavoriteFile(path: String): List<FavoriteFile> {
        val updated = getFavoriteFiles().filterNot { it.path == path }
        saveFavoriteFiles(updated)
        return updated
    }

    private fun saveFavoriteFiles(items: List<FavoriteFile>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(JSONObject().apply {
                put("path", item.path)
                put("name", item.name)
                put("parentPath", item.parentPath)
                put("size", item.size)
                put("lastModified", item.lastModified)
                put("category", item.category.id)
                put("mimeType", item.mimeType)
                put("savedAt", item.savedAt)
            })
        }
        prefs.edit().putString(KEY_FAVORITE_FILES, arr.toString()).apply()
    }
}
