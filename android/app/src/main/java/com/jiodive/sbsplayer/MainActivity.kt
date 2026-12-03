package com.jiodive.sbsplayer

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: VrSbsRenderer
    private var player: ExoPlayer? = null

    private lateinit var hudRoot: LinearLayout
    private lateinit var opticsPanel: LinearLayout
    private lateinit var emptyOverlay: LinearLayout
    private lateinit var subLeftView: TextView
    private lateinit var subRightView: TextView

    private lateinit var titleText: TextView
    private lateinit var statsText: TextView
    private lateinit var playPauseBtn: Button
    private lateinit var audioBtn: Button
    private lateinit var subsBtn: Button
    private lateinit var seekBar: SeekBar
    private lateinit var timeText: TextView

    private lateinit var scaleLabel: TextView
    private lateinit var ipdLabel: TextView
    private lateinit var warpLabel: TextView
    private lateinit var scaleSeek: SeekBar
    private lateinit var ipdSeek: SeekBar
    private lateinit var warpSeek: SeekBar
    private lateinit var zoomBtn: Button

    private var currentVideoUri: Uri? = null
    private var currentSubUri: Uri? = null
    private var audioTrackIndex: Int = 0
    private var audioTrackCount: Int = 0
    private var subsEnabled: Boolean = true
    private var hudVisible: Boolean = true
    private var isSeeking: Boolean = false

    private val handler = Handler(Looper.getMainLooper())
    private val autoHideHud = Runnable {
        if (player?.isPlaying == true && opticsPanel.visibility != View.VISIBLE) {
            hudVisible = false
            hudRoot.visibility = View.GONE
        }
    }
    private var lastTickCount = 0
    private val timeUpdater = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && !isSeeking) {
                val dur = p.duration.coerceAtLeast(1L)
                val pos = p.currentPosition.coerceIn(0L, dur)
                seekBar.max = 1000
                seekBar.progress = ((pos * 1000L) / dur).toInt()
                timeText.text = "${fmtTime(pos)} / ${fmtTime(dur)}"
            }
            lastTickCount++
            if (lastTickCount % 2 == 0) {
                val fps = renderer.consumeFps()
                val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val memInfo = ActivityManager.MemoryInfo()
                am.getMemoryInfo(memInfo)
                val appMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024f * 1024f)
                val nativeMb = android.os.Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)
                statsText.text = String.format("RAM: %.0fMB | %dfps | Offline", appMb + nativeMb, fps)
            }
            handler.postDelayed(this, 500)
        }
    }

    private val pickMovieLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {}
                currentVideoUri = uri
                currentSubUri = null
                loadMedia(uri, null)
                emptyOverlay.visibility = View.GONE
                handler.removeCallbacks(autoHideHud)
                handler.postDelayed(autoHideHud, 3000)
            }
        }

    private val pickSubLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                currentSubUri = uri
                currentVideoUri?.let { vUri ->
                    val pos = player?.currentPosition ?: 0L
                    loadMedia(vUri, uri, pos)
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. OpenGL ES 3.0 60 FPS Live SBS View
        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
        }
        renderer = VrSbsRenderer(
            onSurfaceReady = { surface ->
                runOnUiThread {
                    initPlayer(surface)
                }
            },
            requestRender = {
                glView.requestRender()
            }
        )
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        glView.setOnClickListener {
            hudVisible = !hudVisible
            hudRoot.visibility = if (hudVisible) View.VISIBLE else View.GONE
        }
        root.addView(glView, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        // 2. Dual Mirrored VR Subtitles (Left & Right Eye)
        val subRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, 0, 0, dp(42))
        }
        subLeftView = createSubtitleView()
        subRightView = createSubtitleView()
        subRow.addView(subLeftView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        subRow.addView(subRightView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(subRow, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        // 3. Initial Empty State Card
        emptyOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#CC06080E"))
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val appTitle = TextView(this).apply {
            text = "JIODIVE VR PLAYER"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        val appSub = TextView(this).apply {
            text = "Live 60 FPS Side-by-Side Playback • Zero Export Needed"
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(20))
        }
        val openFirstBtn = createGlassButton("Select Movie from Phone", primary = true) {
            pickMovieLauncher.launch(arrayOf("*/*"))
        }
        emptyOverlay.addView(appTitle)
        emptyOverlay.addView(appSub)
        emptyOverlay.addView(openFirstBtn, LinearLayout.LayoutParams(dp(260), dp(46)))
        root.addView(emptyOverlay, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        // 4. Translucent HUD Overlay
        hudRoot = buildHudOverlay()
        root.addView(hudRoot, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        setContentView(root)
        applyPixel9aFirstPreset()
        handler.post(timeUpdater)
    }

    private fun buildHudOverlay(): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassBg("#CC111622", "#33FFFFFF")
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        titleText = TextView(this).apply {
            text = "JioDive VR Player"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        statsText = TextView(this).apply {
            text = "RAM: --MB | 0fps | Offline"
            setTextColor(Color.parseColor("#34D399"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), 0, dp(6), 0)
        }
        val openBtn = createGlassButton("Open Movie") { pickMovieLauncher.launch(arrayOf("*/*")) }
        val p1Btn = createGlassButton("Pixel 9a First") { applyPixel9aFirstPreset() }
        val p2Btn = createGlassButton("Far-Lens HD") { applyFarLensPreset() }
        audioBtn = createGlassButton("Audio") { cycleAudioTrack() }
        subsBtn = createGlassButton("Subs: ON") { toggleSubtitles() }
        val srtBtn = createGlassButton(".SRT") { pickSubLauncher.launch(arrayOf("*/*")) }
        val opticsBtn = createGlassButton("Optics", active = true) {
            opticsPanel.visibility = if (opticsPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        topBar.addView(titleText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(statsText)
        listOf(openBtn, p1Btn, p2Btn, audioBtn, subsBtn, srtBtn, opticsBtn).forEach { b ->
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                marginStart = dp(6)
            }
            topBar.addView(b, lp)
        }
        outer.addView(topBar, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

        // Collapsible Live Optics Panel
        opticsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = glassBg("#D9111622", "#3338BDF8")
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        scaleLabel = TextView(this).apply { setTextColor(Color.parseColor("#7DD3FC")); textSize = 11f }
        scaleSeek = SeekBar(this).apply {
            max = 35 // 60..95
            progress = 10
            setOnSeekBarChangeListener(simpleSeek { p ->
                val pct = 60 + p
                renderer.screenScale = pct / 100f
                scaleLabel.text = "Screen Size: $pct%"
                glView.requestRender()
            })
        }
        ipdLabel = TextView(this).apply { setTextColor(Color.parseColor("#7DD3FC")); textSize = 11f }
        ipdSeek = SeekBar(this).apply {
            max = 180
            progress = 90
            setOnSeekBarChangeListener(simpleSeek { p ->
                renderer.inwardShiftNorm = p / 1212f
                ipdLabel.text = "Eye Inward IPD Shift: +$p px"
                glView.requestRender()
            })
        }
        warpLabel = TextView(this).apply { setTextColor(Color.parseColor("#FBBF24")); textSize = 11f }
        warpSeek = SeekBar(this).apply {
            max = 25
            progress = 14
            setOnSeekBarChangeListener(simpleSeek { p ->
                renderer.barrelStrength = p / 100f
                warpLabel.text = "YouTube VR Barrel Warp: $p%"
                glView.requestRender()
            })
        }
        zoomBtn = createGlassButton("Framing: Fit Full") {
            renderer.cinemaZoom = !renderer.cinemaZoom
            zoomBtn.text = if (renderer.cinemaZoom) "Framing: Cinema Zoom" else "Framing: Fit Full"
            glView.requestRender()
        }

        opticsPanel.addView(scaleLabel)
        opticsPanel.addView(scaleSeek)
        opticsPanel.addView(ipdLabel)
        opticsPanel.addView(ipdSeek)
        opticsPanel.addView(warpLabel)
        opticsPanel.addView(warpSeek)
        opticsPanel.addView(zoomBtn, LinearLayout.LayoutParams(dp(170), dp(34)).apply { topMargin = dp(6) })

        val opticsLp = LinearLayout.LayoutParams(dp(320), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.END
            topMargin = dp(8)
        }
        outer.addView(opticsPanel, opticsLp)

        // Spacer
        outer.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        // Bottom Transport Bar
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassBg("#CC111622", "#33FFFFFF")
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        playPauseBtn = createGlassButton("Pause", active = true) {
            player?.let { p ->
                if (p.isPlaying) {
                    p.pause()
                    playPauseBtn.text = "Play"
                } else {
                    p.play()
                    playPauseBtn.text = "Pause"
                }
            }
        }
        val backBtn = createGlassButton("-10s") {
            player?.let { p -> p.seekTo((p.currentPosition - 10_000L).coerceAtLeast(0L)) }
        }
        val fwdBtn = createGlassButton("+10s") {
            player?.let { p -> p.seekTo((p.currentPosition + 10_000L).coerceAtMost(p.duration.coerceAtLeast(0L))) }
        }
        seekBar = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = player?.duration?.coerceAtLeast(1L) ?: 1L
                        val target = (dur * progress) / 1000L
                        timeText.text = "${fmtTime(target)} / ${fmtTime(dur)}"
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { isSeeking = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isSeeking = false
                    val dur = player?.duration?.coerceAtLeast(1L) ?: 1L
                    player?.seekTo((dur * (sb?.progress ?: 0)) / 1000L)
                }
            })
        }
        timeText = TextView(this).apply {
            text = "00:00:00 / 00:00:00"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
        }

        bottomBar.addView(playPauseBtn, LinearLayout.LayoutParams(dp(72), dp(34)))
        bottomBar.addView(backBtn, LinearLayout.LayoutParams(dp(54), dp(34)).apply { marginStart = dp(6) })
        bottomBar.addView(fwdBtn, LinearLayout.LayoutParams(dp(54), dp(34)).apply { marginStart = dp(6) })
        bottomBar.addView(seekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        })
        bottomBar.addView(timeText)
        outer.addView(bottomBar, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

        return outer
    }

    private fun initPlayer(surface: android.view.Surface) {
        if (player != null) return
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, 1_500, 3_000)
            .build()
        player = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .build()
            .apply {
            setVideoSurface(surface)
            addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        renderer.videoAspect = videoSize.width.toFloat() / videoSize.height.toFloat()
                        glView.requestRender()
                    }
                }
                override fun onCues(cueGroup: CueGroup) {
                    val txt = cueGroup.cues.joinToString("\n") { it.text?.toString() ?: "" }.trim()
                    val vis = if (subsEnabled && txt.isNotEmpty()) View.VISIBLE else View.GONE
                    subLeftView.text = txt
                    subRightView.text = txt
                    subLeftView.visibility = vis
                    subRightView.visibility = vis
                }
                override fun onTracksChanged(tracks: Tracks) {
                    val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                    audioTrackCount = audioGroups.size
                    audioBtn.text = if (audioTrackCount > 1) "Audio #${audioTrackIndex + 1}" else "Audio"
                }
            })
        }
    }

    private fun loadMedia(videoUri: Uri, subUri: Uri?, seekMs: Long = 0L) {
        val p = player ?: return
        val builder = MediaItem.Builder().setUri(videoUri)
        if (subUri != null) {
            val subConfig = MediaItem.SubtitleConfiguration.Builder(subUri)
                .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            builder.setSubtitleConfigurations(listOf(subConfig))
        }
        titleText.text = videoUri.lastPathSegment?.substringAfterLast('/') ?: "Movie"
        p.setMediaItem(builder.build())
        p.prepare()
        if (seekMs > 0L) p.seekTo(seekMs)
        p.playWhenReady = true
        playPauseBtn.text = "Pause"
    }

    private fun applyPixel9aFirstPreset() {
        renderer.cinemaZoom = false
        renderer.screenScale = 0.70f
        renderer.inwardShiftNorm = 90f / 1212f
        renderer.barrelStrength = 0.14f
        scaleSeek.progress = 10
        ipdSeek.progress = 90
        warpSeek.progress = 14
        scaleLabel.text = "Screen Size: 70%"
        ipdLabel.text = "Eye Inward IPD Shift: +90 px"
        warpLabel.text = "YouTube VR Barrel Warp: 14%"
        zoomBtn.text = "Framing: Fit Full"
        glView.requestRender()
    }

    private fun applyFarLensPreset() {
        renderer.cinemaZoom = false
        renderer.screenScale = 0.82f
        renderer.inwardShiftNorm = 130f / 1920f
        renderer.barrelStrength = 0.06f
        scaleSeek.progress = 22
        ipdSeek.progress = 82
        warpSeek.progress = 6
        scaleLabel.text = "Screen Size: 82%"
        ipdLabel.text = "Eye Inward IPD Shift: +82 px"
        warpLabel.text = "YouTube VR Barrel Warp: 6%"
        zoomBtn.text = "Framing: Fit Full"
        glView.requestRender()
    }

    private fun cycleAudioTrack() {
        val p = player ?: return
        val audioGroups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audioGroups.size <= 1) return
        audioTrackIndex = (audioTrackIndex + 1) % audioGroups.size
        val targetGroup = audioGroups[audioTrackIndex]
        p.trackSelectionParameters = p.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(TrackSelectionOverride(targetGroup.mediaTrackGroup, 0))
            .build()
        audioBtn.text = "Audio #${audioTrackIndex + 1}"
    }

    private fun toggleSubtitles() {
        subsEnabled = !subsEnabled
        subsBtn.text = if (subsEnabled) "Subs: ON" else "Subs: OFF"
        player?.let { p ->
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subsEnabled)
                .build()
        }
        if (!subsEnabled) {
            subLeftView.visibility = View.GONE
            subRightView.visibility = View.GONE
        }
    }

    private fun createSubtitleView(): TextView = TextView(this).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        gravity = Gravity.CENTER
        setShadowLayer(4f, 1f, 1f, Color.BLACK)
        visibility = View.GONE
        setPadding(dp(24), 0, dp(24), 0)
    }

    private fun createGlassButton(
        label: String,
        primary: Boolean = false,
        active: Boolean = false,
        onClick: () -> Unit
    ): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (primary) Color.parseColor("#05080F") else Color.parseColor("#F1F5F9"))
        background = when {
            primary -> glassBg("#E638BDF8", "#FF7DD3FC")
            active -> glassBg("#CC0E3A54", "#AA38BDF8")
            else -> glassBg("#B8191F2B", "#33FFFFFF")
        }
        setPadding(dp(10), 0, dp(10), 0)
        setOnClickListener { onClick() }
    }

    private fun glassBg(fillHex: String, strokeHex: String): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
        cornerRadius = dp(10).toFloat()
    }

    private fun simpleSeek(onChanged: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChanged(progress)
        }
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun fmtTime(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return String.format("%02d:%02d:%02d", h, m, s)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(timeUpdater)
        player?.release()
        renderer.release()
    }
}
