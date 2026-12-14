package com.sparklebox.tv.network

import android.content.Context
import android.net.Uri
import android.util.Xml
import com.sparklebox.tv.model.Channel
import com.sparklebox.tv.model.EpgProgram
import com.sparklebox.tv.model.PlaylistSource
import com.sparklebox.tv.model.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

class IptvEngine(private val context: Context) {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun loadAllPlaylists(
        sources: List<PlaylistSource>,
        customNumbers: Map<String, Int>
    ): Pair<List<Channel>, Map<String, List<EpgProgram>>> = withContext(Dispatchers.IO) {
        val collected = mutableListOf<Channel>()
        val epgMap = mutableMapOf<String, MutableList<EpgProgram>>()
        var autoNumber = 1

        for (source in sources) {
            try {
                when (source.type) {
                    SourceType.M3U_URL -> {
                        val content = fetchText(source.url)
                        if (content.isNotBlank()) {
                            collected.addAll(parseM3u(content, source))
                        }
                    }
                    SourceType.M3U_LOCAL -> {
                        val content = readLocalUri(source.url)
                        if (content.isNotBlank()) {
                            collected.addAll(parseM3u(content, source))
                        }
                    }
                    SourceType.XTREAM -> {
                        collected.addAll(loadXtreamChannels(source))
                    }
                    SourceType.STALKER_MAC -> {
                        collected.addAll(loadStalkerChannels(source))
                    }
                }
            } catch (_: Exception) {
            }

            if (source.epgUrl.isNotBlank()) {
                try {
                    val xmlText = fetchText(source.epgUrl)
                    if (xmlText.isNotBlank()) {
                        parseXmlTv(xmlText, epgMap)
                    }
                } catch (_: Exception) {
                }
            }
        }

        for (ch in collected) {
            ch.number = customNumbers[ch.id] ?: ch.number.takeIf { it > 0 } ?: autoNumber++
        }

        val sorted = collected.sortedBy { it.number }
        val finalEpg: Map<String, List<EpgProgram>> = epgMap.mapValues { (_, list) ->
            list.sortedBy { it.startTimeMillis }
        }
        sorted to finalEpg
    }

    private fun fetchText(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return ""
        val request = Request.Builder()
            .url(trimmed)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
            .header("Accept", "*/*")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return ""
            return response.body?.string().orEmpty()
        }
    }

    private fun readLocalUri(uriString: String): String {
        val uri = Uri.parse(uriString)
        val inputStream = context.contentResolver.openInputStream(uri) ?: return ""
        BufferedReader(InputStreamReader(inputStream)).use { reader ->
            return reader.readText()
        }
    }

    private fun parseM3u(content: String, source: PlaylistSource): List<Channel> {
        val channels = mutableListOf<Channel>()
        val lines = content.lines()

        var pendingName = ""
        var pendingCategory = source.name.ifBlank { "Live TV" }
        var pendingLogo = ""
        var pendingEpgId = ""
        var pendingChNum = 0
        var pendingUa = ""
        var pendingReferer = ""
        var pendingCookie = ""
        var pendingDrmScheme = ""
        var pendingDrmLicense = ""

        fun resetPending() {
            pendingName = ""
            pendingCategory = source.name.ifBlank { "Live TV" }
            pendingLogo = ""
            pendingEpgId = ""
            pendingChNum = 0
            pendingUa = ""
            pendingReferer = ""
            pendingCookie = ""
            pendingDrmScheme = ""
            pendingDrmLicense = ""
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            when {
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val commaIdx = line.lastIndexOf(',')
                    val metaPart = if (commaIdx >= 0) line.substring(0, commaIdx) else line
                    pendingName = if (commaIdx >= 0) line.substring(commaIdx + 1).trim() else "Channel"
                    pendingEpgId = extractAttr(metaPart, "tvg-id")
                    pendingLogo = extractAttr(metaPart, "tvg-logo")
                    val grp = extractAttr(metaPart, "group-title")
                    if (grp.isNotBlank()) pendingCategory = grp
                    val chNo = extractAttr(metaPart, "tvg-chno").toIntOrNull()
                    if (chNo != null && chNo > 0) pendingChNum = chNo
                }
                line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                    val grp = line.substringAfter(":").trim()
                    if (grp.isNotBlank()) pendingCategory = grp
                }
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val opt = line.substringAfter(":").trim()
                    when {
                        opt.startsWith("http-user-agent=", ignoreCase = true) ->
                            pendingUa = opt.substringAfter("=").trim()
                        opt.startsWith("http-referrer=", ignoreCase = true) ->
                            pendingReferer = opt.substringAfter("=").trim()
                        opt.startsWith("http-cookie=", ignoreCase = true) ->
                            pendingCookie = opt.substringAfter("=").trim()
                    }
                }
                line.startsWith("#EXTHTTP:", ignoreCase = true) -> {
                    val jsonStr = line.substringAfter(":").trim()
                    try {
                        val obj = JSONObject(jsonStr)
                        if (obj.has("cookie")) pendingCookie = obj.optString("cookie", "")
                        if (obj.has("user-agent")) pendingUa = obj.optString("user-agent", pendingUa)
                        if (obj.has("referer")) pendingReferer = obj.optString("referer", pendingReferer)
                    } catch (_: Exception) {}
                }
                line.startsWith("#KODIPROP:", ignoreCase = true) -> {
                    val prop = line.substringAfter(":").trim()
                    when {
                        prop.startsWith("inputstream.adaptive.license_type=", ignoreCase = true) ->
                            pendingDrmScheme = prop.substringAfter("=").trim()
                        prop.startsWith("inputstream.adaptive.license_key=", ignoreCase = true) ->
                            pendingDrmLicense = prop.substringAfter("=").trim()
                    }
                }
                line.startsWith("#") -> Unit
                else -> {
                    var finalUrl = line
                    val headerExtras = mutableListOf<String>()
                    if (pendingUa.isNotBlank() && !finalUrl.contains("user-agent=", ignoreCase = true)) {
                        headerExtras.add("user-agent=$pendingUa")
                    }
                    if (pendingReferer.isNotBlank() && !finalUrl.contains("referer=", ignoreCase = true)) {
                        headerExtras.add("referer=$pendingReferer")
                    }
                    if (pendingCookie.isNotBlank() && !finalUrl.contains("cookie=", ignoreCase = true)) {
                        headerExtras.add("cookie=$pendingCookie")
                    }
                    if (headerExtras.isNotEmpty()) {
                        finalUrl = if (finalUrl.contains("|")) {
                            "$finalUrl&${headerExtras.joinToString("&")}"
                        } else {
                            "$finalUrl|${headerExtras.joinToString("&")}"
                        }
                    }

                    val id = "${source.id}_${pendingName}_${finalUrl.hashCode()}"
                    channels.add(
                        Channel(
                            id = id,
                            name = pendingName.ifBlank { "Channel" },
                            number = pendingChNum,
                            category = pendingCategory,
                            streamUrl = finalUrl,
                            logoUrl = pendingLogo,
                            epgChannelId = pendingEpgId.ifBlank { pendingName },
                            userAgent = pendingUa,
                            referer = pendingReferer,
                            drmScheme = pendingDrmScheme,
                            drmLicenseUrl = pendingDrmLicense
                        )
                    )
                    resetPending()
                }
            }
        }
        return channels
    }

    private fun extractAttr(meta: String, attrName: String): String {
        val pattern = """$attrName\s*=\s*"([^"]*)"""".toRegex(RegexOption.IGNORE_CASE)
        val match = pattern.find(meta)
        return match?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    private fun loadXtreamChannels(source: PlaylistSource): List<Channel> {
        val baseUrl = source.url.trim().trimEnd('/')
        val user = URLEncoder.encode(source.username.trim(), "UTF-8")
        val pass = URLEncoder.encode(source.password.trim(), "UTF-8")
        if (baseUrl.isBlank() || user.isBlank() || pass.isBlank()) return emptyList()

        val catMap = mutableMapOf<String, String>()
        val catJson = fetchText("$baseUrl/player_api.php?username=$user&password=$pass&action=get_live_categories")
        if (catJson.isNotBlank()) {
            try {
                val arr = JSONArray(catJson)
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val cid = item.optString("category_id", "")
                    val cname = item.optString("category_name", "Live TV")
                    if (cid.isNotBlank()) catMap[cid] = cname
                }
            } catch (_: Exception) {}
        }

        val streamJson = fetchText("$baseUrl/player_api.php?username=$user&password=$pass&action=get_live_streams")
        if (streamJson.isBlank()) return emptyList()

        val result = mutableListOf<Channel>()
        try {
            val arr = JSONArray(streamJson)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val streamId = item.optString("stream_id", "")
                if (streamId.isBlank()) continue
                val name = item.optString("name", "Channel $streamId")
                val catId = item.optString("category_id", "")
                val category = catMap[catId] ?: item.optString("category_name", source.name.ifBlank { "Live TV" })
                val logo = item.optString("stream_icon", "")
                val epgId = item.optString("epg_channel_id", name)
                val streamUrl = "$baseUrl/live/$user/$pass/$streamId.m3u8"

                result.add(
                    Channel(
                        id = "${source.id}_xt_$streamId",
                        name = name,
                        number = 0,
                        category = category,
                        streamUrl = streamUrl,
                        logoUrl = logo,
                        epgChannelId = epgId
                    )
                )
            }
        } catch (_: Exception) {}
        return result
    }

    private fun loadStalkerChannels(source: PlaylistSource): List<Channel> {
        val mac = source.macAddress.trim()
        val portalBase = normalizePortalBase(source.url.trim())
        if (portalBase.isBlank() || mac.isBlank()) return emptyList()

        val token = fetchStalkerToken(portalBase, mac)
        val genreMap = mutableMapOf<String, String>()

        val genreJson = callStalkerApi(portalBase, mac, token, "type=itv&action=get_genres")
        if (genreJson.isNotBlank()) {
            try {
                val root = JSONTokener(genreJson).nextValue()
                val jsObj = when (root) {
                    is JSONObject -> root.opt("js")
                    else -> null
                }
                if (jsObj is JSONObject) {
                    val keys = jsObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val gObj = jsObj.optJSONObject(k)
                        val title = gObj?.optString("title", "") ?: ""
                        if (title.isNotBlank()) genreMap[k] = title
                    }
                } else if (jsObj is JSONArray) {
                    for (i in 0 until jsObj.length()) {
                        val gObj = jsObj.optJSONObject(i) ?: continue
                        val id = gObj.optString("id", "")
                        val title = gObj.optString("title", "")
                        if (id.isNotBlank() && title.isNotBlank()) genreMap[id] = title
                    }
                }
            } catch (_: Exception) {}
        }

        val chJson = callStalkerApi(portalBase, mac, token, "type=itv&action=get_all_channels")
        if (chJson.isBlank()) return emptyList()

        val list = mutableListOf<Channel>()
        try {
            val root = JSONTokener(chJson).nextValue()
            val jsObj = if (root is JSONObject) root.opt("js") else null
            val dataArray: JSONArray? = when (jsObj) {
                is JSONObject -> jsObj.optJSONArray("data")
                is JSONArray -> jsObj
                else -> null
            }

            if (dataArray != null) {
                for (i in 0 until dataArray.length()) {
                    val item = dataArray.optJSONObject(i) ?: continue
                    val name = item.optString("name", "Channel")
                    val cmd = item.optString("cmd", "")
                    if (cmd.isBlank()) continue
                    val genreId = item.optString("tv_genre_id", "")
                    val category = genreMap[genreId] ?: source.name.ifBlank { "Stalker TV" }
                    val logo = item.optString("logo", "")
                    val xmltvId = item.optString("xmltv_id", name)
                    val chNum = item.optString("number", "0").toIntOrNull() ?: 0

                    list.add(
                        Channel(
                            id = "${source.id}_st_${item.optString("id", i.toString())}",
                            name = name,
                            number = chNum,
                            category = category,
                            streamUrl = cmd,
                            logoUrl = logo,
                            epgChannelId = xmltvId,
                            isStalkerCmd = true,
                            portalUrl = portalBase,
                            portalMac = mac,
                            portalToken = token
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        return list
    }

    suspend fun resolveStalkerStreamUrl(channel: Channel): String = withContext(Dispatchers.IO) {
        val rawCmd = channel.streamUrl.trim()
        if (rawCmd.startsWith("http://", true) || rawCmd.startsWith("https://", true) || rawCmd.startsWith("rtmp://", true)) {
            return@withContext rawCmd
        }
        val portalBase = normalizePortalBase(channel.portalUrl)
        val mac = channel.portalMac.trim()
        if (portalBase.isBlank() || mac.isBlank()) return@withContext rawCmd

        val token = channel.portalToken.ifBlank { fetchStalkerToken(portalBase, mac) }
        val encodedCmd = URLEncoder.encode(rawCmd, "UTF-8")
        val resp = callStalkerApi(portalBase, mac, token, "type=itv&action=create_link&cmd=$encodedCmd")
        if (resp.isNotBlank()) {
            try {
                val obj = JSONObject(resp)
                val js = obj.optJSONObject("js")
                val link = js?.optString("cmd", "") ?: ""
                if (link.isNotBlank()) {
                    val cleaned = link.removePrefix("ffmpeg ").trim()
                    if (cleaned.isNotBlank()) return@withContext cleaned
                }
            } catch (_: Exception) {}
        }
        rawCmd
    }

    private fun normalizePortalBase(raw: String): String {
        val clean = raw.trim().trimEnd('/')
        return when {
            clean.endsWith("/c") -> clean.dropLast(2)
            clean.endsWith("/portal.php") -> clean.substringBeforeLast("/portal.php")
            else -> clean
        }
    }

    private fun fetchStalkerToken(portalBase: String, mac: String): String {
        val resp = callStalkerApi(portalBase, mac, "", "type=stb&action=handshake&token=")
        if (resp.isBlank()) return ""
        return try {
            val obj = JSONObject(resp)
            obj.optJSONObject("js")?.optString("token", "") ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun callStalkerApi(portalBase: String, mac: String, token: String, queryAction: String): String {
        val encMac = URLEncoder.encode(mac, "UTF-8")
        val endpoint = if (portalBase.endsWith("/stalker_portal", true)) {
            "$portalBase/server/load.php?$queryAction&JsHttpRequest=1-xml"
        } else {
            "$portalBase/stalker_portal/server/load.php?$queryAction&JsHttpRequest=1-xml"
        }

        val builder = Request.Builder()
            .url(endpoint)
            .header("User-Agent", "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 2 rev: 250 Safari/533.3")
            .header("Cookie", "mac=$encMac; stb_lang=en; timezone=Asia/Kolkata")
            .header("X-User-Agent", "Model: MAG250; Link: WiFi")
            .header("Referer", "$portalBase/stalker_portal/c/")

        if (token.isNotBlank()) {
            builder.header("Authorization", "Bearer $token")
        }

        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return ""
            return response.body?.string().orEmpty()
        }
    }

    private fun parseXmlTv(xmlContent: String, epgMap: MutableMap<String, MutableList<EpgProgram>>) {
        try {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(xmlContent.reader())

            var eventType = parser.eventType
            var channelId = ""
            var startMillis = 0L
            var stopMillis = 0L
            var title = ""

            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        if (parser.name.equals("programme", ignoreCase = true)) {
                            channelId = parser.getAttributeValue(null, "channel").orEmpty().trim()
                            startMillis = parseXmlTvTime(parser.getAttributeValue(null, "start").orEmpty().trim())
                            stopMillis = parseXmlTvTime(parser.getAttributeValue(null, "stop").orEmpty())
                            title = ""
                        } else if (parser.name.equals("title", ignoreCase = true) && channelId.isNotBlank()) {
                            if (parser.next() == XmlPullParser.TEXT) {
                                title = parser.text.orEmpty().trim()
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name.equals("programme", ignoreCase = true)) {
                            if (channelId.isNotBlank() && title.isNotBlank() && startMillis > 0L) {
                                val endVal = if (stopMillis > startMillis) stopMillis else startMillis + 3600000L
                                val list = epgMap.getOrPut(channelId) { mutableListOf() }
                                list.add(
                                    EpgProgram(
                                        channelId = channelId,
                                        title = title,
                                        startTimeMillis = startMillis,
                                        endTimeMillis = endVal
                                    )
                                )
                            }
                            channelId = ""
                            startMillis = 0L
                            stopMillis = 0L
                            title = ""
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (_: Exception) {
        }
    }

    private fun parseXmlTvTime(raw: String): Long {
        val clean = raw.trim().substringBefore(" ").trim()
        if (clean.length < 14) return 0L
        return try {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            fmt.parse(clean.substring(0, 14))?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }
}
