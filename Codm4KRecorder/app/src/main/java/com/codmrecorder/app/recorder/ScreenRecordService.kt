package com.codmrecorder.app.recorder

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.codmrecorder.app.MainActivity
import com.codmrecorder.app.model.AudioCaptureMode
import com.codmrecorder.app.model.RecordingConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RecorderServiceState(
    val isRecording: Boolean = false,
    val elapsedSeconds: Long = 0L,
    val lastSavedUri: Uri? = null,
    val statusMessage: String = "Ready for CODM 4K capture"
)

class ScreenRecordService : Service() {

    companion object {
        private const val TAG = "ScreenRecordService"
        const val ACTION_START = "com.codmrecorder.app.ACTION_START"
        const val ACTION_STOP = "com.codmrecorder.app.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_CONFIG = "extra_config"

        private const val CHANNEL_ID = "codm_4k_recorder_channel"
        private const val NOTIFICATION_ID = 4001

        private val _state = MutableStateFlow(RecorderServiceState())
        val state: StateFlow<RecorderServiceState> = _state.asStateFlow()
    }

    private var mediaProjection: MediaProjection? = null
    private var pipeline: HardwareEncoderPipeline? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var startTimeMs: Long = 0L

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (_state.value.isRecording) {
                val secs = (System.currentTimeMillis() - startTimeMs) / 1000L
                _state.value = _state.value.copy(elapsedSeconds = secs)
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            stopRecordingInternal()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val config = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getSerializableExtra(EXTRA_CONFIG, RecordingConfig::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getSerializableExtra(EXTRA_CONFIG) as? RecordingConfig
                } ?: RecordingConfig()

                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    startRecordingInternal(resultCode, resultData, config)
                } else {
                    stopSelf()
                }
            }
            ACTION_STOP -> {
                stopRecordingInternal()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecordingInternal(
        resultCode: Int,
        resultData: Intent,
        config: RecordingConfig
    ) {
        createNotificationChannel()
        val notification = buildNotification(config)

        val serviceTypes = if (
            config.audioMode == AudioCaptureMode.INTERNAL_AND_MIC &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        ) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, serviceTypes)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mgr.getMediaProjection(resultCode, resultData)
                ?: error("MediaProjection could not be initialized.")
            projection.registerCallback(projectionCallback, mainHandler)
            mediaProjection = projection

            val (screenW, screenH, densityDpi) = readDisplayMetrics()
            val encoderPipeline = HardwareEncoderPipeline(
                context = this,
                mediaProjection = projection,
                config = config,
                screenWidth = screenW,
                screenHeight = screenH,
                screenDensityDpi = densityDpi
            )
            val outputUri = encoderPipeline.start()
            pipeline = encoderPipeline

            startTimeMs = System.currentTimeMillis()
            _state.value = RecorderServiceState(
                isRecording = true,
                elapsedSeconds = 0L,
                lastSavedUri = outputUri,
                statusMessage = "Recording ${config.resolution.label} @ ${config.fps} FPS (${config.codec.name})"
            )
            mainHandler.postDelayed(timerRunnable, 1000L)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start recording", t)
            _state.value = _state.value.copy(
                isRecording = false,
                statusMessage = "Start failed: ${t.localizedMessage ?: "Unsupported encoder config"}"
            )
            stopRecordingInternal()
        }
    }

    private fun stopRecordingInternal() {
        mainHandler.removeCallbacks(timerRunnable)
        val savedUri = runCatching { pipeline?.stop() }.getOrNull()
        pipeline = null

        runCatching {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        }
        mediaProjection = null

        _state.value = _state.value.copy(
            isRecording = false,
            lastSavedUri = savedUri ?: _state.value.lastSavedUri,
            statusMessage = if (savedUri != null) {
                "Saved to Movies/CODM_Recordings"
            } else {
                _state.value.statusMessage
            }
        )

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun readDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            val density = resources.configuration.densityDpi
            Triple(bounds.width(), bounds.height(), density)
        } else {
            val dm = DisplayMetrics()
            val displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            @Suppress("DEPRECATION")
            displayManager.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.getRealMetrics(dm)
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "CODM 4K Gameplay Recording",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Active screen recording status and quick stop control"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(config: RecordingConfig): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenRecordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("CODM 4K Recorder Active")
            .setContentText("${config.resolution.label} • ${config.fps} FPS • ${config.bitrateMbps} Mbps")
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop Recording", stopIntent)
            .build()
    }

    override fun onDestroy() {
        stopRecordingInternal()
        super.onDestroy()
    }
}
