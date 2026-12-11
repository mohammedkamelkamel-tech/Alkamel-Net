package com.alkamel.network

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory

@OptIn(UnstableApi::class)
class HdPlayerOverlay(
    private val activity: Activity,
    private val onExternalPlayerRequested: (url: String, packageName: String) -> Unit,
    private val onOpenFhdRequested: (url: String) -> Unit = {},
    private val onClosed: () -> Unit
) {

    data class LiveChannel(
        val name: String,
        val url: String,
        val protocolLabel: String
    )

    companion object {
        const val HD_STREAM_URL = "http://10.10.10.10:8888/live/index.m3u8"
        const val FHD_PORTAL_URL = "http://10.10.10.10:9999/"
        private const val MAX_VOLUME_PERCENT = 300
        private const val MAX_BOOST_GAIN_MB = 2200

        val CHANNELS: List<LiveChannel> = listOf(
            LiveChannel("قناة HD", "http://10.10.10.10:8888/live/index.m3u8", "HD · HLS"),
            LiveChannel("القناة 1", "http://30.30.30.30:8080/live/livestream_main.flv", "FLV"),
            LiveChannel("القناة 2", "http://30.30.30.30:8080/live2/livestream_main.flv", "FLV"),
            LiveChannel("القناة 3", "http://30.30.30.30:8080/live3/livestream_main.flv", "FLV"),
            LiveChannel("القناة 4", "http://30.30.30.30:8080/live4/livestream_main.flv", "FLV"),
            LiveChannel("القناة 5", "http://30.30.30.30:8080/live5/livestream_main.flv", "FLV"),
            LiveChannel("القناة 6", "http://30.30.30.30:8080/live6/livestream_main.flv", "FLV"),
            LiveChannel("القناة 7", "http://30.30.30.30:8080/live7/livestream_main.flv", "FLV"),
            LiveChannel("القناة 8", "http://30.10.10.10:88/tmp_hls/livestream1/index.m3u8", "HLS"),
            LiveChannel("القناة 9", "http://30.10.10.10:88/tmp_hls/livestream2/index.m3u8", "HLS"),
            LiveChannel("القناة 10", "http://30.10.10.10:88/tmp_hls/livestream3/index.m3u8", "HLS"),
            LiveChannel("القناة 11", "http://30.10.10.10:88/tmp_hls/livestream4/index.m3u8", "HLS"),
            LiveChannel("القناة 12", "http://30.10.10.10:88/tmp_hls/livestream3/index.m3u8", "HLS"),
            LiveChannel("القناة 13", "http://30.10.10.10:88/tmp_hls/livestream4/index.m3u8", "HLS"),
        )

        val ALLOWED_STREAM_URLS: Set<String> = CHANNELS.mapTo(LinkedHashSet()) { it.url }
    }

    val rootView: FrameLayout
    private val playerCanvas: FrameLayout
    private val portraitShell: LinearLayout
    private val normalTopBar: LinearLayout
    private val normalTopDivider: View
    private val titleText: TextView
    private val statusBadge: TextView
    private val expandButton: Button
    private val stageContainer: FrameLayout
    private val textureView: TextureView
    private val loadingOverlay: LinearLayout
    private val loadingText: TextView
    private val errorOverlay: LinearLayout
    private val errorTitle: TextView
    private val errorText: TextView

    // Portrait lower area (scrollable in multi-channel mode, docked in HD mode)
    private val portraitDeckScroll: ScrollView
    private val normalControlDeck: LinearLayout
    private val activeChannelBanner: TextView
    private val playPauseButton: Button
    private val aspectButton: Button
    private val volumeLabel: TextView
    private val volumeSeekBar: SeekBar
    private val presetMuteBtn: Button
    private val preset100Btn: Button
    private val preset150Btn: Button
    private val preset200Btn: Button
    private val preset300Btn: Button
    private val fhdBannerButton: LinearLayout
    private val channelGridHeader: LinearLayout
    private val channelGridContainer: LinearLayout
    private val channelButtons = ArrayList<LinearLayout>()
    private val channelTitleViews = ArrayList<TextView>()
    private val channelSubViews = ArrayList<TextView>()

    // Horizontal expanded overlay HUD (never squeezes the video, never rotates the Activity)
    private val cinemaTopBar: LinearLayout
    private val cinemaTitleText: TextView
    private val cinemaStatusBadge: TextView
    private val cinemaPrevChBtn: Button
    private val cinemaNextChBtn: Button
    private val cinemaAspectBtn: Button
    private val cinemaBottomBar: LinearLayout
    private val cinemaPlayPauseBtn: Button
    private val cinemaMuteBtn: Button
    private val cinemaVolumeSeekBar: SeekBar
    private val cinemaVolumeLabel: TextView
    private val cinemaPreset150Btn: Button
    private val cinemaPreset200Btn: Button
    private val cinemaPreset300Btn: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var exoPlayer: ExoPlayer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null

    private var multiChannelMode = false
    private var currentChannelIndex = 0
    private var currentStreamUrl = HD_STREAM_URL
    private var currentChannelName = CHANNELS[0].name
    private var isStreamReady = false
    private var userPaused = false
    private var fillMode = false
    private var horizontalExpanded = false
    private var cinemaHudVisible = true
    private var videoWidth = 16
    private var videoHeight = 9
    private var currentVolumePercent = 100
    private var lastNonZeroVolume = 100
    private var retryDelayMs = 2500L
    private var lastCanvasW = 0
    private var lastCanvasH = 0
    private var lastAppliedCinemaMode: Boolean? = null
    private var lastAppliedRotated: Boolean? = null
    private var lastAppliedMultiChannel: Boolean? = null

    private val retryRunnable = Runnable {
        if (isVisible() && !userPaused) {
            playCurrentStream()
        }
    }

    private val loadingTimeoutRunnable = Runnable {
        if (isVisible() && !isStreamReady && !userPaused) {
            showError(
                "استغرق الاتصال بقناة «$currentChannelName» وقتاً طويلاً.\n" +
                    "تحقق من الاتصال بشبكة الكامل ثم اضغط إعادة الاتصال أو اختر قناة أخرى أو VLC / MX Player."
            )
            updateStatus("● تعذر الاتصال", Color.rgb(255, 120, 120))
        }
    }

    private val httpDataSourceFactory by lazy {
        DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(12_000)
            .setUserAgent("AlkamelNetPlayer/2.0 (Android)")
    }

    private val extractorsFactory by lazy {
        DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(false)
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    if (!userPaused) {
                        showLoading("جاري تشغيل $currentChannelName…")
                        updateStatus("● جاري التحميل...", Color.rgb(255, 198, 92))
                    }
                }
                Player.STATE_READY -> {
                    mainHandler.removeCallbacks(loadingTimeoutRunnable)
                    isStreamReady = true
                    retryDelayMs = 2500L
                    exoPlayer?.let { attachLoudnessEnhancer(it.audioSessionId) }
                    applyVolumeToPlayer()
                    if (!userPaused && isVisible()) {
                        hideLoading()
                        showErrorHidden()
                        updateStatus("🔴 مباشر · يعمل الآن", Color.rgb(90, 240, 178))
                    }
                    updatePlayPauseButton()
                    updateVideoLayout()
                }
                Player.STATE_ENDED -> {
                    isStreamReady = false
                    if (isVisible() && !userPaused) {
                        updateStatus("● إعادة ربط البث...", Color.rgb(255, 198, 92))
                        mainHandler.removeCallbacks(retryRunnable)
                        mainHandler.postDelayed(retryRunnable, 1500L)
                    }
                }
                Player.STATE_IDLE -> Unit
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                hideLoading()
                showErrorHidden()
                updateStatus("🔴 مباشر · يعمل الآن", Color.rgb(90, 240, 178))
            }
            updatePlayPauseButton()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                videoWidth = videoSize.width
                videoHeight = videoSize.height
                updateVideoLayout()
            }
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            attachLoudnessEnhancer(audioSessionId)
            applyVolumeToPlayer()
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w("AlkamelNet", "Live ExoPlayer error on $currentChannelName ($currentStreamUrl): ${error.errorCodeName}", error)
            mainHandler.removeCallbacks(loadingTimeoutRunnable)
            isStreamReady = false
            if (isVisible() && !userPaused) {
                showError(
                    "تعذر تشغيل «$currentChannelName» حالياً.\n" +
                        "سيتم إعادة المحاولة تلقائياً أو يمكنك اختيار قناة أخرى أو الفتح عبر VLC / MX Player."
                )
                updateStatus("● انقطع البث", Color.rgb(255, 120, 120))
                mainHandler.removeCallbacks(retryRunnable)
                mainHandler.postDelayed(retryRunnable, retryDelayMs)
                retryDelayMs = (retryDelayMs * 2).coerceAtMost(15_000L)
            }
            updatePlayPauseButton()
        }
    }

    init {
        rootView = FrameLayout(activity).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.rgb(4, 9, 18))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            keepScreenOn = true
            clipChildren = false
            clipToPadding = false
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                applyPlayerLayout()
            }
        }

        playerCanvas = FrameLayout(activity).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.rgb(4, 11, 22))
            clipChildren = true
            clipToPadding = false
        }

        // --- Normal Mode Top Bar ---
        normalTopBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.rgb(8, 22, 44))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            minimumHeight = dp(56)
        }

        val backButton = Button(activity).apply {
            text = "→ رجوع"
            contentDescription = "العودة من مشغل البث المباشر"
            setTextColor(Color.rgb(218, 246, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = roundedBg(Color.rgb(16, 44, 75), Color.rgb(42, 134, 178), dp(12))
            setOnClickListener { close() }
        }

        val titleGroup = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(6), 0, dp(6), 0)
        }
        titleText = TextView(activity).apply {
            text = "بث الكامل HD"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusBadge = TextView(activity).apply {
            text = "● جاري الاتصال..."
            setTextColor(Color.rgb(255, 198, 92))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
        }
        titleGroup.addView(titleText)
        titleGroup.addView(statusBadge)

        expandButton = Button(activity).apply {
            text = "⛶ تكبير"
            contentDescription = "تكبير عرض الفيديو أفقياً داخل المشغل"
            setTextColor(Color.rgb(124, 236, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = roundedBg(Color.rgb(16, 44, 75), Color.rgb(42, 134, 178), dp(12))
            setOnClickListener { toggleHorizontalExpand() }
        }

        val reloadButton = Button(activity).apply {
            text = "↻"
            contentDescription = "إعادة الاتصال بالبث المباشر"
            setTextColor(Color.rgb(124, 236, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            isAllCaps = false
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = roundedBg(Color.rgb(16, 44, 75), Color.rgb(42, 134, 178), dp(12))
            setOnClickListener { reconnectStream() }
        }

        normalTopBar.addView(backButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        normalTopBar.addView(titleGroup, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        normalTopBar.addView(expandButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        normalTopBar.addView(reloadButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        normalTopDivider = View(activity).apply {
            setBackgroundColor(Color.argb(120, 18, 188, 232))
        }

        // --- Video Stage (TextureView supports clean in-player horizontal expansion with zero SurfaceView glitches) ---
        stageContainer = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateVideoLayout() }
            setOnClickListener {
                if (isCinemaMode()) {
                    cinemaHudVisible = !cinemaHudVisible
                    updateCinemaHudVisibility()
                }
            }
        }

        textureView = TextureView(activity).apply {
            keepScreenOn = true
            isOpaque = true
        }

        loadingText = TextView(activity).apply {
            text = "جاري تشغيل البث بالصوت المباشر…"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        loadingOverlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(190, 5, 11, 22))
            setPadding(dp(20), dp(18), dp(20), dp(18))
            visibility = View.GONE
            addView(ProgressBar(activity))
            addView(loadingText)
        }

        errorTitle = TextView(activity).apply {
            text = "تعذر تشغيل القناة"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        errorText = TextView(activity).apply {
            text = "تعذر الاتصال بالبث المباشر."
            setTextColor(Color.rgb(220, 232, 245))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(12))
        }
        errorOverlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(235, 6, 15, 30))
            setPadding(dp(18), dp(16), dp(18), dp(16))
            visibility = View.GONE
            addView(errorTitle)
            addView(errorText)
            val errActions = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val retryBtn = Button(activity).apply {
                text = "إعادة الاتصال"
                setTextColor(Color.rgb(4, 25, 42))
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                minHeight = dp(48)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                background = roundedBg(Color.rgb(19, 201, 243), Color.rgb(19, 201, 243), dp(14))
                setOnClickListener { reconnectStream() }
            }
            val vlcErrBtn = Button(activity).apply {
                text = "VLC"
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                minHeight = dp(48)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = roundedBg(Color.rgb(184, 98, 12), Color.rgb(234, 150, 48), dp(14))
                setOnClickListener { onExternalPlayerRequested(currentStreamUrl, "org.videolan.vlc") }
            }
            val closeBtn = Button(activity).apply {
                text = "رجوع"
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                minHeight = dp(48)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = roundedBg(Color.rgb(18, 47, 78), Color.rgb(42, 134, 178), dp(14))
                setOnClickListener { close() }
            }
            errActions.addView(retryBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
            errActions.addView(vlcErrBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
            errActions.addView(closeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(errActions)
        }

        stageContainer.addView(textureView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        stageContainer.addView(loadingOverlay, FrameLayout.LayoutParams(-1, -1))
        stageContainer.addView(errorOverlay, FrameLayout.LayoutParams(-1, -1))

        // --- Portrait Control Deck + FHD Banner + 14-Channel Grid inside ScrollView ---
        portraitDeckScroll = ScrollView(activity).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            setBackgroundColor(Color.rgb(6, 17, 34))
        }

        normalControlDeck = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.rgb(6, 17, 34))
            setPadding(dp(12), dp(8), dp(12), dp(14))
        }

        activeChannelBanner = TextView(activity).apply {
            text = "📺 قناة HD"
            setTextColor(Color.rgb(255, 224, 102))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedBg(Color.rgb(11, 32, 58), Color.rgb(34, 146, 198), dp(12))
        }

        val volumeHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(0, dp(6), 0, 0)
        }
        val volumeTitle = TextView(activity).apply {
            text = "🔊 تضخيم الصوت (حتى 300%)"
            setTextColor(Color.rgb(212, 236, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }
        volumeLabel = TextView(activity).apply {
            text = "100%"
            setTextColor(Color.rgb(88, 240, 198))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(3), dp(10), dp(3))
            background = roundedBg(Color.rgb(12, 42, 68), Color.rgb(36, 210, 160), dp(10))
        }
        volumeHeader.addView(volumeTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        volumeHeader.addView(volumeLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val sliderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(0, dp(4), 0, dp(4))
        }
        val volDownBtn = Button(activity).apply {
            text = "−"
            contentDescription = "خفض الصوت 10 بالمئة"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            minWidth = dp(48)
            minHeight = dp(48)
            background = roundedBg(Color.rgb(16, 44, 75), Color.rgb(42, 134, 178), dp(12))
            setOnClickListener { setVolumePercent(currentVolumePercent - 10) }
        }
        volumeSeekBar = SeekBar(activity).apply {
            max = MAX_VOLUME_PERCENT
            progress = currentVolumePercent
            contentDescription = "شريط مستوى الصوت وتضخيم الصوت حتى 300 بالمئة"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        setVolumePercent(progress, updateSeekBar = false)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        val volUpBtn = Button(activity).apply {
            text = "+"
            contentDescription = "رفع الصوت 10 بالمئة"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            minWidth = dp(48)
            minHeight = dp(48)
            background = roundedBg(Color.rgb(16, 44, 75), Color.rgb(42, 134, 178), dp(12))
            setOnClickListener { setVolumePercent(currentVolumePercent + 10) }
        }
        sliderRow.addView(volDownBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        sliderRow.addView(volumeSeekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        })
        sliderRow.addView(volUpBtn, LinearLayout.LayoutParams(dp(48), dp(48)))

        val presetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(0, dp(2), 0, dp(6))
        }
        presetMuteBtn = makePresetButton("🔇") { toggleMute() }
        preset100Btn = makePresetButton("100%") { setVolumePercent(100) }
        preset150Btn = makePresetButton("150%") { setVolumePercent(150) }
        preset200Btn = makePresetButton("200%") { setVolumePercent(200) }
        preset300Btn = makePresetButton("🔥300%") { setVolumePercent(300) }

        val presetLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(dp(2), 0, dp(2), 0)
        }
        presetRow.addView(presetMuteBtn, presetLp)
        presetRow.addView(preset100Btn, LinearLayout.LayoutParams(presetLp))
        presetRow.addView(preset150Btn, LinearLayout.LayoutParams(presetLp))
        presetRow.addView(preset200Btn, LinearLayout.LayoutParams(presetLp))
        presetRow.addView(preset300Btn, LinearLayout.LayoutParams(presetLp))

        val playbackRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        playPauseButton = makeActionButton("⏸ إيقاف", Color.rgb(19, 201, 243), Color.rgb(4, 25, 42)) {
            togglePlayPause()
        }
        aspectButton = makeActionButton("ملائمة", Color.rgb(18, 47, 78), Color.WHITE) {
            toggleAspectMode()
        }
        val vlcBtn = makeActionButton("VLC", Color.rgb(184, 98, 12), Color.WHITE) {
            onExternalPlayerRequested(currentStreamUrl, "org.videolan.vlc")
        }
        val mxBtn = makeActionButton("MX", Color.rgb(25, 118, 210), Color.WHITE) {
            onExternalPlayerRequested(currentStreamUrl, "com.mxtech.videoplayer.ad")
        }
        val actionLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(dp(3), 0, dp(3), 0)
        }
        playbackRow.addView(playPauseButton, actionLp)
        playbackRow.addView(aspectButton, LinearLayout.LayoutParams(actionLp))
        playbackRow.addView(vlcBtn, LinearLayout.LayoutParams(actionLp))
        playbackRow.addView(mxBtn, LinearLayout.LayoutParams(actionLp))

        // --- Prominent FHD Option Banner (http://10.10.10.10:9999/) ---
        fhdBannerButton = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            isClickable = true
            isFocusable = true
            minimumHeight = dp(52)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(9, 74, 46), Color.rgb(14, 98, 60))
            ).apply {
                cornerRadius = dp(14).toFloat()
                setStroke(dp(2), Color.rgb(250, 204, 21))
            }
            contentDescription = "لمشاهدة FHD"
            setOnClickListener {
                close(notifyClosed = false)
                onOpenFhdRequested(FHD_PORTAL_URL)
            }
        }
        val fhdTag = TextView(activity).apply {
            text = "1080p FHD"
            setTextColor(Color.rgb(5, 46, 22))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = roundedBg(Color.rgb(250, 204, 21), Color.rgb(250, 204, 21), dp(999))
        }
        val fhdLabel = TextView(activity).apply {
            text = "لمشاهدة FHD اضغط هنا"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        val fhdArrow = TextView(activity).apply {
            text = "◀"
            setTextColor(Color.rgb(253, 224, 71))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        }
        fhdBannerButton.addView(fhdTag, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        fhdBannerButton.addView(fhdLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        fhdBannerButton.addView(fhdArrow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // --- 14-Channel Fast Switcher Grid ---
        channelGridHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(2), dp(12), dp(2), dp(6))
        }
        val gridTitle = TextView(activity).apply {
            text = "📺 قنوات البث المباشر الرئيسي (14 قناة)"
            setTextColor(Color.rgb(186, 234, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val gridHint = TextView(activity).apply {
            text = "تبديل فوري"
            setTextColor(Color.rgb(88, 240, 198))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = roundedBg(Color.rgb(10, 42, 66), Color.rgb(34, 184, 148), dp(999))
        }
        channelGridHeader.addView(gridTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        channelGridHeader.addView(gridHint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        channelGridContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        buildChannelGrid()

        normalControlDeck.addView(
            activeChannelBanner,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        normalControlDeck.addView(volumeHeader)
        normalControlDeck.addView(sliderRow)
        normalControlDeck.addView(presetRow)
        normalControlDeck.addView(playbackRow)
        normalControlDeck.addView(
            fhdBannerButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )
        normalControlDeck.addView(channelGridHeader)
        normalControlDeck.addView(channelGridContainer)

        portraitDeckScroll.addView(
            normalControlDeck,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        )

        // --- Horizontal Cinema Floating Top Bar (translucent overlay, zero video squeeze) ---
        cinemaTopBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.argb(202, 6, 20, 40))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
            isClickable = true
        }
        val cinemaBackBtn = makeCompactButton("→ رجوع", Color.argb(220, 16, 44, 75), Color.rgb(42, 134, 178), Color.rgb(218, 246, 255)) {
            close()
        }
        val cinemaTitleWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(6), 0, dp(6), 0)
        }
        cinemaTitleText = TextView(activity).apply {
            text = "قناة HD  "
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        cinemaStatusBadge = TextView(activity).apply {
            text = "● جاري الاتصال..."
            setTextColor(Color.rgb(255, 198, 92))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        cinemaTitleWrap.addView(cinemaTitleText)
        cinemaTitleWrap.addView(cinemaStatusBadge)

        cinemaPrevChBtn = makeCompactButton("◀ سابقة", Color.argb(220, 14, 52, 84), Color.rgb(42, 164, 212), Color.WHITE) {
            stepChannel(-1)
        }
        cinemaNextChBtn = makeCompactButton("تالية ▶", Color.argb(220, 14, 52, 84), Color.rgb(42, 164, 212), Color.WHITE) {
            stepChannel(1)
        }
        cinemaAspectBtn = makeCompactButton("ملائمة", Color.argb(220, 18, 47, 78), Color.rgb(42, 134, 178), Color.WHITE) {
            toggleAspectMode()
        }
        val cinemaReloadBtn = makeCompactButton("↻", Color.argb(220, 16, 44, 75), Color.rgb(42, 134, 178), Color.rgb(124, 236, 255)) {
            reconnectStream()
        }
        val cinemaCollapseBtn = makeCompactButton("⤡ تصغير", Color.argb(225, 18, 56, 90), Color.rgb(0, 212, 255), Color.rgb(180, 246, 255)) {
            toggleHorizontalExpand()
        }

        cinemaTopBar.addView(cinemaBackBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)))
        cinemaTopBar.addView(cinemaTitleWrap, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        cinemaTopBar.addView(cinemaPrevChBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(4) })
        cinemaTopBar.addView(cinemaNextChBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(4) })
        cinemaTopBar.addView(cinemaAspectBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(4) })
        cinemaTopBar.addView(cinemaReloadBtn, LinearLayout.LayoutParams(dp(42), dp(40)).apply { marginEnd = dp(4) })
        cinemaTopBar.addView(cinemaCollapseBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)))

        // --- Horizontal Cinema Floating Bottom Bar ---
        cinemaBottomBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.argb(212, 6, 20, 40))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = View.GONE
            isClickable = true
        }
        cinemaPlayPauseBtn = makeCompactButton("⏸", Color.rgb(19, 201, 243), Color.rgb(19, 201, 243), Color.rgb(4, 25, 42)) {
            togglePlayPause()
        }
        cinemaMuteBtn = makeCompactButton("🔊", Color.argb(220, 16, 44, 75), Color.rgb(42, 134, 178), Color.WHITE) {
            toggleMute()
        }
        cinemaVolumeSeekBar = SeekBar(activity).apply {
            max = MAX_VOLUME_PERCENT
            progress = currentVolumePercent
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            contentDescription = "شريط مستوى الصوت وتضخيم الصوت حتى 300 بالمئة"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        setVolumePercent(progress, updateSeekBar = false)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        cinemaVolumeLabel = TextView(activity).apply {
            text = "100%"
            setTextColor(Color.rgb(88, 240, 198))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(4), dp(7), dp(4))
            background = roundedBg(Color.rgb(12, 42, 68), Color.rgb(36, 210, 160), dp(10))
        }
        cinemaPreset150Btn = makeCompactButton("150%", Color.argb(220, 16, 42, 72), Color.rgb(42, 114, 156), Color.WHITE) {
            setVolumePercent(150)
        }
        cinemaPreset200Btn = makeCompactButton("200%", Color.argb(220, 16, 42, 72), Color.rgb(42, 114, 156), Color.WHITE) {
            setVolumePercent(200)
        }
        cinemaPreset300Btn = makeCompactButton("300%", Color.argb(220, 16, 42, 72), Color.rgb(42, 114, 156), Color.WHITE) {
            setVolumePercent(300)
        }
        val cinemaVlcBtn = makeCompactButton("VLC", Color.rgb(184, 98, 12), Color.rgb(184, 98, 12), Color.WHITE) {
            onExternalPlayerRequested(currentStreamUrl, "org.videolan.vlc")
        }
        val cinemaMxBtn = makeCompactButton("MX", Color.rgb(25, 118, 210), Color.rgb(25, 118, 210), Color.WHITE) {
            onExternalPlayerRequested(currentStreamUrl, "com.mxtech.videoplayer.ad")
        }

        cinemaBottomBar.addView(cinemaPlayPauseBtn, LinearLayout.LayoutParams(dp(42), dp(40)).apply { marginEnd = dp(4) })
        cinemaBottomBar.addView(cinemaMuteBtn, LinearLayout.LayoutParams(dp(42), dp(40)).apply { marginEnd = dp(4) })
        cinemaBottomBar.addView(cinemaVolumeSeekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        cinemaBottomBar.addView(cinemaVolumeLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
        cinemaBottomBar.addView(cinemaPreset150Btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(3) })
        cinemaBottomBar.addView(cinemaPreset200Btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(3) })
        cinemaBottomBar.addView(cinemaPreset300Btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(4) })
        cinemaBottomBar.addView(cinemaVlcBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(3) })
        cinemaBottomBar.addView(cinemaMxBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)))

        // --- Assemble Normal Portrait Container + Overlay Bars inside playerCanvas ---
        portraitShell = LinearLayout(activity).apply {
            tag = "portrait_shell"
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        portraitShell.addView(normalTopBar, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))
        portraitShell.addView(normalTopDivider, LinearLayout.LayoutParams(-1, dp(1)))
        portraitShell.addView(stageContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        portraitShell.addView(portraitDeckScroll, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))

        playerCanvas.addView(portraitShell, FrameLayout.LayoutParams(-1, -1))
        playerCanvas.addView(cinemaTopBar, FrameLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        playerCanvas.addView(cinemaBottomBar, FrameLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        rootView.addView(playerCanvas, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        refreshVolumeUi()
        refreshChannelSelectionUi()
    }

    private fun buildChannelGrid() {
        channelGridContainer.removeAllViews()
        channelButtons.clear()
        channelTitleViews.clear()
        channelSubViews.clear()

        var row: LinearLayout? = null
        CHANNELS.forEachIndexed { index, ch ->
            if (index % 2 == 0) {
                row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutDirection = View.LAYOUT_DIRECTION_RTL
                }
                channelGridContainer.addView(
                    row,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(8)
                    }
                )
            }
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                minimumHeight = dp(58)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                contentDescription = "تشغيل ${ch.name}"
                setOnClickListener { selectChannel(index) }
            }
            val nameView = TextView(activity).apply {
                text = "⚽ ${ch.name}"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subView = TextView(activity).apply {
                text = "🟢 ${ch.protocolLabel}"
                setTextColor(Color.rgb(154, 214, 238))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(0, dp(2), 0, 0)
            }
            card.addView(nameView)
            card.addView(subView)

            channelButtons.add(card)
            channelTitleViews.add(nameView)
            channelSubViews.add(subView)

            val cellLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index % 2 == 0) marginEnd = dp(8)
            }
            row?.addView(card, cellLp)
        }
    }

    fun isVisible(): Boolean = rootView.visibility == View.VISIBLE

    fun isMultiChannelMode(): Boolean = multiChannelMode

    fun currentChannelIndex(): Int = currentChannelIndex

    fun currentVolume(): Int = currentVolumePercent

    fun openMainLive(
        initialChannelIndex: Int = currentChannelIndex,
        initialVolumePercent: Int = currentVolumePercent
    ) {
        val safeIdx = initialChannelIndex.coerceIn(0, CHANNELS.lastIndex)
        multiChannelMode = true
        currentChannelIndex = safeIdx
        val ch = CHANNELS[safeIdx]
        openInternal(ch.url, ch.name, initialVolumePercent)
    }

    fun open(url: String = HD_STREAM_URL, initialVolumePercent: Int = currentVolumePercent) {
        val cleanUrl = url.ifBlank { HD_STREAM_URL }
        val matchIndex = CHANNELS.indexOfFirst { it.url == cleanUrl }
        multiChannelMode = false
        currentChannelIndex = if (matchIndex >= 0) matchIndex else 0
        val name = if (matchIndex >= 0) CHANNELS[matchIndex].name else "بث الكامل HD"
        openInternal(cleanUrl, name, initialVolumePercent)
    }

    private fun openInternal(url: String, channelName: String, initialVolumePercent: Int) {
        val sameStream = isVisible() && currentStreamUrl == url && isStreamReady && exoPlayer?.isPlaying == true
        currentStreamUrl = url
        currentChannelName = channelName
        userPaused = false
        retryDelayMs = 2500L
        horizontalExpanded = false
        cinemaHudVisible = true
        currentVolumePercent = initialVolumePercent.coerceIn(0, MAX_VOLUME_PERCENT)
        if (currentVolumePercent > 0) lastNonZeroVolume = currentVolumePercent

        updateModeVisibility()
        refreshChannelSelectionUi()
        refreshVolumeUi()

        rootView.visibility = View.VISIBLE
        rootView.bringToFront()
        applyPlayerLayout(force = true)

        if (sameStream) {
            applyVolumeToPlayer()
            return
        }
        ensureAudibleDeviceStream()
        playCurrentStream()
    }

    private fun selectChannel(index: Int) {
        val safeIdx = index.coerceIn(0, CHANNELS.lastIndex)
        val ch = CHANNELS[safeIdx]
        currentChannelIndex = safeIdx
        currentStreamUrl = ch.url
        currentChannelName = ch.name
        userPaused = false
        retryDelayMs = 2500L
        refreshChannelSelectionUi()
        playCurrentStream()
    }

    private fun stepChannel(delta: Int) {
        val next = (currentChannelIndex + delta + CHANNELS.size) % CHANNELS.size
        selectChannel(next)
    }

    private fun updateModeVisibility() {
        val showMulti = multiChannelMode
        activeChannelBanner.visibility = if (showMulti) View.VISIBLE else View.GONE
        fhdBannerButton.visibility = if (showMulti) View.VISIBLE else View.GONE
        channelGridHeader.visibility = if (showMulti) View.VISIBLE else View.GONE
        channelGridContainer.visibility = if (showMulti) View.VISIBLE else View.GONE
        cinemaPrevChBtn.visibility = if (showMulti) View.VISIBLE else View.GONE
        cinemaNextChBtn.visibility = if (showMulti) View.VISIBLE else View.GONE
    }

    private fun refreshChannelSelectionUi() {
        val ch = CHANNELS.getOrNull(currentChannelIndex)
        val displayTitle = if (multiChannelMode) {
            "البث المباشر الرئيسي · $currentChannelName"
        } else {
            "بث الكامل HD"
        }
        titleText.text = displayTitle
        cinemaTitleText.text = "$currentChannelName  "
        activeChannelBanner.text = "📺 تعمل الآن: $currentChannelName (${ch?.protocolLabel ?: "LIVE"})"

        channelButtons.forEachIndexed { idx, card ->
            val selected = idx == currentChannelIndex
            val item = CHANNELS[idx]
            if (selected) {
                card.background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.rgb(12, 74, 118), Color.rgb(8, 46, 82))
                ).apply {
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(2), Color.rgb(250, 204, 21))
                }
                channelTitleViews[idx].setTextColor(Color.rgb(253, 224, 71))
                channelSubViews[idx].text = "🔴 يعمل الآن · ${item.protocolLabel}"
                channelSubViews[idx].setTextColor(Color.rgb(134, 239, 172))
            } else {
                card.background = roundedBg(Color.rgb(12, 31, 56), Color.rgb(34, 96, 138), dp(14))
                channelTitleViews[idx].setTextColor(Color.WHITE)
                channelSubViews[idx].text = "🟢 ${item.protocolLabel}"
                channelSubViews[idx].setTextColor(Color.rgb(154, 214, 238))
            }
        }
    }

    fun handleBack(): Boolean {
        if (!isVisible()) return false
        if (horizontalExpanded) {
            horizontalExpanded = false
            cinemaHudVisible = true
            applyPlayerLayout(force = true)
            return true
        }
        close()
        return true
    }

    fun close(notifyClosed: Boolean = true) {
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(loadingTimeoutRunnable)
        userPaused = false
        horizontalExpanded = false
        cinemaHudVisible = true
        releasePlayer()
        rootView.clearFocus()
        rootView.visibility = View.GONE
        hideLoading()
        showErrorHidden()
        if (notifyClosed) onClosed()
    }

    fun onPause() {
        if (!isVisible()) return
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(loadingTimeoutRunnable)
        runCatching {
            exoPlayer?.playWhenReady = false
            exoPlayer?.pause()
        }
    }

    fun onResume() {
        if (!isVisible()) return
        applyPlayerLayout(force = true)
        if (userPaused) {
            updatePlayPauseButton()
            return
        }
        val player = exoPlayer
        if (player != null && isStreamReady) {
            runCatching {
                player.setVideoTextureView(textureView)
                player.playWhenReady = true
                player.play()
            }.onFailure { reconnectStream() }
            applyVolumeToPlayer()
            updatePlayPauseButton()
            updateStatus("🔴 مباشر · يعمل الآن", Color.rgb(90, 240, 178))
        } else {
            playCurrentStream()
        }
    }

    fun destroy() {
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(loadingTimeoutRunnable)
        releasePlayer()
    }

    private fun isPhysicallyLandscape(): Boolean = rootView.width > rootView.height && rootView.width > 0

    private fun isCinemaMode(): Boolean = horizontalExpanded || isPhysicallyLandscape()

    private fun toggleHorizontalExpand() {
        horizontalExpanded = !horizontalExpanded
        cinemaHudVisible = true
        applyPlayerLayout(force = true)
    }

    private fun toggleAspectMode() {
        fillMode = !fillMode
        aspectButton.text = if (fillMode) "ملء الشاشة" else "ملائمة"
        cinemaAspectBtn.text = if (fillMode) "ملء" else "ملائمة"
        updateVideoLayout()
    }

    private fun toggleMute() {
        if (currentVolumePercent == 0) setVolumePercent(lastNonZeroVolume.coerceAtLeast(100))
        else setVolumePercent(0)
    }

    private fun applyPlayerLayout(force: Boolean = false) {
        val rootW = rootView.width
        val rootH = rootView.height
        if (rootW <= 0 || rootH <= 0) return

        val physicallyLandscape = rootW > rootH
        val cinema = horizontalExpanded || physicallyLandscape
        val rotateInner = horizontalExpanded && !physicallyLandscape
        val targetW = if (rotateInner) rootH else rootW
        val targetH = if (rotateInner) rootW else rootH

        if (!force &&
            targetW == lastCanvasW &&
            targetH == lastCanvasH &&
            cinema == lastAppliedCinemaMode &&
            rotateInner == lastAppliedRotated &&
            multiChannelMode == lastAppliedMultiChannel
        ) {
            return
        }
        lastCanvasW = targetW
        lastCanvasH = targetH
        lastAppliedCinemaMode = cinema
        lastAppliedRotated = rotateInner
        lastAppliedMultiChannel = multiChannelMode

        val lp = (playerCanvas.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
        lp.width = targetW
        lp.height = targetH
        lp.gravity = Gravity.CENTER
        playerCanvas.layoutParams = lp
        playerCanvas.rotation = if (rotateInner) 90f else 0f

        normalTopBar.visibility = if (cinema) View.GONE else View.VISIBLE
        normalTopDivider.visibility = if (cinema) View.GONE else View.VISIBLE
        portraitDeckScroll.visibility = if (cinema) View.GONE else View.VISIBLE
        expandButton.text = if (horizontalExpanded) "⤡ تصغير" else "⛶ تكبير"

        // Adjust stageContainer & deck proportions cleanly between Cinema, Multi-Channel Portrait, and Single HD Portrait
        val stageLp = stageContainer.layoutParams as? LinearLayout.LayoutParams
        val deckLp = portraitDeckScroll.layoutParams as? LinearLayout.LayoutParams
        if (stageLp != null && deckLp != null) {
            if (cinema) {
                stageLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                stageLp.height = 0
                stageLp.weight = 1f
                deckLp.height = 0
                deckLp.weight = 0f
            } else if (multiChannelMode) {
                val ideal16x9 = (targetW * 9) / 16
                val maxStageH = (targetH * 0.34f).toInt().coerceAtLeast(dp(190))
                stageLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                stageLp.height = ideal16x9.coerceIn(dp(185), maxStageH)
                stageLp.weight = 0f
                deckLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                deckLp.height = 0
                deckLp.weight = 1f
            } else {
                stageLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                stageLp.height = 0
                stageLp.weight = 1f
                deckLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                deckLp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                deckLp.weight = 0f
            }
            stageContainer.layoutParams = stageLp
            portraitDeckScroll.layoutParams = deckLp
        }

        updateCinemaHudVisibility()
        playerCanvas.requestLayout()
        stageContainer.post { updateVideoLayout() }
    }

    private fun updateCinemaHudVisibility() {
        val show = isCinemaMode() && cinemaHudVisible
        cinemaTopBar.visibility = if (show) View.VISIBLE else View.GONE
        cinemaBottomBar.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun reconnectStream() {
        userPaused = false
        retryDelayMs = 2500L
        playCurrentStream()
    }

    private fun ensurePlayer(): ExoPlayer {
        exoPlayer?.let { return it }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 4_000,
                /* maxBufferMs = */ 15_000,
                /* bufferForPlaybackMs = */ 1_200,
                /* bufferForPlaybackAfterRebufferMs = */ 2_200
            )
            .build()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        return ExoPlayer.Builder(activity)
            .setLoadControl(loadControl)
            .build()
            .apply {
                setAudioAttributes(audioAttrs, true)
                setHandleAudioBecomingNoisy(true)
                setVideoTextureView(textureView)
                addListener(playerListener)
                exoPlayer = this
            }
    }

    private fun buildMediaSource(url: String): MediaSource {
        val mediaItem = MediaItem.fromUri(Uri.parse(url))
        return if (url.contains(".m3u8", ignoreCase = true)) {
            HlsMediaSource.Factory(httpDataSourceFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(mediaItem)
        } else {
            // Handles HTTP-FLV (.flv) live streams natively via Media3's built-in FlvExtractor
            ProgressiveMediaSource.Factory(httpDataSourceFactory, extractorsFactory)
                .createMediaSource(mediaItem)
        }
    }

    private fun playCurrentStream() {
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(loadingTimeoutRunnable)
        isStreamReady = false
        showErrorHidden()
        showLoading("جاري تشغيل $currentChannelName بالصوت المباشر…")
        updateStatus("● جاري الاتصال...", Color.rgb(255, 198, 92))
        mainHandler.postDelayed(loadingTimeoutRunnable, 18_000L)

        try {
            val player = ensurePlayer()
            player.stop()
            player.clearMediaItems()
            player.setVideoTextureView(textureView)
            player.setMediaSource(buildMediaSource(currentStreamUrl))
            player.prepare()
            player.playWhenReady = !userPaused
            attachLoudnessEnhancer(player.audioSessionId)
            applyVolumeToPlayer()
            updatePlayPauseButton()
        } catch (e: Exception) {
            Log.e("AlkamelNet", "Unable to start live stream $currentStreamUrl", e)
            mainHandler.removeCallbacks(loadingTimeoutRunnable)
            showError("تعذر بدء تشغيل «$currentChannelName»: ${e.localizedMessage ?: "تحقق من اتصال الشبكة"}")
            updateStatus("● خطأ في البث", Color.rgb(255, 120, 120))
        }
    }

    private fun attachLoudnessEnhancer(audioSessionId: Int) {
        if (audioSessionId == C.AUDIO_SESSION_ID_UNSET || audioSessionId == 0 || audioSessionId == AudioManager.ERROR) {
            return
        }
        runCatching { loudnessEnhancer?.release() }
        loudnessEnhancer = null
        runCatching {
            loudnessEnhancer = LoudnessEnhancer(audioSessionId).apply {
                setTargetGain(0)
                enabled = false
            }
        }.onFailure {
            Log.w("AlkamelNet", "LoudnessEnhancer unavailable on this device", it)
        }
    }

    private fun setVolumePercent(targetPercent: Int, updateSeekBar: Boolean = true) {
        val clamped = targetPercent.coerceIn(0, MAX_VOLUME_PERCENT)
        currentVolumePercent = clamped
        if (clamped > 0) {
            lastNonZeroVolume = clamped
            ensureAudibleDeviceStream()
        }
        if (updateSeekBar || volumeSeekBar.progress != clamped) {
            if (volumeSeekBar.progress != clamped) volumeSeekBar.progress = clamped
        }
        if (updateSeekBar || cinemaVolumeSeekBar.progress != clamped) {
            if (cinemaVolumeSeekBar.progress != clamped) cinemaVolumeSeekBar.progress = clamped
        }
        applyVolumeToPlayer()
        refreshVolumeUi()
    }

    private fun applyVolumeToPlayer() {
        val player = exoPlayer ?: return
        val pct = currentVolumePercent.coerceIn(0, MAX_VOLUME_PERCENT)
        if (pct <= 100) {
            runCatching { player.volume = pct / 100f }
            runCatching {
                loudnessEnhancer?.apply {
                    setTargetGain(0)
                    enabled = false
                }
            }
        } else {
            runCatching { player.volume = 1f }
            val extra = (pct - 100) / (MAX_VOLUME_PERCENT - 100).toFloat()
            val gainMb = (extra * MAX_BOOST_GAIN_MB).toInt().coerceIn(0, MAX_BOOST_GAIN_MB)
            if (loudnessEnhancer == null) {
                attachLoudnessEnhancer(player.audioSessionId)
            }
            runCatching {
                loudnessEnhancer?.apply {
                    setTargetGain(gainMb)
                    enabled = true
                }
            }.onFailure {
                Log.w("AlkamelNet", "Failed applying LoudnessEnhancer gain", it)
            }
        }
    }

    private fun ensureAudibleDeviceStream() {
        runCatching {
            val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (current == 0 && max > 0) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, (max * 0.6f).toInt().coerceAtLeast(1), 0)
            }
        }
    }

    private fun refreshVolumeUi() {
        val pct = currentVolumePercent
        val boosted = pct > 100
        val muted = pct == 0
        volumeLabel.text = when {
            muted -> "🔇 0%"
            boosted -> "🔥 $pct% مضخّم"
            else -> "🔊 $pct%"
        }
        cinemaVolumeLabel.text = "$pct%"
        cinemaMuteBtn.text = if (muted) "🔇" else "🔊"

        val labelColor = when {
            muted -> Color.rgb(255, 130, 130)
            boosted -> Color.rgb(255, 208, 72)
            else -> Color.rgb(88, 240, 198)
        }
        val borderColor = when {
            muted -> Color.rgb(198, 72, 92)
            boosted -> Color.rgb(255, 179, 0)
            else -> Color.rgb(36, 210, 160)
        }
        volumeLabel.setTextColor(labelColor)
        volumeLabel.background = roundedBg(Color.rgb(12, 36, 62), borderColor, dp(10))
        cinemaVolumeLabel.setTextColor(labelColor)
        cinemaVolumeLabel.background = roundedBg(Color.rgb(12, 36, 62), borderColor, dp(10))

        stylePreset(presetMuteBtn, muted, Color.rgb(186, 58, 78))
        stylePreset(preset100Btn, pct == 100, Color.rgb(19, 178, 152))
        stylePreset(preset150Btn, pct == 150, Color.rgb(228, 152, 20))
        stylePreset(preset200Btn, pct == 200, Color.rgb(220, 88, 42))
        stylePreset(preset300Btn, pct == 300, Color.rgb(198, 36, 52))
        stylePreset(cinemaPreset150Btn, pct == 150, Color.rgb(228, 152, 20))
        stylePreset(cinemaPreset200Btn, pct == 200, Color.rgb(220, 88, 42))
        stylePreset(cinemaPreset300Btn, pct == 300, Color.rgb(198, 36, 52))
    }

    private fun stylePreset(btn: Button, active: Boolean, activeColor: Int) {
        btn.background = if (active) {
            roundedBg(activeColor, Color.WHITE, dp(10))
        } else {
            roundedBg(Color.rgb(16, 42, 72), Color.rgb(42, 114, 156), dp(10))
        }
        btn.setTextColor(Color.WHITE)
    }

    private fun togglePlayPause() {
        val player = exoPlayer
        if (player == null || !isStreamReady) {
            reconnectStream()
            return
        }
        if (player.isPlaying) {
            userPaused = true
            runCatching {
                player.playWhenReady = false
                player.pause()
            }
            updateStatus("⏸ متوقف مؤقتاً", Color.rgb(186, 212, 236))
        } else {
            userPaused = false
            runCatching {
                player.playWhenReady = true
                player.play()
            }
            applyVolumeToPlayer()
            updateStatus("🔴 مباشر · يعمل الآن", Color.rgb(90, 240, 178))
        }
        updatePlayPauseButton()
    }

    private fun updatePlayPauseButton() {
        val playing = exoPlayer?.isPlaying == true && !userPaused
        playPauseButton.text = if (playing) "⏸ إيقاف" else "▶ تشغيل"
        cinemaPlayPauseBtn.text = if (playing) "⏸" else "▶"
    }

    private fun updateVideoLayout() {
        val containerW = stageContainer.width
        val containerH = stageContainer.height
        if (containerW <= 0 || containerH <= 0 || videoWidth <= 0 || videoHeight <= 0) return

        val lp = textureView.layoutParams as? FrameLayout.LayoutParams ?: return
        if (fillMode) {
            lp.width = containerW
            lp.height = containerH
        } else {
            val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()
            val containerRatio = containerW.toFloat() / containerH.toFloat()
            if (videoRatio > containerRatio) {
                lp.width = containerW
                lp.height = (containerW / videoRatio).toInt().coerceAtLeast(1)
            } else {
                lp.height = containerH
                lp.width = (containerH * videoRatio).toInt().coerceAtLeast(1)
            }
        }
        lp.gravity = Gravity.CENTER
        textureView.layoutParams = lp
    }

    private fun releasePlayer() {
        isStreamReady = false
        runCatching { loudnessEnhancer?.release() }
        loudnessEnhancer = null
        exoPlayer?.let { player ->
            runCatching { player.removeListener(playerListener) }
            runCatching { player.clearVideoTextureView(textureView) }
            runCatching { player.stop() }
            runCatching { player.release() }
        }
        exoPlayer = null
    }

    private fun updateStatus(text: String, color: Int) {
        statusBadge.text = text
        statusBadge.setTextColor(color)
        cinemaStatusBadge.text = text
        cinemaStatusBadge.setTextColor(color)
    }

    private fun showLoading(message: String) {
        loadingText.text = message
        loadingOverlay.visibility = View.VISIBLE
        loadingOverlay.bringToFront()
    }

    private fun hideLoading() {
        loadingOverlay.visibility = View.GONE
    }

    private fun showError(message: String) {
        hideLoading()
        errorTitle.text = "انقطع بث $currentChannelName"
        errorText.text = message
        errorOverlay.visibility = View.VISIBLE
        errorOverlay.bringToFront()
    }

    private fun showErrorHidden() {
        errorOverlay.visibility = View.GONE
    }

    private fun makePresetButton(label: String, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = dp(44)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedBg(Color.rgb(16, 42, 72), Color.rgb(42, 114, 156), dp(10))
            setOnClickListener { onClick() }
        }

    private fun makeActionButton(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = dp(46)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = roundedBg(bgColor, bgColor, dp(12))
            setOnClickListener { onClick() }
        }

    private fun makeCompactButton(
        label: String,
        bgColor: Int,
        strokeColor: Int,
        textColor: Int,
        onClick: () -> Unit
    ): Button = Button(activity).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        isAllCaps = false
        minHeight = dp(40)
        minWidth = dp(40)
        setPadding(dp(8), dp(2), dp(8), dp(2))
        background = roundedBg(bgColor, strokeColor, dp(10))
        setOnClickListener { onClick() }
    }

    private fun roundedBg(fillColor: Int, strokeColor: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()
}
