package com.pagesnap.agent

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: android.content.SharedPreferences

    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvAccessStatus: TextView
    private lateinit var tvAudioStatus: TextView
    private lateinit var tvInstallStatus: TextView
    private lateinit var tvUpdateStatus: TextView
    private lateinit var etGithubRepo: EditText

    private var lastUpdateCheckMs = 0L
    private var updateInProgress = false

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, svc)
            Toast.makeText(this, "Floating HUD launched! Switch to any app.", Toast.LENGTH_SHORT).show()
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "Screen capture permission denied.", Toast.LENGTH_SHORT).show()
        }
    }

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissionStatuses()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("pagesnap_prefs", Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                runtimePermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        setContentView(buildDashboardUi())
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatuses()
        // Auto-refresh updates every time the user closes and reopens the app (10s cooldown avoids installer loop)
        val now = System.currentTimeMillis()
        val autoEnabled = prefs.getBoolean("auto_update_on_open", true)
        if (autoEnabled && !updateInProgress && (now - lastUpdateCheckMs > 10_000L)) {
            runUpdateCheck(silentIfUpToDate = true, autoDownload = true)
        }
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun buildDashboardUi(): ScrollView {
        val dp = resources.displayMetrics.density
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (24 * dp).toInt(), (18 * dp).toInt(), (28 * dp).toInt())
        }

        root.addView(TextView(this).apply {
            text = "PageSnap Agent"
            textSize = 24f
            setTextColor(Color.parseColor("#F8FAFC"))
        })
        root.addView(TextView(this).apply {
            text = "v${BuildConfig.VERSION_NAME} • PDF Capture + 60fps HQ Video/Audio"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, (4 * dp).toInt(), 0, (16 * dp).toInt())
        })

        root.addView(makeActionButton("▶ Launch Floating HUD & Capture", "#16A34A") {
            launchCaptureService()
        })

        // Permissions Card
        val permCard = makeCard("1. Required Permissions")
        tvOverlayStatus = makeStatusRow(permCard, "Overlay HUD", "Grant") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        tvAccessStatus = makeStatusRow(permCard, "Accessibility (Vol-Down + Auto-Scroll)", "Grant") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        tvAudioStatus = makeStatusRow(permCard, "Audio Recording (Internal / Mic)", "Grant") {
            runtimePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        tvInstallStatus = makeStatusRow(permCard, "Install Updates (GitHub APK)", "Grant") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
        }
        root.addView(permCard)

        // Screenshot Modes Card
        val modeCard = makeCard("2. PDF Screenshot Modes")
        val s = SessionController.state.value.settings
        modeCard.addView(makeToggle("Triple-Tap Edge Strip (On-Demand)", s.tripleTapEnabled) { checked ->
            updateSettings { it.copy(tripleTapEnabled = checked) }
        })
        modeCard.addView(makeToggle("Volume-Down Button (On-Demand)", s.volumeDownEnabled) { checked ->
            updateSettings { it.copy(volumeDownEnabled = checked) }
        })
        modeCard.addView(makeToggle("Auto Page Change (New URL / Next)", s.autoPageChangeEnabled) { checked ->
            updateSettings { it.copy(autoPageChangeEnabled = checked) }
        })
        modeCard.addView(makeToggle("Auto-Scroll on Session Start", s.autoScrollEnabled) { checked ->
            updateSettings { it.copy(autoScrollEnabled = checked) }
        })
        root.addView(modeCard)

        // Video & Audio Recording Card
        val videoCard = makeCard("3. High-Quality Video & Audio (MP4)")
        videoCard.addView(TextView(this).apply {
            text = "1080p • Up to 60 fps • 16 Mbps H.264 • 48 kHz 192 kbps AAC"
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, (6 * dp).toInt())
        })
        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        val rbInternal = RadioButton(this).apply {
            id = 101
            text = "Internal App Audio (Android 10+)"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12f
        }
        val rbMic = RadioButton(this).apply {
            id = 102
            text = "Microphone"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12f
        }
        val rbMuted = RadioButton(this).apply {
            id = 103
            text = "Muted (Video Only)"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12f
        }
        radioGroup.addView(rbInternal)
        radioGroup.addView(rbMic)
        radioGroup.addView(rbMuted)
        radioGroup.check(
            when (s.audioSourceMode) {
                AudioSourceMode.INTERNAL -> 101
                AudioSourceMode.MICROPHONE -> 102
                AudioSourceMode.MUTED -> 103
            }
        )
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                101 -> AudioSourceMode.INTERNAL
                102 -> AudioSourceMode.MICROPHONE
                else -> AudioSourceMode.MUTED
            }
            updateSettings { it.copy(audioSourceMode = mode) }
        }
        videoCard.addView(radioGroup)
        root.addView(videoCard)

        // GitHub Direct Auto-Updater Card
        val updateCard = makeCard("4. GitHub Direct Updates")
        val savedRepo = prefs.getString("github_repo", BuildConfig.DEFAULT_GITHUB_REPO) ?: ""
        etGithubRepo = EditText(this).apply {
            hint = "username/repo (e.g. yourname/pagesnap-android)"
            setText(savedRepo)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 13f
        }
        updateCard.addView(etGithubRepo)

        tvUpdateStatus = TextView(this).apply {
            text = "Checks automatically when you open or refresh."
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, (4 * dp).toInt(), 0, (8 * dp).toInt())
        }
        updateCard.addView(tvUpdateStatus)

        val autoChk = makeToggle("Auto-update on close & reopen", prefs.getBoolean("auto_update_on_open", true)) { checked ->
            prefs.edit().putBoolean("auto_update_on_open", checked).apply()
        }
        updateCard.addView(autoChk)

        updateCard.addView(makeActionButton("↻ Refresh & Check GitHub Update", "#0284C7") {
            val repo = etGithubRepo.text.toString().trim()
            prefs.edit().putString("github_repo", repo).apply()
            runUpdateCheck(silentIfUpToDate = false, autoDownload = true)
        })
        root.addView(updateCard)

        scroll.addView(root)
        return scroll
    }

    private fun updateSettings(transform: (CaptureSettings) -> CaptureSettings) {
        val curr = SessionController.state.value
        SessionController.state.value = curr.copy(settings = transform(curr.settings))
    }

    private fun launchCaptureService() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Please grant Overlay HUD permission first.", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun refreshPermissionStatuses() {
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasAccess = PageSnapAccessibilityService.isEnabled()
        val hasAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val hasInstall = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            packageManager.canRequestPackageInstalls()
        } else true

        tvOverlayStatus.text = if (hasOverlay) "✓ Ready" else "⚠ Tap Grant"
        tvOverlayStatus.setTextColor(Color.parseColor(if (hasOverlay) "#22C55E" else "#F59E0B"))

        tvAccessStatus.text = if (hasAccess) "✓ Ready" else "⚠ Tap Grant"
        tvAccessStatus.setTextColor(Color.parseColor(if (hasAccess) "#22C55E" else "#F59E0B"))

        tvAudioStatus.text = if (hasAudio) "✓ Ready" else "⚠ Tap Grant"
        tvAudioStatus.setTextColor(Color.parseColor(if (hasAudio) "#22C55E" else "#F59E0B"))

        tvInstallStatus.text = if (hasInstall) "✓ Ready" else "Optional"
        tvInstallStatus.setTextColor(Color.parseColor(if (hasInstall) "#22C55E" else "#94A3B8"))
    }

    private fun runUpdateCheck(silentIfUpToDate: Boolean, autoDownload: Boolean = true) {
        val repo = prefs.getString("github_repo", BuildConfig.DEFAULT_GITHUB_REPO)?.trim() ?: ""
        if (repo.isBlank() || !repo.contains("/")) {
            if (!silentIfUpToDate) {
                tvUpdateStatus.text = "Enter your GitHub repo as username/repo first."
            }
            return
        }

        lastUpdateCheckMs = System.currentTimeMillis()
        updateInProgress = true
        tvUpdateStatus.text = "Checking GitHub Releases…"
        uiScope.launch {
            try {
                val update = GitHubUpdater.checkForUpdate(repo)
                if (update == null) {
                    tvUpdateStatus.text = "Up to date (v${BuildConfig.VERSION_NAME})."
                    return@launch
                }
                if (autoDownload) {
                    tvUpdateStatus.text = "Downloading ${update.tagName} automatically…"
                    GitHubUpdater.downloadAndPromptInstall(this@MainActivity, update)
                    tvUpdateStatus.text = "Ready — tap Update to finish ${update.tagName}."
                } else {
                    tvUpdateStatus.text = "New version ${update.tagName} available!"
                }
            } catch (e: Exception) {
                tvUpdateStatus.text = "Update failed: ${e.message}"
            } finally {
                updateInProgress = false
            }
        }
    }

    private fun makeCard(title: String): LinearLayout {
        val dp = resources.displayMetrics.density
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 12 * dp
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (14 * dp).toInt() }
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 13f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 0, 0, (8 * dp).toInt())
        })
        return card
    }

    private fun makeStatusRow(
        parent: LinearLayout,
        label: String,
        btnText: String,
        onClick: () -> Unit
    ): TextView {
        val dp = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
        }
        val titleTxt = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor("#E2E8F0"))
        }
        val statusTxt = TextView(this).apply {
            text = "…"
            textSize = 12f
            setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
        }
        val btn = makeActionButton(btnText, "#334155", onClick)
        row.addView(titleTxt, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(statusTxt)
        row.addView(btn, LinearLayout.LayoutParams((68 * dp).toInt(), (32 * dp).toInt()))
        parent.addView(row)
        return statusTxt
    }

    private fun makeToggle(label: String, initial: Boolean, onChanged: (Boolean) -> Unit): CheckBox {
        return CheckBox(this).apply {
            text = label
            isChecked = initial
            textSize = 12f
            setTextColor(Color.parseColor("#E2E8F0"))
            setOnCheckedChangeListener { _, isChecked -> onChanged(isChecked) }
        }
    }

    private fun makeActionButton(label: String, hexBg: String, onClick: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexBg))
                cornerRadius = 10 * dp
            }
            setOnClickListener { onClick() }
        }
    }
}
