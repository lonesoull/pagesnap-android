package com.pagesnap.agent

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs

enum class AudioSourceMode {
    INTERNAL,
    MICROPHONE,
    MUTED
}

data class CaptureSettings(
    val tripleTapEnabled: Boolean = true,
    val volumeDownEnabled: Boolean = true,
    val autoPageChangeEnabled: Boolean = true,
    val autoScrollEnabled: Boolean = false,
    val settleDelayMs: Long = 900L,
    val diffThreshold: Double = 5.0,
    val audioSourceMode: AudioSourceMode = AudioSourceMode.INTERNAL,
    val videoFps: Int = 60,
    val videoBitrateMbps: Int = 16
)

data class SessionUiState(
    val serviceRunning: Boolean = false,
    val active: Boolean = false,
    val paused: Boolean = false,
    val autoScrolling: Boolean = false,
    val videoRecording: Boolean = false,
    val videoDurationSec: Int = 0,
    val count: Int = 0,
    val toast: String = "Ready",
    val settings: CaptureSettings = CaptureSettings()
)

object SessionController {
    val state = MutableStateFlow(SessionUiState())

    @Volatile
    var captureCallback: ((reason: String, force: Boolean) -> Unit)? = null

    @Volatile
    var pageChangeCallback: ((reason: String) -> Unit)? = null

    fun triggerCapture(reason: String, force: Boolean = true) {
        captureCallback?.invoke(reason, force)
    }

    fun notifyPageChanged(reason: String = "Page Change") {
        pageChangeCallback?.invoke(reason)
    }
}

/**
 * Detects 3 rapid taps within [windowMs] with a [cooldownMs] debounce.
 */
class TripleTapDetector(
    private val windowMs: Long = 520L,
    private val cooldownMs: Long = 600L
) {
    private val taps = ArrayList<Long>(4)
    private var lastTrigger = 0L

    fun registerTap(now: Long = SystemClock.elapsedRealtime()): Boolean {
        taps.removeAll { now - it > windowMs }
        taps.add(now)
        if (taps.size >= 3 && now - lastTrigger >= cooldownMs) {
            lastTrigger = now
            taps.clear()
            return true
        }
        return false
    }

    fun reset() {
        taps.clear()
    }
}

/**
 * Lightweight grayscale thumbnail mean-absolute difference (0.0 to 255.0).
 */
fun computeBitmapDiff(a: Bitmap, b: Bitmap): Double {
    val w = 96
    val h = 160
    val sa = Bitmap.createScaledBitmap(a, w, h, true)
    val sb = Bitmap.createScaledBitmap(b, w, h, true)
    val pxA = IntArray(w * h)
    val pxB = IntArray(w * h)
    sa.getPixels(pxA, 0, w, 0, 0, w, h)
    sb.getPixels(pxB, 0, w, 0, 0, w, h)
    if (sa !== a) sa.recycle()
    if (sb !== b) sb.recycle()

    var totalDiff = 0L
    for (i in pxA.indices) {
        val ca = pxA[i]
        val cb = pxB[i]
        val ga = (((ca shr 16) and 0xFF) * 30 + ((ca shr 8) and 0xFF) * 59 + (ca and 0xFF) * 11) / 100
        val gb = (((cb shr 16) and 0xFF) * 30 + ((cb shr 8) and 0xFF) * 59 + (cb and 0xFF) * 11) / 100
        totalDiff += abs(ga - gb)
    }
    return totalDiff.toDouble() / pxA.size.toDouble()
}


/**
 * Persistent storage for active/interrupted session screenshots.
 * Stored in filesDir (never cacheDir) so locking the screen or OS kills never wipe shots.
 */
object SessionStorage {
    private const val DIR_NAME = "active_session"

    fun getSessionDir(context: Context): File {
        return File(context.filesDir, DIR_NAME).apply { mkdirs() }
    }

    fun getSavedShots(context: Context): List<File> {
        val dir = getSessionDir(context)
        return (dir.listFiles { f -> f.isFile && f.extension.equals("jpg", ignoreCase = true) }
            ?: emptyArray())
            .sortedBy { it.name }
    }

    fun clearSavedShots(context: Context) {
        val dir = getSessionDir(context)
        dir.listFiles()?.forEach { it.delete() }
    }
}
