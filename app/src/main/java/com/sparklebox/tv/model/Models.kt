package com.sparklebox.tv.model

data class PlaylistSource(
    val id: String,
    val name: String,
    val type: SourceType,
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val macAddress: String = "",
    val epgUrl: String = ""
)

enum class SourceType {
    M3U_URL,
    M3U_LOCAL,
    XTREAM,
    STALKER_MAC
}

data class Channel(
    val id: String,
    var number: Int,
    val name: String,
    val streamUrl: String,
    val category: String = "General",
    val logoUrl: String = "",
    val epgChannelId: String = "",
    val userAgent: String = "",
    val referer: String = "",
    val drmScheme: String = "",
    val drmLicenseUrl: String = "",
    val isStalkerCmd: Boolean = false,
    val portalUrl: String = "",
    val portalMac: String = "",
    val portalToken: String = ""
)

data class EpgProgram(
    val channelId: String,
    val title: String,
    val startTimeMillis: Long,
    val endTimeMillis: Long,
    val description: String = ""
)
