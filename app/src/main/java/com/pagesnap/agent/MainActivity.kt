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
    private lateinit var tvInstallStatus: TextView
    private lateinit var tvUpdateStatus: TextView
    private lateinit var etGithubRepo: EditText

    private var checkedUpdateThisLaunch = false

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

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* handled */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("pagesnap_prefs", Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        setContentView(buildDashboardUi())
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatuses()
        // Automatically check GitHub Releases whenever the user opens/returns to the app
        if (!checkedUpdateThisLaunch) {
            checkedUpdateThisLaunch = true
            runUpdateCheck(silentIfUpToDate = true)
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
            text = "v${BuildConfig.VERSION_NAME} • Auto & On-Demand Single-PDF Capture"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, (4 * dp).toInt(), 0, (16 * dp).toInt())
        })

        // Primary Launch Button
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
        tvInstallStatus = makeStatusRow(permCard, "Install Updates (GitHub APK)", "Grant") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
        }
        root.addView(permCard)

        // Capture Triggers Card
        val modeCard = makeCard("2. Capture Modes")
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

        // GitHub Direct Auto-Updater Card
        val updateCard = makeCard("3. GitHub Direct Updates")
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

        updateCard.addView(makeActionButton("↻ Refresh & Check GitHub Update", "#0284C7") {
            val repo = etGithubRepo.text.toString().trim()
            prefs.edit().putString("github_repo", repo).apply()
            runUpdateCheck(silentIfUpToDate = false)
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
        val hasInstall = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            packageManager.canRequestPackageInstalls()
        } else true

        tvOverlayStatus.text = if (hasOverlay) "✓ Ready" else "⚠ Tap Grant"
        tvOverlayStatus.setTextColor(Color.parseColor(if (hasOverlay) "#22C55E" else "#F59E0B"))

        tvAccessStatus.text = if (hasAccess) "✓ Ready" else "⚠ Tap Grant"
        tvAccessStatus.setTextColor(Color.parseColor(if (hasAccess) "#22C55E" else "#F59E0B"))

        tvInstallStatus.text = if (hasInstall) "✓ Ready" else "Optional"
        tvInstallStatus.setTextColor(Color.parseColor(if (hasInstall) "#22C55E" else "#94A3B8"))
    }

    private fun runUpdateCheck(silentIfUpToDate: Boolean) {
        val repo = prefs.getString("github_repo", BuildConfig.DEFAULT_GITHUB_REPO)?.trim() ?: ""
        if (repo.isBlank() || !repo.contains("/")) {
            if (!silentIfUpToDate) {
                tvUpdateStatus.text = "Enter your GitHub repo as username/repo first."
            }
            return
        }

        tvUpdateStatus.text = "Checking GitHub Releases…"
        uiScope.launch {
            try {
                val update = GitHubUpdater.checkForUpdate(repo)
                if (update == null) {
                    tvUpdateStatus.text = "Up to date (v${BuildConfig.VERSION_NAME})."
                    return@launch
                }
                tvUpdateStatus.text = "New version ${update.tagName} available!"
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Update Ready (${update.tagName})")
                    .setMessage("Download and install the latest PageSnap APK from GitHub now?")
                    .setPositiveButton("Update Now") { _, _ ->
                        tvUpdateStatus.text = "Downloading ${update.tagName}…"
                        uiScope.launch {
                            try {
                                GitHubUpdater.downloadAndPromptInstall(this@MainActivity, update)
                                tvUpdateStatus.text = "Installer opened for ${update.tagName}."
                            } catch (e: Exception) {
                                tvUpdateStatus.text = "Download failed: ${e.message}"
                            }
                        }
                    }
                    .setNegativeButton("Later", null)
                    .show()
            } catch (e: Exception) {
                tvUpdateStatus.text = "Update check failed: ${e.message}"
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
