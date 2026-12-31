package com.example.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.ExifInterface
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Size
import android.view.Display
import android.view.Surface
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt

data class TakePhotoRequest(
    val lens: String,
    val maxDimension: Int,
    val quality: Int,
    val flash: String,
)

data class ResolvedCameraInfo(
    val cameraId: String,
    val lens: String,
    val sensorOrientation: Int,
    val hasFlash: Boolean,
    val bestJpegSize: Size,
)

object CameraToolExecutor {
    const val MAX_JPEG_RAW_BYTES = 360_000

    fun hasCameraPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun parseTakePhotoRequest(args: Map<String, Any?>): Result<TakePhotoRequest> {
        val lens = (args["lens"] as? String)?.trim()?.lowercase().orEmpty().ifBlank { "back" }
        if (lens != "back" && lens != "front") {
            return Result.failure(IllegalArgumentException("lens must be 'back' or 'front'."))
        }
        val maxDimension = toInt(args["maxDimension"], 1024).coerceIn(320, 1280)
        val quality = toInt(args["quality"], 72).coerceIn(40, 90)
        val flash = (args["flash"] as? String)?.trim()?.lowercase().orEmpty().ifBlank { "off" }
        if (flash != "off" && flash != "on" && flash != "auto") {
            return Result.failure(IllegalArgumentException("flash must be 'off', 'on', or 'auto'."))
        }
        return Result.success(
            TakePhotoRequest(
                lens = lens,
                maxDimension = maxDimension,
                quality = quality,
                flash = flash,
            )
        )
    }

    fun listCameras(context: Context): ToolExecutionResult {
        return try {
            val manager = context.getSystemService(CameraManager::class.java)
                ?: return ToolExecutionResult.Failure(
                    errorCode = "CAMERA_UNAVAILABLE",
                    errorMessage = "Camera service is not available on this device.",
                )
            val cameras = manager.cameraIdList.mapNotNull { id ->
                runCatching {
                    val chars = manager.getCameraCharacteristics(id)
                    val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                        CameraCharacteristics.LENS_FACING_BACK -> "back"
                        CameraCharacteristics.LENS_FACING_FRONT -> "front"
                        CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                        else -> "unknown"
                    }
                    val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                    val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG).orEmpty()
                    val largest = jpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
                    mapOf(
                        "cameraId" to id,
                        "lens" to facing,
                        "hasFlash" to hasFlash,
                        "sensorOrientation" to sensorOrientation,
                        "maxJpegWidth" to (largest?.width ?: 0),
                        "maxJpegHeight" to (largest?.height ?: 0),
                    )
                }.getOrNull()
            }
            ToolExecutionResult.Success(
                data = mapOf(
                    "cameras" to cameras,
                    "count" to cameras.size,
                ),
                activityDetail = "Listed ${cameras.size} camera(s)",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "CAMERA_ERROR",
                errorMessage = e.message ?: "Failed to query device cameras.",
            )
        }
    }

    fun resolveCamera(context: Context, requestedLens: String, maxDimension: Int): Result<ResolvedCameraInfo> {
        val manager = context.getSystemService(CameraManager::class.java)
            ?: return Result.failure(IllegalStateException("Camera service unavailable."))
        val targetFacing = if (requestedLens == "front") {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val chosenId = manager.cameraIdList.firstOrNull { id ->
            runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
            }.getOrDefault(false)
        } ?: return Result.failure(NoSuchElementException("No '$requestedLens' camera found on this device."))

        val chars = manager.getCameraCharacteristics(chosenId)
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val jpegSizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
            .orEmpty()
        val ideal = jpegSizes
            .filter { max(it.width, it.height) >= maxDimension }
            .minByOrNull { it.width.toLong() * it.height.toLong() }
            ?: jpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(1280, 960)

        return Result.success(
            ResolvedCameraInfo(
                cameraId = chosenId,
                lens = requestedLens,
                sensorOrientation = sensorOrientation,
                hasFlash = hasFlash,
                bestJpegSize = ideal,
            )
        )
    }

    suspend fun capturePhotoDirect(
        context: Context,
        request: TakePhotoRequest,
        camera: ResolvedCameraInfo,
    ): ToolExecutionResult {
        val rawResult = withTimeoutOrNull(15_000L) {
            captureRawJpeg(context, request, camera)
        } ?: return ToolExecutionResult.Failure(
            errorCode = "CAPTURE_TIMEOUT",
            errorMessage = "Camera timed out capturing a photo. Try again with the screen awake.",
        )

        return when (rawResult) {
            is RawCapture.Failure -> rawResult.result
            is RawCapture.Success -> encodeCapturedJpeg(
                rawBytes = rawResult.bytes,
                camera = camera,
                maxDimension = request.maxDimension,
                initialQuality = request.quality,
                flash = request.flash,
            )
        }
    }

    private sealed interface RawCapture {
        data class Success(val bytes: ByteArray) : RawCapture
        data class Failure(val result: ToolExecutionResult.Failure) : RawCapture
    }

    @SuppressLint("MissingPermission")
    private suspend fun captureRawJpeg(
        context: Context,
        request: TakePhotoRequest,
        camera: ResolvedCameraInfo,
    ): RawCapture = suspendCancellableCoroutine { cont ->
        val thread = HandlerThread("PhoneMcpCameraDirect").apply { start() }
        val handler = Handler(thread.looper)
        val finished = AtomicBoolean(false)
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        val reader = ImageReader.newInstance(
            camera.bestJpegSize.width,
            camera.bestJpegSize.height,
            ImageFormat.JPEG,
            2,
        )

        fun cleanup() {
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { cameraDevice?.close() }
            cameraDevice = null
            runCatching { reader.close() }
            runCatching { thread.quitSafely() }
        }

        fun finish(result: RawCapture) {
            if (!finished.compareAndSet(false, true)) return
            cleanup()
            if (cont.isActive) cont.resume(result)
        }

        cont.invokeOnCancellation {
            if (finished.compareAndSet(false, true)) {
                cleanup()
            }
        }

        reader.setOnImageAvailableListener({ ir ->
            val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
            val bytes = try {
                val buf = img.planes[0].buffer
                ByteArray(buf.remaining()).also { buf.get(it) }
            } finally {
                img.close()
            }
            finish(RawCapture.Success(bytes))
        }, handler)

        val manager = context.getSystemService(CameraManager::class.java)
        try {
            manager.openCamera(camera.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (finished.get()) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                    try {
                        @Suppress("DEPRECATION")
                        device.createCaptureSession(
                            listOf(reader.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    if (finished.get()) {
                                        session.close()
                                        return
                                    }
                                    captureSession = session
                                    try {
                                        val dm = context.getSystemService(DisplayManager::class.java)
                                        val rotation = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
                                        val jpegOrientation = jpegOrientationDegrees(camera.lens, camera.sensorOrientation, rotation)
                                        val aeMode = if (!camera.hasFlash) {
                                            CaptureRequest.CONTROL_AE_MODE_ON
                                        } else when (request.flash) {
                                            "on" -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                                            "auto" -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                                            else -> CaptureRequest.CONTROL_AE_MODE_ON
                                        }
                                        val captureReq = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                            addTarget(reader.surface)
                                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                            set(CaptureRequest.CONTROL_AE_MODE, aeMode)
                                            if (camera.hasFlash && request.flash == "on") {
                                                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                                            } else {
                                                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                                            }
                                            set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                                            set(CaptureRequest.JPEG_QUALITY, request.quality.toByte())
                                        }
                                        session.capture(captureReq.build(), null, handler)
                                    } catch (e: Exception) {
                                        finish(RawCapture.Failure(ToolExecutionResult.Failure("CAPTURE_ERROR", e.message ?: "Failed to trigger shutter.")))
                                    }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    finish(RawCapture.Failure(ToolExecutionResult.Failure("SESSION_FAILED", "Could not configure camera session.")))
                                }
                            },
                            handler,
                        )
                    } catch (e: Exception) {
                        finish(RawCapture.Failure(ToolExecutionResult.Failure("SESSION_ERROR", e.message ?: "Camera session failed.")))
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    finish(RawCapture.Failure(ToolExecutionResult.Failure("CAMERA_DISCONNECTED", "Camera disconnected.")))
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    val msg = if (error == ERROR_CAMERA_DISABLED) {
                        "Android blocked camera access while in the background. Open Phone MCP and try again."
                    } else {
                        "Camera error ($error)."
                    }
                    finish(RawCapture.Failure(ToolExecutionResult.Failure("CAMERA_ERROR", msg)))
                }
            }, handler)
        } catch (e: SecurityException) {
            finish(
                RawCapture.Failure(
                    ToolExecutionResult.Failure(
                        "BACKGROUND_CAMERA_BLOCKED",
                        "Android blocked camera access from the background. Open Phone MCP and try again.",
                    )
                )
            )
        } catch (e: Exception) {
            finish(RawCapture.Failure(ToolExecutionResult.Failure("CAMERA_OPEN_FAILED", e.message ?: "Could not open camera.")))
        }
    }

    fun jpegOrientationDegrees(lens: String, sensorOrientation: Int, displayRotation: Int): Int {
        val deviceDegrees = when (displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (lens == "front") {
            (sensorOrientation + deviceDegrees) % 360
        } else {
            (sensorOrientation - deviceDegrees + 360) % 360
        }
    }

    suspend fun encodeCapturedJpeg(
        rawBytes: ByteArray,
        camera: ResolvedCameraInfo,
        maxDimension: Int,
        initialQuality: Int,
        flash: String,
    ): ToolExecutionResult = withContext(Dispatchers.Default) {
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val srcMax = max(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while (srcMax / (sampleSize * 2) >= maxDimension) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
                ?: return@withContext ToolExecutionResult.Failure(
                    errorCode = "DECODE_ERROR",
                    errorMessage = "Could not decode captured JPEG image.",
                )

            val scale = maxDimension.toFloat() / max(decoded.width, decoded.height).toFloat()
            val scaled = if (scale < 1f) {
                val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
                val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }

            val rotationDegrees = runCatching {
                val exif = ExifInterface(ByteArrayInputStream(rawBytes))
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }.getOrDefault(0f)

            val finalBitmap = if (rotationDegrees != 0f) {
                val matrix = Matrix().apply { postRotate(rotationDegrees) }
                Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, matrix, true).also {
                    if (it !== scaled) scaled.recycle()
                }
            } else {
                scaled
            }

            var quality = initialQuality.coerceIn(40, 90)
            var encodedBytes: ByteArray
            while (true) {
                val out = ByteArrayOutputStream()
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                encodedBytes = out.toByteArray()
                if (encodedBytes.size <= MAX_JPEG_RAW_BYTES || quality <= 40) break
                quality = (quality - 8).coerceAtLeast(40)
            }

            val width = finalBitmap.width
            val height = finalBitmap.height
            finalBitmap.recycle()

            if (encodedBytes.size > MAX_JPEG_RAW_BYTES) {
                return@withContext ToolExecutionResult.Failure(
                    errorCode = "IMAGE_TOO_LARGE",
                    errorMessage = "Compressed JPEG (${encodedBytes.size} B) exceeds size limit. Lower maxDimension.",
                )
            }

            val sha256 = MessageDigest.getInstance("SHA-256")
                .digest(encodedBytes)
                .joinToString("") { "%02x".format(it) }

            ToolExecutionResult.Success(
                data = mapOf(
                    "captured" to true,
                    "mimeType" to "image/jpeg",
                    "encoding" to "base64",
                    "base64" to Base64.encodeToString(encodedBytes, Base64.NO_WRAP),
                    "width" to width,
                    "height" to height,
                    "bytes" to encodedBytes.size,
                    "quality" to quality,
                    "sha256" to sha256,
                    "lens" to camera.lens,
                    "cameraId" to camera.cameraId,
                    "flash" to if (camera.hasFlash) flash else "unavailable",
                    "capturedAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "Captured ${camera.lens} photo (${width}x${height}, ${encodedBytes.size} B)",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "ENCODE_ERROR",
                errorMessage = e.message ?: "Failed to compress captured photo.",
            )
        }
    }

    private fun toInt(raw: Any?, defaultValue: Int): Int {
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.toIntOrNull() ?: defaultValue
            else -> defaultValue
        }
    }
}
