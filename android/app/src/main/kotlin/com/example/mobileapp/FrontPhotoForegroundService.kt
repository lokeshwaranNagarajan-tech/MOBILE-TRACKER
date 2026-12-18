package com.example.mobileapp

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Size
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class FrontPhotoForegroundService : Service() {
    companion object {
        const val CHANNEL_ID = "antitheft_photo_channel"
        const val NOTIF_ID = 1002
        const val ACTION_CAPTURE_FRONT = "com.antitheft.tracker.CAPTURE_FRONT"
        const val EXTRA_REPLY_TARGET = "extra_reply_target"
        const val EXTRA_SOURCE_LABEL = "extra_source_label"

        private val isCapturing = AtomicBoolean(false)

        fun trigger(
            context: Context,
            replyTarget: String,
            sourceLabel: String = "SMS_CMD"
        ) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, FrontPhotoForegroundService::class.java).apply {
                action = ACTION_CAPTURE_FRONT
                putExtra(EXTRA_REPLY_TARGET, replyTarget)
                putExtra(EXTRA_SOURCE_LABEL, sourceLabel)
            }
            ContextCompat.startForegroundService(appCtx, intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ctx = applicationContext
        val replyTarget = intent?.getStringExtra(EXTRA_REPLY_TARGET).orEmpty().ifBlank {
            "ALL_TRUSTED"
        }
        val sourceLabel = intent?.getStringExtra(EXTRA_SOURCE_LABEL).orEmpty().ifBlank { "SMS_CMD" }

        val hasCam = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCam) {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            val errEntry = "[$ts] PHOTO_FRONT_ERR [NO_CAMERA_PERMISSION] ($sourceLabel)"
            MainActivity.appendPersistedLog(ctx, errEntry)
            MainActivity.emitEvent(errEntry, sourceLabel)
            LocationHelper.ioExecutor.execute {
                LocationHelper.sendSmsToNumber(
                    ctx,
                    replyTarget,
                    "[PHOTO_FRONT_ERR] Camera permission is not granted on this device."
                )
            }
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val notif = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val hasLoc = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED
                val fgsType = if (hasLoc) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                startForeground(NOTIF_ID, notif, fgsType)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            val errEntry = "[$ts] PHOTO_FRONT_FGS_ERR [${e.javaClass.simpleName}] ($sourceLabel)"
            MainActivity.appendPersistedLog(ctx, errEntry)
            MainActivity.emitEvent(errEntry, sourceLabel)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!isCapturing.compareAndSet(false, true)) {
            return START_NOT_STICKY
        }

        val wakeLock = LocationHelper.acquireBoundedWakeLock(ctx, "FrontPhotoCapture", 25_000L)
        LocationHelper.ioExecutor.execute {
            try {
                val (file, captureStatus) = captureSingleFrontJpeg(ctx)
                val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                if (file == null || !file.exists()) {
                    LocationHelper.sendSmsToNumber(
                        ctx,
                        replyTarget,
                        "[PHOTO_FRONT_ERR] Capture failed ($captureStatus)."
                    )
                    val entry = "[$ts] PHOTO_FRONT_ERR [$captureStatus] ($sourceLabel)"
                    MainActivity.appendPersistedLog(ctx, entry)
                    MainActivity.emitEvent(entry, sourceLabel)
                } else {
                    val outcome = LocationHelper.processCapturedFrontPhoto(
                        ctx,
                        file,
                        replyTarget,
                        sourceLabel
                    )
                    val entry = "[$ts] PHOTO_FRONT [$captureStatus | $outcome | To:$replyTarget] ($sourceLabel)"
                    MainActivity.appendPersistedLog(ctx, entry)
                    MainActivity.emitEvent(entry, sourceLabel)
                }
            } finally {
                isCapturing.set(false)
                LocationHelper.releaseWakeLockSafe(wakeLock)
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    private fun captureSingleFrontJpeg(context: Context): Pair<File?, String> {
        val camMgr = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return Pair(null, "NO_CAMERA_SERVICE")

        var frontId: String? = null
        var sensorOrientation = 270
        try {
            for (id in camMgr.cameraIdList) {
                val chars = camMgr.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    frontId = id
                    sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
                    break
                }
            }
        } catch (e: CameraAccessException) {
            return Pair(null, "CAM_ENUM_${e.reason}")
        } catch (_: Exception) {
            return Pair(null, "CAM_ENUM_ERR")
        }

        val cameraId = frontId ?: return Pair(null, "NO_FRONT_CAM")
        val targetSize = chooseCompactSize(camMgr, cameraId)

        val thread = HandlerThread("FrontPhotoCam").apply { start() }
        val handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        var rawJpegBytes: ByteArray? = null
        var captureStatus = "TIMEOUT"
        var activeDevice: CameraDevice? = null
        var activeSession: CameraCaptureSession? = null
        var reader: ImageReader? = null

        try {
            reader = ImageReader.newInstance(
                targetSize.width,
                targetSize.height,
                ImageFormat.JPEG,
                1
            )
            reader.setOnImageAvailableListener({ imgReader ->
                try {
                    imgReader.acquireLatestImage()?.use { image ->
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        rawJpegBytes = bytes
                        captureStatus = "OK"
                    } ?: run {
                        captureStatus = "NULL_IMAGE"
                    }
                } catch (e: Exception) {
                    captureStatus = "READ_ERR_${e.javaClass.simpleName}"
                } finally {
                    latch.countDown()
                }
            }, handler)

            camMgr.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        activeDevice = camera
                        try {
                            val surface = reader!!.surface
                            @Suppress("DEPRECATION")
                            camera.createCaptureSession(
                                listOf(surface),
                                object : CameraCaptureSession.StateCallback() {
                                    override fun onConfigured(session: CameraCaptureSession) {
                                        activeSession = session
                                        try {
                                            val req = camera.createCaptureRequest(
                                                CameraDevice.TEMPLATE_STILL_CAPTURE
                                            ).apply {
                                                addTarget(surface)
                                                set(
                                                    CaptureRequest.CONTROL_MODE,
                                                    CaptureRequest.CONTROL_MODE_AUTO
                                                )
                                                set(
                                                    CaptureRequest.CONTROL_AE_MODE,
                                                    CaptureRequest.CONTROL_AE_MODE_ON
                                                )
                                            }
                                            session.capture(req.build(), null, handler)
                                        } catch (e: Exception) {
                                            captureStatus = "CAPTURE_ERR_${e.javaClass.simpleName}"
                                            latch.countDown()
                                        }
                                    }

                                    override fun onConfigureFailed(session: CameraCaptureSession) {
                                        captureStatus = "CONFIG_FAILED"
                                        latch.countDown()
                                    }
                                },
                                handler
                            )
                        } catch (e: Exception) {
                            captureStatus = "SESSION_ERR_${e.javaClass.simpleName}"
                            latch.countDown()
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        captureStatus = "DISCONNECTED"
                        latch.countDown()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        captureStatus = "CAM_OPEN_ERR_$error"
                        latch.countDown()
                    }
                },
                handler
            )

            latch.await(5, TimeUnit.SECONDS)
        } catch (e: SecurityException) {
            captureStatus = "SECURITY_EX"
        } catch (e: Exception) {
            captureStatus = "CAM_EX_${e.javaClass.simpleName}"
        } finally {
            try {
                activeSession?.close()
            } catch (_: Exception) {
            }
            try {
                activeDevice?.close()
            } catch (_: Exception) {
            }
            try {
                reader?.close()
            } catch (_: Exception) {
            }
            try {
                thread.quitSafely()
            } catch (_: Exception) {
            }
        }

        val bytes = rawJpegBytes ?: return Pair(null, captureStatus)
        return writeCompressedJpeg(context, bytes, sensorOrientation)
    }

    private fun chooseCompactSize(camMgr: CameraManager, cameraId: String): Size {
        return try {
            val map = camMgr.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.JPEG).orEmpty()
            sizes
                .filter { it.width <= 1280 && it.height <= 960 }
                .maxByOrNull { it.width * it.height }
                ?: sizes.minByOrNull { it.width * it.height }
                ?: Size(640, 480)
        } catch (_: Exception) {
            Size(640, 480)
        }
    }

    private fun writeCompressedJpeg(
        context: Context,
        rawBytes: ByteArray,
        sensorOrientation: Int
    ): Pair<File?, String> {
        var decoded: Bitmap? = null
        var rotated: Bitmap? = null
        return try {
            decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
            if (decoded == null) {
                return Pair(null, "DECODE_FAILED")
            }

            val matrix = Matrix()
            val rotDeg = when (sensorOrientation) {
                90, 180, 270 -> sensorOrientation.toFloat()
                else -> 0f
            }
            if (rotDeg != 0f) {
                matrix.postRotate(rotDeg)
            }
            val finalBitmap = if (rotDeg != 0f) {
                rotated = Bitmap.createBitmap(
                    decoded,
                    0,
                    0,
                    decoded.width,
                    decoded.height,
                    matrix,
                    true
                )
                rotated
            } else {
                decoded
            }

            val queueDir = File(context.filesDir, "photo_queue").apply { mkdirs() }
            val outFile = File(queueDir, "pf_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { fos ->
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 76, fos)
                fos.flush()
            }
            Pair(outFile, "OK")
        } catch (e: Exception) {
            Pair(null, "COMPRESS_ERR_${e.javaClass.simpleName}")
        } finally {
            if (rotated != null && rotated !== decoded) {
                rotated.recycle()
            }
            decoded?.recycle()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Front Photo Capture",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Recovery Sentinel")
            .setContentText("Capturing security snapshot...")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
