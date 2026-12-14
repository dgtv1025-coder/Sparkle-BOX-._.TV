package com.sparklebox.tv.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sparklebox.tv.R
import com.sparklebox.tv.model.Channel
import com.sparklebox.tv.model.EpgProgram
import com.sparklebox.tv.model.PlaylistSource
import com.sparklebox.tv.model.SourceType
import com.sparklebox.tv.network.IptvEngine
import com.sparklebox.tv.storage.PrefManager
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: PrefManager
    private lateinit var engine: IptvEngine
    private var player: ExoPlayer? = null
    private var playerListener: Player.Listener? = null

    private lateinit var playerView: PlayerView
    private lateinit var dthInfoBar: View
    private lateinit var tvDateTime: TextView
    private lateinit var tvInfoChannelNumber: TextView
    private lateinit var tvInfoChannelName: TextView
    private lateinit var tvCurrentProgram: TextView
    private lateinit var tvCurrentProgramTime: TextView
    private lateinit var tvNextProgram: TextView
    private lateinit var tvNextProgramTime: TextView
    private lateinit var epgProgressBar: ProgressBar
    private lateinit var tvNumberInputOverlay: TextView

    private lateinit var guideOverlay: View
    private lateinit var rvChannels: RecyclerView
    private lateinit var channelAdapter: ChannelAdapter
    private lateinit var tvCategoryHeader: TextView

    private var allChannels: List<Channel> = emptyList()
    private var filteredChannels: List<Channel> = emptyList()
    private var categories: List<String> = listOf("All Channels")
    private var currentCategoryIndex = 0
    private var epgData: Map<String, List<EpgProgram>> = emptyMap()
    private var currentChannel: Channel? = null

    private val handler = Handler(Looper.getMainLooper())
    private var typedNumberBuffer = ""
    private var pendingLocalFileUri: String = ""

    private val sharedHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val hideInfoBarRunnable = Runnable {
        dthInfoBar.visibility = View.GONE
    }

    private val commitTypedNumberRunnable = Runnable {
        val targetNum = typedNumberBuffer.toIntOrNull()
        typedNumberBuffer = ""
        tvNumberInputOverlay.visibility = View.GONE
        if (targetNum != null) {
            val match = allChannels.find { it.number == targetNum }
            if (match != null) {
                playChannel(match)
            } else {
                Toast.makeText(this, "Channel $targetNum not found", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val clockRunnable = object : Runnable {
        override fun run() {
            val sdf = SimpleDateFormat("EEE dd MMM hh:mm a", Locale.getDefault())
            tvDateTime.text = sdf.format(Date())
            handler.postDelayed(this, 15000)
        }
    }

    private val m3uFilePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            pendingLocalFileUri = uri.toString()
            Toast.makeText(this, "M3U file selected!", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawableResource(android.R.color.black)
        setContentView(R.layout.activity_main)
        hideSystemUI()

        prefs = PrefManager(this)
        engine = IptvEngine(this)

        bindViews()
        guideOverlay.visibility = View.GONE
        dthInfoBar.visibility = View.GONE
        setupChannelList()
        handler.post(clockRunnable)

        val playlists = prefs.getPlaylists()
        if (playlists.isEmpty()) {
            showAddPlaylistDialog(isFirstRun = true)
        } else {
            val cached = prefs.getChannels()
            if (cached.isNotEmpty()) {
                applyLoadedChannels(cached, emptyMap(), autoStartPlayback = true)
            }
            refreshAllPlaylists(autoStartPlayback = cached.isEmpty())
        }
    }

    private fun bindViews() {
        playerView = findViewById(R.id.playerView)
        dthInfoBar = findViewById(R.id.dthInfoBar)
        tvDateTime = findViewById(R.id.tvDateTime)
        tvInfoChannelNumber = findViewById(R.id.tvInfoChannelNumber)
        tvInfoChannelName = findViewById(R.id.tvInfoChannelName)
        tvCurrentProgram = findViewById(R.id.tvCurrentProgram)
        tvCurrentProgramTime = findViewById(R.id.tvCurrentProgramTime)
        tvNextProgram = findViewById(R.id.tvNextProgram)
        tvNextProgramTime = findViewById(R.id.tvNextProgramTime)
        epgProgressBar = findViewById(R.id.epgProgressBar)
        tvNumberInputOverlay = findViewById(R.id.tvNumberInputOverlay)

        guideOverlay = findViewById(R.id.guideOverlay)
        rvChannels = findViewById(R.id.rvChannels)
        tvCategoryHeader = findViewById(R.id.tvCategoryHeader)

        playerView.setOnClickListener {
            if (guideOverlay.visibility == View.VISIBLE) {
                guideOverlay.visibility = View.GONE
            } else {
                toggleDthInfoBar()
            }
        }

        findViewById<View>(R.id.btnOpenGuide).setOnClickListener {
            toggleTvGuide()
        }

        findViewById<View>(R.id.btnOpenSettings).setOnClickListener {
            showSettingsDialog()
        }

        findViewById<View>(R.id.btnPrevGenre).setOnClickListener {
            switchCategory(-1)
        }

        findViewById<View>(R.id.btnNextGenre).setOnClickListener {
            switchCategory(1)
        }
    }

    private fun setupChannelList() {
        channelAdapter = ChannelAdapter(
            channels = emptyList(),
            activeChannelId = "",
            onChannelClick = { ch ->
                playChannel(ch)
                guideOverlay.visibility = View.GONE
            },
            onChannelLongClick = { ch ->
                showEditChannelNumberDialog(ch)
            }
        )
        rvChannels.layoutManager = LinearLayoutManager(this)
        rvChannels.adapter = channelAdapter
    }

    private fun refreshAllPlaylists(autoStartPlayback: Boolean) {
        val sources = prefs.getPlaylists()
        if (sources.isEmpty()) return

        Toast.makeText(this, "Syncing playlists & EPG...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val (channels, epg) = engine.loadAllPlaylists(sources, prefs.getCustomNumbers())
            if (channels.isNotEmpty()) {
                prefs.saveChannels(channels)
                applyLoadedChannels(channels, epg, autoStartPlayback)
            } else {
                Toast.makeText(this@MainActivity, "No channels found. Check playlist URL/credentials.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun applyLoadedChannels(
        channels: List<Channel>,
        epg: Map<String, List<EpgProgram>>,
        autoStartPlayback: Boolean
    ) {
        allChannels = channels
        if (epg.isNotEmpty()) epgData = epg

        val cats = mutableListOf("All Channels")
        cats.addAll(channels.map { it.category }.distinct())
        categories = cats
        currentCategoryIndex = 0
        filteredChannels = allChannels

        channelAdapter.updateList(filteredChannels, currentChannel?.id ?: "")
        guideOverlay.visibility = if (prefs.showTvGuideDefault) View.VISIBLE else View.GONE

        if (autoStartPlayback && allChannels.isNotEmpty()) {
            val startupChannel = determineStartupChannel()
            playChannel(startupChannel)
        }
    }

    private fun determineStartupChannel(): Channel {
        val targetId = if (prefs.startupMode == "SELECTED_CHANNEL") {
            prefs.selectedStartupChannelId
        } else {
            prefs.lastWatchedChannelId
        }
        return allChannels.find { it.id == targetId } ?: allChannels.first()
    }

    private fun playChannel(channel: Channel) {
        currentChannel = channel
        prefs.lastWatchedChannelId = channel.id
        channelAdapter.updateList(filteredChannels, channel.id)

        updateDthInfoBar(channel)
        showDthInfoBarTemporarily()

        lifecycleScope.launch {
            val playableUrl = if (channel.isStalkerCmd) {
                engine.resolveStalkerStreamUrl(channel)
            } else {
                channel.streamUrl
            }
            startExoPlayer(playableUrl, channel, attempt = 0)
        }
    }

    private fun detectStrictMimeType(url: String): String? {
        val lower = url.substringBefore("|").substringBefore("?").lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
            lower.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            lower.endsWith(".ts") -> MimeTypes.VIDEO_MP2T
            lower.endsWith(".mp4") -> MimeTypes.VIDEO_MP4
            else -> null
        }
    }

    private fun buildRetryCandidates(cleanUrl: String): List<Pair<String, String?>> {
        val candidates = mutableListOf<Pair<String, String?>>()
        val basePart = cleanUrl.substringBefore("?")
        val queryPart = if (cleanUrl.contains("?")) "?" + cleanUrl.substringAfter("?") else ""

        candidates.add(cleanUrl to detectStrictMimeType(cleanUrl))

        if (basePart.endsWith(".m3u8", ignoreCase = true)) {
            val tsUrl = basePart.dropLast(5) + ".ts" + queryPart
            candidates.add(tsUrl to MimeTypes.VIDEO_MP2T)
        } else if (basePart.endsWith(".ts", ignoreCase = true)) {
            val hlsUrl = basePart.dropLast(3) + ".m3u8" + queryPart
            candidates.add(hlsUrl to MimeTypes.APPLICATION_M3U8)
        }
        return candidates
    }

    private fun hexToBase64Url(hex: String): String {
        val cleanHex = hex.trim().replace("-", "")
        val bytes = ByteArray(cleanHex.length / 2)
        for (i in bytes.indices) {
            bytes[i] = cleanHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun buildClearKeyJwkJson(licenseKeyRaw: String): ByteArray? {
        val trimmed = licenseKeyRaw.trim()
        if (trimmed.startsWith("{")) return trimmed.toByteArray(Charsets.UTF_8)

        val parts = trimmed.split(":")
        if (parts.size != 2) return null

        val kidB64 = if (parts[0].matches(Regex("[0-9a-fA-F]{32}"))) hexToBase64Url(parts[0]) else parts[0].trim()
        val keyB64 = if (parts[1].matches(Regex("[0-9a-fA-F]{32}"))) hexToBase64Url(parts[1]) else parts[1].trim()

        val keyObj = JSONObject().apply {
            put("kty", "oct")
            put("k", keyB64)
            put("kid", kidB64)
        }
        val root = JSONObject().apply {
            put("keys", JSONArray().put(keyObj))
            put("type", "temporary")
        }
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    private fun buildDrmProvider(
        channel: Channel,
        httpFactory: OkHttpDataSource.Factory
    ): DrmSessionManagerProvider? {
        val scheme = channel.drmScheme.trim().lowercase(Locale.ROOT)
        val license = channel.drmLicenseUrl.trim()
        if (scheme.isBlank() && license.isBlank()) return null

        val uuid = when {
            scheme.contains("clearkey") || (!license.startsWith("http", true) && license.contains(":")) -> C.CLEARKEY_UUID
            scheme.contains("widevine") -> C.WIDEVINE_UUID
            else -> C.CLEARKEY_UUID
        }

        if (uuid == C.CLEARKEY_UUID && !license.startsWith("http", true)) {
            val jwkBytes = buildClearKeyJwkJson(license)
            if (jwkBytes != null) {
                val callback = LocalMediaDrmCallback(jwkBytes)
                val manager = DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, androidx.media3.exoplayer.drm.FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .build(callback)
                return DrmSessionManagerProvider { manager }
            }
        }

        if (license.startsWith("http", true)) {
            val callback = HttpMediaDrmCallback(license, httpFactory)
            val manager = DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(uuid, androidx.media3.exoplayer.drm.FrameworkMediaDrm.DEFAULT_PROVIDER)
                .build(callback)
            return DrmSessionManagerProvider { manager }
        }

        return null
    }

    private fun startExoPlayer(rawUrl: String, channel: Channel, attempt: Int) {
        player?.let { existing ->
            playerListener?.let { existing.removeListener(it) }
            existing.release()
        }
        player = null
        playerListener = null

        var cleanUrl = rawUrl.trim()
        var customUa = channel.userAgent
        var customReferer = channel.referer
        var customCookie = ""

        if (cleanUrl.contains("|")) {
            val parts = cleanUrl.split("|", limit = 2)
            cleanUrl = parts[0].trim()
            val params = parts[1].split("&")
            for (p in params) {
                val kv = p.split("=", limit = 2)
                if (kv.size == 2) {
                    when (kv[0].trim().lowercase(Locale.ROOT)) {
                        "user-agent", "http-user-agent" -> customUa = kv[1].trim()
                        "referer", "http-referer", "referrer" -> customReferer = kv[1].trim()
                        "cookie" -> customCookie = kv[1].trim()
                    }
                }
            }
        }

        if (cleanUrl.isBlank()) {
            Toast.makeText(this, "Empty stream URL", Toast.LENGTH_SHORT).show()
            return
        }

        val retryList = buildRetryCandidates(cleanUrl)
        val (targetUrl, mimeType) = if (attempt == 0) {
            cleanUrl to detectStrictMimeType(cleanUrl)
        } else {
            val idx = attempt - 1
            if (idx < retryList.size) retryList[idx] else cleanUrl to null
        }

        val ua = when {
            attempt == 1 -> "VLC/3.0.20 LibVLC/3.0.20"
            channel.isStalkerCmd -> customUa.ifBlank {
                "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 2 rev: 250 Safari/533.3"
            }
            else -> customUa.ifBlank {
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
            }
        }

        val headers = mutableMapOf(
            "User-Agent" to ua,
            "Accept" to "*/*",
            "Connection" to "keep-alive"
        )
        if (customReferer.isNotBlank()) {
            headers["Referer"] = customReferer
        }
        if (channel.isStalkerCmd && channel.portalMac.isNotBlank()) {
            val encMac = URLEncoder.encode(channel.portalMac.trim(), "UTF-8")
            val stalkerCookie = "mac=$encMac; stb_lang=en; timezone=Asia/Kolkata"
            headers["Cookie"] = if (customCookie.isNotBlank()) "$stalkerCookie; $customCookie" else stalkerCookie
            headers["X-User-Agent"] = "Model: MAG250; Link: WiFi"
            if (channel.portalToken.isNotBlank()) {
                headers["Authorization"] = "Bearer ${channel.portalToken}"
            }
        } else if (customCookie.isNotBlank()) {
            headers["Cookie"] = customCookie
        }

        val httpFactory = OkHttpDataSource.Factory(sharedHttpClient)
            .setDefaultRequestProperties(headers)
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)

        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)

        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(4000, 15000, 1000, 2000)
            .build()

        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
        buildDrmProvider(channel, httpFactory)?.let { drmProvider ->
            mediaSourceFactory.setDrmSessionManagerProvider(drmProvider)
        }

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build()

        playerView.player = exo
        player = exo

        val mediaItemBuilder = MediaItem.Builder().setUri(targetUrl)
        if (mimeType != null) {
            mediaItemBuilder.setMimeType(mimeType)
        }

        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (currentChannel?.id == channel.id && attempt < retryList.size) {
                    startExoPlayer(rawUrl, channel, attempt = attempt + 1)
                    return
                }
                Toast.makeText(
                    this@MainActivity,
                    "Stream error (${error.errorCodeName} / ${error.errorCode})",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        playerListener = listener
        exo.addListener(listener)

        exo.setMediaItem(mediaItemBuilder.build())        exo.playWhenReady = true
        exo.prepare()
    }

    private fun updateDthInfoBar(channel: Channel) {
        tvInfoChannelNumber.text = channel.number.toString()
        tvInfoChannelName.text = channel.name

        val now = System.currentTimeMillis()
        val programs = epgData[channel.epgChannelId] ?: emptyList()
        val currentProg = programs.find { now in it.startTimeMillis..it.endTimeMillis }
        val nextProg = programs.filter { it.startTimeMillis > now }.minByOrNull { it.startTimeMillis }

        val timeFmt = SimpleDateFormat("hh:mm a", Locale.getDefault())

        if (currentProg != null) {
            tvCurrentProgram.text = currentProg.title
            tvCurrentProgramTime.text = "${timeFmt.format(Date(currentProg.startTimeMillis))} - ${timeFmt.format(Date(currentProg.endTimeMillis))}"
            val total = (currentProg.endTimeMillis - currentProg.startTimeMillis).coerceAtLeast(1)
            val elapsed = (now - currentProg.startTimeMillis).coerceIn(0, total)
            epgProgressBar.progress = ((elapsed * 100) / total).toInt()
        } else {
            tvCurrentProgram.text = "${channel.name} Live"
            tvCurrentProgramTime.text = "Now Playing"
            epgProgressBar.progress = 50
        }

        if (nextProg != null) {
            tvNextProgram.text = nextProg.title
            tvNextProgramTime.text = "${timeFmt.format(Date(nextProg.startTimeMillis))} - ${timeFmt.format(Date(nextProg.endTimeMillis))}"
        } else {
            tvNextProgram.text = "Up Next: ${channel.category}"
            tvNextProgramTime.text = "--:--"
        }
    }

    private fun showDthInfoBarTemporarily() {
        dthInfoBar.visibility = View.VISIBLE
        handler.removeCallbacks(hideInfoBarRunnable)
        handler.postDelayed(hideInfoBarRunnable, 6000)
    }

    private fun toggleDthInfoBar() {
        if (dthInfoBar.visibility == View.VISIBLE) {
            dthInfoBar.visibility = View.GONE
        } else {
            showDthInfoBarTemporarily()
        }
    }

    private fun toggleTvGuide() {
        guideOverlay.visibility = if (guideOverlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (guideOverlay.visibility == View.VISIBLE) {
            rvChannels.requestFocus()
        }
    }

    private fun switchCategory(delta: Int) {
        if (categories.isEmpty()) return
        currentCategoryIndex = (currentCategoryIndex + delta + categories.size) % categories.size
        val selectedCat = categories[currentCategoryIndex]
        tvCategoryHeader.text = selectedCat
        filteredChannels = if (selectedCat == "All Channels") {
            allChannels
        } else {
            allChannels.filter { it.category.equals(selectedCat, ignoreCase = true) }
        }
        channelAdapter.updateList(filteredChannels, currentChannel?.id ?: "")
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            val digit = keyCode - KeyEvent.KEYCODE_0
            typedNumberBuffer += digit.toString()
            tvNumberInputOverlay.text = typedNumberBuffer
            tvNumberInputOverlay.visibility = View.VISIBLE
            handler.removeCallbacks(commitTypedNumberRunnable)
            handler.postDelayed(commitTypedNumberRunnable, 1500)
            return true
        }

        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_DPAD_UP -> {
                if (guideOverlay.visibility != View.VISIBLE && allChannels.isNotEmpty()) {
                    zapChannel(1)
                    return true
                }
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (guideOverlay.visibility != View.VISIBLE && allChannels.isNotEmpty()) {
                    zapChannel(-1)
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (guideOverlay.visibility == View.VISIBLE) {
                    switchCategory(-1)
                    return true
                } else {
                    zapChannel(-1)
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (guideOverlay.visibility == View.VISIBLE) {
                    switchCategory(1)
                    return true
                } else {
                    zapChannel(1)
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (typedNumberBuffer.isNotEmpty()) {
                    handler.removeCallbacks(commitTypedNumberRunnable)
                    commitTypedNumberRunnable.run()
                    return true
                }
                if (guideOverlay.visibility != View.VISIBLE) {
                    toggleTvGuide()
                    return true
                }
            }
            KeyEvent.KEYCODE_INFO -> {
                showDthInfoBarTemporarily()
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                showSettingsDialog()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (guideOverlay.visibility == View.VISIBLE) {
                    guideOverlay.visibility = View.GONE
                    return true
                }
                if (dthInfoBar.visibility == View.VISIBLE) {
                    dthInfoBar.visibility = View.GONE
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun zapChannel(step: Int) {
        if (allChannels.isEmpty()) return
        val currentIdx = allChannels.indexOfFirst { it.id == currentChannel?.id }.coerceAtLeast(0)
        val nextIdx = (currentIdx + step + allChannels.size) % allChannels.size
        playChannel(allChannels[nextIdx])
    }

    private fun showEditChannelNumberDialog(channel: Channel) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(channel.number.toString())
            setSelection(text.length)
        }

        AlertDialog.Builder(this)
            .setTitle("Edit Channel Number: ${channel.name}")
            .setMessage("Enter custom channel number (e.g., 101):")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val newNum = input.text.toString().toIntOrNull()
                if (newNum != null && newNum > 0) {
                    prefs.setCustomChannelNumber(channel.id, newNum)
                    channel.number = newNum
                    allChannels = allChannels.sortedBy { it.number }
                    switchCategory(0)
                    if (currentChannel?.id == channel.id) {
                        updateDthInfoBar(channel)
                    }
                    Toast.makeText(this, "${channel.name} set to Ch $newNum", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSettingsDialog() {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val switchGuide = dialogView.findViewById<SwitchCompat>(R.id.switchShowGuide)
        val rbLastWatched = dialogView.findViewById<RadioButton>(R.id.rbLastWatched)
        val rbSelectedChannel = dialogView.findViewById<RadioButton>(R.id.rbSelectedChannel)
        val btnSetCurrentStartup = dialogView.findViewById<Button>(R.id.btnSetCurrentAsStartup)
        val btnManagePlaylists = dialogView.findViewById<Button>(R.id.btnManagePlaylists)
        val btnRefreshPlaylists = dialogView.findViewById<Button>(R.id.btnRefreshPlaylists)

        switchGuide.isChecked = prefs.showTvGuideDefault
        if (prefs.startupMode == "SELECTED_CHANNEL") {
            rbSelectedChannel.isChecked = true
        } else {
            rbLastWatched.isChecked = true
        }

        val currentName = currentChannel?.name ?: "None"
        btnSetCurrentStartup.text = "Set Current ($currentName) as Startup Channel"

        val dialog = AlertDialog.Builder(this)
            .setTitle("SparkleBox TV Settings")
            .setView(dialogView)
            .setPositiveButton("Save & Close") { _, _ ->
                prefs.showTvGuideDefault = switchGuide.isChecked
                prefs.startupMode = if (rbSelectedChannel.isChecked) "SELECTED_CHANNEL" else "LAST_WATCHED"
                guideOverlay.visibility = if (prefs.showTvGuideDefault) View.VISIBLE else View.GONE
            }
            .create()

        btnSetCurrentStartup.setOnClickListener {
            currentChannel?.let {
                prefs.selectedStartupChannelId = it.id
                prefs.startupMode = "SELECTED_CHANNEL"
                rbSelectedChannel.isChecked = true
                Toast.makeText(this, "Startup channel set to ${it.number} ${it.name}", Toast.LENGTH_SHORT).show()
            }
        }

        btnManagePlaylists.setOnClickListener {
            dialog.dismiss()
            showManagePlaylistsDialog()
        }

        btnRefreshPlaylists.setOnClickListener {
            dialog.dismiss()
            refreshAllPlaylists(autoStartPlayback = false)
        }

        dialog.show()
    }

    private fun showManagePlaylistsDialog() {
        val list = prefs.getPlaylists()
        val names = list.map { "${it.name} (${it.type.name})" }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Manage Playlists (${list.size})")
            .setItems(names) { _, which ->
                val selected = list[which]
                AlertDialog.Builder(this)
                    .setTitle("Delete ${selected.name}?")
                    .setPositiveButton("Delete") { _, _ ->
                        prefs.removePlaylist(selected.id)
                        refreshAllPlaylists(autoStartPlayback = true)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setPositiveButton("+ Add New Playlist") { _, _ ->
                showAddPlaylistDialog(isFirstRun = false)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showAddPlaylistDialog(isFirstRun: Boolean) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_playlist, null)
        val rgType = view.findViewById<RadioGroup>(R.id.rgSourceType)
        val etName = view.findViewById<EditText>(R.id.etPlaylistName)
        val etUrl = view.findViewById<EditText>(R.id.etServerUrl)
        val layoutXtream = view.findViewById<LinearLayout>(R.id.layoutXtreamFields)
        val etUser = view.findViewById<EditText>(R.id.etUsername)
        val etPass = view.findViewById<EditText>(R.id.etPassword)
        val etMac = view.findViewById<EditText>(R.id.etMacAddress)
        val etEpg = view.findViewById<EditText>(R.id.etEpgUrl)
        val btnPickFile = view.findViewById<Button>(R.id.btnPickM3uFile)

        rgType.setOnCheckedChangeListener { _, checkedId ->
            etUrl.visibility = if (checkedId == R.id.rbM3uFile) View.GONE else View.VISIBLE
            btnPickFile.visibility = if (checkedId == R.id.rbM3uFile) View.VISIBLE else View.GONE
            layoutXtream.visibility = if (checkedId == R.id.rbXtream) View.VISIBLE else View.GONE
            etMac.visibility = if (checkedId == R.id.rbStalker) View.VISIBLE else View.GONE
        }

        btnPickFile.setOnClickListener {
            m3uFilePicker.launch(arrayOf("*/*"))
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isFirstRun) "Welcome to SparkleBox TV — Add Playlist" else "Add Playlist / Portal")
            .setView(view)
            .setCancelable(!isFirstRun)
            .setPositiveButton("Load Channels", null)
            .apply {
                if (!isFirstRun) setNegativeButton("Cancel", null)
            }
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val type = when (rgType.checkedRadioButtonId) {
                    R.id.rbM3uFile -> SourceType.M3U_LOCAL
                    R.id.rbXtream -> SourceType.XTREAM
                    R.id.rbStalker -> SourceType.STALKER_MAC
                    else -> SourceType.M3U_URL
                }

                val name = etName.text.toString().trim().ifBlank { "My Playlist" }
                val finalUrl = if (type == SourceType.M3U_LOCAL) pendingLocalFileUri else etUrl.text.toString().trim()

                if (finalUrl.isBlank()) {
                    Toast.makeText(this, "Please enter URL or pick M3U file", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                val source = PlaylistSource(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    type = type,
                    url = finalUrl,
                    username = etUser.text.toString().trim(),
                    password = etPass.text.toString().trim(),
                    macAddress = etMac.text.toString().trim(),
                    epgUrl = etEpg.text.toString().trim()
                )

                prefs.addPlaylist(source)
                dialog.dismiss()
                refreshAllPlaylists(autoStartPlayback = true)
            }
        }
        dialog.show()
    }

    private fun hideSystemUI() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        player?.let { existing ->
            playerListener?.let { existing.removeListener(it) }
            existing.release()
        }
        player = null
    }
}
