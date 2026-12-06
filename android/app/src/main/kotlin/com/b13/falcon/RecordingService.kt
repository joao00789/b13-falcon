package com.b13.falcon

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.audiofx.NoiseSuppressor
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.AudioPlaybackCaptureConfiguration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import android.provider.Settings
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.exp
import androidx.core.app.NotificationCompat

class RecordingService : Service() {
    companion object {
        const val ACTION_START = "com.b13.falcon.action.START"
        const val ACTION_STOP = "com.b13.falcon.action.STOP"
        const val ACTION_PAUSE = "com.b13.falcon.action.PAUSE"
        const val ACTION_RESUME = "com.b13.falcon.action.RESUME"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA = "extra_data"
        const val CHANNEL_ID = "b13_falcon_recording"
        const val STATUS_ACTION = "com.b13.falcon.RECORDING_STATUS"
        @Volatile private var currentState = "stopped"
        @Volatile private var sessionStartedAtMs = 0L
        @Volatile private var sessionPausedAtMs = 0L
        @Volatile private var totalPausedMs = 0L
        private const val NOTIFICATION_ID = 101
        private const val VIDEO_MIME = "video/avc"
        private const val HEVC_MIME = "video/hevc"
        private const val AUDIO_MIME = "audio/mp4a-latm"
        private const val AUDIO_SAMPLE_RATE = 48_000
        private const val AUDIO_FRAME_SAMPLES = 960
        private const val AUDIO_FRAME_DURATION_US =
            AUDIO_FRAME_SAMPLES * 1_000_000L / AUDIO_SAMPLE_RATE
        private const val PLAYBACK_CHANNELS = 2
        private const val MAX_PENDING_SAMPLE_COUNT = 600
        private const val MAX_PENDING_SAMPLE_BYTES = 20L * 1024 * 1024

        fun currentStatus(): String = currentState

        fun currentElapsedSeconds(): Long {
            if (currentState != "recording" && currentState != "paused") return 0L
            val now = android.os.SystemClock.elapsedRealtime()
            val end = if (currentState == "paused") sessionPausedAtMs else now
            return ((end - sessionStartedAtMs - totalPausedMs).coerceAtLeast(0L)) / 1000L
        }

        private fun resetSessionClock() {
            sessionStartedAtMs = android.os.SystemClock.elapsedRealtime()
            sessionPausedAtMs = 0L
            totalPausedMs = 0L
        }

        private fun pauseSessionClock() {
            sessionPausedAtMs = android.os.SystemClock.elapsedRealtime()
        }

        private fun resumeSessionClock() {
            val pauseStart = sessionPausedAtMs
            if (pauseStart > 0L) {
                totalPausedMs += android.os.SystemClock.elapsedRealtime() - pauseStart
                sessionPausedAtMs = 0L
            }
        }
    }

    private data class EncodedSample(
        val track: Int,
        val data: java.nio.ByteBuffer,
        val info: MediaCodec.BufferInfo,
    )

    private data class PauseInterval(
        val startRealtimeUs: Long,
        var endRealtimeUs: Long? = null,
    )

    private data class AudioPcmFrame(
        val samples: ShortArray,
        val captureTimeUs: Long,
    )

    private class AudioReaderClock {
        private var startFramePosition: Long? = null
        private var framesRead = 0L

        fun reset(recorder: AudioRecord) {
            framesRead = 0L
            val timestamp = AudioTimestamp()
            startFramePosition = if (recorder.getTimestamp(
                    timestamp,
                    AudioTimestamp.TIMEBASE_MONOTONIC,
                ) == AudioRecord.SUCCESS
            ) {
                timestamp.framePosition
            } else {
                null
            }
        }

        fun addFrames(frameCount: Int) {
            framesRead += frameCount
        }

        fun frameStartTimeUs(recorder: AudioRecord): Long {
            val timestamp = AudioTimestamp()
            if (recorder.getTimestamp(
                    timestamp,
                    AudioTimestamp.TIMEBASE_MONOTONIC,
                ) == AudioRecord.SUCCESS
            ) {
                val framePositionOffset = startFramePosition ?: run {
                    (timestamp.framePosition - framesRead).also {
                        startFramePosition = it
                    }
                }
                val readPosition = framePositionOffset + framesRead
                val unreadFrames = timestamp.framePosition - readPosition
                if (unreadFrames >= 0L) {
                    val endTimeUs = timestamp.nanoTime / 1000L -
                        unreadFrames * 1_000_000L / AUDIO_SAMPLE_RATE
                    return endTimeUs - AUDIO_FRAME_DURATION_US
                }
            }
            return System.nanoTime() / 1000L - AUDIO_FRAME_DURATION_US
        }
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var encoderInputSurface: Surface? = null
    private var microphoneRecorder: AudioRecord? = null
    private var playbackRecorder: AudioRecord? = null
    private var microphoneNoiseSuppressor: NoiseSuppressor? = null
    private var muxer: MediaMuxer? = null
    private var outputUri: Uri? = null
    private var outputFile: File? = null
    private var outputDescriptor: android.os.ParcelFileDescriptor? = null
    private var muxerStarted = false
    @Volatile private var recording = false
    @Volatile private var paused = false
    private var displayWidth = 0
    private var displayHeight = 0
    private var frameRate = 30
    private var bitRate = 8_000_000
    private var videoMime = VIDEO_MIME
    private var outputTitle = "B13_FALCON"
    private var videoCompositor: ScreenCameraCompositor? = null
    private var cameraPreviewView: FrameLayout? = null
    private var cameraPreviewSurface: Surface? = null
    private lateinit var windowManager: WindowManager
    private var frontCameraEnabled = false
    @Volatile private var cameraFailureMessage: String? = null
    private var cameraConfig = CameraOverlayConfig.fromJson("{}")
    private var drainThread: Thread? = null
    private var audioDrainThread: Thread? = null
    private var microphoneReaderThread: Thread? = null
    private var playbackReaderThread: Thread? = null
    private var audioMixerThread: Thread? = null
    @Volatile private var audioRequired = false
    @Volatile private var audioCaptureDisabledForBufferLimit = false
    private var microphoneRequired = false
    private var playbackRequired = false
    private var audioChannelCount = 1
    private var microphoneGain = 1f
    private var gameAudioGain = 1f
    private var microphoneNoiseSuppression = false
    private var videoTrack = -1
    private var audioTrack = -1
    @Volatile private var stopping = false
    private val muxerLock = Any()
    private val stopLock = Any()
    private val pendingSamples = mutableListOf<EncodedSample>()
    private var pendingSampleBytes = 0L
    private val pauseIntervals = mutableListOf<PauseInterval>()
    private var videoClockOffsetUs: Long? = null
    private var videoStartPresentationTimeUs: Long? = null
    private val microphoneFrames = ArrayBlockingQueue<AudioPcmFrame>(4)
    private val playbackFrames = ArrayBlockingQueue<AudioPcmFrame>(4)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopRecording()
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (stopping) {
                    sendStatus("error", "A gravação anterior ainda está sendo finalizada.")
                } else {
                    val audioMode = intent.getStringExtra("audioMode")
                    val needsMicrophone =
                        audioMode == "both" || audioMode == "microphone" || audioMode == "Microfone"
                    try {
                        val cameraConfig = cameraConfigFor(intent)
                        startForegroundCompat(
                            buildNotification("Preparando gravação"),
                            needsMicrophone,
                            cameraConfig.enabled && cameraConfig.mode == "baked",
                        )
                        startRecording(intent)
                    } catch (error: Exception) {
                        stopRecording(
                            state = "error",
                            message = error.message ?: "Não foi possível iniciar a captura.",
                        )
                    }
                }
            }
            ACTION_STOP -> {
                stopRecording()
            }
            ACTION_PAUSE -> {
                if (recording && !paused) {
                    virtualDisplay?.setSurface(null)
                    synchronized(pauseIntervals) {
                        pauseIntervals.add(PauseInterval(System.nanoTime() / 1000L))
                    }
                    paused = true
                    pauseSessionClock()
                    videoCompositor?.setPaused(true)
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, buildNotification("Gravação pausada"))
                    sendStatus("paused", "Gravação pausada.")
                }
                if (!recording && !stopping) stopSelf()
            }
            ACTION_RESUME -> {
                if (recording && paused) {
                    virtualDisplay?.setSurface(
                        videoCompositor?.projectionSurface ?: encoderInputSurface,
                    )
                    synchronized(pauseIntervals) {
                        pauseIntervals.lastOrNull()?.endRealtimeUs = System.nanoTime() / 1000L
                    }
                    resumeSessionClock()
                    paused = false
                    videoCompositor?.setPaused(false)
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, buildNotification("B13 FALCON gravando..."))
                    sendStatus("recording", "Gravação retomada.")
                }
                if (!recording && !stopping) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(
        notification: Notification,
        withMicrophone: Boolean,
        withCamera: Boolean = false,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (withMicrophone && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (withCamera && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            startForeground(NOTIFICATION_ID, notification, serviceType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startRecording(intent: Intent) {
        if (stopping) {
            throw IOException("A gravação anterior ainda está sendo finalizada.")
        }
        if (recording) return
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val permissionData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        } ?: throw IllegalArgumentException("Autorização de captura inválida.")

        val displayMetrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(displayMetrics)
        val requestedOrientation = intent.getStringExtra("orientation") ?: "auto"
        var sourceWidth = if (requestedOrientation == "auto") {
            intent.getIntExtra("sourceWidth", 0).takeIf { it > 0 }
                ?: displayMetrics.widthPixels
        } else {
            displayMetrics.widthPixels
        }
        var sourceHeight = if (requestedOrientation == "auto") {
            intent.getIntExtra("sourceHeight", 0).takeIf { it > 0 }
                ?: displayMetrics.heightPixels
        } else {
            displayMetrics.heightPixels
        }
        when (requestedOrientation) {
            "portrait" -> if (sourceWidth > sourceHeight) {
                val oldWidth = sourceWidth
                sourceWidth = sourceHeight
                sourceHeight = oldWidth
            }
            "landscape" -> if (sourceHeight > sourceWidth) {
                val oldWidth = sourceWidth
                sourceWidth = sourceHeight
                sourceHeight = oldWidth
            }
        }
        val resolution = intent.getStringExtra("resolution") ?: "720p"
        val maxDimension = when (resolution.lowercase(Locale.ROOT)) {
            "360p" -> 640
            "480p" -> 854
            "540p" -> 960
            "1080p" -> 1920
            "1440p" -> 2560
            "native" -> maxOf(sourceWidth, sourceHeight)
            else -> 1280
        }
        val scale = minOf(1f, maxDimension.toFloat() / maxOf(sourceWidth, sourceHeight))
        displayWidth = ((sourceWidth * scale).toInt() / 2) * 2
        displayHeight = ((sourceHeight * scale).toInt() / 2) * 2
        frameRate = (intent.getIntExtra("fps", 30)).coerceIn(15, 90)
        bitRate = (intent.getIntExtra("bitrateKbps", 16000).coerceIn(4_000, 80_000)) * 1000
        cameraConfig = cameraConfigFor(intent)
        microphoneGain = intent.getDoubleExtra("microphoneGain", 1.0)
            .toFloat()
            .coerceIn(0f, 2f)
        gameAudioGain = intent.getDoubleExtra("gameAudioGain", 1.0)
            .toFloat()
            .coerceIn(0f, 2f)
        microphoneNoiseSuppression =
            intent.getBooleanExtra("microphoneNoiseSuppression", false)
        frontCameraEnabled = cameraConfig.enabled
        cameraFailureMessage = null
        val requestedMime = if (intent.getStringExtra("codec") == "hevc") HEVC_MIME else VIDEO_MIME
        videoMime = if (supportsVideoFormat(requestedMime)) requestedMime else VIDEO_MIME
        outputTitle = (intent.getStringExtra("title") ?: "B13_FALCON").replace(Regex("[^A-Za-z0-9_-]"), "_")
        val audioMode = when (intent.getStringExtra("audioMode")) {
            "Microfone", "microphone" -> "microphone"
            "internal" -> "internal"
            "none" -> "none"
            else -> "both"
        }
        microphoneRequired = audioMode == "microphone" || audioMode == "both"
        playbackRequired = audioMode == "internal" || audioMode == "both"
        audioChannelCount = if (playbackRequired && !microphoneRequired) {
            PLAYBACK_CHANNELS
        } else {
            1
        }
        var playbackFallback = false
        if (playbackRequired && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (audioMode == "internal") {
                throw IOException("A captura do áudio interno exige Android 10 ou superior.")
            }
            playbackRequired = false
            playbackFallback = true
        }
        audioRequired = microphoneRequired || playbackRequired
        audioCaptureDisabledForBufferLimit = false
        videoTrack = -1
        audioTrack = -1
        muxerStarted = false
        synchronized(muxerLock) {
            pendingSamples.clear()
            pendingSampleBytes = 0L
        }
        synchronized(pauseIntervals) { pauseIntervals.clear() }
        videoClockOffsetUs = null
        videoStartPresentationTimeUs = null
        microphoneFrames.clear()
        playbackFrames.clear()

        val manager = getSystemService(MediaProjectionManager::class.java)
        val activeProjection = manager.getMediaProjection(resultCode, permissionData)
            ?: throw IOException("O Android não iniciou a projeção da tela.")
        projection = activeProjection
        activeProjection.registerCallback(projectionCallback, android.os.Handler(mainLooper))
        if (audioRequired) prepareAudioCapture(activeProjection)

        val format = MediaFormat.createVideoFormat(videoMime, displayWidth, displayHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setLong(
                    MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                    1_000_000L / frameRate,
                )
            }
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        val videoEncoder = createVideoEncoder(format)
        encoder = videoEncoder
        val inputSurface = videoEncoder.createInputSurface()
        encoderInputSurface = inputSurface
        openOutput()
        videoEncoder.start()
        var projectionSurface = inputSurface
        if (frontCameraEnabled && cameraConfig.mode == "baked") {
            val compositor = ScreenCameraCompositor(
                context = this,
                encoderSurface = inputSurface,
                width = displayWidth,
                height = displayHeight,
                frameRate = frameRate,
                borderColor = cameraConfig.borderColor,
                borderWidthDp = cameraConfig.borderWidthDp,
                shape = cameraConfig.shape,
                onFailure = { message ->
                    cameraFailureMessage = message
                    if (recording) stopRecording(state = "error", message = message)
                },
            )
            videoCompositor = compositor
            compositor.start()
            showCameraPreview(compositor)
            projectionSurface = compositor.projectionSurface
        }
        virtualDisplay = activeProjection.createVirtualDisplay(
            "B13 FALCON Capture",
            displayWidth,
            displayHeight,
            displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            projectionSurface,
            null,
            null,
        ) ?: throw IOException("O Android não conseguiu criar a tela virtual.")
        recording = true
        paused = false
        resetSessionClock()
        cameraFailureMessage?.let { message ->
            stopRecording(state = "error", message = message)
            throw IOException(message)
        }
        drainThread = Thread(::drainEncoder, "B13FalconEncoderDrain").also { it.start() }
        if (audioRequired) {
            audioDrainThread = Thread(::drainAudioEncoder, "B13FalconAudioDrain").also { it.start() }
            startAudioCaptureThreads()
        }
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification("B13 FALCON gravando..."))
        sendStatus(
            "recording",
            buildString {
                append("Gravação em andamento.")
                if (requestedMime == HEVC_MIME && videoMime != HEVC_MIME) {
                    append(" HEVC não suportado nesta resolução/FPS; usando H.264.")
                }
                if (playbackFallback) {
                    append(" Áudio interno exige Android 10 ou superior; gravando pelo microfone.")
                }
            },
            displayWidth,
            displayHeight,
        )
    }

    private fun cameraConfigFor(intent: Intent): CameraOverlayConfig {
        val preferences = getSharedPreferences("b13_falcon_recording", MODE_PRIVATE)
        val json = intent.getStringExtra("cameraConfigJson")
            ?: CameraOverlayConfig.loadFromPreferences(preferences)
        return CameraOverlayConfig.fromJson(json)
    }

    private fun showCameraPreview(compositor: ScreenCameraCompositor) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            throw SecurityException(
                "Permita a sobreposição para mostrar a câmera flutuante durante a gravação.",
            )
        }
        val sizeDp = cameraConfig.sizeDp
        val preview = TextureView(this).apply {
            isOpaque = false
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(
                    surfaceTexture: SurfaceTexture,
                    width: Int,
                    height: Int,
                ) {
                    surfaceTexture.setDefaultBufferSize(width, height)
                    val surface = Surface(surfaceTexture)
                    cameraPreviewSurface = surface
                    compositor.setPreviewSurface(surface)
                }

                override fun onSurfaceTextureSizeChanged(
                    surfaceTexture: SurfaceTexture,
                    width: Int,
                    height: Int,
                ) {
                    surfaceTexture.setDefaultBufferSize(width, height)
                }

                override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                    compositor.setPreviewSurface(null)
                    cameraPreviewSurface?.release()
                    cameraPreviewSurface = null
                    surfaceTexture.release()
                    return true
                }

                override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
            }
        }
        val frameShape = GradientDrawable().apply {
            setColor(android.graphics.Color.argb(188, 8, 11, 18))
            if (cameraConfig.shape == "circle") {
                shape = GradientDrawable.OVAL
            } else {
                cornerRadius = dp(28).toFloat()
            }
            setStroke(
                dp(2),
                android.graphics.Color.argb(
                    190,
                    android.graphics.Color.red(cameraConfig.borderColor),
                    android.graphics.Color.green(cameraConfig.borderColor),
                    android.graphics.Color.blue(cameraConfig.borderColor),
                ),
            )
        }
        val previewFrame = FrameLayout(this).apply {
            background = frameShape
            clipToOutline = true
            elevation = dp(12).toFloat()
            addView(
                preview,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        val params = WindowManager.LayoutParams(
            dp(sizeDp),
            dp(sizeDp),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(18)
            y = dp(110)
        }
        var downRawX = 0f
        var downRawY = 0f
        var initialX = params.x
        var initialY = params.y
        previewFrame.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    initialX = params.x
                    initialY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (initialX + downRawX - event.rawX).toInt()
                    params.y = (initialY + event.rawY - downRawY).toInt()
                    runCatching { windowManager.updateViewLayout(previewFrame, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val margin = dp(16)
                    val width = resources.displayMetrics.widthPixels
                    val height = resources.displayMetrics.heightPixels
                    val previewSize = dp(sizeDp)
                    params.x = if (event.rawX < width / 2f) {
                        (width - previewSize - margin).coerceAtLeast(margin)
                    } else {
                        margin
                    }
                    params.y = (event.rawY.toInt() - previewSize / 2)
                        .coerceIn(margin, (height - previewSize - margin).coerceAtLeast(margin))
                    runCatching { windowManager.updateViewLayout(previewFrame, params) }
                    true
                }
                else -> false
            }
        }
        cameraPreviewView = previewFrame
        windowManager.addView(previewFrame, params)
    }

    private fun removeCameraPreview() {
        if (Looper.myLooper() != mainLooper) {
            android.os.Handler(mainLooper).post { removeCameraPreview() }
            return
        }
        videoCompositor?.setPreviewSurface(null)
        cameraPreviewSurface?.release()
        cameraPreviewSurface = null
        cameraPreviewView?.let { view ->
            runCatching { windowManager.removeViewImmediate(view) }
        }
        cameraPreviewView = null
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun supportsVideoFormat(mime: String): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codecInfo ->
            if (!codecInfo.isEncoder ||
                codecInfo.supportedTypes.none { it.equals(mime, ignoreCase = true) }
            ) {
                false
            } else {
                runCatching {
                    val codecCapabilities = codecInfo.getCapabilitiesForType(mime)
                    codecCapabilities.colorFormats.contains(
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                    ) && codecCapabilities.videoCapabilities.areSizeAndRateSupported(
                        displayWidth,
                        displayHeight,
                        frameRate.toDouble(),
                    )
                }.getOrDefault(false)
            }
        }

    private fun createVideoEncoder(format: MediaFormat): MediaCodec {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { codecInfo ->
                codecInfo.isEncoder &&
                    codecInfo.supportedTypes.any { it.equals(videoMime, ignoreCase = true) }
            }
            .sortedBy { codecInfo ->
                val softwareOnly = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    codecInfo.isSoftwareOnly
                } else {
                    codecInfo.name.contains("google", ignoreCase = true) ||
                        codecInfo.name.contains("software", ignoreCase = true)
                }
                if (softwareOnly) 1 else 0
            }

        var lastConfigurationError: Exception? = null
        for (codecInfo in candidates) {
            val capabilities = try {
                codecInfo.getCapabilitiesForType(videoMime)
            } catch (error: IllegalArgumentException) {
                lastConfigurationError = error
                continue
            }
            if (!capabilities.colorFormats.contains(
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
            ) {
                continue
            }
            val videoCapabilities = capabilities.videoCapabilities
            val supportsRequestedFormat = try {
                videoCapabilities.areSizeAndRateSupported(
                    displayWidth,
                    displayHeight,
                    frameRate.toDouble(),
                )
            } catch (error: IllegalArgumentException) {
                lastConfigurationError = error
                false
            }
            if (!supportsRequestedFormat) continue

            val candidate = try {
                MediaCodec.createByCodecName(codecInfo.name)
            } catch (error: Exception) {
                lastConfigurationError = error
                continue
            }
            try {
                format.setInteger(
                    MediaFormat.KEY_BIT_RATE,
                    videoCapabilities.bitrateRange.clamp(bitRate),
                )
                configureEncoderProfile(format, capabilities)
                configureBitrateMode(format, capabilities)
                candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return candidate
            } catch (error: Exception) {
                candidate.release()
                lastConfigurationError = error
            }
        }

        val fallback = try {
            MediaCodec.createEncoderByType(videoMime)
        } catch (error: Exception) {
            throw IOException("O Android não encontrou um codificador de vídeo compatível.", error)
        }
        try {
            val capabilities = fallback.codecInfo.getCapabilitiesForType(videoMime)
            format.setInteger(
                MediaFormat.KEY_BIT_RATE,
                capabilities.videoCapabilities.bitrateRange.clamp(bitRate),
            )
            configureEncoderProfile(format, capabilities)
            configureBitrateMode(format, capabilities)
            fallback.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return fallback
        } catch (error: Exception) {
            fallback.release()
            lastConfigurationError?.let(error::addSuppressed)
            throw IOException(
                "O Android não conseguiu configurar o codificador de vídeo para "
                    + "${displayWidth}x${displayHeight} a ${frameRate} FPS.",
                error,
            )
        }

    }

    private fun configureEncoderProfile(
        format: MediaFormat,
        capabilities: MediaCodecInfo.CodecCapabilities,
    ) {
        val profile = if (videoMime == HEVC_MIME) {
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
        } else {
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        }
        if (capabilities.profileLevels.any { it.profile == profile }) {
            format.setInteger(MediaFormat.KEY_PROFILE, profile)
        }
    }

    private fun configureBitrateMode(
        format: MediaFormat,
        capabilities: MediaCodecInfo.CodecCapabilities,
    ) {
        val encoderCapabilities = capabilities.encoderCapabilities
        val bitrateMode = if (
            encoderCapabilities.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
            )
        ) {
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        } else {
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        }
        format.setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
    }

    private fun prepareAudioCapture(activeProjection: MediaProjection) {
        val audioFormat = MediaFormat.createAudioFormat(
            AUDIO_MIME,
            AUDIO_SAMPLE_RATE,
            audioChannelCount,
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(
                MediaFormat.KEY_MAX_INPUT_SIZE,
                AUDIO_FRAME_SAMPLES * audioChannelCount * Short.SIZE_BYTES,
            )
        }
        audioEncoder = MediaCodec.createEncoderByType(AUDIO_MIME).apply {
            configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }

        if (microphoneRequired) {
            val bufferSize = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (bufferSize <= 0) throw IOException("Não foi possível preparar o microfone.")
            val frameBufferSize = AUDIO_FRAME_SAMPLES * Short.SIZE_BYTES * 8
            microphoneRecorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(bufferSize, frameBufferSize),
            ).also {
                if (it.state != AudioRecord.STATE_INITIALIZED) {
                    throw IOException("O microfone não pôde ser inicializado.")
                }
            }
            if (microphoneNoiseSuppression && NoiseSuppressor.isAvailable()) {
                try {
                    microphoneNoiseSuppressor = NoiseSuppressor
                        .create(microphoneRecorder!!.audioSessionId)
                        ?.apply { enabled = true }
                    if (microphoneNoiseSuppressor == null) {
                        android.util.Log.w(
                            "B13FalconAudio",
                            "O filtro de redução de ruído não pôde ser criado neste aparelho.",
                        )
                    }
                } catch (error: RuntimeException) {
                    android.util.Log.w(
                        "B13FalconAudio",
                        "Redução de ruído indisponível: ${error.message}",
                    )
                }
            } else if (microphoneNoiseSuppression) {
                android.util.Log.w(
                    "B13FalconAudio",
                    "Este aparelho não disponibiliza redução de ruído por hardware.",
                )
            }
        }

        if (playbackRequired) {
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(AUDIO_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(activeProjection)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val minBufferSize = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBufferSize <= 0) throw IOException("Não foi possível preparar o áudio interno.")
            playbackRecorder = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .setBufferSizeInBytes(
                    maxOf(
                        minBufferSize * 2,
                        AUDIO_FRAME_SAMPLES * PLAYBACK_CHANNELS * Short.SIZE_BYTES * 2,
                    ),
                )
                .build()
                .also {
                    if (it.state != AudioRecord.STATE_INITIALIZED) {
                        throw IOException("O áudio interno não pôde ser inicializado.")
                    }
                }
        }
    }

    private fun startAudioCaptureThreads() {
        microphoneRecorder?.let { recorder ->
            microphoneReaderThread = Thread({
                try {
                    val clock = AudioReaderClock()
                    while (recording) {
                        if (paused) {
                            microphoneFrames.clear()
                            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                recorder.stop()
                            }
                            TimeUnit.MILLISECONDS.sleep(10)
                            continue
                        }
                        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                            recorder.startRecording()
                            clock.reset(recorder)
                        }
                        val frame = readMicrophoneFrame(recorder, clock) ?: continue
                        if (!recording || paused) continue
                        offerLatestAudioFrame(microphoneFrames, frame)
                    }
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (error: Exception) {
                    if (recording) {
                        sendStatus("error", error.message ?: "Falha ao capturar o áudio do microfone.")
                        android.os.Handler(mainLooper).post {
                            if (recording) stopRecording()
                        }
                    }
                }
            }, "B13FalconMicReader").also { it.start() }
        }
        playbackRecorder?.let { recorder ->
            playbackReaderThread = Thread({
                try {
                    recorder.startRecording()
                    val clock = AudioReaderClock().apply { reset(recorder) }
                    while (recording) {
                        val stereo = readPlaybackFrame(recorder, clock) ?: continue
                        if (!recording || paused) continue

                        val frame = if (microphoneRequired) {
                            AudioPcmFrame(
                                ShortArray(AUDIO_FRAME_SAMPLES) { index ->
                                    (
                                        (
                                            stereo[index * PLAYBACK_CHANNELS].toInt() +
                                                stereo[index * PLAYBACK_CHANNELS + 1].toInt()
                                            ) / 2
                                        ).toShort()
                                },
                                stereo.captureTimeUs,
                            )
                        } else {
                            stereo
                        }
                        offerLatestAudioFrame(playbackFrames, frame)
                    }
                } catch (error: Exception) {
                    if (recording) {
                        sendStatus(
                            "error",
                            error.message ?: "Falha ao capturar o áudio interno.",
                        )
                        android.os.Handler(mainLooper).post {
                            if (recording) stopRecording()
                        }
                    }
                }
            }, "B13FalconPlaybackReader").also { it.start() }
        }
        audioMixerThread = Thread(::mixAudioFrames, "B13FalconAudioMixer").also { it.start() }
    }

    private fun offerLatestAudioFrame(
        queue: ArrayBlockingQueue<AudioPcmFrame>,
        frame: AudioPcmFrame,
    ) {
        if (!queue.offer(frame)) {
            queue.poll()
            queue.offer(frame)
        }
    }

    private fun readMicrophoneFrame(
        recorder: AudioRecord,
        clock: AudioReaderClock,
    ): AudioPcmFrame? {
        val frame = ShortArray(AUDIO_FRAME_SAMPLES)
        var samplesRead = 0
        while (samplesRead < frame.size && recording && !paused) {
            val read = recorder.read(
                frame,
                samplesRead,
                frame.size - samplesRead,
                AudioRecord.READ_BLOCKING,
            )
            if (read < 0) {
                if (!recording || paused) return null
                throw IOException("Falha ao ler o microfone (AudioRecord: $read).")
            }
            samplesRead += read
            clock.addFrames(read)
        }
        return if (samplesRead == frame.size) {
            AudioPcmFrame(frame, clock.frameStartTimeUs(recorder))
        } else {
            null
        }
    }

    private fun readPlaybackFrame(
        recorder: AudioRecord,
        clock: AudioReaderClock,
    ): AudioPcmFrame? {
        val frame = ShortArray(AUDIO_FRAME_SAMPLES * PLAYBACK_CHANNELS)
        var samplesRead = 0
        while (samplesRead < frame.size && recording) {
            val read = recorder.read(
                frame,
                samplesRead,
                frame.size - samplesRead,
                AudioRecord.READ_BLOCKING,
            )
            if (read < 0) {
                if (!recording) return null
                throw IOException("Falha ao ler áudio interno (AudioRecord: $read).")
            }
            samplesRead += read
            clock.addFrames(read / PLAYBACK_CHANNELS)
        }
        return if (samplesRead == frame.size) {
            AudioPcmFrame(frame, clock.frameStartTimeUs(recorder))
        } else {
            null
        }
    }

    private fun mixAudioFrames() {
        val audioCodec = audioEncoder ?: return
        if (playbackRequired && !microphoneRequired) {
            mixPlaybackOnly(audioCodec)
            return
        }
        var pendingPlaybackFrame: AudioPcmFrame? = null
        var lastPresentationTimeUs = -1L
        while (recording) {
            if (paused) {
                microphoneFrames.clear()
                playbackFrames.clear()
                pendingPlaybackFrame = null
                TimeUnit.MILLISECONDS.sleep(10)
                continue
            }
            if (!hasVideoTimeBase()) {
                TimeUnit.MILLISECONDS.sleep(2)
                continue
            }
            val microphone = if (microphoneRequired) {
                microphoneFrames.poll(40, TimeUnit.MILLISECONDS)
            } else null
            if (microphoneRequired && microphone == null) {
                continue
            }
            val microphoneFrame = microphone ?: continue
            val playback = if (playbackRequired && microphone != null) {
                var candidate = pendingPlaybackFrame
                    ?: playbackFrames.poll(10, TimeUnit.MILLISECONDS)
                while (candidate != null &&
                    candidate.captureTimeUs <
                    microphone.captureTimeUs - AUDIO_FRAME_DURATION_US / 2
                ) {
                    candidate = playbackFrames.poll()
                }
                if (candidate != null &&
                    candidate.captureTimeUs >
                    microphone.captureTimeUs + AUDIO_FRAME_DURATION_US / 2
                ) {
                    pendingPlaybackFrame = candidate
                    null
                } else {
                    pendingPlaybackFrame = null
                    candidate
                }
            } else {
                null
            }
            val normalizedTimeUs =
                normalizeAudioPresentationTimeUs(microphoneFrame.captureTimeUs) ?: continue
            val presentationTimeUs = if (lastPresentationTimeUs < normalizedTimeUs) {
                normalizedTimeUs
            } else {
                lastPresentationTimeUs + 1
            }
            val inputIndex = audioCodec.dequeueInputBuffer(10_000)
            if (inputIndex < 0) continue
            val inputBuffer = audioCodec.getInputBuffer(inputIndex)
                ?.order(java.nio.ByteOrder.LITTLE_ENDIAN) ?: continue
            inputBuffer.clear()
            for (index in 0 until AUDIO_FRAME_SAMPLES) {
                val mic = microphoneFrame.samples.getOrNull(index)?.toInt() ?: 0
                val sampleTimeUs = microphoneFrame.captureTimeUs +
                    index * 1_000_000L / AUDIO_SAMPLE_RATE
                val gameIndex = playback?.let {
                    ((sampleTimeUs - it.captureTimeUs) * AUDIO_SAMPLE_RATE /
                        1_000_000L).toInt()
                } ?: -1
                val game = if (gameIndex in 0 until AUDIO_FRAME_SAMPLES) {
                    playback?.samples?.get(gameIndex)?.toInt() ?: 0
                } else {
                    0
                }
                inputBuffer.putShort(limitMixedSample(mic, game))
            }
            audioCodec.queueInputBuffer(
                inputIndex,
                0,
                AUDIO_FRAME_SAMPLES * 2,
                presentationTimeUs,
                0,
            )
            lastPresentationTimeUs = presentationTimeUs
        }
        val inputIndex = audioCodec.dequeueInputBuffer(10_000)
        if (inputIndex >= 0) {
            audioCodec.queueInputBuffer(
                inputIndex,
                0,
                0,
                (lastPresentationTimeUs + 1).coerceAtLeast(0L),
                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
            )
        }
    }

    private fun mixPlaybackOnly(audioCodec: MediaCodec) {
        var lastPresentationTimeUs = -1L
        var pendingFrame: AudioPcmFrame? = null
        while (recording) {
            if (paused) {
                playbackFrames.clear()
                pendingFrame = null
                TimeUnit.MILLISECONDS.sleep(10)
                continue
            }
            if (!hasVideoTimeBase()) {
                TimeUnit.MILLISECONDS.sleep(2)
                continue
            }
            if (pendingFrame == null) {
                pendingFrame = playbackFrames.poll(10, TimeUnit.MILLISECONDS)
                if (pendingFrame == null) continue
            }
            val frame = pendingFrame ?: continue
            val normalizedTimeUs = normalizeAudioPresentationTimeUs(frame.captureTimeUs)
            if (normalizedTimeUs == null) {
                pendingFrame = null
                continue
            }
            val presentationTimeUs = if (lastPresentationTimeUs < normalizedTimeUs) {
                normalizedTimeUs
            } else {
                lastPresentationTimeUs + 1
            }

            val inputIndex = audioCodec.dequeueInputBuffer(10_000)
            if (inputIndex < 0) continue
            val inputBuffer = audioCodec.getInputBuffer(inputIndex)
                ?.order(java.nio.ByteOrder.LITTLE_ENDIAN) ?: continue
            inputBuffer.clear()
            for (sample in frame.samples) {
                inputBuffer.putShort(limitSample(sample / 32768f * gameAudioGain))
            }

            audioCodec.queueInputBuffer(
                inputIndex,
                0,
                frame.samples.size * Short.SIZE_BYTES,
                presentationTimeUs,
                0,
            )
            lastPresentationTimeUs = presentationTimeUs
            pendingFrame = null
        }
        val inputIndex = audioCodec.dequeueInputBuffer(10_000)
        if (inputIndex >= 0) {
            audioCodec.queueInputBuffer(
                inputIndex,
                0,
                0,
                (lastPresentationTimeUs + 1).coerceAtLeast(0L),
                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
            )
        }
    }

    private fun hasVideoTimeBase(): Boolean = synchronized(pauseIntervals) {
        videoClockOffsetUs != null && videoStartPresentationTimeUs != null
    }

    private fun normalizeAudioPresentationTimeUs(captureTimeUs: Long): Long? {
        synchronized(pauseIntervals) {
            val clockOffset = videoClockOffsetUs ?: return null
            val recordingStart = videoStartPresentationTimeUs ?: return null
            val presentationTimeUs = captureTimeUs - clockOffset
            var removedPauseDurationUs = 0L
            for (interval in pauseIntervals) {
                val startUs = interval.startRealtimeUs - clockOffset
                val endUs = interval.endRealtimeUs?.minus(clockOffset)
                if (presentationTimeUs >= startUs &&
                    (endUs == null || presentationTimeUs < endUs)
                ) {
                    return null
                }
                if (endUs != null && presentationTimeUs >= endUs) {
                    removedPauseDurationUs += endUs - startUs
                }
            }
            return (presentationTimeUs - recordingStart - removedPauseDurationUs)
                .coerceAtLeast(0L)
        }
    }

    private fun limitMixedSample(microphone: Int, playback: Int): Short {
        val mixed =
            microphone / 32768f * microphoneGain + playback / 32768f * gameAudioGain
        return limitSample(mixed)
    }

    private fun limitSample(sample: Float): Short {
        val magnitude = kotlin.math.abs(sample)
        val limited = when {
            sample > 0.85f ->
                0.85f + 0.15f * (1f - exp(-(magnitude - 0.85f) / 0.15f))
            sample < -0.85f ->
                -(0.85f + 0.15f * (1f - exp(-(magnitude - 0.85f) / 0.15f)))
            else -> sample
        }
        return (limited * Short.MAX_VALUE)
            .toInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            .toShort()
    }

    private fun openOutput() {
        val displayName = "${outputTitle}_${System.currentTimeMillis()}.mp4"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/B13 Falcon")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            outputUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Não foi possível criar o arquivo de vídeo.")
            outputDescriptor = contentResolver.openFileDescriptor(outputUri!!, "w")
                ?: throw IOException("Não foi possível abrir o arquivo de vídeo.")
            muxer = MediaMuxer(outputDescriptor!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            val directory = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "B13 Falcon")
            if (!directory.exists() && !directory.mkdirs()) throw IOException("Não foi possível criar a pasta de gravações.")
            outputFile = File(directory, displayName)
            muxer = MediaMuxer(outputFile!!.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
    }

    private fun drainEncoder() {
        val localEncoder = encoder ?: return
        val localBufferInfo = MediaCodec.BufferInfo()
        var outputEnded = false
        try {
            while (!outputEnded) {
                val index = localEncoder.dequeueOutputBuffer(localBufferInfo, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            videoTrack = muxer!!.addTrack(localEncoder.outputFormat)
                            startMuxerIfReady()
                        }
                    }
                    index >= 0 -> {
                        val buffer = localEncoder.getOutputBuffer(index)
                        if (buffer != null && localBufferInfo.size > 0) {
                            val adjustedPresentationTimeUs =
                                normalizeVideoPresentationTimeUs(localBufferInfo.presentationTimeUs)
                            if (adjustedPresentationTimeUs != null) {
                                writeMuxerSample(
                                    videoTrack,
                                    buffer,
                                    localBufferInfo,
                                    adjustedPresentationTimeUs,
                                )
                            }
                        }
                        outputEnded =
                            localBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        localEncoder.releaseOutputBuffer(index, false)
                    }
                }
            }
        } catch (error: Exception) {
            sendStatus("error", error.message ?: "Falha ao codificar o vídeo.")
        }
    }

    private fun drainAudioEncoder() {
        val localEncoder = audioEncoder ?: return
        val localBufferInfo = MediaCodec.BufferInfo()
        var outputEnded = false
        try {
            while (!outputEnded) {
                val index = localEncoder.dequeueOutputBuffer(localBufferInfo, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            if (!audioCaptureDisabledForBufferLimit) {
                                audioTrack = muxer!!.addTrack(localEncoder.outputFormat)
                                startMuxerIfReady()
                            }
                        }
                    }
                    index >= 0 -> {
                        val buffer = localEncoder.getOutputBuffer(index)
                        if (!audioCaptureDisabledForBufferLimit &&
                            buffer != null && localBufferInfo.size > 0
                        ) {
                            writeMuxerSample(audioTrack, buffer, localBufferInfo)
                        }
                        outputEnded =
                            localBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        localEncoder.releaseOutputBuffer(index, false)
                    }
                }
            }
        } catch (error: Exception) {
            sendStatus("error", error.message ?: "Falha ao codificar o áudio.")
        }
    }

    private fun startMuxerIfReady() {
        if (muxerStarted || videoTrack < 0 || (audioRequired && audioTrack < 0)) return
        muxer!!.start()
        muxerStarted = true
        pendingSamples
            .sortedBy { it.info.presentationTimeUs }
            .forEach { sample -> muxer!!.writeSampleData(sample.track, sample.data, sample.info) }
        pendingSamples.clear()
        pendingSampleBytes = 0L
    }

    private fun writeMuxerSample(
        track: Int,
        source: java.nio.ByteBuffer,
        sourceInfo: MediaCodec.BufferInfo,
        presentationTimeUs: Long = sourceInfo.presentationTimeUs,
    ) {
        synchronized(muxerLock) {
            if (track < 0 || sourceInfo.size <= 0) return
            val data = java.nio.ByteBuffer.allocateDirect(sourceInfo.size)
            val sample = source.duplicate().apply {
                position(sourceInfo.offset)
                limit(sourceInfo.offset + sourceInfo.size)
            }
            data.put(sample).flip()
            val info = MediaCodec.BufferInfo().apply {
                set(0, sourceInfo.size, presentationTimeUs, sourceInfo.flags)
            }
            if (audioCaptureDisabledForBufferLimit && track != videoTrack) return
            if (muxerStarted) {
                muxer!!.writeSampleData(track, data, info)
            } else {
                if (audioRequired && audioTrack < 0 &&
                    (pendingSamples.size >= MAX_PENDING_SAMPLE_COUNT ||
                        pendingSampleBytes + data.remaining() > MAX_PENDING_SAMPLE_BYTES)
                ) {
                    audioRequired = false
                    audioCaptureDisabledForBufferLimit = true
                    val iterator = pendingSamples.iterator()
                    while (iterator.hasNext()) {
                        val pending = iterator.next()
                        if (pending.track != videoTrack) {
                            pendingSampleBytes -= pending.info.size
                            iterator.remove()
                        }
                    }
                    sendStatus(
                        "recording",
                        "Áudio não produziu formato a tempo; continuando somente com vídeo.",
                    )
                    startMuxerIfReady()
                }
                if (muxerStarted) {
                    if (track == videoTrack) muxer!!.writeSampleData(track, data, info)
                } else {
                    while (pendingSamples.isNotEmpty() &&
                        (pendingSamples.size >= MAX_PENDING_SAMPLE_COUNT ||
                            pendingSampleBytes + data.remaining() > MAX_PENDING_SAMPLE_BYTES)
                    ) {
                        val removed = pendingSamples.removeAt(0)
                        pendingSampleBytes -= removed.info.size
                    }
                    if (data.remaining() <= MAX_PENDING_SAMPLE_BYTES) {
                        pendingSamples.add(EncodedSample(track, data, info))
                        pendingSampleBytes += data.remaining()
                    }
                }
            }
        }
    }

    private fun normalizeVideoPresentationTimeUs(presentationTimeUs: Long): Long? {
        synchronized(pauseIntervals) {
            if (videoClockOffsetUs == null) {
                // Surface and AudioRecord share a clock; drain time adds encoder latency.
                videoClockOffsetUs = 0L
                videoStartPresentationTimeUs = presentationTimeUs
            }
            val clockOffset = videoClockOffsetUs ?: return presentationTimeUs
            val recordingStart = videoStartPresentationTimeUs ?: presentationTimeUs
            var removedPauseDurationUs = 0L
            for (interval in pauseIntervals) {
                val startUs = interval.startRealtimeUs - clockOffset
                val endUs = interval.endRealtimeUs?.minus(clockOffset)
                if (presentationTimeUs >= startUs && (endUs == null || presentationTimeUs < endUs)) {
                    return null
                }
                if (endUs != null && presentationTimeUs >= endUs) {
                    removedPauseDurationUs += endUs - startUs
                }
            }
            return (presentationTimeUs - recordingStart - removedPauseDurationUs)
                .coerceAtLeast(0L)
        }
    }

    private fun stopRecording(
        state: String = "stopped",
        message: String = "Gravação finalizada.",
    ) {
        val wasRecording = recording
        synchronized(stopLock) {
            if (stopping) return
            stopping = true
            recording = false
        }
        var finalState = state
        var finalMessage = message

        Thread({
            try {
                runCatching { virtualDisplay?.release() }
                virtualDisplay = null
                videoCompositor?.setPreviewSurface(null)
                removeCameraPreview()
                runCatching { videoCompositor?.release() }
                videoCompositor = null
                runCatching { microphoneRecorder?.stop() }
                runCatching { playbackRecorder?.stop() }
                joinThread(microphoneReaderThread, 1000)
                joinThread(playbackReaderThread, 1000)
                joinThread(audioMixerThread, 1000)
                runCatching { encoder?.signalEndOfInputStream() }
                if (audioMixerThread == null) {
                    runCatching { audioEncoder?.signalEndOfInputStream() }
                }
                projection?.unregisterCallback(projectionCallback)
                runCatching { projection?.stop() }
                projection = null
                joinThread(drainThread, 5000)
                drainThread = null
                joinThread(audioDrainThread, 5000)
                audioDrainThread = null
                runCatching { encoder?.stop() }
                runCatching { encoder?.release() }
                encoder = null
                runCatching { audioEncoder?.stop() }
                runCatching { audioEncoder?.release() }
                audioEncoder = null
                runCatching { microphoneNoiseSuppressor?.release() }
                microphoneNoiseSuppressor = null
                runCatching { microphoneRecorder?.release() }
                microphoneRecorder = null
                runCatching { playbackRecorder?.release() }
                playbackRecorder = null
                runCatching { encoderInputSurface?.release() }
                encoderInputSurface = null
                microphoneReaderThread = null
                playbackReaderThread = null
                audioMixerThread = null
                finishOutput()
            } catch (error: Exception) {
                finalState = "error"
                finalMessage = error.message ?: "Não foi possível finalizar a gravação."
            } finally {
                android.os.Handler(mainLooper).post {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    if (wasRecording || finalState == "error") {
                        sendStatus(finalState, finalMessage)
                    }
                    stopping = false
                    stopSelf()
                }
            }
        }, "B13FalconRecordingStop").start()
    }

    private fun joinThread(thread: Thread?, timeoutMs: Long) {
        try {
            thread?.join(timeoutMs)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    @Synchronized
    private fun finishOutput() {
        val shouldPublishOutput = muxerStarted
        runCatching { if (muxerStarted) muxer?.stop() }
        runCatching { muxer?.release() }
        muxer = null
        muxerStarted = false
        runCatching { outputDescriptor?.close() }
        outputDescriptor = null
        if (!shouldPublishOutput) {
            outputUri?.let { uri ->
                if (contentResolver.delete(uri, null, null) == 0) {
                    throw IOException("Não foi possível apagar a gravação incompleta.")
                }
                outputUri = null
            }
            outputFile?.let { file ->
                if (file.exists() && !file.delete()) {
                    throw IOException("Não foi possível apagar a gravação incompleta.")
                }
                outputFile = null
            }
            synchronized(muxerLock) {
                pendingSamples.clear()
                pendingSampleBytes = 0L
            }
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            outputUri?.let { uri ->
                val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                if (contentResolver.update(uri, values, null, null) == 0) {
                    throw IOException("Não foi possível publicar a gravação finalizada.")
                }
            }
        } else {
            outputFile?.let { file ->
                sendBroadcast(Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(file)))
            }
        }
    }

    private fun sendStatus(
        state: String,
        message: String,
        actualWidth: Int? = null,
        actualHeight: Int? = null,
    ) {
        currentState = state
        sendBroadcast(Intent(STATUS_ACTION).setPackage(packageName).apply {
            putExtra("state", state)
            putExtra("message", message)
            putExtra("uri", outputUri?.toString())
            putExtra("path", outputFile?.absolutePath)
            actualWidth?.let { putExtra("actualWidth", it) }
            actualHeight?.let { putExtra("actualHeight", it) }
        })
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "B13 FALCON gravação",
                NotificationManager.IMPORTANCE_LOW,
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, RecordingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RecordingService::class.java).apply { action = if (paused) ACTION_RESUME else ACTION_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val brushIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, FloatingControlsService::class.java).apply {
                action = FloatingControlsService.ACTION_NOTIFICATION_BRUSH
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("B13 FALCON")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sdcard)
            .addAction(if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause, if (paused) "Retomar" else "Pausar", pauseIntent)
            .addAction(R.drawable.ic_lucide_brush, "Pincel", brushIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Parar", stopIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        removeCameraPreview()
        if (recording) stopRecording()
        super.onDestroy()
    }
}
