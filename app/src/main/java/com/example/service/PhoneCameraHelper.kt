package com.example.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ExifInterface
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Manages both live TextureView camera streaming and upright JPEG capture
 * for phone camera vision analysis.
 */
class PhoneCameraHelper(private val context: Context) {

    private val tag = "PhoneCameraHelper"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val previewLock = Any()

    var isFrontCamera: Boolean = false
        private set

    private val _isPreviewActive = MutableStateFlow(false)
    val isPreviewActive: StateFlow<Boolean> = _isPreviewActive.asStateFlow()

    private var previewTextureViewRef: WeakReference<TextureView>? = null
    private var previewSurfaceTexture: SurfaceTexture? = null
    private var previewWidth: Int = 0
    private var previewHeight: Int = 0
    private var previewThread: HandlerThread? = null
    private var previewHandler: Handler? = null
    private var previewDevice: CameraDevice? = null
    private var previewSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var previewSize: Size = Size(1280, 720)
    private var isOpeningPreview: Boolean = false

    fun switchCamera(): Boolean {
        isFrontCamera = !isFrontCamera
        Log.d(tag, "Switched camera. isFrontCamera=$isFrontCamera")
        restartPreviewIfAttached()
        return isFrontCamera
    }

    fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun attachPreview(textureView: TextureView, width: Int, height: Int) {
        synchronized(previewLock) {
            previewTextureViewRef = WeakReference(textureView)
            previewWidth = width
            previewHeight = height
            val surfaceTexture = textureView.surfaceTexture ?: return
            previewSurfaceTexture = surfaceTexture
            openPreviewLocked(textureView, surfaceTexture, width, height)
        }
    }

    fun updatePreviewSize(textureView: TextureView, width: Int, height: Int) {
        synchronized(previewLock) {
            previewTextureViewRef = WeakReference(textureView)
            previewWidth = width
            previewHeight = height
            applyPreviewTransform(textureView, width, height, previewSize)
        }
    }

    fun detachPreview(textureView: TextureView? = null) {
        synchronized(previewLock) {
            val current = previewTextureViewRef?.get()
            if (textureView != null && current != null && current !== textureView) {
                return
            }
            previewTextureViewRef = null
            previewSurfaceTexture = null
            closePreviewLocked()
        }
    }

    fun restartPreviewIfAttached() {
        synchronized(previewLock) {
            val tv = previewTextureViewRef?.get()
            val st = tv?.surfaceTexture ?: previewSurfaceTexture
            val w = if (tv != null && tv.width > 0) tv.width else previewWidth
            val h = if (tv != null && tv.height > 0) tv.height else previewHeight
            closePreviewLocked()
            if (tv != null && st != null && tv.isAvailable && w > 0 && h > 0) {
                openPreviewLocked(tv, st, w, h)
            }
        }
    }

    private fun closePreviewLocked() {
        isOpeningPreview = false
        try {
            previewSession?.stopRepeating()
        } catch (_: Exception) {}
        try {
            previewSession?.close()
        } catch (_: Exception) {}
        previewSession = null

        try {
            previewDevice?.close()
        } catch (_: Exception) {}
        previewDevice = null

        try {
            previewSurface?.release()
        } catch (_: Exception) {}
        previewSurface = null

        try {
            previewThread?.quitSafely()
        } catch (_: Exception) {}
        previewThread = null
        previewHandler = null
        _isPreviewActive.value = false
    }

    private fun selectCameraId(cameraManager: CameraManager): String? {
        val targetFacing = if (isFrontCamera) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        return cameraManager.cameraIdList.firstOrNull { id ->
            val characteristics = cameraManager.getCameraCharacteristics(id)
            characteristics.get(CameraCharacteristics.LENS_FACING) == targetFacing
        } ?: cameraManager.cameraIdList.firstOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun openPreviewLocked(
        textureView: TextureView,
        surfaceTexture: SurfaceTexture,
        viewWidth: Int,
        viewHeight: Int
    ) {
        if (!hasCameraPermission() || isOpeningPreview || previewDevice != null) {
            return
        }
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val cameraId = try {
            selectCameraId(cameraManager)
        } catch (_: Exception) {
            null
        } ?: return

        isOpeningPreview = true
        val thread = HandlerThread("PhoneCameraPreview").apply { start() }
        val handler = Handler(thread.looper)
        previewThread = thread
        previewHandler = handler

        try {
            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val configMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val previewChoices = configMap?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
            val chosenSize = previewChoices
                .filter { it.width <= 1280 && it.height <= 960 }
                .maxByOrNull { it.width * it.height }
                ?: previewChoices.firstOrNull()
                ?: Size(1280, 720)
            previewSize = chosenSize
            surfaceTexture.setDefaultBufferSize(chosenSize.width, chosenSize.height)
            applyPreviewTransform(textureView, viewWidth, viewHeight, chosenSize)

            val targetSurface = Surface(surfaceTexture)
            previewSurface = targetSurface

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                @Suppress("DEPRECATION")
                override fun onOpened(camera: CameraDevice) {
                    synchronized(previewLock) {
                        if (!isOpeningPreview && previewThread == null) {
                            try { camera.close() } catch (_: Exception) {}
                            return
                        }
                        isOpeningPreview = false
                        previewDevice = camera
                        try {
                            camera.createCaptureSession(
                                listOf(targetSurface),
                                object : CameraCaptureSession.StateCallback() {
                                    override fun onConfigured(session: CameraCaptureSession) {
                                        synchronized(previewLock) {
                                            if (previewDevice !== camera) {
                                                try { session.close() } catch (_: Exception) {}
                                                return
                                            }
                                            previewSession = session
                                            try {
                                                val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                                    addTarget(targetSurface)
                                                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                                }
                                                session.setRepeatingRequest(req.build(), null, previewHandler)
                                                _isPreviewActive.value = true
                                            } catch (e: Exception) {
                                                Log.w(tag, "Preview repeating request failed: ${e.message}")
                                                closePreviewLocked()
                                            }
                                        }
                                    }

                                    override fun onConfigureFailed(session: CameraCaptureSession) {
                                        synchronized(previewLock) {
                                            closePreviewLocked()
                                        }
                                    }
                                },
                                previewHandler
                            )
                        } catch (e: Exception) {
                            Log.w(tag, "Preview session creation failed: ${e.message}")
                            closePreviewLocked()
                        }
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    synchronized(previewLock) {
                        closePreviewLocked()
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.w(tag, "Preview camera error=$error")
                    synchronized(previewLock) {
                        closePreviewLocked()
                    }
                }
            }, handler)
        } catch (e: Exception) {
            Log.w(tag, "Failed opening live camera preview: ${e.message}")
            closePreviewLocked()
        }
    }

    private fun applyPreviewTransform(
        textureView: TextureView,
        viewWidth: Int,
        viewHeight: Int,
        bufferSize: Size
    ) {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferSize.width <= 0 || bufferSize.height <= 0) return
        mainHandler.post {
            try {
                @Suppress("DEPRECATION")
                val rotation = (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                    ?.defaultDisplay?.rotation ?: Surface.ROTATION_0

                val matrix = Matrix()
                val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
                val centerX = viewRect.centerX()
                val centerY = viewRect.centerY()

                if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
                    val bufferRect = RectF(0f, 0f, bufferSize.height.toFloat(), bufferSize.width.toFloat())
                    bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
                    matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
                    val scale = maxOf(
                        viewHeight.toFloat() / bufferSize.height,
                        viewWidth.toFloat() / bufferSize.width
                    )
                    matrix.postScale(scale, scale, centerX, centerY)
                    matrix.postRotate((90 * (rotation - 2)).toFloat(), centerX, centerY)
                } else {
                    val naturalW = bufferSize.height.toFloat()
                    val naturalH = bufferSize.width.toFloat()
                    val uniformScale = maxOf(viewWidth / naturalW, viewHeight / naturalH)
                    val sx = (uniformScale * naturalW) / viewWidth.toFloat()
                    val sy = (uniformScale * naturalH) / viewHeight.toFloat()
                    matrix.setScale(sx, sy, centerX, centerY)
                    if (rotation == Surface.ROTATION_180) {
                        matrix.postRotate(180f, centerX, centerY)
                    }
                }
                textureView.setTransform(matrix)
            } catch (_: Exception) {}
        }
    }

    /**
     * Captures a high-speed upright JPEG frame from the active live preview if running,
     * falling back to a dedicated Camera2 snapshot session when preview is inactive.
     */
    private fun captureFromActivePreview(): ByteArray? {
        val tv = synchronized(previewLock) {
            if (_isPreviewActive.value) previewTextureViewRef?.get() else null
        } ?: return null

        var captured: Bitmap? = null
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                if (tv.isAvailable && tv.width > 0 && tv.height > 0) {
                    captured = tv.bitmap
                }
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            return null
        }

        val bmp = captured ?: return null
        return try {
            val out = ByteArrayOutputStream()
            val maxBound = 1024
            val scaled = if (bmp.width > maxBound || bmp.height > maxBound) {
                val scale = minOf(maxBound.toFloat() / bmp.width, maxBound.toFloat() / bmp.height)
                Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
            } else {
                bmp
            }
            scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
            out.toByteArray()
        } catch (e: Exception) {
            Log.w(tag, "Preview bitmap encode failed: ${e.message}")
            try { bmp.recycle() } catch (_: Exception) {}
            null
        }
    }

    /**
     * Captures a single live upright JPEG photo from the phone camera within 4.5 seconds.
     */
    suspend fun captureLiveFrame(): ByteArray? {
        try {
            return withTimeoutOrNull(4500L) {
                if (!hasCameraPermission()) {
                    Log.w(tag, "Camera permission not granted")
                    return@withTimeoutOrNull null
                }

                // Fast path: if live TextureView preview is already streaming, grab instant upright frame
                captureFromActivePreview()?.let { bytes ->
                    if (bytes.isNotEmpty()) {
                        return@withTimeoutOrNull bytes
                    }
                }

                // Standalone capture: temporarily release any stalled preview device so cameraId is never in use
                synchronized(previewLock) {
                    closePreviewLocked()
                }

                suspendCancellableCoroutine<ByteArray?> { continuation ->
                    val cameraThread = HandlerThread("PhoneCameraCapture").apply { start() }
                    val cameraHandler = Handler(cameraThread.looper)

                    try {
                        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                        if (cameraManager == null) {
                            cameraThread.quitSafely()
                            continuation.resume(null)
                            return@suspendCancellableCoroutine
                        }

                        val cameraId = selectCameraId(cameraManager)
                        if (cameraId == null) {
                            cameraThread.quitSafely()
                            continuation.resume(null)
                            return@suspendCancellableCoroutine
                        }

                        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
                        val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

                        val configMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        val jpegSizes = configMap?.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()
                        val targetSize = jpegSizes
                            .filter { it.width <= 1920 && it.height <= 1080 }
                            .maxByOrNull { it.width * it.height }
                            ?: jpegSizes.firstOrNull()
                            ?: Size(1280, 720)

                        val imageReader = ImageReader.newInstance(targetSize.width, targetSize.height, ImageFormat.JPEG, 2)
                        var cameraDevice: CameraDevice? = null
                        var captureSession: CameraCaptureSession? = null
                        val isCancelled = AtomicBoolean(false)

                        fun cleanup() {
                            try { captureSession?.close() } catch (_: Exception) {}
                            try { cameraDevice?.close() } catch (_: Exception) {}
                            try { imageReader.close() } catch (_: Exception) {}
                            try { cameraThread.quitSafely() } catch (_: Exception) {}
                        }

                        imageReader.setOnImageAvailableListener({ reader ->
                            try {
                                val image = reader.acquireLatestImage()
                                if (image != null) {
                                    val buffer: ByteBuffer = image.planes[0].buffer
                                    val rawBytes = ByteArray(buffer.remaining())
                                    buffer.get(rawBytes)
                                    image.close()

                                    val uprightBytes = ensureUprightJpeg(rawBytes, sensorOrientation)
                                    cleanup()
                                    if (continuation.isActive) {
                                        continuation.resume(uprightBytes)
                                    }
                                }
                            } catch (e: Exception) {
                                Log.w(tag, "Image processing error: ${e.message}")
                                cleanup()
                                if (continuation.isActive) {
                                    continuation.resume(null)
                                }
                            }
                        }, cameraHandler)

                        @SuppressLint("MissingPermission")
                        val stateCallback = object : CameraDevice.StateCallback() {
                            @Suppress("DEPRECATION")
                            override fun onOpened(camera: CameraDevice) {
                                cameraDevice = camera
                                if (isCancelled.get() || !continuation.isActive) {
                                    cleanup()
                                    return
                                }
                                try {
                                    camera.createCaptureSession(
                                        listOf(imageReader.surface),
                                        object : CameraCaptureSession.StateCallback() {
                                            override fun onConfigured(session: CameraCaptureSession) {
                                                captureSession = session
                                                try {
                                                    val captureBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                                        addTarget(imageReader.surface)
                                                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                                        set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                                                    }
                                                    session.capture(captureBuilder.build(), null, cameraHandler)
                                                } catch (e: Exception) {
                                                    Log.w(tag, "Capture request failed: ${e.message}")
                                                    cleanup()
                                                    if (continuation.isActive) continuation.resume(null)
                                                }
                                            }

                                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                                cleanup()
                                                if (continuation.isActive) continuation.resume(null)
                                            }
                                        },
                                        cameraHandler
                                    )
                                } catch (e: Exception) {
                                    Log.w(tag, "CreateCaptureSession error: ${e.message}")
                                    cleanup()
                                    if (continuation.isActive) continuation.resume(null)
                                }
                            }

                            override fun onDisconnected(camera: CameraDevice) {
                                cleanup()
                                if (continuation.isActive) continuation.resume(null)
                            }

                            override fun onError(camera: CameraDevice, error: Int) {
                                cleanup()
                                if (continuation.isActive) continuation.resume(null)
                            }
                        }

                        if (ContextCompat.checkSelfPermission(
                                context,
                                android.Manifest.permission.CAMERA
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            cleanup()
                            if (continuation.isActive) continuation.resume(null)
                            return@suspendCancellableCoroutine
                        }
                        cameraManager.openCamera(cameraId, stateCallback, cameraHandler)

                        continuation.invokeOnCancellation {
                            isCancelled.set(true)
                            cleanup()
                        }
                    } catch (e: Exception) {
                        Log.e(tag, "Failed to initialize phone camera capture: ${e.message}", e)
                        cameraThread.quitSafely()
                        if (continuation.isActive) {
                            continuation.resume(null)
                        }
                    }
                }
            }
        } finally {
            restartPreviewIfAttached()
        }
    }

    /**
     * Inspects EXIF and hardware sensor orientation, rotating the JPEG bytes
<<<<<<< HEAD
     * to guaranteed 0-degree upright portrait orientation and downscaling to 640x480 (0.65 quality).
=======
     * to upright portrait orientation and clamping max side to 1280px.
>>>>>>> 30540a318c6ec7328fcc7bfe969f764db419f0f7
     */
    private fun ensureUprightJpeg(jpegBytes: ByteArray, defaultSensorOrientation: Int): ByteArray {
        try {
            val originalBitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return jpegBytes
<<<<<<< HEAD
            
=======

>>>>>>> 30540a318c6ec7328fcc7bfe969f764db419f0f7
            var rotationDegrees = 0
            try {
                val exif = ExifInterface(ByteArrayInputStream(jpegBytes))
                val orientation = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_UNDEFINED
                )
                rotationDegrees = when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } catch (_: Exception) {}

<<<<<<< HEAD
            // If the camera delivers landscape (width > height) for a handheld portrait shot, rotate upright
=======
>>>>>>> 30540a318c6ec7328fcc7bfe969f764db419f0f7
            if (originalBitmap.width > originalBitmap.height && rotationDegrees == 0) {
                rotationDegrees = if (defaultSensorOrientation != 0) defaultSensorOrientation else 90
            }

            val matrix = Matrix()
            if (rotationDegrees != 0) {
                matrix.postRotate(rotationDegrees.toFloat())
            }

            val rotatedBitmap = if (rotationDegrees != 0) {
                Bitmap.createBitmap(
                    originalBitmap, 0, 0,
                    originalBitmap.width, originalBitmap.height,
                    matrix, true
                )
            } else {
                originalBitmap
            }

<<<<<<< HEAD
            // Downscale to 640x480 max bounds to preserve token budget
            val maxBound = 640
=======
            val maxBound = 1280
>>>>>>> 30540a318c6ec7328fcc7bfe969f764db419f0f7
            val scaledBitmap = if (rotatedBitmap.width > maxBound || rotatedBitmap.height > maxBound) {
                val scale = minOf(maxBound.toFloat() / rotatedBitmap.width, maxBound.toFloat() / rotatedBitmap.height)
                Bitmap.createScaledBitmap(
                    rotatedBitmap,
                    (rotatedBitmap.width * scale).toInt(),
                    (rotatedBitmap.height * scale).toInt(),
                    true
                )
            } else {
                rotatedBitmap
            }

            val outputStream = ByteArrayOutputStream()
<<<<<<< HEAD
            // Strict 65% quality JPEG downscaling
            scaledBitmap.compress(Bitmap.CompressFormat.JPEG, 65, outputStream)
=======
            scaledBitmap.compress(Bitmap.CompressFormat.JPEG, 85, outputStream)
>>>>>>> 30540a318c6ec7328fcc7bfe969f764db419f0f7

            if (scaledBitmap != originalBitmap && scaledBitmap != rotatedBitmap) scaledBitmap.recycle()
            if (rotatedBitmap != originalBitmap) rotatedBitmap.recycle()
            originalBitmap.recycle()

            return outputStream.toByteArray()
        } catch (e: Exception) {
            Log.w(tag, "ensureUprightJpeg rotation error: ${e.message}")
            return jpegBytes
        }
    }

    /**
     * Toggles phone flashlight on or off
     */
    fun setTorch(enabled: Boolean): Boolean {
        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val characteristics = cameraManager.getCameraCharacteristics(id)
                val hasFlash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
                hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: cameraManager.cameraIdList.firstOrNull() ?: return false

            cameraManager.setTorchMode(cameraId, enabled)
            Log.d(tag, "Torch mode set to $enabled on camera $cameraId")
            true
        } catch (e: Exception) {
            Log.w(tag, "Torch toggle failed: ${e.message}")
            false
        }
    }
}
