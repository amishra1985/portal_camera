/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.portal.sampleapp

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.ColorMatrixColorFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors

private const val FILENAME_FORMAT = "yyyy-MM-dd-HH-mm-ss-SSS"

// ── Mirror mode ───────────────────────────────────────────────────────────────

enum class MirrorMode { NONE, VERTICAL, HORIZONTAL }

// ── Camera filters ────────────────────────────────────────────────────────────

enum class CameraFilter(
    val displayName: String,
    val colorMatrix: FloatArray?,
    val mirrorMode: MirrorMode = MirrorMode.NONE
) {
    NONE("✨ None", null),
    GRAYSCALE("⬛ Grayscale", floatArrayOf(
        0.33f, 0.33f, 0.33f, 0f, 0f,
        0.33f, 0.33f, 0.33f, 0f, 0f,
        0.33f, 0.33f, 0.33f, 0f, 0f,
        0f,    0f,    0f,    1f, 0f
    )),
    SEPIA("🟤 Sepia", floatArrayOf(
        0.393f, 0.769f, 0.189f, 0f, 0f,
        0.349f, 0.686f, 0.168f, 0f, 0f,
        0.272f, 0.534f, 0.131f, 0f, 0f,
        0f,     0f,     0f,     1f, 0f
    )),
    COOL("🔵 Cool", floatArrayOf(
        0.85f, 0f,    0f,    0f, 0f,
        0f,    0.95f, 0f,    0f, 0f,
        0f,    0f,    1.4f,  0f, 0f,
        0f,    0f,    0f,    1f, 0f
    )),
    WARM("🟠 Warm", floatArrayOf(
        1.4f, 0f,    0f,    0f, 0f,
        0f,   1.05f, 0f,    0f, 0f,
        0f,   0f,    0.7f,  0f, 0f,
        0f,   0f,    0f,    1f, 0f
    )),
    VIVID("🌈 Vivid", floatArrayOf(
        1.6f,  -0.3f, -0.3f, 0f, 0f,
        -0.3f,  1.6f, -0.3f, 0f, 0f,
        -0.3f, -0.3f,  1.6f, 0f, 0f,
        0f,     0f,    0f,   1f, 0f
    )),
    NEGATIVE("🔄 Negative", floatArrayOf(
        -1f,  0f,  0f, 0f, 255f,
        0f, -1f,  0f, 0f, 255f,
        0f,  0f, -1f, 0f, 255f,
        0f,  0f,  0f, 1f,   0f
    )),
    // ── Mirror effects ────────────────────────────────────────────────────────
    VERTICAL_MIRROR("🪞 V-Split Mirror", null, MirrorMode.VERTICAL),
    HORIZONTAL_MIRROR("↕ H-Split Mirror", null, MirrorMode.HORIZONTAL),
}

// ── Composable ────────────────────────────────────────────────────────────────

@Composable
fun CameraSection() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // GL-based preview view — owns the OES texture that CameraX writes into
    val glView = remember { CameraGLSurfaceView(context) }

    // Set to non-null once GLSurfaceView has created its OES SurfaceTexture
    var glSurfaceTex by remember { mutableStateOf<android.graphics.SurfaceTexture?>(null) }

    var hasPermissions by remember { mutableStateOf(false) }

    val displayRotation = remember {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            context.display?.rotation ?: android.view.Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(android.content.Context.WINDOW_SERVICE)
                    as android.view.WindowManager).defaultDisplay.rotation
        }
    }

    val imageCapture = remember { ImageCapture.Builder().setTargetRotation(displayRotation).build() }
    val videoCapture = remember {
        VideoCapture.Builder(
            Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.HIGHEST)).build()
        ).setTargetRotation(displayRotation).build()
    }
    var recording by remember { mutableStateOf<Recording?>(null) }
    val timerOptions = listOf(0, 3, 5, 10)
    var timerDuration by remember { mutableStateOf(0) }
    var isCountdownRunning by remember { mutableStateOf(false) }
    var countdown by remember { mutableStateOf(0) }
    var selectedFilter by remember { mutableStateOf(CameraFilter.NONE) }
    var filterDropdownExpanded by remember { mutableStateOf(false) }
    var isProcessingVideo by remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    val cameraProviderFuture = remember { ProcessCameraProvider.getInstance(context) }
    val previewUseCase = remember { Preview.Builder().setTargetRotation(displayRotation).build() }

    // ── AR face tracking ──────────────────────────────────────────────────────

    var arGlassesEnabled by remember { mutableStateOf(false) }
    var detectedFaces by remember { mutableStateOf<List<FaceData>>(emptyList()) }
    val faceTracker = remember { FaceTracker() }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val imageAnalysis = remember {
        ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
    }

    // ── Permissions ───────────────────────────────────────────────────────────

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions -> hasPermissions = permissions.values.all { it } }

    LaunchedEffect(Unit) {
        val required = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P)
            required.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        permissionLauncher.launch(required.toTypedArray())
    }

    // ── GL surface ready callback ─────────────────────────────────────────────

    DisposableEffect(glView) {
        glView.onSurfaceAvailable = { st -> glSurfaceTex = st }
        onDispose { glView.onSurfaceAvailable = null }
    }

    // ── Bind camera once we have both permissions and the GL surface ───────────

    LaunchedEffect(hasPermissions, glSurfaceTex) {
        if (!hasPermissions || glSurfaceTex == null) return@LaunchedEffect
        val st = glSurfaceTex!!
        val cameraProvider = cameraProviderFuture.await()
        cameraProvider.unbindAll()

        previewUseCase.setSurfaceProvider { request ->
            st.setDefaultBufferSize(request.resolution.width, request.resolution.height)
            val surface = Surface(st)
            request.provideSurface(surface, ContextCompat.getMainExecutor(context)) {
                surface.release()
            }
            // CameraX does not rotate pixel data for custom surfaces; it reports the
            // required clockwise rotation here so the renderer can apply it.
            request.setTransformationInfoListener(ContextCompat.getMainExecutor(context)) { info ->
                glView.setPreviewRotation(info.rotationDegrees)

            }
        }

        try {
            cameraProvider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_FRONT_CAMERA,
                previewUseCase, imageCapture, videoCapture, imageAnalysis
            )
        } catch (exc: Exception) {
            Log.w("CameraSection", "4-use-case binding failed, retrying without ImageAnalysis", exc)
            try {
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    previewUseCase, imageCapture, videoCapture
                )
            } catch (exc2: Exception) {
                Log.e("CameraSection", "Use case binding failed", exc2)
            }
        }
    }

    // ── Push filter changes to the GL view ────────────────────────────────────

    LaunchedEffect(selectedFilter) { glView.updateFilter(selectedFilter) }

    // ── GLSurfaceView needs explicit pause / resume ───────────────────────────

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> glView.onResume()
                Lifecycle.Event.ON_PAUSE  -> glView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // ── AR tracker lifecycle ──────────────────────────────────────────────────

    DisposableEffect(Unit) {
        onDispose {
            faceTracker.close()
            analysisExecutor.shutdown()
        }
    }

    // Set / clear analyzer whenever AR glasses toggle changes.
    DisposableEffect(arGlassesEnabled) {
        if (arGlassesEnabled) {
            imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                faceTracker.analyze(imageProxy) { faces ->
                    coroutineScope.launch(Dispatchers.Main) { detectedFaces = faces }
                }
            }
        }
        onDispose {
            imageAnalysis.clearAnalyzer()
            detectedFaces = emptyList()
        }
    }

    // ── UI ────────────────────────────────────────────────────────────────────

    if (hasPermissions) {
        Box(modifier = Modifier.fillMaxSize()) {

            AndroidView(factory = { glView }, modifier = Modifier.fillMaxSize())

            // AR glasses overlay
            if (arGlassesEnabled) {
                FaceArOverlay(faces = detectedFaces, modifier = Modifier.fillMaxSize())
            }

            // Countdown overlay
            if (isCountdownRunning) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("$countdown", style = MaterialTheme.typography.headlineLarge, color = Color.White)
                }
            }

            // Processing overlay
            if (isProcessingVideo) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Applying filter to video…", style = MaterialTheme.typography.bodyLarge, color = Color.White)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Timer buttons
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    timerOptions.forEach { duration ->
                        val src = remember { MutableInteractionSource() }
                        val focused by src.collectIsFocusedAsState()
                        val selected = timerDuration == duration
                        Button(
                            onClick = { timerDuration = duration },
                            enabled = !isCountdownRunning && !isProcessingVideo,
                            interactionSource = src,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (focused || selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.surface,
                                contentColor   = if (focused || selected) MaterialTheme.colorScheme.onPrimary
                                else MaterialTheme.colorScheme.onSurface
                            )
                        ) { Text(if (duration == 0) "Off" else "$duration s") }
                    }
                }

                // Filter dropdown
                Box {
                    Button(
                        onClick = { filterDropdownExpanded = true },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (selectedFilter != CameraFilter.NONE)
                                MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surface,
                            contentColor = if (selectedFilter != CameraFilter.NONE)
                                MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurface
                        )
                    ) { Text("Filter: ${selectedFilter.displayName}") }

                    DropdownMenu(
                        expanded = filterDropdownExpanded,
                        onDismissRequest = { filterDropdownExpanded = false }
                    ) {
                        CameraFilter.entries.forEach { filter ->
                            DropdownMenuItem(
                                text = { Text(filter.displayName) },
                                onClick = { selectedFilter = filter; filterDropdownExpanded = false }
                            )
                        }
                    }
                }

                // AR glasses toggle
                Button(
                    onClick = { arGlassesEnabled = !arGlassesEnabled },
                    enabled = !isCountdownRunning && !isProcessingVideo,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (arGlassesEnabled) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surface,
                        contentColor = if (arGlassesEnabled) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurface
                    )
                ) { Text(if (arGlassesEnabled) "AR: Glasses ON" else "AR: Off") }

                // Take photo / Record video
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val photoSrc = remember { MutableInteractionSource() }
                    val photoFocused by photoSrc.collectIsFocusedAsState()
                    Button(
                        onClick = {
                            if (!isCountdownRunning && !isProcessingVideo) {
                                coroutineScope.launch {
                                    if (timerDuration > 0) {
                                        isCountdownRunning = true
                                        for (i in timerDuration downTo 1) { countdown = i; delay(1000) }
                                        isCountdownRunning = false
                                    }
                                    takePhoto(context, imageCapture,
                                        ContextCompat.getMainExecutor(context), selectedFilter)
                                }
                            }
                        },
                        enabled = !isCountdownRunning && !isProcessingVideo,
                        interactionSource = photoSrc,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (photoFocused) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surface,
                            contentColor   = if (photoFocused) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurface
                        )
                    ) { Text(stringResource(R.string.take_picture)) }

                    val recSrc = remember { MutableInteractionSource() }
                    val recFocused by recSrc.collectIsFocusedAsState()
                    val isRecording = recording != null
                    Button(
                        onClick = {
                            if (!isCountdownRunning && !isProcessingVideo) {
                                if (recording == null) {
                                    coroutineScope.launch {
                                        if (timerDuration > 0) {
                                            isCountdownRunning = true
                                            for (i in timerDuration downTo 1) { countdown = i; delay(1000) }
                                            isCountdownRunning = false
                                        }
                                        recording = startRecording(
                                            context, videoCapture,
                                            ContextCompat.getMainExecutor(context),
                                            recording, selectedFilter, coroutineScope
                                        ) { isProcessingVideo = it }
                                    }
                                } else {
                                    recording?.stop(); recording = null
                                }
                            }
                        },
                        enabled = !isCountdownRunning && !isProcessingVideo,
                        interactionSource = recSrc,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = when {
                                isRecording  -> MaterialTheme.colorScheme.error
                                recFocused   -> MaterialTheme.colorScheme.primary
                                else         -> MaterialTheme.colorScheme.surface
                            },
                            contentColor = when {
                                isRecording  -> MaterialTheme.colorScheme.onError
                                recFocused   -> MaterialTheme.colorScheme.onPrimary
                                else         -> MaterialTheme.colorScheme.onSurface
                            }
                        )
                    ) {
                        Text(if (isRecording) stringResource(R.string.stop_recording)
                        else stringResource(R.string.record_video))
                    }
                }
            }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(stringResource(R.string.error_camera_permission),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(16.dp))
        }
    }
}

// ── Photo capture ─────────────────────────────────────────────────────────────

private fun takePhoto(
    context: android.content.Context,
    imageCapture: ImageCapture,
    executor: Executor,
    filter: CameraFilter = CameraFilter.NONE
) {
    val name = SimpleDateFormat(FILENAME_FORMAT, Locale.US).format(System.currentTimeMillis())
    val outputOptions = if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
        }
        ImageCapture.OutputFileOptions.Builder(
            context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv
        ).build()
    } else {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera"
        ).also { it.mkdirs() }
        ImageCapture.OutputFileOptions.Builder(File(dir, "$name.jpg")).build()
    }

    imageCapture.takePicture(outputOptions, executor,
        object : ImageCapture.OnImageSavedCallback {
            override fun onError(exc: ImageCaptureException) {
                Log.e("CameraSection", "Photo capture failed: ${exc.message}", exc)
                Toast.makeText(context, "Photo capture failed: ${exc.message}", Toast.LENGTH_SHORT).show()
            }
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                val uri = output.savedUri
                Log.d("CameraSection", "Photo capture succeeded: $uri")
                if (filter != CameraFilter.NONE && uri != null) {
                    Thread { applyFilterToSavedImage(context, uri, filter) }.start()
                } else {
                    Toast.makeText(context, "Photo saved", Toast.LENGTH_SHORT).show()
                }
            }
        }
    )
}

private fun applyFilterToSavedImage(
    context: android.content.Context,
    uri: Uri,
    filter: CameraFilter
) {
    try {
        // ── Decode ────────────────────────────────────────────────────────────
        val original = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it)
        } ?: run {
            Log.e("CameraSection", "Could not open saved image"); return
        }

        // ── Apply colour matrix (if any) ──────────────────────────────────────
        var bitmap = if (filter.colorMatrix != null) {
            val out = android.graphics.Bitmap.createBitmap(
                original.width, original.height, android.graphics.Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(out).drawBitmap(original, 0f, 0f,
                android.graphics.Paint().apply {
                    colorFilter = ColorMatrixColorFilter(android.graphics.ColorMatrix(filter.colorMatrix))
                })
            original.recycle()
            out
        } else {
            original
        }

        // ── Apply mirror (if any) ─────────────────────────────────────────────
        if (filter.mirrorMode != MirrorMode.NONE) {
            val w = bitmap.width; val h = bitmap.height
            val mirrored = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(mirrored)

            when (filter.mirrorMode) {
                MirrorMode.VERTICAL -> {
                    // Left half: normal
                    canvas.save()
                    canvas.clipRect(0, 0, w / 2, h)
                    canvas.drawBitmap(bitmap, 0f, 0f, null)
                    canvas.restore()
                    // Right half: flip horizontally around centre
                    canvas.save()
                    canvas.clipRect(w / 2, 0, w, h)
                    canvas.scale(-1f, 1f, w / 2f, 0f)
                    canvas.drawBitmap(bitmap, 0f, 0f, null)
                    canvas.restore()
                }
                MirrorMode.HORIZONTAL -> {
                    // Top half: normal
                    canvas.save()
                    canvas.clipRect(0, 0, w, h / 2)
                    canvas.drawBitmap(bitmap, 0f, 0f, null)
                    canvas.restore()
                    // Bottom half: flip vertically around centre
                    canvas.save()
                    canvas.clipRect(0, h / 2, w, h)
                    canvas.scale(1f, -1f, 0f, h / 2f)
                    canvas.drawBitmap(bitmap, 0f, 0f, null)
                    canvas.restore()
                }
                MirrorMode.NONE -> Unit
            }
            bitmap.recycle()
            bitmap = mirrored
        }

        // ── Write back ────────────────────────────────────────────────────────
        context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, out)
        }
        bitmap.recycle()

        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, "Photo saved with ${filter.displayName} filter", Toast.LENGTH_SHORT).show()
        }
    } catch (e: Exception) {
        Log.e("CameraSection", "Failed to apply filter to saved image", e)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, "Photo saved (filter not applied)", Toast.LENGTH_SHORT).show()
        }
    }
}

// ── Video recording ───────────────────────────────────────────────────────────

private fun startRecording(
    context: android.content.Context,
    videoCapture: VideoCapture<Recorder>,
    executor: Executor,
    currentRecording: Recording?,
    filter: CameraFilter = CameraFilter.NONE,
    coroutineScope: kotlinx.coroutines.CoroutineScope? = null,
    onProcessingStateChange: (Boolean) -> Unit = {}
): Recording {
    val name = SimpleDateFormat(FILENAME_FORMAT, Locale.US).format(System.currentTimeMillis())
    val pendingRecording = if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
        }
        videoCapture.output.prepareRecording(
            context,
            MediaStoreOutputOptions.Builder(context.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                .setContentValues(cv).build()
        )
    } else {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera"
        ).also { it.mkdirs() }
        videoCapture.output.prepareRecording(
            context, FileOutputOptions.Builder(File(dir, "$name.mp4")).build()
        )
    }

    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
        == PackageManager.PERMISSION_GRANTED) {
        pendingRecording.withAudioEnabled()
    } else {
        Toast.makeText(context, "Audio permission not granted", Toast.LENGTH_SHORT).show()
    }

    return pendingRecording.start(executor, object : Consumer<VideoRecordEvent> {
        override fun accept(event: VideoRecordEvent) {
            when (event) {
                is VideoRecordEvent.Start ->
                    Toast.makeText(context, "Recording started", Toast.LENGTH_SHORT).show()

                is VideoRecordEvent.Finalize -> {
                    if (!event.hasError()) {
                        val uri = event.outputResults.outputUri
                        Log.d("CameraSection", "Video capture succeeded: $uri")
                        if (filter != CameraFilter.NONE && coroutineScope != null) {
                            onProcessingStateChange(true)
                            coroutineScope.launch {
                                val ok = VideoFilterProcessor.process(context, uri, filter)
                                onProcessingStateChange(false)
                                Toast.makeText(
                                    context,
                                    if (ok) "Video saved with ${filter.displayName} filter"
                                    else "Video saved (filter not applied)",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        } else {
                            Toast.makeText(context, "Video saved", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        currentRecording?.close()
                        Log.e("CameraSection", "Video capture ends with error: ${event.error}")
                    }
                }
            }
        }
    })
}

// ── ListenableFuture helper ───────────────────────────────────────────────────

private suspend fun <T> ListenableFuture<T>.await(): T =
    withContext(Dispatchers.IO) { get() }
