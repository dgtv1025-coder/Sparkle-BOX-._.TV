package com.sparklebox.tv.storage

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.sparklebox.tv.model.Channel
import com.sparklebox.tv.model.PlaylistSource

class PrefManager(context: Context) {
    private val prefs = context.getSharedPreferences("sparklebox_tv_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun getPlaylists(): MutableList<PlaylistSource> {
        val json = prefs.getString("playlists", null) ?: return mutableListOf()
        val type = object : TypeToken<MutableList<PlaylistSource>>() {}.type
        return gson.fromJson<MutableList<PlaylistSource>>(json, type) ?: mutableListOf()
    }

    fun savePlaylists(list: List<PlaylistSource>) {
        prefs.edit().putString("playlists", gson.toJson(list)).apply()
    }

    fun addPlaylist(source: PlaylistSource) {
        val current = getPlaylists()
        current.add(source)
        savePlaylists(current)
    }

    fun removePlaylist(id: String) {
        val current = getPlaylists().filterNot { it.id == id }
        savePlaylists(current)
    }

    fun saveChannels(channels: List<Channel>) {
        prefs.edit().putString("cached_channels", gson.toJson(channels)).apply()
    }

    fun getChannels(): MutableList<Channel> {
        val json = prefs.getString("cached_channels", null) ?: return mutableListOf()
        val type = object : TypeToken<MutableList<Channel>>() {}.type
        return gson.fromJson<MutableList<Channel>>(json, type) ?: mutableListOf()
    }

    fun getCustomNumbers(): MutableMap<String, Int> {
        val json = prefs.getString("custom_numbers", null) ?: return mutableMapOf()
        val type = object : TypeToken<MutableMap<String, Int>>() {}.type
        return gson.fromJson<MutableMap<String, Int>>(json, type) ?: mutableMapOf()
    }

    fun setCustomChannelNumber(channelId: String, newNumber: Int) {
        val map = getCustomNumbers()
        map[channelId] = newNumber
        prefs.edit().putString("custom_numbers", gson.toJson(map)).apply()
    }

    var showTvGuideDefault: Boolean
        get() = prefs.getBoolean("show_tv_guide", false)
        set(value) = prefs.edit().putBoolean("show_tv_guide", value).apply()

    var startupMode: String
        get() = prefs.getString("startup_mode", "LAST_WATCHED") ?: "LAST_WATCHED"
        set(value) = prefs.edit().putString("startup_mode", value).apply()

    var selectedStartupChannelId: String
        get() = prefs.getString("selected_startup_channel_id", "") ?: ""
        set(value) = prefs.edit().putString("selected_startup_channel_id", value).apply()

    var lastWatchedChannelId: String
        get() = prefs.getString("last_watched_channel_id", "") ?: ""
        set(value) = prefs.edit().putString("last_watched_channel_id", value).apply()
}
