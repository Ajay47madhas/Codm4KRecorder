package com.codmrecorder.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.codmrecorder.app.model.AudioCaptureMode
import com.codmrecorder.app.model.RecordingConfig
import com.codmrecorder.app.model.RecordingPreset
import com.codmrecorder.app.model.VideoCodecOption
import com.codmrecorder.app.model.VideoResolution
import com.codmrecorder.app.recorder.DeviceEncoderCapabilities
import com.codmrecorder.app.recorder.HardwareEncoderReport
import com.codmrecorder.app.recorder.ScreenRecordService

private val BgDark = Color(0xFF0B0E14)
private val CardDark = Color(0xFF151A23)
private val AccentAmber = Color(0xFFFFB300)
private val DangerRed = Color(0xFFE53935)
private val TextPrimary = Color(0xFFF3F6FA)
private val TextMuted = Color(0xFF9AA4B2)

class MainActivity : ComponentActivity() {

    private var pendingConfig: RecordingConfig = RecordingConfig()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        launchScreenCaptureConsent()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenRecordService::class.java).apply {
                action = ScreenRecordService.ACTION_START
                putExtra(ScreenRecordService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenRecordService.EXTRA_RESULT_DATA, result.data)
                putExtra(ScreenRecordService.EXTRA_CONFIG, pendingConfig)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val encoderReport = DeviceEncoderCapabilities.inspectBestVideoEncoder()

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = AccentAmber,
                    background = BgDark,
                    surface = CardDark,
                    onPrimary = Color.Black,
                    onBackground = TextPrimary,
                    onSurface = TextPrimary
                )
            ) {
                RecorderScreen(
                    encoderReport = encoderReport,
                    onStartRequested = { cfg ->
                        pendingConfig = cfg
                        requestPermissionsAndCapture(cfg)
                    },
                    onStopRequested = {
                        val stopIntent = Intent(this, ScreenRecordService::class.java)
                            .setAction(ScreenRecordService.ACTION_STOP)
                        startService(stopIntent)
                    },
                    onOpenLastVideo = { uri ->
                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "video/mp4")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching { startActivity(viewIntent) }
                    }
                )
            }
        }
    }

    private fun requestPermissionsAndCapture(config: RecordingConfig) {
        val needed = mutableListOf<String>()
        if (config.audioMode != AudioCaptureMode.MUTE &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            launchScreenCaptureConsent()
        }
    }

    private fun launchScreenCaptureConsent() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecorderScreen(
    encoderReport: HardwareEncoderReport,
    onStartRequested: (RecordingConfig) -> Unit,
    onStopRequested: () -> Unit,
    onOpenLastVideo: (android.net.Uri) -> Unit
) {
    val serviceState by ScreenRecordService.state.collectAsState()
    var config by remember { mutableStateOf(RecordingPreset.CODM_4K_ULTRA.config) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header
        Column {
            Text(
                text = "CODM 4K RECORDER",
                color = AccentAmber,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.5.sp
            )
            Text(
                text = "Zero-Copy Hardware Capture",
                color = TextPrimary,
                fontSize = 24.sp,
                fontWeight = FontWeight.ExtraBold
            )
            Text(
                text = serviceState.statusMessage,
                color = TextMuted,
                fontSize = 13.sp
            )
        }

        // Hardware capability card
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = if (encoderReport.isHardwareAccelerated) "HARDWARE ENCODER DETECTED" else "SOFTWARE ENCODER FALLBACK",
                    color = if (encoderReport.supports4k60) Color(0xFF4CAF50) else AccentAmber,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = encoderReport.encoderName,
                    color = TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                val capabilitySummary = when {
                    encoderReport.supports4k60 -> "4K @ 60 FPS verified on this SoC (max ${encoderReport.max4kFps} FPS at 4K)."
                    encoderReport.supports4k30 -> "4K @ 30 FPS supported. For 60 FPS without lag, use 2K Ranked or 1080p."
                    else -> "Max hardware size ${encoderReport.maxSupportedWidth}x${encoderReport.maxSupportedHeight}. Use 1080p for smooth CODM."
                }
                Text(text = capabilitySummary, color = TextMuted, fontSize = 12.sp)
            }
        }

        // Quick Presets
        SectionLabel("CODM PRESETS")
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            RecordingPreset.entries.forEach { preset ->
                val selected = config.resolution == preset.config.resolution &&
                    config.fps == preset.config.fps &&
                    config.bitrateMbps == preset.config.bitrateMbps
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .background(CardDark, RoundedCornerShape(12.dp))
                        .border(
                            width = if (selected) 1.5.dp else 1.dp,
                            color = if (selected) AccentAmber else Color(0xFF252C3A),
                            shape = RoundedCornerShape(12.dp)
                        )
                        .clickable(enabled = !serviceState.isRecording) { config = preset.config }
                        .padding(12.dp)
                ) {
                    Column {
                        Text(
                            text = preset.title,
                            color = if (selected) AccentAmber else TextPrimary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = preset.subtitle,
                            color = TextMuted,
                            fontSize = 10.sp,
                            lineHeight = 13.sp
                        )
                    }
                }
            }
        }

        // Resolution
        SectionLabel("RESOLUTION")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VideoResolution.entries.forEach { res ->
                FilterChip(
                    selected = config.resolution == res,
                    onClick = { if (!serviceState.isRecording) config = config.copy(resolution = res) },
                    label = { Text(res.label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentAmber,
                        selectedLabelColor = Color.Black
                    )
                )
            }
        }

        // Frame Rate
        SectionLabel("FRAME RATE (FPS)")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(30, 60, 90, 120).forEach { fps ->
                FilterChip(
                    selected = config.fps == fps,
                    onClick = { if (!serviceState.isRecording) config = config.copy(fps = fps) },
                    label = { Text("$fps FPS") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentAmber,
                        selectedLabelColor = Color.Black
                    )
                )
            }
        }

        // Bitrate Slider
        SectionLabel("VIDEO BITRATE: ${config.bitrateMbps} Mbps")
        Slider(
            value = config.bitrateMbps.toFloat(),
            onValueChange = { if (!serviceState.isRecording) config = config.copy(bitrateMbps = it.toInt()) },
            valueRange = 12f..60f,
            steps = 11,
            colors = SliderDefaults.colors(
                thumbColor = AccentAmber,
                activeTrackColor = AccentAmber
            )
        )

        // Codec
        SectionLabel("HARDWARE CODEC")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VideoCodecOption.entries.forEach { codec ->
                FilterChip(
                    selected = config.codec == codec,
                    onClick = { if (!serviceState.isRecording) config = config.copy(codec = codec) },
                    label = { Text(codec.label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentAmber,
                        selectedLabelColor = Color.Black
                    )
                )
            }
        }

        // Audio
        SectionLabel("AUDIO SOURCE")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AudioCaptureMode.entries.forEach { mode ->
                FilterChip(
                    selected = config.audioMode == mode,
                    onClick = { if (!serviceState.isRecording) config = config.copy(audioMode = mode) },
                    label = { Text(mode.label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentAmber,
                        selectedLabelColor = Color.Black
                    )
                )
            }
        }

        // Landscape lock toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(CardDark, RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Lock Landscape for CODM", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text("Forces horizontal 4K output even if started from portrait", color = TextMuted, fontSize = 12.sp)
            }
            Spacer(modifier = Modifier.width(8.dp))
            Switch(
                checked = config.landscapeLock,
                onCheckedChange = { if (!serviceState.isRecording) config = config.copy(landscapeLock = it) }
            )
        }

        // Start / Stop CTA
        Button(
            onClick = {
                if (serviceState.isRecording) onStopRequested() else onStartRequested(config)
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = if (serviceState.isRecording) DangerRed else AccentAmber,
                contentColor = if (serviceState.isRecording) Color.White else Color.Black
            ),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
        ) {
            val mins = serviceState.elapsedSeconds / 60
            val secs = serviceState.elapsedSeconds % 60
            val label = if (serviceState.isRecording) {
                String.format("STOP RECORDING (%02d:%02d)", mins, secs)
            } else {
                "START RECORDING"
            }
            Text(text = label, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
        }

        if (!serviceState.isRecording && serviceState.lastSavedUri != null) {
            Button(
                onClick = { onOpenLastVideo(serviceState.lastSavedUri!!) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = CardDark,
                    contentColor = AccentAmber
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("PLAY LAST RECORDED CLIP", fontWeight = FontWeight.Bold)
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        color = TextMuted,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.2.sp
    )
}
