package com.dashcam.m30s

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.io.File

data class EngineStatus(
    val isRecording: Boolean = false,
    val activeCameraId: String = "0",
    val activeResolution: String = "-",
    val stabilizationStatus: String = "Idle",
    val audioActive: Boolean = false,
    val jpegActive: Boolean = false,
    val currentFileName: String = "-",
    val currentFileSizeMb: Double = 0.0,
    val videoCount: Int = 0,
    val photoCount: Int = 0,
    val videoWidth: Int = 1280,
    val videoHeight: Int = 720,
    val fallbackNote: String = "",
    val message: String = "Stopped"
)

private data class AttemptProfile(
    val cameraId: String,
    val targetWidth: Int,
    val targetHeight: Int,
    val sessionMode: SessionMode,
    val useAudio: Boolean,
    val useStabilization: Boolean,
    val useSamsungVendorEis: Boolean,
    val label: String
)

private enum class SessionMode {
    FULL_WITH_PREVIEW,
    RECORD_AND_JPEG,
    RECORD_AND_PREVIEW,
    RECORD_ONLY
}

class Camera2DashcamEngine(
    private val context: Context,
    private val ringBuffer: RingBufferManager,
    private val onStatusChanged: (EngineStatus) -> Unit
) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var config: DashcamConfig = DashcamConfig.load(context)
    @Volatile
    private var wantRunning = false
    private var sessionEpoch: Long = 0L

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var mediaRecorder: MediaRecorder? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null

    private var attemptQueue: List<AttemptProfile> = emptyList()
    private var attemptIndex: Int = 0
    private var activeProfile: AttemptProfile? = null
    private var cycleFailures: Int = 0

    private var resolvedCameraId: String = "0"
    private var videoSize: Size = Size(1280, 720)
    private var jpegSize: Size = Size(1280, 720)
    private var oisSupported = false
    private var eisSupported = false
    private var chosenFpsRange: Range<Int>? = null

    private var currentVideoFile: File? = null
    private var nextVideoFile: File? = null
    private var nextFilePrepared = false
    private var recorderStarted = false
    private var audioActive = false
    private var jpegActive = false
    private var lastPhotoMs = 0L
    private var recordingStartedAtMs = 0L
    private var lastGrowthBytes = 0L
    private var lastGrowthCheckMs = 0L
    private var stabilizationStatus = "Idle"
    private var fallbackNote = ""
    private var lastMessage = "Stopped"
    private var reattachFailedForSurface = false

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!wantRunning) return
            try {
                checkRecordingHealth()
                checkSegmentRotation()
                checkPeriodicPhoto()
                emitStatus()
            } catch (e: Exception) {
                Log.w(TAG, "Watchdog error: ${e.message}")
            }
            bgHandler?.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    @Synchronized
    fun isRunning(): Boolean = wantRunning

    @Synchronized
    fun isActivelyRecording(): Boolean = wantRunning && recorderStarted

    @Synchronized
    fun startIfNeeded(newConfig: DashcamConfig, initialDelayMs: Long = 0L) {
        if (wantRunning && recorderStarted) {
            Log.i(TAG, "Already recording; ignoring duplicate start")
            return
        }
        config = newConfig
        if (wantRunning) {
            // Already trying to open; let current ladder run.
            return
        }
        wantRunning = true
        sessionEpoch++
        val epoch = sessionEpoch
        ensureBackgroundThread()
        bgHandler?.removeCallbacksAndMessages(null)
        val task = Runnable {
            if (epoch != sessionEpoch || !wantRunning) return@Runnable
            cycleFailures = 0
            rebuildAttemptQueue()
            attemptIndex = 0
            fallbackNote = ""
            lastMessage = "Starting camera..."
            emitStatus()
            tryCurrentAttempt(epoch)
        }
        if (initialDelayMs > 0L) {
            bgHandler?.postDelayed(task, initialDelayMs)
        } else {
            bgHandler?.post(task)
        }
    }

    /**
     * Race-free sequential restart executed strictly on the camera handler thread.
     * Mirrors a clean Stop -> settle -> Start cycle.
     */
    @Synchronized
    fun restart(newConfig: DashcamConfig, settleMs: Long = 600L) {
        config = newConfig
        wantRunning = true
        sessionEpoch++
        val epoch = sessionEpoch
        ensureBackgroundThread()
        bgHandler?.removeCallbacksAndMessages(null)
        bgHandler?.post {
            if (epoch != sessionEpoch || !wantRunning) return@post
            Log.i(TAG, "Clean restart (epoch=$epoch cam=${newConfig.cameraId} res=${newConfig.resolution})")
            releasePipeline()
            cycleFailures = 0
            rebuildAttemptQueue()
            attemptIndex = 0
            fallbackNote = ""
            lastMessage = "Restarting..."
            emitStatus()
            bgHandler?.postDelayed({
                if (epoch == sessionEpoch && wantRunning) {
                    tryCurrentAttempt(epoch)
                }
            }, settleMs)
        }
    }

    @Synchronized
    fun stop() {
        wantRunning = false
        sessionEpoch++
        val handler = bgHandler
        if (handler != null) {
            handler.removeCallbacksAndMessages(null)
            handler.post {
                releasePipeline()
                lastMessage = "Stopped"
                stabilizationStatus = "Idle"
                fallbackNote = ""
                emitStatus()
                stopBackgroundThread()
            }
        } else {
            emitStatus()
        }
    }

    fun attachPreview(surface: Surface?) {
        val handler = bgHandler
        if (handler == null) {
            previewSurface = surface
            return
        }
        handler.post {
            if (previewSurface == surface) return@post
            previewSurface = surface
            reattachFailedForSurface = false
            val epoch = sessionEpoch
            if (!wantRunning || cameraDevice == null || !recorderStarted) {
                return@post
            }
            // Avoid tearing down the capture session during the first 4 seconds of startup
            // (e.g. SurfaceView created/paused churn right after boot).
            val ageMs = System.currentTimeMillis() - recordingStartedAtMs
            if (ageMs < 4_000L) {
                val deferMs = 4_000L - ageMs
                handler.postDelayed({
                    if (epoch == sessionEpoch && wantRunning && cameraDevice != null && recorderStarted) {
                        restartSessionPreservingRecorder(epoch, allowFallback = true)
                    }
                }, deferMs)
            } else {
                restartSessionPreservingRecorder(epoch, allowFallback = true)
            }
        }
    }

    fun triggerManualPhoto() {
        bgHandler?.post { captureStillPhoto(force = true) }
    }

    private fun ensureBackgroundThread() {
        if (bgThread != null && bgThread!!.isAlive) return
        bgThread = HandlerThread("DashcamCamera").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)
    }

    private fun stopBackgroundThread() {
        try {
            bgThread?.quitSafely()
            bgThread?.join(1500)
        } catch (_: InterruptedException) {
        } finally {
            bgThread = null
            bgHandler = null
        }
    }

    private fun rebuildAttemptQueue() {
        val allIds = try {
            cameraManager.cameraIdList.toList()
        } catch (e: Exception) {
            listOf("0")
        }
        val backIds = mutableListOf<String>()
        val frontIds = mutableListOf<String>()
        for (id in allIds) {
            val facing = try {
                cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            } catch (_: Exception) {
                null
            }
            when (facing) {
                CameraCharacteristics.LENS_FACING_BACK -> backIds.add(id)
                CameraCharacteristics.LENS_FACING_FRONT -> frontIds.add(id)
                else -> backIds.add(id)
            }
        }

        // Order lenses: preferred first -> Cam 0 -> Cam 50 -> remaining back -> front as last resort.
        val lensOrder = linkedSetOf<String>()
        if (config.cameraId in allIds) lensOrder.add(config.cameraId)
        if ("0" in allIds) lensOrder.add("0")
        if ("50" in allIds) lensOrder.add("50")
        lensOrder.addAll(backIds)
        lensOrder.addAll(frontIds)
        if (lensOrder.isEmpty()) lensOrder.add("0")

        val prefSize = config.targetVideoSize
        val resOrder = linkedSetOf<Pair<Int, Int>>()
        resOrder.add(prefSize)
        resOrder.add(1280 to 720)
        resOrder.add(1920 to 1080)
        resOrder.add(960 to 720)
        resOrder.add(720 to 480)
        resOrder.add(640 to 480)

        val hasPreview = previewSurface != null && previewSurface!!.isValid
        val wantJpeg = config.photoIntervalSec > 0

        val list = mutableListOf<AttemptProfile>()

        // Tier 1: Preferred lens, step through modes & resolutions (full features).
        val primaryLens = lensOrder.first()
        if (hasPreview && wantJpeg) {
            list.add(
                AttemptProfile(
                    primaryLens, prefSize.first, prefSize.second,
                    SessionMode.FULL_WITH_PREVIEW,
                    config.recordAudio, config.stabilizationEnabled, config.samsungVendorEis,
                    "preferred"
                )
            )
        }
        if (wantJpeg) {
            list.add(
                AttemptProfile(
                    primaryLens, prefSize.first, prefSize.second,
                    SessionMode.RECORD_AND_JPEG,
                    config.recordAudio, config.stabilizationEnabled, config.samsungVendorEis,
                    "no-preview"
                )
            )
        }
        if (hasPreview) {
            list.add(
                AttemptProfile(
                    primaryLens, prefSize.first, prefSize.second,
                    SessionMode.RECORD_AND_PREVIEW,
                    config.recordAudio, config.stabilizationEnabled, config.samsungVendorEis,
                    "no-jpeg"
                )
            )
        }
        // Preferred lens bare record (no vendor EIS, no preview, no JPEG)
        list.add(
            AttemptProfile(
                primaryLens, prefSize.first, prefSize.second,
                SessionMode.RECORD_ONLY,
                config.recordAudio, config.stabilizationEnabled, false,
                "record-only"
            )
        )
        // Preferred lens fallback resolutions (720p, 480p, etc.), audio optional, stab off.
        for ((w, h) in resOrder) {
            list.add(
                AttemptProfile(
                    primaryLens, w, h,
                    if (hasPreview) SessionMode.RECORD_AND_PREVIEW else SessionMode.RECORD_ONLY,
                    config.recordAudio, false, false,
                    "fallback-${w}x$h"
                )
            )
        }
        // Preferred lens video-only minimal (640x480 / smallest)
        list.add(
            AttemptProfile(
                primaryLens, 640, 480,
                SessionMode.RECORD_ONLY,
                false, false, false,
                "safe-video-only"
            )
        )

        // Tier 2: Auto-switch to other cameras (e.g., Cam 0 <-> Cam 1),
        // but first give preferred rear lens one more clean try after the 1.5s pause.
        list.add(
            AttemptProfile(
                primaryLens, 1280, 720,
                if (hasPreview) SessionMode.RECORD_AND_PREVIEW else SessionMode.RECORD_ONLY,
                config.recordAudio, config.stabilizationEnabled, false,
                "retry-rear-720p"
            )
        )
        for (altLens in lensOrder.drop(1)) {
            list.add(
                AttemptProfile(
                    altLens, 1280, 720,
                    if (hasPreview && wantJpeg) SessionMode.FULL_WITH_PREVIEW else SessionMode.RECORD_AND_JPEG,
                    config.recordAudio, config.stabilizationEnabled, false,
                    "auto-switch-cam$altLens-720p"
                )
            )
            list.add(
                AttemptProfile(
                    altLens, 1280, 720,
                    SessionMode.RECORD_ONLY,
                    config.recordAudio, false, false,
                    "auto-switch-cam$altLens-720p-bare"
                )
            )
            list.add(
                AttemptProfile(
                    altLens, 640, 480,
                    SessionMode.RECORD_ONLY,
                    false, false, false,
                    "auto-switch-cam$altLens-safe"
                )
            )
        }

        attemptQueue = list
        Log.i(TAG, "Built fallback ladder with ${list.size} profiles (lenses=$lensOrder)")
    }

    private fun advanceFallback(epoch: Long, reason: String) {
        if (epoch != sessionEpoch || !wantRunning) return
        Log.w(TAG, "Fallback triggered: $reason")
        releasePipeline()
        attemptIndex++
        if (attemptIndex < attemptQueue.size) {
            val nextProfile = attemptQueue[attemptIndex]
            val prevProfile = attemptQueue.getOrNull(attemptIndex - 1)
            // If switching from rear lens to a different lens (e.g. front cam),
            // pause 1.5s so transient boot/lockscreen camera clients (Face Unlock) can close.
            val delayMs = if (nextProfile.label == "retry-rear-720p" ||
                (prevProfile != null && prevProfile.cameraId != nextProfile.cameraId)
            ) {
                1_500L
            } else {
                400L
            }
            lastMessage = "Retrying ($reason)..."
            emitStatus()
            bgHandler?.postDelayed({
                if (epoch == sessionEpoch && wantRunning) {
                    tryCurrentAttempt(epoch)
                }
            }, delayMs)
        } else {
            // Finished entire ladder — never give up! Wait gently and restart ladder.
            cycleFailures++
            val cooldownMs = (cycleFailures.coerceAtMost(4) * 3_000L).coerceAtMost(15_000L)
            lastMessage = "Retrying all cameras in ${cooldownMs / 1000}s ($reason)"
            emitStatus()
            attemptIndex = 0
            bgHandler?.postDelayed({
                if (epoch == sessionEpoch && wantRunning) {
                    rebuildAttemptQueue()
                    tryCurrentAttempt(epoch)
                }
            }, cooldownMs)
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryCurrentAttempt(epoch: Long) {
        if (epoch != sessionEpoch || !wantRunning) return
        if (attemptQueue.isEmpty()) rebuildAttemptQueue()
        val profile = attemptQueue[attemptIndex.coerceIn(0, attemptQueue.lastIndex)]
        activeProfile = profile

        try {
            resolvedCameraId = profile.cameraId
            val chars = cameraManager.getCameraCharacteristics(resolvedCameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: throw IllegalStateException("No StreamConfigurationMap for cam $resolvedCameraId")

            videoSize = chooseVideoSize(map, profile.targetWidth to profile.targetHeight)
            jpegSize = chooseJpegSize(map, videoSize)
            chosenFpsRange = chooseFpsRange(chars)

            val availOis = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            oisSupported = availOis?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
            val availEis = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            eisSupported = availEis?.contains(CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true

            Log.i(
                TAG,
                "Attempt [${attemptIndex + 1}/${attemptQueue.size}] ${profile.label}: " +
                    "cam=$resolvedCameraId video=${videoSize.width}x${videoSize.height} " +
                    "mode=${profile.sessionMode} audio=${profile.useAudio} stab=${profile.useStabilization}"
            )

            cameraManager.openCamera(
                resolvedCameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (epoch != sessionEpoch || !wantRunning) {
                            camera.close()
                            return
                        }
                        cameraDevice = camera
                        startRecordingPipeline(epoch, profile)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        if (cameraDevice === camera) cameraDevice = null
                        if (epoch == sessionEpoch && wantRunning) {
                            advanceFallback(epoch, "cam $resolvedCameraId disconnected")
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        if (cameraDevice === camera) cameraDevice = null
                        if (epoch == sessionEpoch && wantRunning) {
                            advanceFallback(epoch, "cam $resolvedCameraId error $error")
                        }
                    }
                },
                bgHandler
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "Camera permission missing: ${e.message}")
            lastMessage = "Waiting for camera permission..."
            emitStatus()
            bgHandler?.postDelayed({
                if (epoch == sessionEpoch && wantRunning) tryCurrentAttempt(epoch)
            }, 5_000L)
        } catch (e: Exception) {
            advanceFallback(epoch, "open failed: ${e.message}")
        }
    }

    private fun startRecordingPipeline(epoch: Long, profile: AttemptProfile) {
        if (epoch != sessionEpoch || !wantRunning) return
        val camera = cameraDevice ?: return
        try {
            closeSessionAndRecorderOnly()
            prepareMediaRecorder(profile)
            prepareImageReaderIfNeeded(profile)

            val targets = buildSessionSurfaces(profile)
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(mediaRecorder!!.surface)
                if (includePreviewInMode(profile)) {
                    previewSurface?.takeIf { it.isValid }?.let { addTarget(it) }
                }
                applyCaptureSettings(this, profile)
            }

            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (epoch != sessionEpoch || !wantRunning || cameraDevice == null) {
                            session.close()
                            return
                        }
                        captureSession = session
                        try {
                            session.setRepeatingRequest(reqBuilder.build(), null, bgHandler)
                            mediaRecorder?.start()
                            recorderStarted = true
                            recordingStartedAtMs = System.currentTimeMillis()
                            cycleFailures = 0
                            lastPhotoMs = System.currentTimeMillis()
                            lastGrowthBytes = 0L
                            lastGrowthCheckMs = System.currentTimeMillis()
                            fallbackNote = if (profile.label == "preferred" ||
                                (profile.cameraId == config.cameraId &&
                                    videoSize.width == config.targetVideoSize.first &&
                                    profile.sessionMode == SessionMode.FULL_WITH_PREVIEW)
                            ) {
                                ""
                            } else {
                                "Fallback: ${profile.label}"
                            }
                            lastMessage = if (fallbackNote.isEmpty()) "Recording" else "Recording ($fallbackNote)"
                            Log.i(
                                TAG,
                                "Recording STARTED: ${currentVideoFile?.name} cam=$resolvedCameraId " +
                                    "${videoSize.width}x${videoSize.height} mode=${profile.sessionMode} audio=$audioActive"
                            )
                            bgHandler?.removeCallbacks(watchdogRunnable)
                            bgHandler?.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
                            emitStatus()
                        } catch (e: Exception) {
                            Log.e(TAG, "Start repeating/recorder failed: ${e.message}", e)
                            advanceFallback(epoch, "start failed: ${e.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        advanceFallback(epoch, "config failed (${profile.sessionMode})")
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "startRecordingPipeline error: ${e.message}", e)
            advanceFallback(epoch, "pipeline error: ${e.message}")
        }
    }

    private fun restartSessionPreservingRecorder(epoch: Long, allowFallback: Boolean) {
        if (epoch != sessionEpoch || !wantRunning) return
        val camera = cameraDevice ?: return
        val recorder = mediaRecorder ?: return
        val base = activeProfile ?: return
        if (!recorderStarted) return

        val hasValidPreview = !reattachFailedForSurface &&
            previewSurface != null && previewSurface!!.isValid
        val wantJpeg = config.photoIntervalSec > 0 && base.sessionMode != SessionMode.RECORD_ONLY &&
            base.sessionMode != SessionMode.RECORD_AND_PREVIEW
        val desiredMode = when {
            hasValidPreview && wantJpeg -> SessionMode.FULL_WITH_PREVIEW
            wantJpeg -> SessionMode.RECORD_AND_JPEG
            hasValidPreview -> SessionMode.RECORD_AND_PREVIEW
            else -> SessionMode.RECORD_ONLY
        }
        val updated = base.copy(sessionMode = desiredMode)
        activeProfile = updated

        try {
            captureSession?.close()
            captureSession = null
            prepareImageReaderIfNeeded(updated)
            val targets = buildSessionSurfaces(updated)
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(recorder.surface)
                if (includePreviewInMode(updated)) {
                    previewSurface?.takeIf { it.isValid }?.let { addTarget(it) }
                }
                applyCaptureSettings(this, updated)
            }
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (epoch != sessionEpoch || !wantRunning) {
                            session.close()
                            return
                        }
                        captureSession = session
                        try {
                            session.setRepeatingRequest(reqBuilder.build(), null, bgHandler)
                            emitStatus()
                        } catch (e: Exception) {
                            Log.w(TAG, "Preview re-attach failed: ${e.message}")
                            advanceFallback(epoch, "preview attach failed")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (allowFallback) {
                            reattachFailedForSurface = true
                            restartSessionPreservingRecorder(epoch, allowFallback = false)
                        } else {
                            lastMessage = "Recording (preview unavailable)"
                            emitStatus()
                        }
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            Log.w(TAG, "restartSessionPreservingRecorder error: ${e.message}")
        }
    }

    private fun prepareMediaRecorder(profile: AttemptProfile) {
        val outputFile = ringBuffer.allocateNextVideoFile(config.maxVideoCount)
        currentVideoFile = outputFile
        nextVideoFile = null
        nextFilePrepared = false
        recorderStarted = false

        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        val epochAtCreate = sessionEpoch
        var configured = false
        if (profile.useAudio) {
            try {
                configureRecorder(recorder, outputFile, withAudio = true)
                audioActive = true
                configured = true
            } catch (e: Exception) {
                Log.w(TAG, "Audio config failed, falling back to video-only: ${e.message}")
                recorder.reset()
            }
        }
        if (!configured) {
            configureRecorder(recorder, outputFile, withAudio = false)
            audioActive = false
        }

        recorder.setOnInfoListener { _, what, _ ->
            bgHandler?.post { handleRecorderInfo(epochAtCreate, what) }
        }
        recorder.setOnErrorListener { _, what, extra ->
            Log.e(TAG, "MediaRecorder error what=$what extra=$extra")
            bgHandler?.post {
                if (epochAtCreate == sessionEpoch && wantRunning) {
                    advanceFallback(epochAtCreate, "recorder err $what")
                }
            }
        }

        recorder.prepare()
        mediaRecorder = recorder
    }

    private fun configureRecorder(recorder: MediaRecorder, outputFile: File, withAudio: Boolean) {
        if (withAudio) {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
        }
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        recorder.setVideoSize(videoSize.width, videoSize.height)
        recorder.setVideoFrameRate(30)
        recorder.setVideoEncodingBitRate(bitrateForSize(videoSize))
        if (withAudio) {
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioSamplingRate(44100)
            recorder.setAudioEncodingBitRate(128_000)
        }
        recorder.setOrientationHint(computeOrientationHint())
        recorder.setOutputFile(outputFile.absolutePath)
        recorder.setMaxFileSize(config.maxVideoSizeBytes)
    }

    private fun bitrateForSize(size: Size): Int {
        val pixels = size.width * size.height
        return when {
            pixels >= 3840 * 2160 -> 18_000_000
            pixels >= 1920 * 1080 -> 7_000_000
            pixels >= 1280 * 720 -> 4_000_000
            else -> 2_000_000
        }
    }

    private fun computeOrientationHint(): Int {
        return when (config.mountOrientationDeg) {
            0, 90, 180, 270 -> config.mountOrientationDeg
            else -> 0
        }
    }

    private fun handleRecorderInfo(epoch: Long, what: Int) {
        if (epoch != sessionEpoch || !wantRunning) return
        when (what) {
            MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING -> {
                prepareNextGaplessFile()
            }
            MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED -> {
                val finished = currentVideoFile
                Log.i(TAG, "Gapless switch to ${nextVideoFile?.name}")
                ringBuffer.notifyMediaScanner(finished)
                currentVideoFile = nextVideoFile
                nextVideoFile = null
                nextFilePrepared = false
                lastGrowthBytes = 0L
                lastGrowthCheckMs = System.currentTimeMillis()
                val protected = setOfNotNull(currentVideoFile?.absolutePath)
                ringBuffer.pruneVideos(config.maxVideoCount, protected)
                emitStatus()
            }
            MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED -> {
                Log.i(TAG, "Max file size reached; rotating segment")
                val profile = activeProfile ?: return
                startRecordingPipeline(epoch, profile)
            }
        }
    }

    private fun prepareNextGaplessFile() {
        if (nextFilePrepared || !recorderStarted) return
        val recorder = mediaRecorder ?: return
        try {
            val protected = setOfNotNull(currentVideoFile?.absolutePath)
            val next = ringBuffer.allocateNextVideoFile(
                maxFiles = config.maxVideoCount,
                protectedFiles = protected
            )
            recorder.setNextOutputFile(next)
            nextVideoFile = next
            nextFilePrepared = true
            Log.i(TAG, "Prepared next gapless segment: ${next.name}")
        } catch (e: Exception) {
            Log.w(TAG, "setNextOutputFile failed (will roll over by restart): ${e.message}")
            nextFilePrepared = false
            nextVideoFile = null
        }
    }

    private fun checkRecordingHealth() {
        val file = currentVideoFile ?: return
        if (!recorderStarted) return
        val now = System.currentTimeMillis()
        val size = if (file.exists()) file.length() else 0L
        if (size > lastGrowthBytes) {
            lastGrowthBytes = size
            lastGrowthCheckMs = now
        } else if (now - lastGrowthCheckMs > STALL_TIMEOUT_MS) {
            Log.w(TAG, "Recording stalled at $size bytes for >${STALL_TIMEOUT_MS / 1000}s; auto-recovering!")
            advanceFallback(sessionEpoch, "stall detected")
        }
    }

    private fun checkSegmentRotation() {
        val file = currentVideoFile ?: return
        val limit = config.maxVideoSizeBytes
        val size = if (file.exists()) file.length() else 0L
        if (size >= (limit * 0.94).toLong() && !nextFilePrepared) {
            prepareNextGaplessFile()
        }
        if (size >= (limit * 0.995).toLong() && !nextFilePrepared) {
            Log.i(TAG, "Proactive segment rotation at ${size / 1_000_000} MB")
            val profile = activeProfile ?: return
            startRecordingPipeline(sessionEpoch, profile)
        }
    }

    private fun prepareImageReaderIfNeeded(profile: AttemptProfile) {
        if (!includeJpegInMode(profile)) {
            imageReader?.close()
            imageReader = null
            jpegActive = false
            return
        }
        val existing = imageReader
        if (existing != null && existing.width == jpegSize.width && existing.height == jpegSize.height) {
            jpegActive = true
            return
        }
        existing?.close()
        imageReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    val saved = ringBuffer.savePhotoBytes(bytes, config.maxPhotoCount)
                    Log.i(TAG, "Captured rotating photo: ${saved.name} (${bytes.size / 1024} KB)")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to save JPEG: ${e.message}")
                } finally {
                    image.close()
                }
            }, bgHandler)
        }
        jpegActive = true
    }

    private fun checkPeriodicPhoto() {
        val intervalMs = config.photoIntervalSec * 1000L
        if (intervalMs <= 0 || !jpegActive) return
        val now = System.currentTimeMillis()
        if (now - lastPhotoMs >= intervalMs) {
            lastPhotoMs = now
            captureStillPhoto(force = false)
        }
    }

    private fun captureStillPhoto(force: Boolean) {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val reader = imageReader ?: return
        val profile = activeProfile ?: return
        if (!wantRunning || !recorderStarted) return
        if (!force && !jpegActive) return
        try {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_VIDEO_SNAPSHOT).apply {
                addTarget(reader.surface)
                set(CaptureRequest.JPEG_QUALITY, 85.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, computeOrientationHint())
                applyStabilization(this, profile)
            }
            session.capture(req.build(), null, bgHandler)
        } catch (e: Exception) {
            Log.w(TAG, "Still snapshot failed: ${e.message}")
        }
    }

    private fun buildSessionSurfaces(profile: AttemptProfile): List<Surface> {
        val list = mutableListOf<Surface>()
        mediaRecorder?.surface?.let { list.add(it) }
        if (includePreviewInMode(profile)) {
            previewSurface?.takeIf { it.isValid }?.let { list.add(it) }
        }
        if (includeJpegInMode(profile)) {
            imageReader?.surface?.let { list.add(it) }
        }
        return list
    }

    private fun includePreviewInMode(profile: AttemptProfile): Boolean {
        return (profile.sessionMode == SessionMode.FULL_WITH_PREVIEW ||
            profile.sessionMode == SessionMode.RECORD_AND_PREVIEW) &&
            previewSurface != null && previewSurface!!.isValid
    }

    private fun includeJpegInMode(profile: AttemptProfile): Boolean {
        return (profile.sessionMode == SessionMode.FULL_WITH_PREVIEW ||
            profile.sessionMode == SessionMode.RECORD_AND_JPEG) &&
            config.photoIntervalSec > 0
    }

    private fun applyCaptureSettings(builder: CaptureRequest.Builder, profile: AttemptProfile) {
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        chosenFpsRange?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        applyStabilization(builder, profile)
    }

    private fun applyStabilization(builder: CaptureRequest.Builder, profile: AttemptProfile) {
        if (!profile.useStabilization) {
            if (oisSupported) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                )
            }
            if (eisSupported) {
                builder.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                )
            }
            stabilizationStatus = "Disabled"
            return
        }

        val activeTags = mutableListOf<String>()
        if (oisSupported) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
            activeTags.add("OIS/HAL=ON")
        }
        if (eisSupported) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            )
            activeTags.add("EIS=ON")
        }
        if (profile.useSamsungVendorEis) {
            val applied = tryApplySamsungVendorEis(builder)
            activeTags.add(if (applied) "SamsungSW=ON" else "SamsungSW=N/A")
        }
        stabilizationStatus = if (activeTags.isEmpty()) {
            "None exposed on Cam $resolvedCameraId"
        } else {
            activeTags.joinToString(", ")
        }
    }

    private fun tryApplySamsungVendorEis(builder: CaptureRequest.Builder): Boolean {
        return try {
            val ctor = CaptureRequest.Key::class.java.getConstructor(
                String::class.java,
                Class::class.java
            )
            @Suppress("UNCHECKED_CAST")
            val key = ctor.newInstance(
                "samsung.android.control.swVideoStabilization",
                Byte::class.javaObjectType
            ) as CaptureRequest.Key<Byte>
            builder.set(key, 1.toByte())
            true
        } catch (e: Exception) {
            Log.w(TAG, "Samsung vendor swVideoStabilization rejected: ${e.message}")
            false
        }
    }

    private fun chooseVideoSize(map: StreamConfigurationMap, target: Pair<Int, Int>): Size {
        val choices = map.getOutputSizes(MediaRecorder::class.java) ?: return Size(1280, 720)
        choices.firstOrNull { it.width == target.first && it.height == target.second }?.let { return it }
        choices.firstOrNull { it.width == 1280 && it.height == 720 }?.let { return it }
        choices.firstOrNull { it.width == 1920 && it.height == 1080 }?.let { return it }
        return choices
            .filter { it.width <= target.first && it.height <= target.second }
            .maxByOrNull { it.width * it.height }
            ?: choices.minByOrNull { it.width * it.height }
            ?: choices.first()
    }

    private fun chooseJpegSize(map: StreamConfigurationMap, maxLikeVideo: Size): Size {
        val choices = map.getOutputSizes(ImageFormat.JPEG) ?: return maxLikeVideo
        choices.firstOrNull { it.width == maxLikeVideo.width && it.height == maxLikeVideo.height }
            ?.let { return it }
        choices.firstOrNull { it.width == 1280 && it.height == 720 }?.let { return it }
        return choices
            .filter { it.width <= maxLikeVideo.width && it.height <= maxLikeVideo.height }
            .maxByOrNull { it.width * it.height }
            ?: choices.minByOrNull { it.width * it.height }
            ?: maxLikeVideo
    }

    private fun chooseFpsRange(chars: CameraCharacteristics): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
            ?: ranges.firstOrNull { it.upper == 30 }
            ?: ranges.maxByOrNull { it.upper }
    }

    private fun closeSessionAndRecorderOnly() {
        bgHandler?.removeCallbacks(watchdogRunnable)
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null

        val recorder = mediaRecorder
        val finishedFile = currentVideoFile
        if (recorder != null) {
            if (recorderStarted) {
                try {
                    recorder.stop()
                    ringBuffer.notifyMediaScanner(finishedFile)
                } catch (e: Exception) {
                    Log.w(TAG, "MediaRecorder stop warning: ${e.message}")
                    finishedFile?.takeIf { it.length() < 1024L }?.delete()
                }
            }
            try {
                recorder.reset()
                recorder.release()
            } catch (_: Exception) {
            }
        }
        mediaRecorder = null
        recorderStarted = false
        nextFilePrepared = false
        nextVideoFile = null
    }

    private fun releasePipeline() {
        closeSessionAndRecorderOnly()
        imageReader?.close()
        imageReader = null
        jpegActive = false
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
    }

    private fun emitStatus() {
        val file = currentVideoFile
        val fileSizeMb = if (file != null && file.exists()) {
            file.length().toDouble() / 1_000_000.0
        } else 0.0

        val status = EngineStatus(
            isRecording = wantRunning && recorderStarted,
            activeCameraId = resolvedCameraId,
            activeResolution = "${videoSize.width}x${videoSize.height}",
            stabilizationStatus = stabilizationStatus,
            audioActive = audioActive,
            jpegActive = jpegActive,
            currentFileName = file?.name ?: "-",
            currentFileSizeMb = fileSizeMb,
            videoCount = ringBuffer.listVideoFiles().size,
            photoCount = ringBuffer.listPhotoFiles().size,
            videoWidth = videoSize.width,
            videoHeight = videoSize.height,
            fallbackNote = fallbackNote,
            message = lastMessage
        )
        onStatusChanged(status)
    }

    companion object {
        private const val TAG = "Camera2DashcamEngine"
        private const val WATCHDOG_INTERVAL_MS = 5_000L
        private const val STALL_TIMEOUT_MS = 18_000L
    }
}
