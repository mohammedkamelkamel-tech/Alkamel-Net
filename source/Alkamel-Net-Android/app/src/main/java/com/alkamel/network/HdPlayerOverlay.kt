package com.alkamel.network

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView

class HdPlayerOverlay(
    private val activity: Activity,
    private val onExternalPlayerRequested: (url: String, packageName: String) -> Unit,
    private val onClosed: () -> Unit
) {

    companion object {
        const val HD_STREAM_URL = "http://10.10.10.10:8888/live/index.m3u8"
        private const val MAX_VOLUME_PERCENT = 200
        private const val MAX_BOOST_GAIN_MB = 1500
    }

    val rootView: FrameLayout
    private val playerCanvas: FrameLayout
    private val normalTopBar: LinearLayout
    private val normalTopDivider: View
    private val statusBadge: TextView
    private val expandButton: Button
    private val stageContainer: FrameLayout
    private val textureView: TextureView
    private val loadingOverlay: LinearLayout
    private val loadingText: TextView
    private val errorOverlay: LinearLayout
    private val errorText: TextView

    // Portrait normal controls
    private val normalControlDeck: LinearLayout
    private val playPauseButton: Button
    private val aspectButton: Button
    private val volumeLabel: TextView
    private val volumeSeekBar: SeekBar
    private val presetMuteBtn: Button
    private val preset100Btn: Button
    private val preset150Btn: Button
    private val preset200Btn: Button

    // Horizontal expanded overlay HUD (never squeezes the video, never rotates the Activity)
    private val cinemaTopBar: LinearLayout
    private val cinemaStatusBadge: TextView
    private val cinemaAspectBtn: Button
    private val cinemaBottomBar: LinearLayout
    private val cinemaPlayPauseBtn: Button
    private val cinemaMuteBtn: Button
    private val cinemaVolumeSeekBar: SeekBar
    private val cinemaVolumeLabel: TextView
    private val cinemaPreset150Btn: Button
    private val cinemaPreset200Btn: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var mediaPlayer: MediaPlayer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var videoSurface: Surface? = null

    private var surfaceReady = false
    private var isPrepared = false
    private var userPaused = false
    private var fillMode = false
    private var horizontalExpanded = false
    private var cinemaHudVisible = true
    private var videoWidth = 16
    private var videoHeight = 9
    private var currentVolumePercent = 100
    private var lastNonZeroVolume = 100
    private var retryDelayMs = 2500L
    private var currentStreamUrl = HD_STREAM_URL
    private var lastCanvasW = 0
    private var lastCanvasH = 0
    private var lastAppliedCinemaMode: Boolean? = null
    private var lastAppliedRotated: Boolean? = null

    private val retryRunnable = Runnable {
        if (isVisible() && !userPaused) {
            startStream(currentStreamUrl)
        }
    }

    private val loadingTimeoutRunnable = Runnable {
        if (isVisible() && !isPrepared) {
            showError("استغرق الاتصال ببث HD وقتاً طويلاً.\nتحقق من اتصالك بشبكة الكامل ثم اضغط إعادة الاتصال.")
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
            setBackgroundColor(Color.BLACK)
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
            contentDescription = "العودة من بث HD"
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
        val titleText = TextView(activity).apply {
            text = "بث الكامل HD"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
        }
        statusBadge = TextView(activity).apply {
            text = "● جاري الاتصال..."
            setTextColor(Color.rgb(255, 198, 92))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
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
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                    runCatching { videoSurface?.release() }
                    val newSurface = Surface(surfaceTexture)
                    videoSurface = newSurface
                    surfaceReady = true
                    val mp = mediaPlayer
                    if (mp != null) {
                        runCatching { mp.setSurface(newSurface) }
                        if (isPrepared && !userPaused && !mp.isPlaying) {
                            runCatching { mp.start() }
                        }
                    } else if (isVisible() && !userPaused) {
                        startStream(currentStreamUrl)
                    }
                    updateVideoLayout()
                }

                override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                    updateVideoLayout()
                }

                override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                    surfaceReady = false
                    runCatching { mediaPlayer?.setSurface(null) }
                    runCatching { videoSurface?.release() }
                    videoSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
            }
        }

        loadingText = TextView(activity).apply {
            text = "جاري تشغيل بث HD بالصوت المباشر…"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }
        loadingOverlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(190, 5, 11, 22))
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = View.GONE
            addView(ProgressBar(activity))
            addView(loadingText)
        }

        errorText = TextView(activity).apply {
            text = "تعذر الاتصال ببث HD."
            setTextColor(Color.rgb(220, 232, 245))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(16))
        }
        errorOverlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(235, 6, 15, 30))
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = View.GONE
            addView(TextView(activity).apply {
                text = "انقطع بث HD"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            })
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
                setPadding(dp(18), dp(10), dp(18), dp(10))
                background = roundedBg(Color.rgb(19, 201, 243), Color.rgb(19, 201, 243), dp(14))
                setOnClickListener { reconnectStream() }
            }
            val closeBtn = Button(activity).apply {
                text = "العودة"
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                minHeight = dp(48)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                background = roundedBg(Color.rgb(18, 47, 78), Color.rgb(42, 134, 178), dp(14))
                setOnClickListener { close() }
            }
            errActions.addView(retryBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) })
            errActions.addView(closeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(errActions)
        }

        stageContainer.addView(textureView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        stageContainer.addView(loadingOverlay, FrameLayout.LayoutParams(-1, -1))
        stageContainer.addView(errorOverlay, FrameLayout.LayoutParams(-1, -1))

        // --- Normal Portrait Bottom Control Deck ---
        normalControlDeck = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.rgb(8, 22, 44))
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }

        val volumeHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val volumeTitle = TextView(activity).apply {
            text = "🔊 مستوى الصوت وتضخيم الصوت (حتى 200%)"
            setTextColor(Color.rgb(212, 236, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }
        volumeLabel = TextView(activity).apply {
            text = "100%"
            setTextColor(Color.rgb(88, 240, 198))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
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
            setPadding(0, dp(6), 0, dp(4))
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
            contentDescription = "شريط مستوى الصوت وتضخيم الصوت حتى 200 بالمئة"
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
            setPadding(0, dp(2), 0, dp(8))
        }
        presetMuteBtn = makePresetButton("🔇 كتم") { toggleMute() }
        preset100Btn = makePresetButton("100%") { setVolumePercent(100) }
        preset150Btn = makePresetButton("🔊 150%") { setVolumePercent(150) }
        preset200Btn = makePresetButton("🔥 200%") { setVolumePercent(200) }

        val presetLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(dp(3), 0, dp(3), 0)
        }
        presetRow.addView(presetMuteBtn, presetLp)
        presetRow.addView(preset100Btn, LinearLayout.LayoutParams(presetLp))
        presetRow.addView(preset150Btn, LinearLayout.LayoutParams(presetLp))
        presetRow.addView(preset200Btn, LinearLayout.LayoutParams(presetLp))

        val playbackRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        playPauseButton = makeActionButton("⏸ إيقاف", Color.rgb(19, 201, 243), Color.rgb(4, 25, 42)) {
            togglePlayPause()
        }
        aspectButton = makeActionButton("ملائمة الشاشة", Color.rgb(18, 47, 78), Color.WHITE) {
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

        normalControlDeck.addView(volumeHeader)
        normalControlDeck.addView(sliderRow)
        normalControlDeck.addView(presetRow)
        normalControlDeck.addView(playbackRow)

        // --- Horizontal Cinema Floating Top Bar (translucent overlay, zero video squeeze) ---
        cinemaTopBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.argb(198, 6, 20, 40))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
            isClickable = true
        }
        val cinemaBackBtn = makeCompactButton("→ رجوع", Color.argb(220, 16, 44, 75), Color.rgb(42, 134, 178), Color.rgb(218, 246, 255)) {
            close()
        }
        val cinemaTitleWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
        }
        val cinemaTitle = TextView(activity).apply {
            text = "بث الكامل HD  "
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        cinemaStatusBadge = TextView(activity).apply {
            text = "● جاري الاتصال..."
            setTextColor(Color.rgb(255, 198, 92))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        cinemaTitleWrap.addView(cinemaTitle)
        cinemaTitleWrap.addView(cinemaStatusBadge)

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
        cinemaTopBar.addView(cinemaAspectBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(6) })
        cinemaTopBar.addView(cinemaReloadBtn, LinearLayout.LayoutParams(dp(44), dp(40)).apply { marginEnd = dp(6) })
        cinemaTopBar.addView(cinemaCollapseBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)))

        // --- Horizontal Cinema Floating Bottom Bar (single compact row: Play/Pause + Volume 0-200% + Boost + VLC/MX) ---
        cinemaBottomBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.argb(210, 6, 20, 40))
            setPadding(dp(10), dp(6), dp(10), dp(6))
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
            contentDescription = "شريط مستوى الصوت وتضخيم الصوت حتى 200 بالمئة"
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
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = roundedBg(Color.rgb(12, 42, 68), Color.rgb(36, 210, 160), dp(10))
        }
        cinemaPreset150Btn = makeCompactButton("150%", Color.argb(220, 16, 42, 72), Color.rgb(42, 114, 156), Color.WHITE) {
            setVolumePercent(150)
        }
        cinemaPreset200Btn = makeCompactButton("200%", Color.argb(220, 16, 42, 72), Color.rgb(42, 114, 156), Color.WHITE) {
            setVolumePercent(200)
        }
        val cinemaVlcBtn = makeCompactButton("VLC", Color.rgb(184, 98, 12), Color.rgb(184, 98, 12), Color.WHITE) {
            onExternalPlayerRequested(currentStreamUrl, "org.videolan.vlc")
        }
        val cinemaMxBtn = makeCompactButton("MX", Color.rgb(25, 118, 210), Color.rgb(25, 118, 210), Color.WHITE) {
            onExternalPlayerRequested(currentStreamUrl, "com.mxtech.videoplayer.ad")
        }

        cinemaBottomBar.addView(cinemaPlayPauseBtn, LinearLayout.LayoutParams(dp(44), dp(40)).apply { marginEnd = dp(6) })
        cinemaBottomBar.addView(cinemaMuteBtn, LinearLayout.LayoutParams(dp(44), dp(40)).apply { marginEnd = dp(6) })
        cinemaBottomBar.addView(cinemaVolumeSeekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        cinemaBottomBar.addView(cinemaVolumeLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        cinemaBottomBar.addView(cinemaPreset150Btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(4) })
        cinemaBottomBar.addView(cinemaPreset200Btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(6) })
        cinemaBottomBar.addView(cinemaVlcBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(4) })
        cinemaBottomBar.addView(cinemaMxBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)))

        // --- Assemble Normal Portrait Container + Overlay Bars inside playerCanvas ---
        val portraitShell = LinearLayout(activity).apply {
            tag = "portrait_shell"
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        portraitShell.addView(normalTopBar, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))
        portraitShell.addView(normalTopDivider, LinearLayout.LayoutParams(-1, dp(1)))
        portraitShell.addView(stageContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        portraitShell.addView(normalControlDeck, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))

        playerCanvas.addView(portraitShell, FrameLayout.LayoutParams(-1, -1))
        playerCanvas.addView(cinemaTopBar, FrameLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        playerCanvas.addView(cinemaBottomBar, FrameLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        rootView.addView(playerCanvas, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        refreshVolumeUi()
    }

    fun isVisible(): Boolean = rootView.visibility == View.VISIBLE

    fun currentVolume(): Int = currentVolumePercent

    fun open(url: String = HD_STREAM_URL, initialVolumePercent: Int = currentVolumePercent) {
        currentStreamUrl = url.ifBlank { HD_STREAM_URL }
        userPaused = false
        retryDelayMs = 2500L
        horizontalExpanded = false
        cinemaHudVisible = true
        currentVolumePercent = initialVolumePercent.coerceIn(0, MAX_VOLUME_PERCENT)
        if (currentVolumePercent > 0) lastNonZeroVolume = currentVolumePercent
        refreshVolumeUi()

        val alreadyPlaying = isVisible() && isPrepared && mediaPlayer?.isPlaying == true
        rootView.visibility = View.VISIBLE
        rootView.bringToFront()
        applyPlayerLayout(force = true)
        if (alreadyPlaying) {
            applyVolumeToPlayer()
            return
        }
        ensureAudibleDeviceStream()
        showErrorHidden()
        showLoading("جاري تشغيل بث HD بالصوت المباشر…")
        updateStatus("● جاري الاتصال...", Color.rgb(255, 198, 92))
        if (surfaceReady) {
            startStream(currentStreamUrl)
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
        abandonAudioFocus()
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
            if (mediaPlayer?.isPlaying == true) {
                mediaPlayer?.pause()
            }
        }
    }

    fun onResume() {
        if (!isVisible()) return
        applyPlayerLayout(force = true)
        if (userPaused) {
            updatePlayPauseButton()
            return
        }
        val mp = mediaPlayer
        if (mp != null && isPrepared) {
            requestAudioFocus()
            videoSurface?.takeIf { surfaceReady }?.let { surface ->
                runCatching { mp.setSurface(surface) }
            }
            runCatching { mp.start() }.onFailure { reconnectStream() }
            applyVolumeToPlayer()
            updatePlayPauseButton()
            updateStatus("🔴 مباشر · يعمل الآن", Color.rgb(90, 240, 178))
        } else if (surfaceReady) {
            startStream(currentStreamUrl)
        }
    }

    fun destroy() {
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(loadingTimeoutRunnable)
        releasePlayer()
        runCatching { videoSurface?.release() }
        videoSurface = null
        abandonAudioFocus()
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
        val label = if (fillMode) "ملء الشاشة" else "ملائمة الشاشة"
        aspectButton.text = label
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
            rotateInner == lastAppliedRotated
        ) {
            return
        }
        lastCanvasW = targetW
        lastCanvasH = targetH
        lastAppliedCinemaMode = cinema
        lastAppliedRotated = rotateInner

        val lp = (playerCanvas.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
        lp.width = targetW
        lp.height = targetH
        lp.gravity = Gravity.CENTER
        playerCanvas.layoutParams = lp
        playerCanvas.rotation = if (rotateInner) 90f else 0f

        normalTopBar.visibility = if (cinema) View.GONE else View.VISIBLE
        normalTopDivider.visibility = if (cinema) View.GONE else View.VISIBLE
        normalControlDeck.visibility = if (cinema) View.GONE else View.VISIBLE
        expandButton.text = if (horizontalExpanded) "⤡ تصغير" else "⛶ تكبير"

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
        showErrorHidden()
        showLoading("جاري إعادة الاتصال ببث HD…")
        updateStatus("● إعادة الاتصال...", Color.rgb(255, 198, 92))
        startStream(currentStreamUrl)
    }

    private fun startStream(url: String) {
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(loadingTimeoutRunnable)
        releasePlayer()
        isPrepared = false
        showErrorHidden()
        showLoading("جاري الاتصال ببث HD…")
        updateStatus("● جاري الاتصال...", Color.rgb(255, 198, 92))
        requestAudioFocus()
        mainHandler.postDelayed(loadingTimeoutRunnable, 18000L)

        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                videoSurface?.takeIf { surfaceReady }?.let { surface ->
                    setSurface(surface)
                }
                setScreenOnWhilePlaying(true)
                setDataSource(activity, Uri.parse(url))
                setOnVideoSizeChangedListener { _, width, height ->
                    if (width > 0 && height > 0) {
                        this@HdPlayerOverlay.videoWidth = width
                        this@HdPlayerOverlay.videoHeight = height
                        updateVideoLayout()
                    }
                }
                setOnPreparedListener { player ->
                    mainHandler.removeCallbacks(loadingTimeoutRunnable)
                    isPrepared = true
                    retryDelayMs = 2500L
                    attachLoudnessEnhancer(player.audioSessionId)
                    applyVolumeToPlayer()
                    if (!userPaused && isVisible()) {
                        runCatching { player.start() }
                        hideLoading()
                        showErrorHidden()
                        updateStatus("🔴 مباشر · يعمل الآن", Color.rgb(90, 240, 178))
                    }
                    updatePlayPauseButton()
                    updateVideoLayout()
                }
                setOnInfoListener { _, what, _ ->
                    when (what) {
                        MediaPlayer.MEDIA_INFO_BUFFERING_START -> {
                            showLoading("جاري التحميل المؤقت للبث…")
                            updateStatus("● جاري التحميل...", Color.rgb(255, 198, 92))
                        }
                        MediaPlayer.MEDIA_INFO_BUFFERING_END,
                        MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                            hideLoading()
                            showErrorHidden()
                            updateStatus("🔴 مباشر · يعمل الآن", Color.rgb(90, 240, 178))
                        }
                    }
                    false
                }
                setOnErrorListener { _, what, extra ->
                    Log.w("AlkamelNet", "HD MediaPlayer error what=$what extra=$extra")
                    mainHandler.removeCallbacks(loadingTimeoutRunnable)
                    isPrepared = false
                    releasePlayer()
                    if (isVisible() && !userPaused) {
                        showError("تعذر تشغيل بث HD حالياً (رمز $what).\nسيتم المحاولة مجدداً أو يمكنك استخدام VLC / MX Player.")
                        updateStatus("● انقطع البث", Color.rgb(255, 120, 120))
                        mainHandler.postDelayed(retryRunnable, retryDelayMs)
                        retryDelayMs = (retryDelayMs * 2).coerceAtMost(15000L)
                    }
                    true
                }
                setOnCompletionListener {
                    if (isVisible() && !userPaused) {
                        updateStatus("● إعادة ربط البث...", Color.rgb(255, 198, 92))
                        mainHandler.postDelayed(retryRunnable, 1500L)
                    }
                }
                prepareAsync()
            }
            mediaPlayer = mp
            updatePlayPauseButton()
        } catch (e: Exception) {
            Log.e("AlkamelNet", "Unable to initialize HD stream player", e)
            mainHandler.removeCallbacks(loadingTimeoutRunnable)
            showError("تعذر بدء بث HD: ${e.localizedMessage ?: "تحقق من اتصال الشبكة"}")
            updateStatus("● خطأ في البث", Color.rgb(255, 120, 120))
        }
    }

    private fun attachLoudnessEnhancer(audioSessionId: Int) {
        runCatching { loudnessEnhancer?.release() }
        loudnessEnhancer = null
        if (audioSessionId == 0 || audioSessionId == AudioManager.ERROR) return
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
        val mp = mediaPlayer ?: return
        val pct = currentVolumePercent.coerceIn(0, MAX_VOLUME_PERCENT)
        if (pct <= 100) {
            val scalar = pct / 100f
            runCatching { mp.setVolume(scalar, scalar) }
            runCatching {
                loudnessEnhancer?.apply {
                    setTargetGain(0)
                    enabled = false
                }
            }
        } else {
            runCatching { mp.setVolume(1f, 1f) }
            val extra = (pct - 100) / 100f
            val gainMb = (extra * MAX_BOOST_GAIN_MB).toInt().coerceIn(0, MAX_BOOST_GAIN_MB)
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
        stylePreset(cinemaPreset150Btn, pct == 150, Color.rgb(228, 152, 20))
        stylePreset(cinemaPreset200Btn, pct == 200, Color.rgb(220, 88, 42))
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
        val mp = mediaPlayer
        if (mp == null || !isPrepared) {
            reconnectStream()
            return
        }
        if (mp.isPlaying) {
            userPaused = true
            runCatching { mp.pause() }
            updateStatus("⏸ متوقف مؤقتاً", Color.rgb(186, 212, 236))
        } else {
            userPaused = false
            requestAudioFocus()
            runCatching { mp.start() }
            applyVolumeToPlayer()
            updateStatus("🔴 مباشر · يعمل الآن", Color.rgb(90, 240, 178))
        }
        updatePlayPauseButton()
    }

    private fun updatePlayPauseButton() {
        val playing = mediaPlayer?.isPlaying == true && !userPaused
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

    private fun requestAudioFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener { }
                    .build()
                audioFocusRequest = req
                audioManager.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
        }
    }

    private fun abandonAudioFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        }
    }

    private fun releasePlayer() {
        runCatching { loudnessEnhancer?.enabled = false }
        runCatching { loudnessEnhancer?.release() }
        loudnessEnhancer = null
        mediaPlayer?.let { mp ->
            runCatching { mp.setSurface(null) }
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        mediaPlayer = null
        isPrepared = false
    }

    private fun showLoading(message: String) {
        loadingText.text = message
        loadingOverlay.visibility = View.VISIBLE
    }

    private fun hideLoading() {
        loadingOverlay.visibility = View.GONE
    }

    private fun showError(message: String) {
        hideLoading()
        errorText.text = message
        errorOverlay.visibility = View.VISIBLE
    }

    private fun showErrorHidden() {
        errorOverlay.visibility = View.GONE
    }

    private fun updateStatus(text: String, color: Int) {
        statusBadge.text = text
        statusBadge.setTextColor(color)
        cinemaStatusBadge.text = text
        cinemaStatusBadge.setTextColor(color)
    }

    private fun makePresetButton(label: String, onClick: () -> Unit): Button {
        return Button(activity).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = dp(48)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = roundedBg(Color.rgb(16, 42, 72), Color.rgb(42, 114, 156), dp(10))
            setOnClickListener { onClick() }
        }
    }

    private fun makeActionButton(label: String, bgColor: Int, txtColor: Int, onClick: () -> Unit): Button {
        return Button(activity).apply {
            text = label
            setTextColor(txtColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = dp(48)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = roundedBg(bgColor, bgColor, dp(12))
            setOnClickListener { onClick() }
        }
    }

    private fun makeCompactButton(label: String, fillColor: Int, strokeColor: Int, txtColor: Int, onClick: () -> Unit): Button {
        return Button(activity).apply {
            text = label
            setTextColor(txtColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = dp(40)
            minWidth = dp(44)
            setPadding(dp(10), dp(2), dp(10), dp(2))
            background = roundedBg(fillColor, strokeColor, dp(10))
            setOnClickListener { onClick() }
        }
    }

    private fun roundedBg(fillColor: Int, strokeColor: Int, radiusPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            activity.resources.displayMetrics
        ).toInt()
}
