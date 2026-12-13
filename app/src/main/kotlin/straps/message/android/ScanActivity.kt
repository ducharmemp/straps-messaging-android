package straps.message.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.WindowManager
import android.widget.TextView
import straps.message.QrDecode

class ScanActivity : Activity() {
    companion object {
        const val RESULT = "straps.message.android.QR"
        const val DENIED = "straps.message.android.CAMERA_DENIED"
        const val UNAVAILABLE = "straps.message.android.CAMERA_UNAVAILABLE"
        const val INTERRUPTED = "straps.message.android.CAMERA_INTERRUPTED"
        private const val PERMISSION = 7
    }
    private var thread: HandlerThread? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private val lock = Any()
    private var generation = 0
    @Volatile private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(TextView(this).apply {
            text = "Point the camera at the code the machine shows."
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(24 + insets.systemWindowInsetLeft, 24 + insets.systemWindowInsetTop, 24 + insets.systemWindowInsetRight, 24 + insets.systemWindowInsetBottom)
                insets
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) start()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), PERMISSION)
    }

    override fun onPause() {
        stop()
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != PERMISSION || grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) return
        setResult(RESULT_CANCELED, Intent().putExtra(if (grantResults.isEmpty()) INTERRUPTED else DENIED, true))
        finish()
    }

    private fun cancel(token: Int) = runOnUiThread {
        if (!isFinishing && synchronized(lock) { generation == token }) { setResult(RESULT_CANCELED, Intent().putExtra(UNAVAILABLE, true)); finish() }
    }

    private fun size(manager: CameraManager, id: String): Size {
        val sizes = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
        return sizes.filter { it.width * it.height <= 1920 * 1080 }.maxByOrNull { it.width * it.height } ?: sizes.minByOrNull { it.width * it.height } ?: Size(640, 480)
    }

    private fun start() {
        if (done) return
        val token = synchronized(lock) {
            if (camera != null || thread != null) return
            ++generation
        }
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val id = manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
                ?: manager.cameraIdList.firstOrNull()
            if (id == null) { cancel(token); return }
            val chosen = size(manager, id)
            val background = HandlerThread("straps-scan").also { it.start() }
            synchronized(lock) { thread = background }
            val handler = Handler(background.looper)
            val images = ImageReader.newInstance(chosen.width, chosen.height, ImageFormat.YUV_420_888, 2)
            synchronized(lock) { reader = images }
            images.setOnImageAvailableListener({ source ->
                val image = try { source.acquireLatestImage() } catch (_: IllegalStateException) { null } ?: return@setOnImageAvailableListener
                try {
                    val plane = image.planes[0]
                    val bytes = ByteArray(plane.buffer.remaining()).also { plane.buffer.get(it) }
                    val text = QrDecode.luminance(bytes, plane.rowStride, image.width, image.height)
                    if (text != null && text.startsWith(straps.message.PairingProtocol.PREFIX + " ") && !done) {
                        done = true
                        runOnUiThread { setResult(RESULT_OK, Intent().putExtra(RESULT, text)); finish() }
                    }
                } catch (_: RuntimeException) {
                } finally { image.close() }
            }, handler)
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    val current = synchronized(lock) { (generation == token && reader === images).also { if (it) camera = device } }
                    if (!current) { device.close(); return }
                    try {
                        @Suppress("DEPRECATION")
                        device.createCaptureSession(listOf(images.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(capture: CameraCaptureSession) {
                                val live = synchronized(lock) { (generation == token && camera === device).also { if (it) session = capture } }
                                if (!live) { capture.close(); return }
                                try {
                                    val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(images.surface) }.build()
                                    capture.setRepeatingRequest(request, null, handler)
                                } catch (_: Exception) { cancel(token) }
                            }
                            override fun onConfigureFailed(capture: CameraCaptureSession) { cancel(token) }
                        }, handler)
                    } catch (_: Exception) { cancel(token) }
                }
                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    synchronized(lock) { if (camera === device) camera = null }
                    cancel(token)
                }
                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    synchronized(lock) { if (camera === device) camera = null }
                    cancel(token)
                }
            }, handler)
        } catch (_: SecurityException) { cancel(token); stop() } catch (_: CameraAccessException) { cancel(token); stop() } catch (_: RuntimeException) { cancel(token); stop() }
    }

    private fun stop() {
        val capture: CameraCaptureSession?
        val device: CameraDevice?
        val images: ImageReader?
        val background: HandlerThread?
        synchronized(lock) {
            generation++
            capture = session; device = camera; images = reader; background = thread
            session = null; camera = null; reader = null; thread = null
        }
        val close = Runnable {
            try { capture?.close() } catch (_: Exception) { }
            device?.close()
            images?.close()
        }
        if (background == null) close.run() else {
            Handler(background.looper).post(close)
            background.quitSafely()
        }
    }
}
