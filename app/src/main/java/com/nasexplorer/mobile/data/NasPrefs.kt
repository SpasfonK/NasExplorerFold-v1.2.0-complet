package com.nasexplorer.mobile.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class NasPrefs(context: Context) {
    private val sp = context.getSharedPreferences("nas_explorer_fold_prefs", Context.MODE_PRIVATE)

    var isGridView: Boolean
        get() = sp.getBoolean("grid_view", true)
        set(value) = sp.edit().putBoolean("grid_view", value).apply()

    var sortMode: SortMode
        get() {
            val saved = sp.getString("sort_mode", SortMode.NAME_ASC.name)
            return SortMode.entries.firstOrNull { it.name == saved } ?: SortMode.NAME_ASC
        }
        set(value) = sp.edit().putString("sort_mode", value.name).apply()

    var preferredVideoPlayer: PreferredPlayer
        get() {
            val saved = sp.getString("video_player", PreferredPlayer.SYSTEM_CHOOSER.name)
            return PreferredPlayer.entries.firstOrNull { it.name == saved } ?: PreferredPlayer.SYSTEM_CHOOSER
        }
        set(value) = sp.edit().putString("video_player", value.name).apply()

    var preferredAudioPlayer: PreferredPlayer
        get() {
            val saved = sp.getString("audio_player", PreferredPlayer.SYSTEM_CHOOSER.name)
            return PreferredPlayer.entries.firstOrNull { it.name == saved } ?: PreferredPlayer.SYSTEM_CHOOSER
        }
        set(value) = sp.edit().putString("audio_player", value.name).apply()

    var themeMode: AppThemeMode
        get() {
            val saved = sp.getString("theme_mode", AppThemeMode.MIDNIGHT.name)
            return AppThemeMode.entries.firstOrNull { it.name == saved } ?: AppThemeMode.MIDNIGHT
        }
        set(value) = sp.edit().putString("theme_mode", value.name).apply()

    var showHiddenFiles: Boolean
        get() = sp.getBoolean("show_hidden", false)
        set(value) = sp.edit().putBoolean("show_hidden", value).apply()

    var overwriteOnUpload: Boolean
        get() = sp.getBoolean("overwrite_on_upload", false)
        set(value) = sp.edit().putBoolean("overwrite_on_upload", value).apply()

    var enableImageThumbnails: Boolean
        get() = sp.getBoolean("enable_thumbnails", true)
        set(value) = sp.edit().putBoolean("enable_thumbnails", value).apply()

    fun getSavedServers(): List<NasServer> {
        val raw = sp.getString("saved_servers", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val host = o.optString("host").trim()
                    if (host.isBlank()) continue
                    add(
                        NasServer(
                            id = o.optString("id", host),
                            name = o.optString("name", host),
                            host = host,
                            username = o.optString("username", ""),
                            password = o.optString("password", ""),
                            domain = o.optString("domain", ""),
                            discoveredMethod = o.optString("method", "Enregistré"),
                            isSaved = true
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveServers(servers: List<NasServer>) {
        val arr = JSONArray()
        servers.forEach { s ->
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("name", s.name)
                    put("host", s.host)
                    put("username", s.username)
                    put("password", s.password)
                    put("domain", s.domain)
                    put("method", s.discoveredMethod)
                }
            )
        }
        sp.edit().putString("saved_servers", arr.toString()).apply()
    }

    fun getFavorites(): List<FavoriteFolder> {
        val raw = sp.getString("favorites", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val url = o.optString("smbUrl")
                    if (url.isBlank()) continue
                    add(
                        FavoriteFolder(
                            id = o.optString("id", url),
                            label = o.optString("label", "Dossier"),
                            serverId = o.optString("serverId", ""),
                            serverHost = o.optString("serverHost", ""),
                            smbUrl = url
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveFavorites(favorites: List<FavoriteFolder>) {
        val arr = JSONArray()
        favorites.forEach { f ->
            arr.put(
                JSONObject().apply {
                    put("id", f.id)
                    put("label", f.label)
                    put("serverId", f.serverId)
                    put("serverHost", f.serverHost)
                    put("smbUrl", f.smbUrl)
                }
            )
        }
        sp.edit().putString("favorites", arr.toString()).apply()
    }
}
