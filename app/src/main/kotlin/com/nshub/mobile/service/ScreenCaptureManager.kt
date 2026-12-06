package com.nshub.mobile.service

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.nshub.mobile.vision.RgbFrame
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages Android MediaProjection + VirtualDisplay + ImageReader screen capture cleanly.
 *
 * Key Android 14/15 fixes:
 * - Never destroys/recreates VirtualDisplay on Portrait <-> Landscape rotation (which Android 14/15
 *   blocks on single-use MediaProjection tokens). Instead uses `virtualDisplay.resize()` +
 *   `virtualDisplay.surface = newReader.surface`.
 * - Reads true live rotated screen dimensions via `WindowManager.maximumWindowMetrics` +
 *   `DisplayManager` rotation so switching from Portrait NSHUB -> Landscape Ninja Saga updates
 *   capture dimensions immediately.
 */
class ScreenCaptureManager(
    private val context: Context,
    private val onProjectionStopped: () -> Unit,
) {
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    @Volatile
    private var captureWidth: Int = 0

    @Volatile
    private var captureHeight: Int = 0

    @Volatile
    private var physicalWidth: Int = 0

    @Volatile
    private var physicalHeight: Int = 0

    @Volatile
    var lastError: String? = null
        private set

    private val latestFrame = AtomicReference<RgbFrame?>(null)
    private val frameCounter = AtomicInteger(0)
    private val lock = Any()

    @Volatile
    private var lastDecodeElapsedMs: Long = 0L
    private var reusableRowBytes = ByteArray(0)
    private var reusableRowInts = IntArray(0)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            lastError = "Izin rekam layar dihentikan sistem"
            stop()
            onProjectionStopped()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                ensureOrientationMatchesScreen()
            }
        }
    }

    fun start(resultCode: Int, data: Intent): Boolean {
        stop()
        lastError = null
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mgr.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            lastError = "MediaProjection error: ${t.message}"
            null
        } ?: return false
        mediaProjection = projection

        val thread = HandlerThread("NshubScreenCapture").apply { start() }
        val handler = Handler(thread.looper)
        captureThread = thread
        captureHandler = handler

        projection.registerCallback(projectionCallback, handler)
        displayManager.registerDisplayListener(displayListener, handler)
        return createInitialVirtualDisplay(projection, handler)
    }

    fun ensureOrientationMatchesScreen() {
        synchronized(lock) {
            val vd = virtualDisplay ?: return
            val handler = captureHandler ?: return
            val (sw, sh, dpi) = currentScreenMetrics()
            if (sw == captureWidth && sh == captureHeight) return
            try {
                val oldReader = imageReader
                val newReader = createImageReader(sw, sh, handler)
                // Android 14/15 safe resize: NEVER call projection.createVirtualDisplay() twice!
                vd.resize(sw, sh, dpi)
                vd.surface = newReader.surface
                imageReader = newReader
                captureWidth = sw
                captureHeight = sh
                try {
                    oldReader?.close()
                } catch (_: Throwable) {
                }
            } catch (t: Throwable) {
                lastError = "Resize error: ${t.message}"
            }
        }
    }

    fun getLatestFrame(): RgbFrame? = latestFrame.get()

    fun capturedFrameCount(): Int = frameCounter.get()

    fun currentCaptureSize(): Pair<Int, Int> = captureWidth to captureHeight

    fun physicalScreenSize(): Pair<Int, Int> =
        (if (physicalWidth > 0) physicalWidth else captureWidth) to
            (if (physicalHeight > 0) physicalHeight else captureHeight)

    fun stop() {
        synchronized(lock) {
            latestFrame.set(null)
            frameCounter.set(0)
            try {
                displayManager.unregisterDisplayListener(displayListener)
            } catch (_: Throwable) {
            }
            try {
                virtualDisplay?.release()
            } catch (_: Throwable) {
            }
            virtualDisplay = null
            try {
                imageReader?.close()
            } catch (_: Throwable) {
            }
            imageReader = null
            try {
                mediaProjection?.unregisterCallback(projectionCallback)
                mediaProjection?.stop()
            } catch (_: Throwable) {
            }
            mediaProjection = null
            try {
                captureThread?.quitSafely()
            } catch (_: Throwable) {
            }
            captureThread = null
            captureHandler = null
            captureWidth = 0
            captureHeight = 0
        }
    }

    private fun createInitialVirtualDisplay(projection: MediaProjection, handler: Handler): Boolean {
        synchronized(lock) {
            val (sw, sh, dpi) = currentScreenMetrics()
            captureWidth = sw
            captureHeight = sh
            return try {
                val reader = createImageReader(sw, sh, handler)
                imageReader = reader
                virtualDisplay = projection.createVirtualDisplay(
                    "NshubVirtualDisplay",
                    sw,
                    sh,
                    dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    null,
                    handler,
                )
                virtualDisplay != null
            } catch (t: Throwable) {
                lastError = "VirtualDisplay error: ${t.message}"
                false
            }
        }
    }

    private fun createImageReader(sw: Int, sh: Int, handler: Handler): ImageReader {
        val reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            val img = try {
                r.acquireLatestImage()
            } catch (_: Throwable) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                // Throttle heavy RGBA decode to max ~45 FPS (22ms) so 60 FPS animations never
                // starve Cloud VPS CPUs or trigger 90MB/s GC stalls!
                val nowElapsed = SystemClock.elapsedRealtime()
                if (latestFrame.get() != null && (nowElapsed - lastDecodeElapsedMs) < MIN_DECODE_INTERVAL_MS) {
                    return@setOnImageAvailableListener
                }
                lastDecodeElapsedMs = nowElapsed

                val plane = img.planes[0]
                val buffer = plane.buffer
                buffer.rewind()
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val w = img.width
                val h = img.height
                val total = w * h
                val argb = IntArray(total)

                if (pixelStride == 4 && (rowStride and 3) == 0) {
                    // Ultra-fast JNI bulk IntBuffer copy + 3-op RGBA->ARGB swizzle (~4x faster than byte loop)
                    buffer.order(ByteOrder.LITTLE_ENDIAN)
                    val intBuf = buffer.asIntBuffer()
                    val intStride = rowStride ushr 2
                    if (intStride == w && intBuf.remaining() >= total) {
                        intBuf.get(argb, 0, total)
                        for (i in 0 until total) {
                            val rgba = argb[i]
                            argb[i] = (0xFF shl 24) or
                                ((rgba and 0xFF) shl 16) or
                                (rgba and 0x0000FF00) or
                                ((rgba ushr 16) and 0xFF)
                        }
                    } else {
                        if (reusableRowInts.size < intStride) {
                            reusableRowInts = IntArray(intStride)
                        }
                        val rowInts = reusableRowInts
                        var dstIdx = 0
                        for (y in 0 until h) {
                            val toRead = minOf(intStride, intBuf.remaining())
                            if (toRead <= 0) break
                            intBuf.get(rowInts, 0, toRead)
                            val cols = minOf(w, toRead)
                            for (x in 0 until cols) {
                                val rgba = rowInts[x]
                                argb[dstIdx++] = (0xFF shl 24) or
                                    ((rgba and 0xFF) shl 16) or
                                    (rgba and 0x0000FF00) or
                                    ((rgba ushr 16) and 0xFF)
                            }
                        }
                    }
                } else {
                    if (reusableRowBytes.size < rowStride) {
                        reusableRowBytes = ByteArray(rowStride)
                    }
                    val rowBytes = reusableRowBytes
                    var dstIdx = 0
                    for (y in 0 until h) {
                        val toRead = minOf(rowStride, buffer.remaining())
                        if (toRead <= 0) break
                        buffer.get(rowBytes, 0, toRead)
                        var srcOff = 0
                        val maxSrc = toRead - 3
                        for (x in 0 until w) {
                            if (srcOff > maxSrc) break
                            val rr = rowBytes[srcOff].toInt() and 0xFF
                            val gg = rowBytes[srcOff + 1].toInt() and 0xFF
                            val bb = rowBytes[srcOff + 2].toInt() and 0xFF
                            argb[dstIdx++] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                            srcOff += pixelStride
                        }
                    }
                }

                latestFrame.set(RgbFrame(w, h, argb))
                frameCounter.incrementAndGet()
            } catch (t: Throwable) {
                lastError = "Frame decode: ${t.message}"
            } finally {
                try {
                    img.close()
                } catch (_: Throwable) {
                }
            }
        }, handler)
        return reader
    }

    companion object {
        private const val MIN_DECODE_INTERVAL_MS = 22L
    }

    private fun currentScreenMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val rotation = display?.rotation ?: Surface.ROTATION_0
        val isLandscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270

        val dpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
        var rawW: Int
        var rawH: Int

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            rawW = bounds.width()
            rawH = bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            display?.getRealMetrics(dm) ?: wm.defaultDisplay.getRealMetrics(dm)
            rawW = dm.widthPixels
            rawH = dm.heightPixels
        }

        // Guarantee width/height orientation matches live physical Display.rotation even inside a Service!
        val longSide = maxOf(rawW, rawH).coerceAtLeast(320)
        val shortSide = minOf(rawW, rawH).coerceAtLeast(320)
        val finalW = if (isLandscape) longSide else shortSide
        val finalH = if (isLandscape) shortSide else longSide
        physicalWidth = finalW
        physicalHeight = finalH

        // Downscale to <= 800px long side for ultra-fast <4ms frame copy while keeping OCR crisp!
        // (Tap coordinates are automatically scaled back up to full physicalWidth x physicalHeight.)
        val scale = if (longSide > 800) 800.0 / longSide.toDouble() else 1.0
        val capW = (finalW * scale).toInt().coerceAtLeast(320) and 0x7FFFFFFE // even width
        val capH = (finalH * scale).toInt().coerceAtLeast(320) and 0x7FFFFFFE // even height
        return Triple(capW, capH, dpi)
    }
}
