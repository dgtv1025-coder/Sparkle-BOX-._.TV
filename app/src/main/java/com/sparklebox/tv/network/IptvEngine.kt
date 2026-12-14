package com.sparklebox.tv.network

import android.content.Context
import android.net.Uri
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sparklebox.tv.model.Channel
import com.sparklebox.tv.model.EpgProgram
import com.sparklebox.tv.model.PlaylistSource
import com.sparklebox.tv.model.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.StringReader
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class IptvEngine(private val context: Context) {

    private val defaultUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun loadAllPlaylists(
        sources: List<PlaylistSource>,
        customNumbers: Map<String, Int>
    ): Pair<List<Channel>, Map<String, List<EpgProgram>>> = withContext(Dispatchers.IO) {
        val allChannels = mutableListOf<Channel>()
        val epgMap = mutableMapOf<String, MutableList<EpgProgram>>()
        var autoNumber = 1

        for (source in sources) {
            try {
                when (source.type) {
                    SourceType.M3U_URL -> {
                        val content = fetchUrlText(source.url)
                        val parsed = parseM3u(content, source.id, autoNumber)
                        allChannels.addAll(parsed.first)
                        autoNumber += parsed.first.size
                        val tvgUrl = source.epgUrl.ifBlank { parsed.second }
                        if (tvgUrl.isNotBlank()) {
                            mergeEpg(epgMap, fetchAndParseXmltv(tvgUrl))
                        }
                    }
                    SourceType.M3U_LOCAL -> {
                        val content = readUriText(Uri.parse(source.url))
                        val parsed = parseM3u(content, source.id, autoNumber)
                        allChannels.addAll(parsed.first)
                        autoNumber += parsed.first.size
                        val tvgUrl = source.epgUrl.ifBlank { parsed.second }
                        if (tvgUrl.isNotBlank()) {
                            mergeEpg(epgMap, fetchAndParseXmltv(tvgUrl))
                        }
                    }
                    SourceType.XTREAM -> {
                        val channels = loadXtreamChannels(source, autoNumber)
                        allChannels.addAll(channels)
                        autoNumber += channels.size
                        val base = normalizeBaseUrl(source.url)
                        val xtreamEpg = "$base/xmltv.php?username=${enc(source.username)}&password=${enc(source.password)}"
                        val tvgUrl = source.epgUrl.ifBlank { xtreamEpg }
                        mergeEpg(epgMap, fetchAndParseXmltv(tvgUrl))
                    }
                    SourceType.STALKER_MAC -> {
                        val channels = loadStalkerChannels(source, autoNumber)
                        allChannels.addAll(channels)
                        autoNumber += channels.size
                        if (source.epgUrl.isNotBlank()) {
                            mergeEpg(epgMap, fetchAndParseXmltv(source.epgUrl))
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        for (ch in allChannels) {
            customNumbers[ch.id]?.let { customNum ->
                ch.number = customNum
            }
        }
        val sortedChannels = allChannels.sortedBy { it.number }
        Pair(sortedChannels, epgMap)
    }

    private fun parseM3u(
        raw: String,
        sourceId: String,
        startNum: Int
    ): Pair<List<Channel>, String> {
        val channels = mutableListOf<Channel>()
        var headerEpgUrl = ""
        val lines = raw.lines()
        var currentName = ""
        var currentGroup = "General"
        var currentLogo = ""
        var currentTvgId = ""
        var currentUserAgent = ""
        var currentReferer = ""
        var currentDrmScheme = ""
        var currentDrmLicense = ""
        var idx = startNum

        for (lineRaw in lines) {
            val line = lineRaw.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#EXTM3U", ignoreCase = true)) {
                headerEpgUrl = extractAttr(line, "x-tvg-url")
                    .ifBlank { extractAttr(line, "url-tvg") }
            } else if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                currentName = line.substringAfterLast(",").trim()
                currentGroup = extractAttr(line, "group-title").ifBlank { "General" }
                currentLogo = extractAttr(line, "tvg-logo")
                currentTvgId = extractAttr(line, "tvg-id").ifBlank { currentName }
                val ua = extractAttr(line, "user-agent")
                if (ua.isNotBlank()) currentUserAgent = ua
                val ref = extractAttr(line, "referer")
                if (ref.isNotBlank()) currentReferer = ref
            } else if (line.startsWith("#EXTVLCOPT:", ignoreCase = true)) {
                val opt = line.substringAfter(":")
                if (opt.startsWith("http-user-agent=", ignoreCase = true)) {
                    currentUserAgent = opt.substringAfter("=")
                } else if (opt.startsWith("http-referrer=", ignoreCase = true)) {
                    currentReferer = opt.substringAfter("=")
                }
            } else if (line.startsWith("#KODIPROP:", ignoreCase = true)) {
                val prop = line.substringAfter(":")
                if (prop.startsWith("inputstream.adaptive.license_type=", ignoreCase = true)) {
                    currentDrmScheme = prop.substringAfter("=").trim()
                } else if (prop.startsWith("inputstream.adaptive.license_key=", ignoreCase = true)) {
                    currentDrmLicense = prop.substringAfter("=").trim()
                }
            } else if (!line.startsWith("#")) {
                var cleanUrl = line
                if (line.contains("|")) {
                    cleanUrl = line.substringBefore("|")
                    val params = line.substringAfter("|").split("&")
                    for (p in params) {
                        val kv = p.split("=", limit = 2)
                        if (kv.size == 2) {
                            if (kv[0].equals("User-Agent", true)) currentUserAgent = kv[1]
                            if (kv[0].equals("Referer", true)) currentReferer = kv[1]
                        }
                    }
                }

                val name = currentName.ifBlank { "Channel $idx" }
                val id = "${sourceId}_${name.hashCode()}_${cleanUrl.hashCode()}"
                channels.add(
                    Channel(
                        id = id,
                        number = idx++,
                        name = name,
                        streamUrl = cleanUrl,
                        category = currentGroup,
                        logoUrl = currentLogo,
                        epgChannelId = currentTvgId,
                        userAgent = currentUserAgent,
                        referer = currentReferer,
                        drmScheme = currentDrmScheme,
                        drmLicenseUrl = currentDrmLicense
                    )
                )
                currentName = ""
                currentUserAgent = ""
                currentReferer = ""
                currentDrmScheme = ""
                currentDrmLicense = ""
            }
        }
        return Pair(channels, headerEpgUrl)
    }

    private fun loadXtreamChannels(source: PlaylistSource, startNum: Int): List<Channel> {
        val base = normalizeBaseUrl(source.url)
        val user = enc(source.username)
        val pass = enc(source.password)

        val catMap = mutableMapOf<String, String>()
        try {
            val catJson = fetchUrlText("$base/player_api.php?username=$user&password=$pass&action=get_live_categories")
            val catArr = JsonParser.parseString(catJson).asJsonArray
            for (el in catArr) {
                val obj = el.asJsonObject
                val cId = obj.get("category_id")?.asString ?: ""
                val cName = obj.get("category_name")?.asString ?: "Live TV"
                catMap[cId] = cName
            }
        } catch (_: Exception) {}

        val streamJson = fetchUrlText("$base/player_api.php?username=$user&password=$pass&action=get_live_streams")
        val streamArr = JsonParser.parseString(streamJson).asJsonArray
        val channels = mutableListOf<Channel>()
        var idx = startNum

        for (el in streamArr) {
            val obj = el.asJsonObject
            val streamId = obj.get("stream_id")?.asString ?: continue
            val name = obj.get("name")?.asString ?: "Channel $idx"
            val icon = obj.get("stream_icon")?.asString ?: ""
            val epgId = obj.get("epg_channel_id")?.asString ?: name
            val catId = obj.get("category_id")?.asString ?: ""
            val category = catMap[catId] ?: "Live TV"
            val streamUrl = "$base/live/${source.username}/${source.password}/$streamId.m3u8"

            channels.add(
                Channel(
                    id = "${source.id}_xtream_$streamId",
                    number = idx++,
                    name = name,
                    streamUrl = streamUrl,
                    category = category,
                    logoUrl = icon,
                    epgChannelId = epgId
                )
            )
        }
        return channels
    }

    private fun loadStalkerChannels(source: PlaylistSource, startNum: Int): List<Channel> {
        val base = normalizeBaseUrl(source.url)
        val mac = source.macAddress.trim()
        val encodedMac = enc(mac)
        val cookie = "mac=$encodedMac; stb_lang=en; timezone=Asia/Kolkata"

        val apiEndpoint = if (base.endsWith(".php")) base else "$base/portal.php"

        val handshakeUrl = "$apiEndpoint?type=stb&action=handshake&token=&JsHttpRequest=1-xml"
        val hsResp = fetchStalkerJson(handshakeUrl, cookie, "")
        val token = hsResp?.getAsJsonObject("js")?.get("token")?.asString ?: ""

        val profileUrl = "$apiEndpoint?type=stb&action=get_profile&JsHttpRequest=1-xml"
        fetchStalkerJson(profileUrl, cookie, token)

        val genreMap = mutableMapOf<String, String>()
        try {
            val genreUrl = "$apiEndpoint?type=itv&action=get_genres&JsHttpRequest=1-xml"
            val gResp = fetchStalkerJson(genreUrl, cookie, token)
            val gArr = gResp?.getAsJsonArray("js")
            if (gArr != null) {
                for (el in gArr) {
                    val obj = el.asJsonObject
                    genreMap[obj.get("id")?.asString ?: ""] = obj.get("title")?.asString ?: "TV"
                }
            }
        } catch (_: Exception) {}

        val chUrl = "$apiEndpoint?type=itv&action=get_all_channels&JsHttpRequest=1-xml"
        val chResp = fetchStalkerJson(chUrl, cookie, token)
        val dataArr = chResp?.getAsJsonObject("js")?.getAsJsonArray("data") ?: return emptyList()

        val channels = mutableListOf<Channel>()
        var idx = startNum
        for (el in dataArr) {
            val obj = el.asJsonObject
            val chId = obj.get("id")?.asString ?: continue
            val name = obj.get("name")?.asString ?: "Channel $idx"
            val cmd = obj.get("cmd")?.asString ?: continue
            val logo = obj.get("logo")?.asString ?: ""
            val genreId = obj.get("tv_genre_id")?.asString ?: ""
            val category = genreMap[genreId] ?: "Stalker TV"

            channels.add(
                Channel(
                    id = "${source.id}_stalker_$chId",
                    number = idx++,
                    name = name,
                    streamUrl = cmd,
                    category = category,
                    logoUrl = logo,
                    epgChannelId = chId,
                    isStalkerCmd = true,
                    portalUrl = apiEndpoint,
                    portalMac = mac,
                    portalToken = token
                )
            )
        }
        return channels
    }

    suspend fun resolveStalkerStreamUrl(channel: Channel): String = withContext(Dispatchers.IO) {
        if (!channel.isStalkerCmd) return@withContext channel.streamUrl
        try {
            val encodedMac = enc(channel.portalMac)
            val cookie = "mac=$encodedMac; stb_lang=en; timezone=Asia/Kolkata"
            val encodedCmd = enc(channel.streamUrl)
            val linkApi = "${channel.portalUrl}?type=itv&action=create_link&cmd=$encodedCmd&JsHttpRequest=1-xml"
            val resp = fetchStalkerJson(linkApi, cookie, channel.portalToken)
            var resolved = resp?.getAsJsonObject("js")?.get("cmd")?.asString ?: channel.streamUrl
            if (resolved.startsWith("ffmpeg ", ignoreCase = true)) {
                resolved = resolved.substring(7).trim()
            }
            resolved
        } catch (e: Exception) {
            e.printStackTrace()
            channel.streamUrl.removePrefix("ffmpeg ").trim()
        }
    }

    private fun fetchStalkerJson(url: String, cookie: String, token: String): JsonObject? {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 2 rev: 250 Safari/533.3")
            .header("X-User-Agent", "Model: MAG250; Link: WiFi")
            .header("Cookie", cookie)
        if (token.isNotBlank()) {
            builder.header("Authorization", "Bearer $token")
        }
        client.newCall(builder.build()).execute().use { resp ->
            val body = resp.body?.string() ?: return null
            return JsonParser.parseString(body).asJsonObject
        }
    }

    private fun fetchAndParseXmltv(epgUrl: String): Map<String, List<EpgProgram>> {
        val result = mutableMapOf<String, MutableList<EpgProgram>>()
        try {
            val xmlText = fetchUrlText(epgUrl)
            val factory = XmlPullParserFactory.newInstance()
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xmlText))

            val fmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
            val fmtNoTz = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }

            var eventType = parser.eventType
            var currentChannel = ""
            var currentStart = 0L
            var currentEnd = 0L
            var currentTitle = ""
            var currentDesc = ""
            var inProgramme = false

            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "programme" -> {
                                inProgramme = true
                                currentChannel = parser.getAttributeValue(null, "channel") ?: ""
                                currentStart = parseXmltvDate(parser.getAttributeValue(null, "start"), fmt, fmtNoTz)
                                currentEnd = parseXmltvDate(parser.getAttributeValue(null, "stop"), fmt, fmtNoTz)
                                currentTitle = ""
                                currentDesc = ""
                            }
                            "title" -> if (inProgramme) currentTitle = parser.nextText()
                            "desc" -> if (inProgramme) currentDesc = parser.nextText()
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "programme" && inProgramme && currentChannel.isNotBlank()) {
                            result.getOrPut(currentChannel) { mutableListOf() }.add(
                                EpgProgram(currentChannel, currentTitle, currentStart, currentEnd, currentDesc)
                            )
                            inProgramme = false
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (_: Exception) {}
        return result
    }

    private fun parseXmltvDate(raw: String?, fmt: SimpleDateFormat, fmtNoTz: SimpleDateFormat): Long {
        if (raw.isNullOrBlank()) return 0L
        return try {
            fmt.parse(raw)?.time ?: 0L
        } catch (_: Exception) {
            try {
                fmtNoTz.parse(raw.take(14))?.time ?: 0L
            } catch (_: Exception) { 0L }
        }
    }

    private fun mergeEpg(
        target: MutableMap<String, MutableList<EpgProgram>>,
        incoming: Map<String, List<EpgProgram>>
    ) {
        for ((k, v) in incoming) {
            target.getOrPut(k) { mutableListOf() }.addAll(v)
        }
    }

    private fun fetchUrlText(url: String): String {
        val req = Request.Builder()
            .url(url.trim())
            .header("User-Agent", defaultUserAgent)
            .build()
        client.newCall(req).execute().use { resp ->
            return resp.body?.string() ?: ""
        }
    }

    private fun readUriText(uri: Uri): String {
        val sb = StringBuilder()
        context.contentResolver.openInputStream(uri)?.use { input ->
            BufferedReader(InputStreamReader(input)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    sb.append(line).append("\n")
                }
            }
        }
        return sb.toString()
    }

    private fun extractAttr(line: String, attr: String): String {
        val pattern = "$attr=\"([^\"]*)\""
        val regex = Regex(pattern, RegexOption.IGNORE_CASE)
        return regex.find(line)?.groupValues?.getOrNull(1)?.trim() ?: ""
    }

    private fun normalizeBaseUrl(url: String): String {
        var clean = url.trim().removeSuffix("/")
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) {
            clean = "http://$clean"
        }
        return clean
    }

    private fun enc(value: String): String = URLEncoder.encode(value.trim(), "UTF-8")
}
