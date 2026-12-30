package com.pagesnap.agent

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "pagesnap_capture_channel"
        private const val NOTIF_ID = 1001
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var windowManager: WindowManager

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var screenWidth = 1080
    private var screenHeight = 2340
    private var screenDpi = 420

    private lateinit var videoRecorder: VideoRecorderEngine

    // Floating HUD views
    private var hudView: LinearLayout? = null
    private var edgeStripView: View? = null
    private var tvCount: TextView? = null
    private var tvStatus: TextView? = null
    private var tvToast: TextView? = null
    private var idleRow: LinearLayout? = null
    private var activeRow: LinearLayout? = null
    private var btnPause: Button? = null
    private var btnScroll: Button? = null
    private var btnVideoRec: Button? = null

    // Session state
    private val tripleTapDetector = TripleTapDetector()
    private val shotFiles = ArrayList<File>()
    private var sessionDir: File? = null
    private var lastBitmap: Bitmap? = null
    private var lastCaptureMs = 0L
    private val captureBusy = AtomicBoolean(false)
    private var pendingChangeRunnable: Runnable? = null
    private var receiverRegistered = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                val st = SessionController.state.value
                // Auto-pause PDF capture while screen is locked (keeps all saved shots safe)
                if (st.active && !st.paused) {
                    SessionController.state.value = st.copy(
                        paused = true,
                        autoScrolling = false,
                        toast = "Screen locked — paused (${shotFiles.size} saved)"
                    )
                    refreshHud()
                }
                // Flush active MP4 recording cleanly so the file isn't corrupted when locked
                if (videoRecorder.isRecording()) {
                    stopVideoRecording()
                }
            }
        }
    }

    private val periodicCheckRunnable = object : Runnable {
        override fun run() {
            val st = SessionController.state.value
            if (st.active && !st.paused && !st.autoScrolling && !st.videoRecording && st.settings.autoPageChangeEnabled) {
                checkAndCaptureIfChanged("Auto Page")
            }
            mainHandler.postDelayed(this, 1300L)
        }
    }

    private val videoTimerRunnable = object : Runnable {
        override fun run() {
            val st = SessionController.state.value
            if (st.videoRecording) {
                val nextSec = st.videoDurationSec + 1
                SessionController.state.value = st.copy(videoDurationSec = nextSec)
                refreshHud()
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        videoRecorder = VideoRecorderEngine(this)
        createNotificationChannel()
        if (!receiverRegistered) {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            receiverRegistered = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification("PageSnap HUD active — tap Start or Rec")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasAudio = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasAudio) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIF_ID, notif, fgType)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        setupProjection(resultCode, data)
        createFloatingHud()
        createTripleTapEdgeStrip()

        // Restore any unsaved screenshots from a previous/interrupted session
        sessionDir = SessionStorage.getSessionDir(this)
        shotFiles.clear()
        shotFiles.addAll(SessionStorage.getSavedShots(this))
        val restoredCount = shotFiles.size
        SessionController.state.value = SessionController.state.value.copy(
            serviceRunning = true,
            active = restoredCount > 0,
            paused = restoredCount > 0,
            count = restoredCount,
            toast = if (restoredCount > 0) "Resumed $restoredCount saved shots" else "Ready"
        )
        refreshHud()
        SessionController.captureCallback = { reason, force ->
            mainHandler.post { captureNow(reason, force) }
        }
        SessionController.pageChangeCallback = { reason ->
            mainHandler.post { scheduleSettledDiffCheck(reason) }
        }

        mainHandler.removeCallbacks(periodicCheckRunnable)
        mainHandler.postDelayed(periodicCheckRunnable, 1500L)
        return START_NOT_STICKY
    }

    private fun setupProjection(resultCode: Int, data: Intent) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDpi = metrics.densityDpi

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mgr.getMediaProjection(resultCode, data)
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    // Save any active video cleanly, and NEVER wipe unsaved screenshots!
                    if (videoRecorder.isRecording()) {
                        stopVideoRecording()
                    }
                    if (shotFiles.isNotEmpty()) {
                        Toast.makeText(
                            this@ScreenCaptureService,
                            "Screen capture stopped. ${shotFiles.size} screenshots safely kept — open PageSnap to resume or save PDF.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    stopSelf()
                }
            }
        }, mainHandler)

        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "PageSnapVirtualDisplay",
            screenWidth,
            screenHeight,
            screenDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            null
        )
    }

    // --- Floating On-Screen Counter HUD ---

    private fun createFloatingHud() {
        if (hudView != null) return

        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EE0F172A"))
                cornerRadius = 14 * dp
                setStroke((1 * dp).toInt(), Color.parseColor("#475569"))
            }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val statusTxt = TextView(this).apply {
            text = "Idle"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 11f
        }
        tvStatus = statusTxt

        val countBadge = TextView(this).apply {
            text = "0 SHOTS"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 12f
            setPadding((8 * dp).toInt(), (2 * dp).toInt(), (8 * dp).toInt(), (2 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 99 * dp
            }
        }
        tvCount = countBadge

        val btnClose = TextView(this).apply {
            text = "  ✕"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
            setOnClickListener { stopSelf() }
        }

        topRow.addView(statusTxt, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        topRow.addView(countBadge)
        topRow.addView(btnClose)
        root.addView(topRow)

        // Idle row: Start PDF session OR Start High-Quality Video Recording
        val idRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val startBtn = makeSmallButton("▶ PDF Shots", "#16A34A") { startSession() }
        val recBtn = makeSmallButton("🎥 Rec MP4", "#7C3AED") { toggleVideoRecording() }
        btnVideoRec = recBtn

        idRow.addView(startBtn, LinearLayout.LayoutParams(0, (34 * dp).toInt(), 1f).apply {
            marginEnd = (4 * dp).toInt()
        })
        idRow.addView(recBtn, LinearLayout.LayoutParams(0, (34 * dp).toInt(), 1f))
        idleRow = idRow
        root.addView(idRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (6 * dp).toInt() })

        // Active PDF controls row
        val actRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        val pauseBtn = makeSmallButton("⏸", "#334155") { togglePause() }
        val scrollBtn = makeSmallButton("⬇ Scroll", "#0284C7") { toggleAutoScroll() }
        val stopBtn = makeSmallButton("■ PDF", "#DC2626") { stopAndExportPdf() }
        btnPause = pauseBtn
        btnScroll = scrollBtn

        val lpBtn = LinearLayout.LayoutParams(0, (34 * dp).toInt(), 1f).apply {
            marginEnd = (4 * dp).toInt()
        }
        actRow.addView(pauseBtn, lpBtn)
        actRow.addView(scrollBtn, lpBtn)
        actRow.addView(stopBtn, LinearLayout.LayoutParams(0, (34 * dp).toInt(), 1f))
        activeRow = actRow
        root.addView(actRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (6 * dp).toInt() })

        val toastTxt = TextView(this).apply {
            text = "3× tap edge or Vol-Down"
            setTextColor(Color.parseColor("#86EFAC"))
            textSize = 10f
            gravity = Gravity.CENTER
        }
        tvToast = toastTxt
        root.addView(toastTxt, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (4 * dp).toInt() })

        val params = WindowManager.LayoutParams(
            (228 * dp).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * dp).toInt()
            y = (120 * dp).toInt()
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        topRow.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX + (ev.rawX - touchX).toInt()
                    params.y = initY + (ev.rawY - touchY).toInt()
                    windowManager.updateViewLayout(root, params)
                    true
                }
                else -> false
            }
        }

        hudView = root
        windowManager.addView(root, params)
    }

    private fun createTripleTapEdgeStrip() {
        if (edgeStripView != null) return
        val dp = resources.displayMetrics.density
        val strip = TextView(this).apply {
            text = "3×"
            gravity = Gravity.CENTER
            textSize = 10f
            setTextColor(Color.parseColor("#CC38BDF8"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#440F172A"))
                cornerRadius = 12 * dp
                setStroke((1 * dp).toInt(), Color.parseColor("#6638BDF8"))
            }
        }

        val params = WindowManager.LayoutParams(
            (28 * dp).toInt(),
            (96 * dp).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            x = 0
            y = 0
        }

        var startY = 0
        var rawStartY = 0f
        var moved = false

        strip.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    startY = params.y
                    rawStartY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.rawY - rawStartY
                    if (kotlin.math.abs(dy) > 12 * dp) {
                        moved = true
                        params.y = startY + dy.toInt()
                        windowManager.updateViewLayout(strip, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val st = SessionController.state.value
                        if (st.active && !st.paused && st.settings.tripleTapEnabled) {
                            if (tripleTapDetector.registerTap()) {
                                captureNow("Triple-Tap", force = true)
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }

        edgeStripView = strip
        windowManager.addView(strip, params)
    }

    private fun makeSmallButton(label: String, hexBg: String, onClick: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexBg))
                cornerRadius = 8 * dp
            }
            setOnClickListener { onClick() }
        }
    }

    // --- High-Quality MP4 Video + Audio Recording ---

    private fun toggleVideoRecording() {
        val st = SessionController.state.value
        if (st.videoRecording) {
            stopVideoRecording()
        } else {
            startVideoRecording()
        }
    }

    private fun startVideoRecording() {
        val proj = mediaProjection ?: return
        val settings = SessionController.state.value.settings
        try {
            videoRecorder.start(
                mediaProjection = proj,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                screenDpi = screenDpi,
                audioMode = settings.audioSourceMode,
                targetFps = settings.videoFps,
                bitrateMbps = settings.videoBitrateMbps
            )
            SessionController.state.value = SessionController.state.value.copy(
                videoRecording = true,
                videoDurationSec = 0,
                toast = "Recording ${settings.audioSourceMode.name.lowercase()}…"
            )
            refreshHud()
            mainHandler.removeCallbacks(videoTimerRunnable)
            mainHandler.postDelayed(videoTimerRunnable, 1000L)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start video: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopVideoRecording() {
        mainHandler.removeCallbacks(videoTimerRunnable)
        SessionController.state.value = SessionController.state.value.copy(
            videoRecording = false,
            toast = "Saving MP4…"
        )
        refreshHud()

        serviceScope.launch {
            try {
                val savedPath = videoRecorder.stopAndSaveToDownloads()
                withContext(Dispatchers.Main) {
                    SessionController.state.value = SessionController.state.value.copy(
                        videoDurationSec = 0,
                        toast = "MP4 saved!"
                    )
                    refreshHud()
                    Toast.makeText(
                        this@ScreenCaptureService,
                        "Video saved: $savedPath",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    SessionController.state.value = SessionController.state.value.copy(
                        videoDurationSec = 0,
                        toast = "Video save failed"
                    )
                    refreshHud()
                    Toast.makeText(this@ScreenCaptureService, "Video error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // --- PDF Screenshot Session Lifecycle ---

    private fun startSession() {
        if (SessionController.state.value.videoRecording) {
            Toast.makeText(this, "Stop video recording first.", Toast.LENGTH_SHORT).show()
            return
        }
        sessionDir = SessionStorage.getSessionDir(this)
        if (shotFiles.isEmpty()) {
            shotFiles.addAll(SessionStorage.getSavedShots(this))
        }
        lastBitmap?.recycle()
        lastBitmap = null
        tripleTapDetector.reset()

        SessionController.state.value = SessionController.state.value.copy(
            active = true,
            paused = false,
            autoScrolling = false,
            count = 0,
            toast = "Session started"
        )
        refreshHud()
        mainHandler.postDelayed({ captureNow("Start Page", force = true) }, 220L)
        if (SessionController.state.value.settings.autoScrollEnabled) {
            mainHandler.postDelayed({ toggleAutoScroll() }, 900L)
        }
    }

    private fun togglePause() {
        val st = SessionController.state.value
        if (!st.active) return
        val newPaused = !st.paused
        SessionController.state.value = st.copy(
            paused = newPaused,
            autoScrolling = if (newPaused) false else st.autoScrolling,
            toast = if (newPaused) "Paused" else "Resumed"
        )
        refreshHud()
    }

    private fun toggleAutoScroll() {
        val st = SessionController.state.value
        if (!st.active || st.paused) return
        if (st.autoScrolling) {
            SessionController.state.value = st.copy(autoScrolling = false, toast = "Scroll stopped")
            refreshHud()
            return
        }
        val acc = PageSnapAccessibilityService.instance
        if (acc == null) {
            Toast.makeText(this, "Enable PageSnap Accessibility Service for Auto-Scroll", Toast.LENGTH_LONG).show()
            return
        }
        SessionController.state.value = st.copy(autoScrolling = true, toast = "Auto-scrolling…")
        refreshHud()
        runAutoScrollStep(1)
    }

    private fun runAutoScrollStep(step: Int) {
        val st = SessionController.state.value
        if (!st.active || st.paused || !st.autoScrolling || step > 80) {
            SessionController.state.value = st.copy(autoScrolling = false)
            refreshHud()
            return
        }
        val acc = PageSnapAccessibilityService.instance ?: run {
            SessionController.state.value = st.copy(autoScrolling = false)
            refreshHud()
            return
        }

        acc.performAutoScrollSwipe {
            mainHandler.postDelayed({
                val currentState = SessionController.state.value
                if (!currentState.active || currentState.paused || !currentState.autoScrolling) return@postDelayed
                val frame = grabFrameWithHiddenHud()
                if (frame != null) {
                    val prev = lastBitmap
                    val diff = if (prev != null) computeBitmapDiff(prev, frame) else 99.0
                    if (prev != null && diff < 1.5) {
                        frame.recycle()
                        SessionController.state.value = currentState.copy(
                            autoScrolling = false,
                            toast = "Reached page bottom"
                        )
                        refreshHud()
                        return@postDelayed
                    }
                    saveFrame(frame, "Auto-Scroll #$step")
                    mainHandler.postDelayed({ runAutoScrollStep(step + 1) }, 550L)
                }
            }, 650L)
        }
    }

    private fun stopAndExportPdf() {
        val st = SessionController.state.value
        SessionController.state.value = st.copy(
            active = false,
            paused = false,
            autoScrolling = false,
            toast = "Building PDF…"
        )
        refreshHud()

        if (shotFiles.isEmpty()) {
            SessionController.state.value = SessionController.state.value.copy(toast = "No shots captured")
            refreshHud()
            return
        }

        val filesCopy = ArrayList(shotFiles)
        serviceScope.launch {
            try {
                val savedPath = PdfExporter.exportToDownloads(this@ScreenCaptureService, filesCopy)
                withContext(Dispatchers.Main) {
                    val total = filesCopy.size
                    shotFiles.clear()
                    cleanupSessionDir()
                    SessionController.state.value = SessionController.state.value.copy(
                        count = 0,
                        toast = "Saved $total pages!"
                    )
                    refreshHud()
                    Toast.makeText(
                        this@ScreenCaptureService,
                        "PDF saved ($total pages): $savedPath",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    SessionController.state.value = SessionController.state.value.copy(toast = "Export failed")
                    refreshHud()
                    Toast.makeText(this@ScreenCaptureService, "PDF error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // --- Capture & Frame-Diff Logic ---

    private fun scheduleSettledDiffCheck(reason: String) {
        pendingChangeRunnable?.let { mainHandler.removeCallbacks(it) }
        val delay = SessionController.state.value.settings.settleDelayMs
        val task = Runnable { checkAndCaptureIfChanged(reason) }
        pendingChangeRunnable = task
        mainHandler.postDelayed(task, delay)
    }

    private fun checkAndCaptureIfChanged(reason: String) {
        val st = SessionController.state.value
        if (!st.active || st.paused || st.autoScrolling || st.videoRecording || !st.settings.autoPageChangeEnabled) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastCaptureMs < 550L) return

        val bmp = grabFrameWithHiddenHud() ?: return
        val prev = lastBitmap
        val diff = if (prev != null) computeBitmapDiff(prev, bmp) else 100.0
        if (diff >= st.settings.diffThreshold) {
            saveFrame(bmp, reason)
        } else {
            bmp.recycle()
        }
    }

    private fun captureNow(reason: String, force: Boolean) {
        val st = SessionController.state.value
        if (!st.active || (st.paused && !force)) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastCaptureMs < 500L) return

        val bmp = grabFrameWithHiddenHud() ?: return
        saveFrame(bmp, reason)
    }

    private fun grabFrameWithHiddenHud(): Bitmap? {
        if (!captureBusy.compareAndSet(false, true)) return null
        return try {
            hudView?.visibility = View.INVISIBLE
            edgeStripView?.visibility = View.INVISIBLE
            Thread.sleep(90)

            val image = imageReader?.acquireLatestImage() ?: return null
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * screenWidth
                val padded = Bitmap.createBitmap(
                    screenWidth + rowPadding / pixelStride,
                    screenHeight,
                    Bitmap.Config.ARGB_8888
                )
                padded.copyPixelsFromBuffer(buffer)
                val cropped = Bitmap.createBitmap(padded, 0, 0, screenWidth, screenHeight)
                padded.recycle()
                cropped
            } finally {
                image.close()
            }
        } catch (_: Exception) {
            null
        } finally {
            hudView?.visibility = View.VISIBLE
            edgeStripView?.visibility = View.VISIBLE
            captureBusy.set(false)
        }
    }

    private fun saveFrame(bmp: Bitmap, reason: String) {
        val dir = SessionStorage.getSessionDir(this).also { sessionDir = it }
        val num = shotFiles.size + 1
        val outFile = File(dir, "shot_%04d.jpg".format(num))
        FileOutputStream(outFile).use { fos ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, fos)
        }
        shotFiles.add(outFile)
        lastBitmap?.recycle()
        lastBitmap = bmp
        lastCaptureMs = SystemClock.elapsedRealtime()

        SessionController.state.value = SessionController.state.value.copy(
            count = num,
            toast = "#$num ($reason)"
        )
        refreshHud()
    }

    private fun formatTimer(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        return "%02d:%02d".format(m, s)
    }

    private fun refreshHud() {
        val st = SessionController.state.value
        tvCount?.text = if (st.videoRecording) "REC ${formatTimer(st.videoDurationSec)}" else "${st.count} SHOTS"
        tvCount?.setTextColor(Color.parseColor(if (st.videoRecording) "#F87171" else "#38BDF8"))
        tvToast?.text = st.toast
        tvStatus?.text = when {
            st.videoRecording -> "Recording"
            st.active && st.autoScrolling -> "Scrolling…"
            st.active && st.paused -> "Paused"
            st.active -> "Active"
            else -> "Idle"
        }
        idleRow?.visibility = if (st.active) View.GONE else View.VISIBLE
        activeRow?.visibility = if (st.active) View.VISIBLE else View.GONE
        btnPause?.text = if (st.paused) "▶" else "⏸"
        btnScroll?.text = if (st.autoScrolling) "⏹" else "⬇ Scroll"
        btnVideoRec?.text = if (st.videoRecording) "■ Save MP4" else "🎥 Rec MP4"
        (btnVideoRec?.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (st.videoRecording) "#DC2626" else "#7C3AED")
        )
    }

    private fun cleanupSessionDir() {
        SessionStorage.clearSavedShots(this)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "PageSnap Capture Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PageSnap Agent")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        if (videoRecorder.isRecording()) {
            runCatching { videoRecorder.stopAndSaveToDownloads() }
        }
        serviceScope.cancel()
        SessionController.captureCallback = null
        SessionController.pageChangeCallback = null
        SessionController.state.value = SessionController.state.value.copy(
            serviceRunning = false,
            active = false,
            paused = false,
            autoScrolling = false,
            videoRecording = false,
            videoDurationSec = 0
        )
        hudView?.let { runCatching { windowManager.removeView(it) } }
        edgeStripView?.let { runCatching { windowManager.removeView(it) } }
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            receiverRegistered = false
        }
        lastBitmap?.recycle()
        // Intentionally preserve unsaved screenshots in SessionStorage so user never loses them!
        super.onDestroy()
    }
}
