package com.jiodive.sbsplayer

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        private const val APP_VERSION = "v1.3.0"
        private const val GITHUB_REPO = "aryan4502/jiodive-sbs-studio"
    }

    private lateinit var homeScreen: ScrollView
    private lateinit var playerContainer: FrameLayout
    private lateinit var settingsOverlay: FrameLayout

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: VrSbsRenderer
    private var player: ExoPlayer? = null

    private lateinit var hudRoot: LinearLayout
    private lateinit var subLeftView: TextView
    private lateinit var subRightView: TextView

    // Home UI views
    private lateinit var homeMovieLabel: TextView
    private lateinit var homeSubLabel: TextView
    private lateinit var startVrBtn: Button
    private lateinit var exportVrBtn: Button
    private lateinit var exportCard: LinearLayout
    private lateinit var exportStatusText: TextView
    private lateinit var exportProgressBar: ProgressBar
    private lateinit var cancelExportBtn: Button
    private lateinit var homeScaleLabel: TextView
    private lateinit var homeIpdLabel: TextView
    private lateinit var homeWarpLabel: TextView
    private lateinit var homeScaleSeek: SeekBar
    private lateinit var homeIpdSeek: SeekBar
    private lateinit var homeWarpSeek: SeekBar
    private lateinit var homeZoomBtn: Button
    private val envButtons = mutableMapOf<VrEnvironment, Button>()
    private val followButtons = mutableMapOf<ScreenFollowMode, Button>()

    // Sensor head-tracking
    private lateinit var sensorManager: SensorManager
    private var rotSensor: Sensor? = null
    private val rawRotMatrix = FloatArray(16)
    private val remappedRotMatrix = FloatArray(16)

    // Player HUD views
    private lateinit var titleText: TextView
    private lateinit var statsText: TextView
    private lateinit var recenterBtn: Button
    private lateinit var lensTuneBtn: Button
    private lateinit var lensTunePanel: LinearLayout
    private lateinit var liveEnvBtn: Button
    private lateinit var liveFollowBtn: Button
    private lateinit var liveScaleLabel: TextView
    private lateinit var liveIpdLabel: TextView
    private lateinit var liveWarpLabel: TextView
    private lateinit var liveScaleSeek: SeekBar
    private lateinit var liveIpdSeek: SeekBar
    private lateinit var liveWarpSeek: SeekBar
    private lateinit var liveZoomBtn: Button
    private lateinit var playPauseBtn: Button
    private lateinit var audioBtn: Button
    private lateinit var subsBtn: Button
    private lateinit var seekBar: SeekBar
    private lateinit var timeText: TextView

    // Settings / OTA UI views
    private lateinit var updateStatusText: TextView
    private lateinit var updateNotesText: TextView
    private lateinit var updateProgressBar: ProgressBar
    private lateinit var checkUpdateBtn: Button
    private lateinit var installUpdateBtn: Button

    private var currentVideoUri: Uri? = null
    private var currentVideoName: String = "Movie"
    private var currentSubUri: Uri? = null
    private var activeTransformer: Transformer? = null
    private var isExporting: Boolean = false
    private var audioTrackIndex: Int = 0
    private var audioTrackCount: Int = 0
    private var subsEnabled: Boolean = true
    private var hudVisible: Boolean = true
    private var lensTuneVisible: Boolean = false
    private var isSeeking: Boolean = false
    private var isInVrPlayer: Boolean = false
    private var pendingPlayAfterSurface: Boolean = false

    private var pendingApkUrl: String? = null
    private var pendingApkSize: Long = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val autoHideHud = Runnable {
        if (isInVrPlayer && player?.isPlaying == true && !lensTuneVisible) {
            hudVisible = false
            hudRoot.visibility = View.GONE
        }
    }
    private var lastTickCount = 0
    private val timeUpdater = object : Runnable {
        override fun run() {
            val p = player
            if (isInVrPlayer && p != null && !isSeeking) {
                val dur = p.duration.coerceAtLeast(1L)
                val pos = p.currentPosition.coerceIn(0L, dur)
                seekBar.max = 1000
                seekBar.progress = ((pos * 1000L) / dur).toInt()
                timeText.text = "${fmtTime(pos)} / ${fmtTime(dur)}"
            }
            lastTickCount++
            if (isInVrPlayer && lastTickCount % 2 == 0) {
                val fps = renderer.consumeFps()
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
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {}
                currentVideoUri = uri
                val (name, sizeStr) = resolveDisplayNameAndSize(uri)
                currentVideoName = name
                homeMovieLabel.text = if (sizeStr.isNotEmpty()) "✓ Selected: $name ($sizeStr)" else "✓ Selected: $name"
                homeMovieLabel.setTextColor(Color.parseColor("#34D399"))
                homeMovieLabel.typeface = Typeface.DEFAULT_BOLD
                startVrBtn.isEnabled = true
                startVrBtn.alpha = 1.0f
                if (!isExporting) {
                    exportVrBtn.isEnabled = true
                    exportVrBtn.alpha = 1.0f
                }
            }
        }

    private val pickSubLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {}
                currentSubUri = uri
                val (name, _) = resolveDisplayNameAndSize(uri)
                homeSubLabel.text = "External Sub: $name"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        rotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#06080E"))
        }

        // 1. Portrait Home Screen
        homeScreen = buildHomeScreen()
        root.addView(homeScreen, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        // 2. Full-Screen Landscape Live VR Player Container
        playerContainer = buildPlayerContainer()
        playerContainer.visibility = View.GONE
        root.addView(playerContainer, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        // 3. Settings & OTA Updates Modal Overlay
        settingsOverlay = buildSettingsOverlay()
        settingsOverlay.visibility = View.GONE
        root.addView(settingsOverlay, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        setContentView(root)
        applyPixel9aFirstPreset()
        handler.post(timeUpdater)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (settingsOverlay.visibility == View.VISIBLE) {
                    settingsOverlay.visibility = View.GONE
                } else if (isInVrPlayer) {
                    exitVrPlayer()
                } else {
                    finish()
                }
            }
        })
    }

    private fun buildHomeScreen(): ScrollView {
        val scroll = ScrollView(this).apply {
            clipToPadding = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(28))
        }

        // Apply Android 15 safe-area insets so App Bar never overlaps status bar / camera cutout
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top + dp(8), bars.right, bars.bottom + dp(12))
            insets
        }

        // Clean Top App Bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassBg("#E6131A28", "#3338BDF8", radiusDp = 16)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val badge = TextView(this).apply {
            text = "VR"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = glassBg("#FF0C1829", "#AA38BDF8", radiusDp = 10)
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        val appTitle = TextView(this).apply {
            text = "JioDive VR Player"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val appSub = TextView(this).apply {
            text = "Pixel 9a Live SBS • $APP_VERSION"
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        titleCol.addView(appTitle)
        titleCol.addView(appSub)
        val settingsBtn = createGlassButton("⚙ Settings", active = true) {
            settingsOverlay.visibility = View.VISIBLE
        }
        header.addView(badge, LinearLayout.LayoutParams(dp(38), dp(38)))
        header.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(settingsBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)))
        col.addView(header)

        // Card 1: Select Movie
        val card1 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassBg("#CC111622", "#22FFFFFF", radiusDp = 16)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        card1.addView(sectionLabel("1. SELECT MOVIE (OFFLINE)"))
        val pickBtn = createGlassButton("Select Movie from Phone", active = true) {
            pickMovieLauncher.launch(arrayOf("*/*"))
        }
        card1.addView(pickBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
            topMargin = dp(10)
        })
        homeMovieLabel = TextView(this).apply {
            text = "No movie selected (supports .mp4, .mkv & extensionless files)"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(10), 0, dp(8))
        }
        card1.addView(homeMovieLabel)

        val subRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        homeSubLabel = TextView(this).apply {
            text = "Subtitles: Embedded (Auto)"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        val pickSrtBtn = createGlassButton("Pick .SRT") { pickSubLauncher.launch(arrayOf("*/*")) }
        subRow.addView(homeSubLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        subRow.addView(pickSrtBtn, LinearLayout.LayoutParams(dp(92), dp(34)))
        card1.addView(subRow)
        col.addView(card1, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })

        // Card 2: Presets & Calibration
        val card2 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassBg("#CC111622", "#22FFFFFF", radiusDp = 16)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        card2.addView(sectionLabel("2. PIXEL 9a + JIODIVE PRESETS"))
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val p1Btn = createGlassButton("Pixel 9a First Preset", active = true) { applyPixel9aFirstPreset() }
        val p2Btn = createGlassButton("Far-Lens HD") { applyFarLensPreset() }
        presetRow.addView(p1Btn, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
        presetRow.addView(p2Btn, LinearLayout.LayoutParams(0, dp(40), 1f))
        card2.addView(presetRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
            bottomMargin = dp(12)
        })

        homeScaleLabel = TextView(this).apply { setTextColor(Color.parseColor("#7DD3FC")); textSize = 11f; setPadding(0, dp(4), 0, dp(2)) }
        homeScaleSeek = createTintedSeekBar(35, 10, "#38BDF8") { p -> updateScalePct(60 + p) }
        homeIpdLabel = TextView(this).apply { setTextColor(Color.parseColor("#7DD3FC")); textSize = 11f; setPadding(0, dp(8), 0, dp(2)) }
        homeIpdSeek = createTintedSeekBar(180, 90, "#38BDF8") { p -> updateIpdPx(p) }
        homeWarpLabel = TextView(this).apply { setTextColor(Color.parseColor("#FBBF24")); textSize = 11f; setPadding(0, dp(8), 0, dp(2)) }
        homeWarpSeek = createTintedSeekBar(25, 14, "#F59E0B") { p -> updateWarpPct(p) }
        homeZoomBtn = createGlassButton("Framing: Fit Full") { toggleFraming() }

        card2.addView(homeScaleLabel)
        card2.addView(homeScaleSeek)
        card2.addView(homeIpdLabel)
        card2.addView(homeIpdSeek)
        card2.addView(homeWarpLabel)
        card2.addView(homeWarpSeek)
        card2.addView(homeZoomBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(36)).apply {
            topMargin = dp(12)
        })
        col.addView(card2, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })

        // Card 3: 3D Virtual Environment & Lie-Down Screen Follow
        val card3 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassBg("#CC111622", "#22FFFFFF", radiusDp = 16)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        card3.addView(sectionLabel("3. 3D VIRTUAL ENVIRONMENT & POSTURE"))

        val envRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val envRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val bTheater = createGlassButton("🎬 IMAX Theater", active = true) { selectEnvironment(VrEnvironment.IMAX_THEATER) }
        val bLounge = createGlassButton("🛋 Cozy Lounge") { selectEnvironment(VrEnvironment.COZY_LOUNGE) }
        val bSpace = createGlassButton("🌌 Cosmic Space") { selectEnvironment(VrEnvironment.COSMIC_SPACE) }
        val bBlack = createGlassButton("⬛ Pure Black") { selectEnvironment(VrEnvironment.PURE_BLACK) }
        envButtons[VrEnvironment.IMAX_THEATER] = bTheater
        envButtons[VrEnvironment.COZY_LOUNGE] = bLounge
        envButtons[VrEnvironment.COSMIC_SPACE] = bSpace
        envButtons[VrEnvironment.PURE_BLACK] = bBlack

        envRow1.addView(bTheater, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(8) })
        envRow1.addView(bLounge, LinearLayout.LayoutParams(0, dp(38), 1f))
        envRow2.addView(bSpace, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(8) })
        envRow2.addView(bBlack, LinearLayout.LayoutParams(0, dp(38), 1f))

        card3.addView(envRow1, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        card3.addView(envRow2, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
            bottomMargin = dp(10)
        })

        card3.addView(sectionLabel("SCREEN FOLLOW (SITTING / LYING DOWN)"))
        val followRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val fAuto = createGlassButton("🛏 Auto-Recline", active = true) { selectFollowMode(ScreenFollowMode.AUTO_RECLINE) }
        val fFront = createGlassButton("🎯 Always Front") { selectFollowMode(ScreenFollowMode.LOCKED_FRONT) }
        val fFixed = createGlassButton("🏛 Fixed Room") { selectFollowMode(ScreenFollowMode.FIXED_ROOM) }
        followButtons[ScreenFollowMode.AUTO_RECLINE] = fAuto
        followButtons[ScreenFollowMode.LOCKED_FRONT] = fFront
        followButtons[ScreenFollowMode.FIXED_ROOM] = fFixed

        followRow.addView(fAuto, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
        followRow.addView(fFront, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
        followRow.addView(fFixed, LinearLayout.LayoutParams(0, dp(36), 1f))
        card3.addView(followRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        col.addView(card3, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })

        // Step 3: Start Live VR Playback & Export SBS Movie
        startVrBtn = createGlassButton("▶  Start Live VR Playback (SBS)", primary = true) {
            currentVideoUri?.let { enterVrPlayer(it, currentSubUri) }
        }.apply {
            isEnabled = false
            alpha = 0.45f
        }
        col.addView(startVrBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply {
            topMargin = dp(18)
        })

        exportVrBtn = createGlassButton("⬇  Export SBS Movie to Phone (.mp4)", active = true) {
            currentVideoUri?.let { startSbsExport(it) }
        }.apply {
            isEnabled = false
            alpha = 0.45f
        }
        col.addView(exportVrBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply {
            topMargin = dp(10)
        })

        exportCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassBg("#CC111622", "#4438BDF8", radiusDp = 14)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            visibility = View.GONE
        }
        exportStatusText = TextView(this).apply {
            text = "Preparing SBS export..."
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
        }
        exportProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
        }
        cancelExportBtn = createGlassButton("Cancel Export") { cancelSbsExport() }
        exportCard.addView(exportStatusText)
        exportCard.addView(exportProgressBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)).apply {
            topMargin = dp(8)
            bottomMargin = dp(10)
        })
        exportCard.addView(cancelExportBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(36)))
        col.addView(exportCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        scroll.addView(col)
        return scroll
    }

    private fun buildPlayerContainer(): FrameLayout {
        val container = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        glView = GLSurfaceView(this).apply { setEGLContextClientVersion(3) }
        renderer = VrSbsRenderer(
            onSurfaceReady = { surface -> runOnUiThread { initPlayer(surface) } },
            requestRender = { glView.requestRender() }
        )
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        glView.setOnClickListener {
            hudVisible = !hudVisible
            hudRoot.visibility = if (hudVisible) View.VISIBLE else View.GONE
            handler.removeCallbacks(autoHideHud)
            if (hudVisible) handler.postDelayed(autoHideHud, 3500)
        }
        container.addView(glView, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        // Mirrored Subtitles
        val subRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, 0, 0, dp(36))
        }
        subLeftView = createSubtitleView()
        subRightView = createSubtitleView()
        subRow.addView(subLeftView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        subRow.addView(subRightView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(subRow, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        // Minimal Translucent HUD
        hudRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassBg("#CC111622", "#33FFFFFF")
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val exitBtn = createGlassButton("← Exit") { exitVrPlayer() }
        titleText = TextView(this).apply {
            text = "Live VR"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            setPadding(dp(10), 0, dp(6), 0)
        }
        statsText = TextView(this).apply {
            text = "RAM: --MB | 0fps | Offline"
            setTextColor(Color.parseColor("#34D399"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
        }
        audioBtn = createGlassButton("Audio") { cycleAudioTrack() }
        subsBtn = createGlassButton("Subs: ON") { toggleSubtitles() }
        recenterBtn = createGlassButton("🎯 Recenter", active = true) { renderer.recenterView() }
        lensTuneBtn = createGlassButton("🎛 Lens Tune", active = true) { toggleLensTunePanel() }
        topBar.addView(exitBtn, LinearLayout.LayoutParams(dp(64), dp(32)))
        topBar.addView(titleText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(statsText)
        topBar.addView(recenterBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)).apply { marginStart = dp(6) })
        topBar.addView(lensTuneBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)).apply { marginStart = dp(6) })
        topBar.addView(audioBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)).apply { marginStart = dp(6) })
        topBar.addView(subsBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)).apply { marginStart = dp(6) })
        hudRoot.addView(topBar)

        // Live Lens Calibration Panel (toggled via Lens Tune while watching VR)
        lensTunePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassBg("#E6101622", "#6638BDF8", radiusDp = 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            setOnClickListener { /* absorb taps */ }
        }
        val tuneHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tuneTitle = TextView(this).apply {
            text = "LIVE LENS CALIBRATION (Adjusts Instantly)"
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val p1Live = createGlassButton("Pixel 9a", active = true) { applyPixel9aFirstPreset() }
        val p2Live = createGlassButton("Far-Lens") { applyFarLensPreset() }
        val doneTune = createGlassButton("Done") { toggleLensTunePanel(force = false) }
        tuneHeader.addView(tuneTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        tuneHeader.addView(p1Live, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(6) })
        tuneHeader.addView(p2Live, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(6) })
        tuneHeader.addView(doneTune, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)))
        lensTunePanel.addView(tuneHeader)

        liveScaleLabel = TextView(this).apply { setTextColor(Color.parseColor("#7DD3FC")); textSize = 10f; setPadding(0, dp(6), 0, dp(1)) }
        liveScaleSeek = createTintedSeekBar(35, 10, "#38BDF8") { p -> updateScalePct(60 + p) }
        liveIpdLabel = TextView(this).apply { setTextColor(Color.parseColor("#7DD3FC")); textSize = 10f; setPadding(0, dp(4), 0, dp(1)) }
        liveIpdSeek = createTintedSeekBar(180, 90, "#38BDF8") { p -> updateIpdPx(p) }
        liveWarpLabel = TextView(this).apply { setTextColor(Color.parseColor("#FBBF24")); textSize = 10f; setPadding(0, dp(4), 0, dp(1)) }
        liveWarpSeek = createTintedSeekBar(25, 14, "#F59E0B") { p -> updateWarpPct(p) }
        val liveModeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        liveEnvBtn = createGlassButton("Env: IMAX Theater", active = true) { cycleEnvironmentLive() }
        liveFollowBtn = createGlassButton("Mode: Auto-Recline", active = true) { cycleFollowModeLive() }
        liveModeRow.addView(liveEnvBtn, LinearLayout.LayoutParams(0, dp(30), 1f).apply { marginEnd = dp(6) })
        liveModeRow.addView(liveFollowBtn, LinearLayout.LayoutParams(0, dp(30), 1f))

        liveZoomBtn = createGlassButton("Framing: Fit Full") { toggleFraming() }

        lensTunePanel.addView(liveModeRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        lensTunePanel.addView(liveScaleLabel)
        lensTunePanel.addView(liveScaleSeek)
        lensTunePanel.addView(liveIpdLabel)
        lensTunePanel.addView(liveIpdSeek)
        lensTunePanel.addView(liveWarpLabel)
        lensTunePanel.addView(liveWarpSeek)
        lensTunePanel.addView(liveZoomBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(30)).apply {
            topMargin = dp(6)
        })

        val midWrapper = FrameLayout(this)
        midWrapper.addView(lensTunePanel, FrameLayout.LayoutParams(dp(440), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        hudRoot.addView(midWrapper, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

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
                        timeText.text = "${fmtTime((dur * progress) / 1000L)} / ${fmtTime(dur)}"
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
        bottomBar.addView(playPauseBtn, LinearLayout.LayoutParams(dp(68), dp(32)))
        bottomBar.addView(backBtn, LinearLayout.LayoutParams(dp(50), dp(32)).apply { marginStart = dp(6) })
        bottomBar.addView(fwdBtn, LinearLayout.LayoutParams(dp(50), dp(32)).apply { marginStart = dp(6) })
        bottomBar.addView(seekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        })
        bottomBar.addView(timeText)
        hudRoot.addView(bottomBar)

        container.addView(hudRoot, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        return container
    }

    private fun buildSettingsOverlay(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#CC05070B"))
            setOnClickListener { settingsOverlay.visibility = View.GONE }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassBg("#F0141A26", "#4438BDF8")
            setPadding(dp(18), dp(18), dp(18), dp(18))
            setOnClickListener { /* absorb */ }
        }
        val title = TextView(this).apply {
            text = "SETTINGS & OTA UPDATES ($APP_VERSION)"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        }
        updateStatusText = TextView(this).apply {
            text = "Tap 'Check for Updates' to check for new APK releases."
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(10), 0, dp(6))
        }
        updateNotesText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, 0, 0, dp(10))
        }
        updateProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        checkUpdateBtn = createGlassButton("Check for Updates", active = true) { checkOtaUpdate() }
        installUpdateBtn = createGlassButton("Download & Install", primary = true) { downloadAndInstallApk() }.apply {
            visibility = View.GONE
        }
        val closeBtn = createGlassButton("Close") { settingsOverlay.visibility = View.GONE }

        btnRow.addView(checkUpdateBtn, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        btnRow.addView(installUpdateBtn, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        btnRow.addView(closeBtn, LinearLayout.LayoutParams(dp(76), dp(38)))

        card.addView(title)
        card.addView(updateStatusText)
        card.addView(updateNotesText)
        card.addView(updateProgressBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)).apply {
            bottomMargin = dp(10)
        })
        card.addView(btnRow)

        val lp = FrameLayout.LayoutParams(dp(340), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        overlay.addView(card, lp)
        return overlay
    }

    private fun enterVrPlayer(videoUri: Uri, subUri: Uri?) {
        isInVrPlayer = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        hideSystemBars()
        homeScreen.visibility = View.GONE
        playerContainer.visibility = View.VISIBLE
        glView.onResume()
        rotSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        renderer.recenterView()
        hudVisible = true
        hudRoot.visibility = View.VISIBLE
        if (player != null) {
            pendingPlayAfterSurface = false
            loadMedia(videoUri, subUri)
        } else {
            pendingPlayAfterSurface = true
            titleText.text = "Initializing GPU surface..."
        }
        handler.removeCallbacks(autoHideHud)
        handler.postDelayed(autoHideHud, 3500)
    }

    private fun exitVrPlayer() {
        isInVrPlayer = false
        pendingPlayAfterSurface = false
        toggleLensTunePanel(force = false)
        sensorManager.unregisterListener(this)
        player?.pause()
        glView.onPause()
        handler.removeCallbacks(autoHideHud)
        playerContainer.visibility = View.GONE
        homeScreen.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        showSystemBars()
    }

    private fun selectEnvironment(env: VrEnvironment) {
        renderer.environment = env
        envButtons.forEach { (key, btn) ->
            val active = key == env
            btn.background = if (active) glassBg("#CC0E3A54", "#AA38BDF8") else glassBg("#B8191F2B", "#33FFFFFF")
        }
        liveEnvBtn.text = "Env: ${env.label}"
        glView.requestRender()
    }

    private fun selectFollowMode(mode: ScreenFollowMode) {
        renderer.followMode = mode
        followButtons.forEach { (key, btn) ->
            val active = key == mode
            btn.background = if (active) glassBg("#CC0E3A54", "#AA38BDF8") else glassBg("#B8191F2B", "#33FFFFFF")
        }
        liveFollowBtn.text = "Mode: ${mode.label}"
        renderer.recenterView()
    }

    private fun cycleEnvironmentLive() {
        val all = VrEnvironment.values()
        val next = all[(all.indexOf(renderer.environment) + 1) % all.size]
        selectEnvironment(next)
    }

    private fun cycleFollowModeLive() {
        val all = ScreenFollowMode.values()
        val next = all[(all.indexOf(renderer.followMode) + 1) % all.size]
        selectFollowMode(next)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!isInVrPlayer || event == null) return
        if (event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR || event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(rawRotMatrix, event.values)
            SensorManager.remapCoordinateSystem(
                rawRotMatrix,
                SensorManager.AXIS_Y,
                SensorManager.AXIS_MINUS_X,
                remappedRotMatrix
            )
            renderer.updateHeadRotationMatrix(remappedRotMatrix)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun checkOtaUpdate() {
        checkUpdateBtn.isEnabled = false
        updateStatusText.text = "Checking for updates..."
        updateNotesText.text = ""
        installUpdateBtn.visibility = View.GONE

        thread {
            try {
                val conn = (URL("https://api.github.com/repos/$GITHUB_REPO/releases/latest").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "JioDive-VR-Android")
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val body = conn.inputStream.bufferedReader().readText()
                val json = JSONObject(body)
                val latestTag = json.optString("tag_name", APP_VERSION)
                val notes = json.optString("body", "").lines().filter { it.isNotBlank() }.take(4).joinToString("\n")
                val assets = json.optJSONArray("assets")
                var apkUrl = ""
                var apkSize = 0L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name").equals("JioDive_VR_Player.apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url")
                            apkSize = a.optLong("size", 0L)
                            break
                        }
                    }
                }
                val isNewer = isNewerVersion(latestTag, APP_VERSION) && apkUrl.isNotEmpty()
                runOnUiThread {
                    checkUpdateBtn.isEnabled = true
                    if (isNewer) {
                        pendingApkUrl = apkUrl
                        pendingApkSize = apkSize
                        val mb = apkSize / (1024.0 * 1024.0)
                        updateStatusText.text = String.format("Update %s Available (%.1f MB)", latestTag, mb)
                        updateNotesText.text = notes.ifBlank { "Performance & JioDive VR improvements." }
                        installUpdateBtn.visibility = View.VISIBLE
                    } else {
                        updateStatusText.text = "You are on the latest version ($latestTag)."
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    checkUpdateBtn.isEnabled = true
                    updateStatusText.text = "Offline or unable to check updates."
                }
            }
        }
    }

    private fun downloadAndInstallApk() {
        val urlStr = pendingApkUrl ?: return
        installUpdateBtn.isEnabled = false
        updateProgressBar.visibility = View.VISIBLE
        updateProgressBar.progress = 0

        thread {
            try {
                val outFile = File(cacheDir, "JioDive_VR_Player_update.apk")
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 10000
                    readTimeout = 15000
                }
                val total = if (pendingApkSize > 0) pendingApkSize else conn.contentLengthLong.coerceAtLeast(1L)
                var downloaded = 0L
                val startNs = System.nanoTime()
                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.1)
                            val speedMb = (downloaded / (1024.0 * 1024.0)) / elapsedSec
                            runOnUiThread {
                                updateProgressBar.progress = pct
                                updateStatusText.text = String.format("Downloading: %d%% (%.2f MB/s)", pct, speedMb)
                            }
                        }
                    }
                }

                val apkUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runOnUiThread {
                    installUpdateBtn.isEnabled = true
                    updateStatusText.text = "Opening Android installer..."
                    startActivity(intent)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    installUpdateBtn.isEnabled = true
                    updateStatusText.text = "Download failed: ${e.message}"
                }
            }
        }
    }

    private fun isNewerVersion(latest: String, current: String): Boolean {
        val l = latest.trim().removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        val c = current.trim().removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(l.size, c.size)) {
            val lv = l.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (lv != cv) return lv > cv
        }
        return false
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
                    override fun onPlayerError(error: PlaybackException) {
                        titleText.text = "Playback error: ${error.errorCodeName}"
                        hudVisible = true
                        hudRoot.visibility = View.VISIBLE
                    }
                })
            }
        if (pendingPlayAfterSurface) {
            pendingPlayAfterSurface = false
            currentVideoUri?.let { loadMedia(it, currentSubUri) }
        }
    }

    private fun loadMedia(videoUri: Uri, subUri: Uri?) {
        val p = player ?: return
        val builder = MediaItem.Builder().setUri(videoUri)
        if (subUri != null) {
            val subConfig = MediaItem.SubtitleConfiguration.Builder(subUri)
                .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            builder.setSubtitleConfigurations(listOf(subConfig))
        }
        titleText.text = currentVideoName
        p.setMediaItem(builder.build())
        p.prepare()
        p.playWhenReady = true
        playPauseBtn.text = "Pause"
    }

    private fun toggleLensTunePanel(force: Boolean? = null) {
        lensTuneVisible = force ?: !lensTuneVisible
        lensTunePanel.visibility = if (lensTuneVisible) View.VISIBLE else View.GONE
        handler.removeCallbacks(autoHideHud)
        if (!lensTuneVisible && isInVrPlayer && player?.isPlaying == true) {
            handler.postDelayed(autoHideHud, 3500)
        }
    }

    private fun updateScalePct(pct: Int) {
        val clamped = pct.coerceIn(60, 95)
        renderer.screenScale = clamped / 100f
        val txt = "JioDive Safe Screen Size: $clamped%"
        homeScaleLabel.text = txt
        liveScaleLabel.text = txt
        if (homeScaleSeek.progress != clamped - 60) homeScaleSeek.progress = clamped - 60
        if (liveScaleSeek.progress != clamped - 60) liveScaleSeek.progress = clamped - 60
        glView.requestRender()
    }

    private fun updateIpdPx(px: Int) {
        val clamped = px.coerceIn(0, 180)
        renderer.inwardShiftNorm = clamped / 1212f
        val txt = "Eye Inward IPD Shift: +$clamped px"
        homeIpdLabel.text = txt
        liveIpdLabel.text = txt
        if (homeIpdSeek.progress != clamped) homeIpdSeek.progress = clamped
        if (liveIpdSeek.progress != clamped) liveIpdSeek.progress = clamped
        glView.requestRender()
    }

    private fun updateWarpPct(pct: Int) {
        val clamped = pct.coerceIn(0, 25)
        renderer.barrelStrength = clamped / 100f
        val txt = "YouTube VR Barrel Warp: $clamped%"
        homeWarpLabel.text = txt
        liveWarpLabel.text = txt
        if (homeWarpSeek.progress != clamped) homeWarpSeek.progress = clamped
        if (liveWarpSeek.progress != clamped) liveWarpSeek.progress = clamped
        glView.requestRender()
    }

    private fun toggleFraming() {
        renderer.cinemaZoom = !renderer.cinemaZoom
        val txt = if (renderer.cinemaZoom) "Framing: Cinema Zoom" else "Framing: Fit Full"
        homeZoomBtn.text = txt
        liveZoomBtn.text = txt
        glView.requestRender()
    }

    private fun applyPixel9aFirstPreset() {
        renderer.cinemaZoom = false
        homeZoomBtn.text = "Framing: Fit Full"
        liveZoomBtn.text = "Framing: Fit Full"
        updateScalePct(70)
        updateIpdPx(90)
        updateWarpPct(14)
    }

    private fun applyFarLensPreset() {
        renderer.cinemaZoom = false
        homeZoomBtn.text = "Framing: Fit Full"
        liveZoomBtn.text = "Framing: Fit Full"
        updateScalePct(82)
        renderer.inwardShiftNorm = 130f / 1920f
        val ipdTxt = "Eye Inward IPD Shift: +82 px"
        homeIpdLabel.text = ipdTxt
        liveIpdLabel.text = ipdTxt
        homeIpdSeek.progress = 82
        liveIpdSeek.progress = 82
        updateWarpPct(6)
    }

    private fun resolveDisplayNameAndSize(uri: Uri): Pair<String, String> {
        var name: String? = null
        var sizeBytes = -1L
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = c.getString(nameIdx)
                    if (sizeIdx >= 0) sizeBytes = c.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) {}
        val cleanName = name?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "Selected Movie"
        val sizeStr = if (sizeBytes > 0L) {
            val mb = sizeBytes / (1024.0 * 1024.0)
            if (mb >= 1024.0) String.format("%.2f GB", mb / 1024.0) else String.format("%.0f MB", mb)
        } else ""
        return Pair(cleanName, sizeStr)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun startSbsExport(videoUri: Uri) {
        if (isExporting) return
        isExporting = true
        exportVrBtn.isEnabled = false
        exportVrBtn.alpha = 0.45f
        exportCard.visibility = View.VISIBLE
        exportProgressBar.progress = 0
        exportStatusText.setTextColor(Color.parseColor("#E2E8F0"))
        exportStatusText.text = "Exporting SBS (2424×1080)... 0%"
        cancelExportBtn.visibility = View.VISIBLE

        val tempOut = File(cacheDir, "jiodive_export_temp.mp4")
        if (tempOut.exists()) tempOut.delete()

        val sbsEffect = SbsExportEffect(
            screenScale = renderer.screenScale,
            inwardShiftNorm = renderer.inwardShiftNorm,
            barrelStrength = renderer.barrelStrength,
            cinemaZoom = renderer.cinemaZoom
        )
        val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(videoUri))
            .setEffects(Effects(emptyList(), listOf(sbsEffect)))
            .build()

        val baseName = currentVideoName.substringBeforeLast('.').ifBlank { "JioDive_Movie" }
        val outFileName = "${baseName}_JioDive_SBS.mp4"

        val progressHolder = ProgressHolder()
        lateinit var pollRunnable: Runnable

        val transformer = Transformer.Builder(this)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    handler.removeCallbacks(pollRunnable)
                    thread {
                        val savedDesc = saveExportedVideoToMovies(tempOut, outFileName)
                        tempOut.delete()
                        runOnUiThread {
                            isExporting = false
                            activeTransformer = null
                            exportVrBtn.isEnabled = true
                            exportVrBtn.alpha = 1.0f
                            exportProgressBar.progress = 100
                            cancelExportBtn.visibility = View.GONE
                            if (savedDesc != null) {
                                exportStatusText.setTextColor(Color.parseColor("#34D399"))
                                exportStatusText.text = "✓ Exported: $savedDesc"
                            } else {
                                exportStatusText.setTextColor(Color.parseColor("#F87171"))
                                exportStatusText.text = "Export finished, but failed to save to Movies."
                            }
                        }
                    }
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    handler.removeCallbacks(pollRunnable)
                    tempOut.delete()
                    runOnUiThread {
                        isExporting = false
                        activeTransformer = null
                        exportVrBtn.isEnabled = true
                        exportVrBtn.alpha = 1.0f
                        cancelExportBtn.visibility = View.GONE
                        exportStatusText.setTextColor(Color.parseColor("#F87171"))
                        exportStatusText.text = "Export failed: ${exportException.errorCodeName}"
                    }
                }
            })
            .build()

        pollRunnable = object : Runnable {
            override fun run() {
                if (!isExporting) return
                val state = transformer.getProgress(progressHolder)
                if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                    val pct = progressHolder.progress.coerceIn(0, 100)
                    exportProgressBar.progress = pct
                    exportStatusText.text = "Exporting SBS (2424×1080)... $pct%"
                }
                handler.postDelayed(this, 300)
            }
        }

        activeTransformer = transformer
        transformer.start(editedMediaItem, tempOut.absolutePath)
        handler.postDelayed(pollRunnable, 300)
    }

    private fun cancelSbsExport() {
        activeTransformer?.cancel()
        activeTransformer = null
        isExporting = false
        exportVrBtn.isEnabled = currentVideoUri != null
        exportVrBtn.alpha = if (currentVideoUri != null) 1.0f else 0.45f
        exportCard.visibility = View.GONE
        File(cacheDir, "jiodive_export_temp.mp4").delete()
    }

    private fun saveExportedVideoToMovies(srcFile: File, displayName: String): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/JioDive VR")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
                contentResolver.openOutputStream(uri)?.use { out ->
                    srcFile.inputStream().use { inp -> inp.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                "Movies/JioDive VR/$displayName"
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "JioDive VR")
                dir.mkdirs()
                val dst = File(dir, displayName)
                srcFile.copyTo(dst, overwrite = true)
                dst.absolutePath
            }
        } catch (_: Exception) {
            null
        }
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

    private fun sectionLabel(txt: String): TextView = TextView(this).apply {
        text = txt
        setTextColor(Color.parseColor("#8E9BAE"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        typeface = Typeface.DEFAULT_BOLD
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

    private fun glassBg(fillHex: String, strokeHex: String, radiusDp: Int = 10): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun createTintedSeekBar(maxVal: Int, initVal: Int, accentHex: String, onChanged: (Int) -> Unit): SeekBar =
        SeekBar(this).apply {
            max = maxVal
            progress = initVal
            val tint = ColorStateList.valueOf(Color.parseColor(accentHex))
            progressTintList = tint
            thumbTintList = tint
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#33FFFFFF"))
            setOnSeekBarChangeListener(simpleSeek(onChanged))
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

    private fun showSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    private fun fmtTime(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return String.format("%02d:%02d:%02d", h, m, s)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
    }

    override fun onResume() {
        super.onResume()
        if (isInVrPlayer) {
            rotSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        sensorManager.unregisterListener(this)
        handler.removeCallbacks(timeUpdater)
        handler.removeCallbacks(autoHideHud)
        activeTransformer?.cancel()
        player?.release()
        renderer.release()
    }
}
