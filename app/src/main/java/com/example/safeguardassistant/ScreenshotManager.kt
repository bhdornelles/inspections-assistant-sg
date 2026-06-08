package com.example.safeguardassistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.min

/**
 * Captura de tela com sessão persistente de [VirtualDisplay] para evitar criar uma nova
 * instância em cada frame. Alguns Androids revogam a projeção quando `createVirtualDisplay`
 * é chamado repetidamente no mesmo token.
 */
object ScreenshotManager {

    private const val TAG = "ScreenshotManager"
    private const val JPEG_QUALITY = 72
    private const val MAX_CAPTURE_DIMENSION = 960
    private const val CAPTURE_TIMEOUT_MS = 1200L
    private const val POLL_INTERVAL_MS = 35L

    private data class CaptureSession(
        val projection: MediaProjection,
        val imageReader: ImageReader,
        val virtualDisplay: VirtualDisplay,
        val thread: HandlerThread,
        val width: Int,
        val height: Int,
    )

    private val sessionLock = Any()
    @Volatile
    private var session: CaptureSession? = null
    @Volatile
    private var sessionGeneration: Long = 0L

    /**
     * Captura o ecrã como [Bitmap] em coordenadas do frame (útil p.ex. com ML Kit OCR).
     * @param maxDisplayLongestSide Se > 0, reduz o ecrã para encaixar o maior lado; se 0, usa
     * a resolução do ecrã (apenas ajusta para dimensões pares) — preferível para leitura de texto.
     */
    fun captureScreenBitmap(
        context: Context,
        projection: MediaProjection,
        maxDisplayLongestSide: Int = 0,
    ): Bitmap? = captureFrameToBitmap(context, projection, maxDisplayLongestSide)

    fun captureJpegBase64(context: Context, projection: MediaProjection): String? {
        val bitmap = captureFrameToBitmap(context, projection, MAX_CAPTURE_DIMENSION) ?: return null
        return try {
            val baos = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)) {
                Log.e(TAG, "JPEG compress failed")
                null
            } else {
                Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            }
        } finally {
            bitmap.recycle()
        }
    }

    fun onProjectionStopped() {
        synchronized(sessionLock) {
            closeSessionLocked(session)
            session = null
        }
    }

    private fun captureFrameToBitmap(
        context: Context,
        projection: MediaProjection,
        maxDisplayLongestSide: Int,
    ): Bitmap? {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        var targetW = metrics.widthPixels
        var targetH = metrics.heightPixels
        val density = metrics.densityDpi.takeIf { it > 0 } ?: DisplayMetrics.DENSITY_DEFAULT
        if (targetW <= 0 || targetH <= 0) {
            Log.e(TAG, "invalid display size $targetW x $targetH")
            return null
        }
        targetW = evenPositive(targetW)
        targetH = evenPositive(targetH)

        return try {
            val s = ensureSession(projection, targetW, targetH, density) ?: return null
            val image = awaitLatestImage(s.imageReader, CAPTURE_TIMEOUT_MS)
            if (image == null) {
                Log.e(
                    TAG,
                    "timeout waiting image (${s.width}x${s.height}) captureOn=${ScreenCaptureHolder.hasProjection()}",
                )
                return null
            }
            try {
                val raw = imageToBitmap(image) ?: run {
                    Log.e(TAG, "imageToBitmap returned null")
                    null
                }
                if (raw == null) return null
                maybeScaleDown(raw, maxDisplayLongestSide)
            } finally {
                image.close()
            }
        } catch (e: SecurityException) {
            Log.e(
                TAG,
                "capture security failure (invalid projection/token) msg=${e.message}",
                e,
            )
            closeSessionIfMatches(projection)
            null
        } catch (e: Exception) {
            Log.e(TAG, "capture failed", e)
            closeSessionIfMatches(projection)
            null
        }
    }

    private fun ensureSession(
        projection: MediaProjection,
        width: Int,
        height: Int,
        density: Int,
    ): CaptureSession? {
        synchronized(sessionLock) {
            val current = session
            if (current != null && current.projection === projection) {
                if (current.width != width || current.height != height) {
                    Log.i(
                        TAG,
                        "reusing capture session generation=$sessionGeneration despite size change " +
                            "requested=${width}x$height current=${current.width}x${current.height}",
                    )
                }
                return current
            }
            closeSessionLocked(current)
            session = null
            val thread = HandlerThread("safeguard_capture").apply { start() }
            val bgHandler = Handler(thread.looper)
            return try {
                val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
                val virtualDisplay = projection.createVirtualDisplay(
                    "safeguard_screenshot",
                    width,
                    height,
                    density,
                    /* flags = */ 0,
                    imageReader.surface,
                    null,
                    bgHandler,
                ) ?: throw IllegalStateException("createVirtualDisplay returned null")
                CaptureSession(
                    projection = projection,
                    imageReader = imageReader,
                    virtualDisplay = virtualDisplay,
                    thread = thread,
                    width = width,
                    height = height,
                ).also { created ->
                    session = created
                    sessionGeneration++
                    Log.i(
                        TAG,
                        "created capture session generation=$sessionGeneration size=${width}x$height",
                    )
                }
            } catch (e: SecurityException) {
                try {
                    thread.quitSafely()
                } catch (_: Exception) {
                }
                Log.e(TAG, "createVirtualDisplay denied msg=${e.message}", e)
                null
            } catch (e: Exception) {
                try {
                    thread.quitSafely()
                } catch (_: Exception) {
                }
                Log.e(TAG, "createVirtualDisplay failed", e)
                null
            }
        }
    }

    private fun awaitLatestImage(reader: ImageReader, timeoutMs: Long): Image? {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            val img = runCatching { reader.acquireLatestImage() }.getOrNull()
            if (img != null) return img
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return null
    }

    private fun maybeScaleDown(bitmap: Bitmap, maxLongestSide: Int): Bitmap {
        if (maxLongestSide <= 0) return bitmap
        val w = bitmap.width
        val h = bitmap.height
        val longest = maxOf(w, h)
        if (longest <= maxLongestSide) return bitmap
        val scale = maxLongestSide.toFloat() / longest.toFloat()
        val nw = (w * scale).toInt().coerceAtLeast(1)
        val nh = (h * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, nw, nh, true)
        if (scaled !== bitmap) {
            bitmap.recycle()
        }
        return scaled
    }

    private fun closeSessionIfMatches(projection: MediaProjection) {
        synchronized(sessionLock) {
            val current = session ?: return
            if (current.projection !== projection) return
            closeSessionLocked(current)
            session = null
        }
    }

    private fun closeSessionLocked(s: CaptureSession?) {
        if (s == null) return
        try {
            s.virtualDisplay.release()
        } catch (e: Exception) {
            Log.w(TAG, "release VirtualDisplay", e)
        }
        try {
            s.imageReader.close()
        } catch (e: Exception) {
            Log.w(TAG, "close ImageReader", e)
        }
        try {
            s.thread.quitSafely()
        } catch (_: Exception) {
        }
        Log.i(TAG, "closed capture session size=${s.width}x${s.height}")
    }

    private fun evenPositive(n: Int): Int {
        val e = (n / 2) * 2
        return when {
            e >= 2 -> e
            n >= 2 -> 2
            else -> 2
        }
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val width = image.width
        val height = image.height
        val planes = image.planes
        if (planes.isEmpty() || width <= 0 || height <= 0) return null
        val plane = planes[0]
        val pixelStride = plane.pixelStride.takeIf { it > 0 } ?: 4
        val rowStride = plane.rowStride
        if (rowStride <= 0) return null

        val buffer: ByteBuffer = plane.buffer.duplicate()
        buffer.rewind()

        if (rowStride % pixelStride != 0) {
            Log.w(TAG, "rowStride % pixelStride != 0, using row copy")
            return imageToBitmapRowCopy(width, height, buffer, rowStride, pixelStride)
        }

        val stridePx = rowStride / pixelStride
        val full = Bitmap.createBitmap(stridePx, height, Bitmap.Config.ARGB_8888)
        return try {
            full.copyPixelsFromBuffer(buffer)
            if (stridePx == width) {
                full
            } else {
                val cropped = Bitmap.createBitmap(full, 0, 0, width, height)
                full.recycle()
                cropped
            }
        } catch (e: Exception) {
            Log.w(TAG, "copyPixelsFromBuffer failed, row copy", e)
            full.recycle()
            buffer.rewind()
            imageToBitmapRowCopy(width, height, buffer, rowStride, pixelStride)
        }
    }

    /** Fallback quando o buffer não corresponde exactamente ao que [copyPixelsFromBuffer] espera. */
    private fun imageToBitmapRowCopy(
        width: Int,
        height: Int,
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
    ): Bitmap? {
        if (pixelStride < 4) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val rowBytes = ByteArray(rowStride)
        val pixels = IntArray(width)
        try {
            for (y in 0 until height) {
                buffer.position(y * rowStride)
                val toRead = min(rowStride, buffer.remaining())
                if (toRead <= 0) return null
                buffer.get(rowBytes, 0, toRead)
                for (x in 0 until width) {
                    val i = x * pixelStride
                    if (i + 3 >= rowBytes.size) return null
                    val r = rowBytes[i].toInt() and 0xFF
                    val g = rowBytes[i + 1].toInt() and 0xFF
                    val b = rowBytes[i + 2].toInt() and 0xFF
                    val a = rowBytes[i + 3].toInt() and 0xFF
                    pixels[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
                bitmap.setPixels(pixels, 0, width, 0, y, width, 1)
            }
        } catch (e: Exception) {
            Log.e(TAG, "row copy failed", e)
            bitmap.recycle()
            return null
        }
        return bitmap
    }
}
