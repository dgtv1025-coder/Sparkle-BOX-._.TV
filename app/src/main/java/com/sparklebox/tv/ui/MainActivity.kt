package com.sparklebox.tv.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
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
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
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
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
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
        setContentView(R.layout.activity_main)
        hideSystemUI()

        prefs = PrefManager(this)
        engine = IptvEngine(this)

        bindViews()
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
                if (!prefs.showTvGuideDefault) {
                    guideOverlay.visibility = View.GONE
                }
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
            startExoPlayer(playableUrl, channel, retriedFallback = false)
        }
    }

    private fun startExoPlayer(rawUrl: String, channel: Channel, retriedFallback: Boolean) {
        player?.release()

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

        val ua = if (channel.isStalkerCmd) {
            customUa.ifBlank { "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 2 rev: 250 Safari/533.3" }
        } else {
            customUa.ifBlank { "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/533.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/533.36" }
        }

        val headers = mutableMapOf("User-Agent" to ua)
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

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()

        playerView.player = exo
        player = exo

        val mediaItemBuilder = MediaItem.Builder().setUri(cleanUrl)

        if (channel.drmScheme.contains("clearkey", ignoreCase = true) && channel.drmLicenseUrl.isNotBlank()) {
            mediaItemBuilder.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                    .setLicenseUri(channel.drmLicenseUrl)
                    .build()
            )
        } else if (channel.drmScheme.contains("widevine", ignoreCase = true) && channel.drmLicenseUrl.isNotBlank()) {
            mediaItemBuilder.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                    .setLicenseUri(channel.drmLicenseUrl)
                    .build()
            )
        }

        exo.setMediaItem(mediaItemBuilder.build())
        exo.playWhenReady = true
        exo.prepare()

        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (!retriedFallback && currentChannel?.id == channel.id) {
                    val altUrl = when {
                        cleanUrl.endsWith(".m3u8", ignoreCase = true) ->
                            cleanUrl.dropLast(5) + ".ts"
                        cleanUrl.endsWith(".ts", ignoreCase = true) ->
                            cleanUrl.dropLast(3) + ".m3u8"
                        else -> ""
                    }
                    if (altUrl.isNotBlank()) {
                        startExoPlayer(altUrl, channel, retriedFallback = true)
                        return
                    }
                }
                Toast.makeText(
                    this@MainActivity,
                    "Stream error (${error.errorCodeName}): Server rejected stream",
                    Toast.LENGTH_SHORT
                ).show()
            }
        })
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
  
