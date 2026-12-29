package io.github.acle6263.quizlens.capture

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 屏幕捕获：MediaProjection 常驻 VirtualDisplay + ImageReader 按需取帧。
 * 授权一次后（每次开机/服务重启后一次），每次截屏都是毫秒级。
 *
 * 坐标约定：captureCrop 的入参是屏幕百分比（与预选区域一致），内部换算像素。
 */
class CaptureManager(private val service: Service) {

    @Volatile
    var hasProjection = false
        private set

    /** 用户从系统状态栏停止了投屏/捕获时回调（主线程） */
    var projectionLost: (() -> Unit)? = null

    /** 截屏前隐藏自家悬浮 UI（会在主线程执行），避免拍进画面 */
    var hideSelf: () -> Unit = {}

    private val mpm =
        service.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var readerRotation = -1
    private var screenW = 0
    private var screenH = 0

    // 串行化整个「排干→隐藏→等待→稳定→拷贝」序列，防止快速模式监视与手动识别互相偷帧
    private val cropMutex = Mutex()
    // attach/onStop 在主线程、captureCrop 在 IO 线程，共享资源操作必须持这把锁；
    // 等待帧时不持锁，拷贝像素时持锁，防止 reader 提前关闭
    private val lock = Any()

    fun attach(resultCode: Int, data: Intent) {
        synchronized(lock) {
            teardownProjection()
            val p = mpm.getMediaProjection(resultCode, data)
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    synchronized(lock) {
                        if (projection !== p) return
                        hasProjection = false
                        teardownDisplay()
                        projection = null
                    }
                    projectionLost?.invoke()
                }
            }, Handler(Looper.getMainLooper()))
            projection = p
            hasProjection = true
            try {
                check(ensureDisplay()) { "创建屏幕捕获失败" }
            } catch (e: Exception) {
                teardownProjection()
                throw e
            }
        }
    }

    fun destroy() {
        synchronized(lock) {
            teardownProjection()
            hasProjection = false
        }
    }

    @Suppress("DEPRECATION")
    private fun displayInfo(): Pair<Point, Int> {
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val disp = wm.defaultDisplay
        val pt = Point()
        disp.getRealSize(pt)
        return pt to disp.rotation
    }

    @Suppress("DEPRECATION")
    fun currentRotation(): Int = displayInfo().second

    /** 屏幕旋转后复用 VirtualDisplay 并更换输出 Surface，保证帧尺寸与屏幕一致 */
    private fun ensureDisplay(): Boolean {
        val (pt, rot) = displayInfo()
        screenW = pt.x
        screenH = pt.y
        if (reader != null && readerRotation == rot && reader!!.width == screenW && reader!!.height == screenH) return true
        if (screenW <= 0 || screenH <= 0) return false
        val r = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        val existing = virtualDisplay
        if (existing != null) {
            try {
                existing.resize(screenW, screenH, 160)
                existing.surface = r.surface
                reader?.close()
                reader = r
                readerRotation = rot
                return true
            } catch (e: Exception) {
                r.close()
                throw e
            }
        }
        val vd = try {
            projection?.createVirtualDisplay(
                "quizlens_capture",
                screenW, screenH, 160,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                r.surface, null, Handler(Looper.getMainLooper())
            )
        } catch (e: Exception) {
            r.close()
            throw e
        }
        if (vd == null) {
            r.close()
            return false
        }
        reader = r
        virtualDisplay = vd
        readerRotation = rot
        return true
    }

    // 直接从 RGBA 缓冲区抽样，监视时不生成全屏 Bitmap，也不隐藏悬浮窗。
    suspend fun sample(mask: List<android.graphics.Rect>): IntArray? = withContext(Dispatchers.IO) {
        cropMutex.withLock {
            synchronized(lock) {
                if (!hasProjection || !ensureDisplay()) return@synchronized null
                val image = reader?.acquireLatestImage() ?: return@synchronized null
                image.use {
                    val plane = image.planes[0]
                    val data = plane.buffer
                    IntArray(48 * 72) { i ->
                        val x = (i % 48 * 2 + 1) * image.width / 96
                        val y = (60 + i / 48 * 12) * image.height / 1000
                        if (mask.any { it.contains(x, y) }) -1 else {
                            val k = y * plane.rowStride + x * plane.pixelStride
                            ((data.get(k).toInt() and 255) + 2 * (data.get(k + 1).toInt() and 255) +
                                (data.get(k + 2).toInt() and 255)) / 4
                        }
                    }
                }
            }
        }
    }

    var restoreSelf: () -> Unit = {}

    suspend fun captureCrop(l: Float, t: Float, r: Float, b: Float): Bitmap =
        withContext(Dispatchers.IO) {
            cropMutex.withLock {
                synchronized(lock) {
                    if (!hasProjection) throw IllegalStateException("屏幕捕获未授权，请点气泡重新授权")
                    if (!ensureDisplay()) throw IllegalStateException("创建虚拟显示屏失败")
                }
                drainStaleFrames()
                try {
                    withContext(Dispatchers.Main.immediate) { hideSelf() }
                    delay(160)
                    var image = waitForFirstFrame() ?: throw IllegalStateException("没有取到屏幕画面，请重试")
                    try {
                        delay(70)
                        synchronized(lock) {
                            reader?.acquireLatestImage()?.let { newer ->
                                image.close()
                                image = newer
                            }
                            val bmp = imageToBitmap(image)
                            val cl = (l * bmp.width).toInt().coerceIn(0, bmp.width - 16)
                            val ct = (t * bmp.height).toInt().coerceIn(0, bmp.height - 16)
                            val cr = (r * bmp.width).toInt().coerceIn(cl + 16, bmp.width)
                            val cb = (b * bmp.height).toInt().coerceIn(ct + 16, bmp.height)
                            val crop = Bitmap.createBitmap(bmp, cl, ct, cr - cl, cb - ct)
                            if (crop !== bmp) bmp.recycle()
                            crop
                        }
                    } finally {
                        image.close()
                    }
                } finally {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) { restoreSelf() }
                }
            }
        }

    private fun drainStaleFrames() {
        var guard = 0
        while (guard++ < 8) {
            val img = synchronized(lock) { runCatching { reader?.acquireLatestImage() }.getOrNull() } ?: break
            runCatching { img.close() }
        }
    }

    private suspend fun waitForFirstFrame(): Image? {
        val deadline = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < deadline) {
            val img = synchronized(lock) { runCatching { reader?.acquireLatestImage() }.getOrNull() }
            if (img != null) return img
            delay(30)
        }
        return null
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = image.width
        val h = image.height
        val paddedW = rowStride / pixelStride
        val bmp = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888)
        plane.buffer.rewind()
        bmp.copyPixelsFromBuffer(plane.buffer)
        return if (paddedW == w) bmp else Bitmap.createBitmap(bmp, 0, 0, w, h).also { bmp.recycle() }
    }


    private fun teardownDisplay() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { reader?.close() }
        reader = null
    }

    private fun teardownProjection() {
        hasProjection = false
        teardownDisplay()
        runCatching { projection?.stop() }
        projection = null
    }
}
