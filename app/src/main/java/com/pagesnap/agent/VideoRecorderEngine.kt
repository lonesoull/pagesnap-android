package com.pagesnap.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standard high-quality MP4 screen recorder using Android's MediaProjection,
 * MediaCodec (H.264 16 Mbps @ up to 60 fps + AAC 192 kbps @ 48 kHz stereo),
 * AudioPlaybackCapture (internal audio on API 29+) or Microphone, and MediaMuxer.
 * Strictly respects OS/app capture restrictions (FLAG_SECURE and ALLOW_CAPTURE_BY_NONE).
 */
class VideoRecorderEngine(private val context: Context) {

    private val running = AtomicBoolean(false)
    private val muxerLock = Any()

    private var tempMp4File: File? = null
    private var muxer: MediaMuxer? = null
    private var muxerStarted = false
    private var expectedTrackCount = 1
    private var addedTrackCount = 0

    private var videoCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoTrackIndex = -1
    private var videoThread: Thread? = null

    private var audioRecord: AudioRecord? = null
    private var audioCodec: MediaCodec? = null
    private var audioTrackIndex = -1
    private var audioThread: Thread? = null
    private var recordAudioActive = false

    fun isRecording(): Boolean = running.get()

    @SuppressLint("MissingPermission")
    fun start(
        mediaProjection: MediaProjection,
        screenWidth: Int,
        screenHeight: Int,
        screenDpi: Int,
        audioMode: AudioSourceMode,
        targetFps: Int = 60,
        bitrateMbps: Int = 16
    ) {
        if (!running.compareAndSet(false, true)) return

        try {
            // Compute encoder-safe even dimensions capped at 1920px on longest side
            val (encW, encH) = computeEncoderSize(screenWidth, screenHeight, maxLongSide = 1920)
            val bitrateBps = bitrateMbps.coerceIn(4, 24) * 1_000_000

            val outDir = File(context.cacheDir, "recordings").apply { mkdirs() }
            val tempFile = File(outDir, "rec_${System.currentTimeMillis()}.mp4")
            tempMp4File = tempFile
            muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxerStarted = false
            addedTrackCount = 0
            videoTrackIndex = -1
            audioTrackIndex = -1

            val hasAudioPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

            val wantsAudio = audioMode != AudioSourceMode.MUTED && hasAudioPerm &&
                (audioMode == AudioSourceMode.MICROPHONE || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)

            // 1. Configure Video Encoder (try targetFps, fallback to 30 fps if encoder caps FPS)
            val vCodec = createAndConfigureVideoCodec(encW, encH, targetFps, bitrateBps)
            videoCodec = vCodec
            inputSurface = vCodec.createInputSurface()
            vCodec.start()

            virtualDisplay = mediaProjection.createVirtualDisplay(
                "PageSnapVideoDisplay",
                encW,
                encH,
                screenDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                null
            )

            // 2. Configure Audio Encoder + AudioRecord (if enabled & permitted)
            recordAudioActive = false
            if (wantsAudio) {
                recordAudioActive = setupAudioPipeline(mediaProjection, audioMode)
            }
            expectedTrackCount = if (recordAudioActive) 2 else 1

            // 3. Start encoding drain threads
            videoThread = Thread({ drainVideoLoop() }, "PageSnap-VideoDrain").apply { start() }
            if (recordAudioActive) {
                audioThread = Thread({ pumpAndDrainAudioLoop() }, "PageSnap-AudioDrain").apply { start() }
            }
        } catch (e: Exception) {
            running.set(false)
            releaseResources()
            throw e
        }
    }

    fun stopAndSaveToDownloads(): String {
        if (!running.compareAndSet(true, false)) {
            error("Recorder is not running.")
        }

        // Signal end-of-stream to video surface encoder
        runCatching { videoCodec?.signalEndOfInputStream() }
        runCatching { videoThread?.join(3000) }
        runCatching { audioThread?.join(3000) }

        val recordedFile = tempMp4File
        releaseResources()

        if (recordedFile == null || !recordedFile.exists() || recordedFile.length() == 0L) {
            error("Recording file is empty.")
        }

        val savedPath = copyMp4ToDownloads(recordedFile)
        recordedFile.delete()
        return savedPath
    }

    private fun computeEncoderSize(srcW: Int, srcH: Int, maxLongSide: Int): Pair<Int, Int> {
        val longSide = maxOf(srcW, srcH)
        val scale = if (longSide > maxLongSide) maxLongSide.toFloat() / longSide.toFloat() else 1f
        val w = ((srcW * scale).toInt() / 16) * 16
        val h = ((srcH * scale).toInt() / 16) * 16
        return Pair(maxOf(320, w), maxOf(320, h))
    }

    private fun createAndConfigureVideoCodec(
        width: Int,
        height: Int,
        targetFps: Int,
        bitrateBps: Int
    ): MediaCodec {
        val fpsCandidates = if (targetFps > 30) listOf(targetFps, 30) else listOf(30)
        var lastErr: Exception? = null
        for (fps in fpsCandidates) {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return codec
            } catch (e: Exception) {
                codec.release()
                lastErr = e
            }
        }
        throw lastErr ?: IllegalStateException("Failed to configure video encoder")
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioPipeline(
        mediaProjection: MediaProjection,
        audioMode: AudioSourceMode
    ): Boolean {
        val sampleRate = 48_000
        val channelMask = AudioFormat.CHANNEL_IN_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding)
        if (minBuf <= 0) return false
        val bufferSize = maxOf(minBuf * 2, 8192)

        val record = try {
            if (audioMode == AudioSourceMode.INTERNAL && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val captureCfg = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val audioFmt = AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
                AudioRecord.Builder()
                    .setAudioFormat(audioFmt)
                    .setBufferSizeInBytes(bufferSize)
                    .setAudioPlaybackCaptureConfig(captureCfg)
                    .build()
            } else {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    channelMask,
                    encoding,
                    bufferSize
                )
            }
        } catch (_: Exception) {
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val aFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferSize)
        }
        aCodec.configure(aFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aCodec.start()
        record.startRecording()

        audioRecord = record
        audioCodec = aCodec
        return true
    }

    private fun drainVideoLoop() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()

        while (true) {
            val outIdx = try {
                codec.dequeueOutputBuffer(info, 15_000)
            } catch (_: Exception) {
                break
            }

            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        val m = muxer ?: return
                        if (videoTrackIndex < 0) {
                            videoTrackIndex = m.addTrack(codec.outputFormat)
                            addedTrackCount++
                            maybeStartMuxerLocked()
                        }
                    }
                }
                outIdx >= 0 -> {
                    val buf = codec.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && videoTrackIndex >= 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                muxer?.writeSampleData(videoTrackIndex, buf, info)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!running.get()) {
                        // Give encoder a moment to emit EOS after signalEndOfInputStream
                        Thread.sleep(10)
                    }
                }
            }
        }
    }

    private fun pumpAndDrainAudioLoop() {
        val record = audioRecord ?: return
        val codec = audioCodec ?: return
        val info = MediaCodec.BufferInfo()
        val pcmBuf = ByteArray(4096)
        var totalSamples = 0L
        val sampleRate = 48_000L
        val bytesPerFrame = 4 // stereo 16-bit PCM

        var eosSent = false
        while (true) {
            if (!eosSent) {
                val inIdx = try {
                    codec.dequeueInputBuffer(10_000)
                } catch (_: Exception) {
                    -1
                }
                if (inIdx >= 0) {
                    val inputBuf = codec.getInputBuffer(inIdx)
                    if (!running.get()) {
                        val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                        codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                    } else if (inputBuf != null) {
                        val read = record.read(pcmBuf, 0, minOf(pcmBuf.size, inputBuf.capacity()))
                        if (read > 0) {
                            inputBuf.clear()
                            inputBuf.put(pcmBuf, 0, read)
                            val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                            totalSamples += (read / bytesPerFrame)
                            codec.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, 0)
                        }
                    }
                }
            }

            var drained = false
            while (!drained) {
                val outIdx = try {
                    codec.dequeueOutputBuffer(info, 5_000)
                } catch (_: Exception) {
                    return
                }
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            val m = muxer ?: return
                            if (audioTrackIndex < 0) {
                                audioTrackIndex = m.addTrack(codec.outputFormat)
                                addedTrackCount++
                                maybeStartMuxerLocked()
                            }
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            synchronized(muxerLock) {
                                if (muxerStarted && audioTrackIndex >= 0) {
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    muxer?.writeSampleData(audioTrackIndex, outBuf, info)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            return
                        }
                    }
                    else -> drained = true
                }
            }
        }
    }

    private fun maybeStartMuxerLocked() {
        if (!muxerStarted && addedTrackCount >= expectedTrackCount) {
            muxer?.start()
            muxerStarted = true
        }
    }

    private fun copyMp4ToDownloads(srcFile: File): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "recording_$ts.mp4"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, filename)
                put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/PageSnap")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create MP4 in Downloads/PageSnap")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(srcFile).use { input -> input.copyTo(out) }
            } ?: error("Failed to open MP4 output stream")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "PageSnap"
            ).apply { mkdirs() }
            val dest = File(dir, filename)
            FileInputStream(srcFile).use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out) }
            }
        }
        return "Downloads/PageSnap/$filename"
    }

    private fun releaseResources() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        runCatching { inputSurface?.release() }
        inputSurface = null

        runCatching { videoCodec?.stop() }
        runCatching { videoCodec?.release() }
        videoCodec = null

        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        audioCodec = null

        synchronized(muxerLock) {
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
        }
    }
}
