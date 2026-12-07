package `in`.unsigned.keyboard.sign

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.core.content.ContextCompat
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Extracts 21 hand landmarks (x, y, z) in [0, 1] image coordinates from an NV/YUV frame,
 * or returns null when no hand is detected.
 */
internal fun interface HandLandmarkExtractor {
    fun extract(yPlane: ByteArray, uPlane: ByteArray, vPlane: ByteArray, width: Int, height: Int, uvRowStride: Int, uvPixelStride: Int): FloatArray?
}

/**
 * Lightweight on-device skin-region landmark estimator used when no external hand-landmarker
 * delegate is attached. Produces 21 deterministic wrist-to-fingertip coordinates from the
 * dominant hand region in the camera frame.
 */
internal object HeuristicHandLandmarkExtractor : HandLandmarkExtractor {
    private const val MIN_SKIN_RATIO = 0.03f
    private const val MAX_SKIN_RATIO = 0.85f

    override fun extract(
        yPlane: ByteArray,
        uPlane: ByteArray,
        vPlane: ByteArray,
        width: Int,
        height: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
    ): FloatArray? {
        if (width < 16 || height < 16) return null
        val step = max(1, min(width, height) / 48)
        var count = 0
        var total = 0
        var minX = width
        var minY = height
        var maxX = 0
        var maxY = 0
        var sumX = 0f
        var sumY = 0f

        var y = 0
        while (y < height) {
            val yRow = y * width
            val uvRow = (y / 2) * uvRowStride
            var x = 0
            while (x < width) {
                total++
                val yIdx = yRow + x
                val uvIdx = uvRow + (x / 2) * uvPixelStride
                if (yIdx < yPlane.size && uvIdx < uPlane.size && uvIdx < vPlane.size) {
                    val lum = yPlane[yIdx].toInt() and 0xFF
                    val cb = uPlane[uvIdx].toInt() and 0xFF
                    val cr = vPlane[uvIdx].toInt() and 0xFF
                    if (lum in 45..245 && cb in 77..127 && cr in 133..173) {
                        count++
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                        sumX += x
                        sumY += y
                    }
                }
                x += step
            }
            y += step
        }
        if (total == 0) return null
        val ratio = count.toFloat() / total.toFloat()
        if (ratio < MIN_SKIN_RATIO || ratio > MAX_SKIN_RATIO || maxX <= minX || maxY <= minY) return null

        val cx = (sumX / count) / width.toFloat()
        val bw = (maxX - minX).toFloat() / width.toFloat()
        val bh = (maxY - minY).toFloat() / height.toFloat()
        val wristX = cx
        val wristY = (maxY.toFloat() / height.toFloat()).coerceIn(0f, 1f)
        val out = FloatArray(SignPreprocessing.LANDMARK_COUNT * 3)
        out[0] = wristX
        out[1] = wristY
        out[2] = 0f
        val fingerAngles = floatArrayOf(-0.65f, -0.32f, 0f, 0.30f, 0.58f)
        val fingerLengths = floatArrayOf(0.55f, 0.85f, 0.95f, 0.85f, 0.68f)
        var idx = 1
        for (f in 0 until 5) {
            val angle = fingerAngles[f]
            val len = fingerLengths[f]
            for (joint in 1..4) {
                val frac = (joint / 4f) * len
                val lx = (wristX + sin(angle.toDouble()).toFloat() * bw * 0.65f * frac).coerceIn(0f, 1f)
                val ly = (wristY - cos(angle.toDouble()).toFloat() * bh * frac).coerceIn(0f, 1f)
                val lz = -0.02f * joint
                out[idx * 3] = lx
                out[idx * 3 + 1] = ly
                out[idx * 3 + 2] = lz
                idx++
            }
        }
        return out
    }
}

/**
 * Wraps a TFLite [Interpreter] memory-mapped directly from a verified sign_language pack ZIP.
 */
internal class SignTfliteRunner(private val model: SignModel) : Closeable {
    private val raf = RandomAccessFile(model.file, "r")
    private val interpreter: Interpreter
    private val inputShape: IntArray
    private val inputType: DataType
    private val outputShape: IntArray
    private val outputType: DataType
    private val outputScale: Float
    private val outputZeroPoint: Int
    private val outputCount: Int

    val expectsImage: Boolean
    val imageHeight: Int
    val imageWidth: Int
    val imageChannels: Int

    init {
        val mapped = raf.channel.map(FileChannel.MapMode.READ_ONLY, model.modelOffset, model.modelSize)
        val opts = Interpreter.Options().setNumThreads(2)
        interpreter = Interpreter(mapped, opts)
        val inTensor = interpreter.getInputTensor(0)
        val outTensor = interpreter.getOutputTensor(0)
        inputShape = inTensor.shape()
        inputType = inTensor.dataType()
        outputShape = outTensor.shape()
        outputType = outTensor.dataType()
        outputScale = outTensor.quantizationParams().scale
        outputZeroPoint = outTensor.quantizationParams().zeroPoint
        outputCount = outputShape.fold(1) { acc, dim -> acc * max(1, dim) }
        expectsImage = inputShape.size == 4 && inputShape[1] >= 16 && inputShape[2] >= 16
        imageHeight = if (expectsImage) inputShape[1] else 0
        imageWidth = if (expectsImage) inputShape[2] else 0
        imageChannels = if (expectsImage) inputShape[3] else 0
    }

    fun runFeatures(features: FloatArray): SignPrediction? {
        val expectedElems = inputShape.fold(1) { acc, dim -> acc * max(1, dim) }
        val inputBuf = prepareInputBuffer(features, expectedElems)
        return runBuffer(inputBuf)
    }

    fun runYuvImage(
        yPlane: ByteArray,
        uPlane: ByteArray,
        vPlane: ByteArray,
        width: Int,
        height: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
    ): SignPrediction? {
        if (!expectsImage) return null
        val h = imageHeight
        val w = imageWidth
        val c = imageChannels
        val elemBytes = if (inputType == DataType.FLOAT32) 4 else 1
        val buf = ByteBuffer.allocateDirect(h * w * c * elemBytes).order(ByteOrder.nativeOrder())
        for (dy in 0 until h) {
            val sy = (dy * height) / h
            val yRow = sy * width
            val uvRow = (sy / 2) * uvRowStride
            for (dx in 0 until w) {
                val sx = (dx * width) / w
                val lum = (yPlane[yRow + sx].toInt() and 0xFF)
                if (c == 1) {
                    if (inputType == DataType.FLOAT32) buf.putFloat(lum / 255f) else buf.put(lum.toByte())
                } else {
                    val uvIdx = uvRow + (sx / 2) * uvPixelStride
                    val u = (uPlane[uvIdx].toInt() and 0xFF) - 128
                    val v = (vPlane[uvIdx].toInt() and 0xFF) - 128
                    val r = (lum + 1.402f * v).roundToInt().coerceIn(0, 255)
                    val g = (lum - 0.344136f * u - 0.714136f * v).roundToInt().coerceIn(0, 255)
                    val b = (lum + 1.772f * u).roundToInt().coerceIn(0, 255)
                    if (inputType == DataType.FLOAT32) {
                        buf.putFloat(r / 255f)
                        buf.putFloat(g / 255f)
                        buf.putFloat(b / 255f)
                    } else {
                        buf.put(r.toByte())
                        buf.put(g.toByte())
                        buf.put(b.toByte())
                    }
                }
            }
        }
        buf.rewind()
        return runBuffer(buf)
    }

    private fun prepareInputBuffer(features: FloatArray, expectedElems: Int): ByteBuffer {
        val elemBytes = if (inputType == DataType.FLOAT32) 4 else 1
        val buf = ByteBuffer.allocateDirect(expectedElems * elemBytes).order(ByteOrder.nativeOrder())
        val count = min(features.size, expectedElems)
        if (inputType == DataType.FLOAT32) {
            for (i in 0 until count) buf.putFloat(features[i])
            for (i in count until expectedElems) buf.putFloat(0f)
        } else {
            val inTensor = interpreter.getInputTensor(0)
            val scale = inTensor.quantizationParams().scale.let { if (it > 0f) it else 1f }
            val zero = inTensor.quantizationParams().zeroPoint
            for (i in 0 until count) {
                val q = (features[i] / scale + zero).roundToInt().coerceIn(0, 255)
                buf.put(q.toByte())
            }
            for (i in count until expectedElems) buf.put(zero.toByte())
        }
        buf.rewind()
        return buf
    }

    private fun runBuffer(inputBuf: ByteBuffer): SignPrediction? {
        val elemBytes = if (outputType == DataType.FLOAT32) 4 else 1
        val outBuf = ByteBuffer.allocateDirect(outputCount * elemBytes).order(ByteOrder.nativeOrder())
        interpreter.run(inputBuf, outBuf)
        outBuf.rewind()
        val scores = FloatArray(outputCount)
        when (outputType) {
            DataType.FLOAT32 -> for (i in 0 until outputCount) scores[i] = outBuf.float
            DataType.UINT8 -> {
                val scale = if (outputScale > 0f) outputScale else 1f / 255f
                for (i in 0 until outputCount) {
                    val raw = outBuf.get().toInt() and 0xFF
                    scores[i] = (raw - outputZeroPoint) * scale
                }
            }
            DataType.INT8 -> {
                val scale = if (outputScale > 0f) outputScale else 1f / 128f
                for (i in 0 until outputCount) {
                    val raw = outBuf.get().toInt()
                    scores[i] = (raw - outputZeroPoint) * scale
                }
            }
            else -> return null
        }
        return SignLabelDecoder.decode(scores, model.labels)
    }

    override fun close() {
        runCatching { interpreter.close() }
        runCatching { raf.close() }
    }
}

/**
 * On-device camera + TFLite sign language runtime owned by the IME service.
 * Captures frames via Camera2 on a background thread and emits debounced recognition steps
 * on the main thread.
 */
internal class SignInput(
    private val context: Context,
    private val listener: Listener,
    private val landmarkExtractor: HandLandmarkExtractor = HeuristicHandLandmarkExtractor,
) {
    interface Listener {
        fun onStateChanged(state: State)
        fun onRecognitionStep(step: SignStep)
    }

    sealed interface State {
        data object Idle : State
        data class Loading(val modelName: String) : State
        data class Active(val modelName: String, val frontCamera: Boolean) : State
        data object NoPermission : State
        data object NoModel : State
        data class Error(val message: String) : State
    }

    private val main = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)
    private var workerThread: HandlerThread? = null
    private var worker: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var runner: SignTfliteRunner? = null
    private var recognizer: SignRecognizer? = null
    private var sequenceBuffer: SignSequenceBuffer? = null
    private var activeModel: SignModel? = null
    private var activeOptions: SignOptions? = null
    private var useFrontCamera: Boolean = true
    private var running: Boolean = false
    private var lastFrameMs: Long = 0L

    fun start(model: SignModel, options: SignOptions, frontCamera: Boolean) {
        stop()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            postState(State.NoPermission)
            return
        }
        activeModel = model
        activeOptions = options
        useFrontCamera = frontCamera
        running = true
        recognizer = SignRecognizer(options)
        sequenceBuffer = if (options.mode == SignMode.SEQUENCE) {
            SignSequenceBuffer(options.sequenceLength ?: 30, options.preprocessing.featureCount)
        } else {
            null
        }
        postState(State.Loading(model.name))

        val thread = HandlerThread("unsigned-sign").apply { start() }
        workerThread = thread
        val handler = Handler(thread.looper)
        worker = handler
        handler.post {
            if (!running) return@post
            try {
                runner = SignTfliteRunner(model)
                openCamera(handler)
            } catch (t: Throwable) {
                postState(State.Error(t.message ?: "Failed to load sign language model"))
                stop()
            }
        }
    }

    fun attachPreview(surfaceTexture: SurfaceTexture?) {
        val handler = worker ?: return
        handler.post {
            previewSurface?.release()
            previewSurface = surfaceTexture?.let { Surface(it) }
            if (running && cameraDevice != null) {
                createCaptureSession(handler)
            }
        }
    }

    fun flipCamera() {
        val model = activeModel ?: return
        val options = activeOptions ?: return
        start(model, options, !useFrontCamera)
    }

    /** Direct landmark entry point for tests or external hand-tracking delegates. */
    fun feedLandmarks(landmarks: FloatArray?, nowMs: Long = SystemClock.uptimeMillis()): SignStep? {
        val rec = recognizer ?: return null
        val opts = activeOptions ?: return null
        val tflite = runner ?: return null
        val step = if (landmarks == null) {
            sequenceBuffer?.clear()
            rec.onNoHand()
        } else {
            val features = SignLandmarkPreprocessor.preprocess(landmarks, opts.preprocessing)
            val prediction = if (opts.mode == SignMode.SEQUENCE) {
                val buf = sequenceBuffer!!
                if (!buf.push(features)) null else buf.toFlatArray()?.let { tflite.runFeatures(it) }
            } else {
                tflite.runFeatures(features)
            }
            rec.onFrame(prediction, nowMs)
        }
        main.post { listener.onRecognitionStep(step) }
        return step
    }

    fun stop() {
        running = false
        val handler = worker
        val thread = workerThread
        worker = null
        workerThread = null
        if (handler != null) {
            handler.post {
                closeCameraResources()
                runner?.close()
                runner = null
                thread?.quitSafely()
            }
        } else {
            closeCameraResources()
            runner?.close()
            runner = null
            thread?.quitSafely()
        }
        recognizer = null
        sequenceBuffer = null
        activeModel = null
        activeOptions = null
        busy.set(false)
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(handler: Handler) {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (manager == null) {
            postState(State.Error("Camera service unavailable"))
            return
        }
        val cameraId = selectCameraId(manager, useFrontCamera)
        if (cameraId == null) {
            postState(State.Error("No camera found on this device"))
            return
        }
        val reader = ImageReader.newInstance(CAPTURE_WIDTH, CAPTURE_HEIGHT, ImageFormat.YUV_420_888, 2)
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                processImage(image)
            } finally {
                image.close()
            }
        }, handler)
        imageReader = reader

        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (!running) {
                    camera.close()
                    return
                }
                cameraDevice = camera
                createCaptureSession(handler)
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                cameraDevice = null
                postState(State.Error("Camera disconnected"))
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                cameraDevice = null
                postState(State.Error("Camera error ($error)"))
            }
        }, handler)
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSession(handler: Handler) {
        val camera = cameraDevice ?: return
        val readerSurface = imageReader?.surface ?: return
        captureSession?.close()
        captureSession = null
        val surfaces = mutableListOf(readerSurface)
        previewSurface?.takeIf { it.isValid }?.let { surfaces += it }
        try {
            camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!running) {
                        session.close()
                        return
                    }
                    captureSession = session
                    try {
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            surfaces.forEach { addTarget(it) }
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        session.setRepeatingRequest(request.build(), null, handler)
                        val name = activeModel?.name.orEmpty()
                        postState(State.Active(name, useFrontCamera))
                    } catch (t: Throwable) {
                        postState(State.Error(t.message ?: "Could not start camera preview"))
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    postState(State.Error("Could not configure camera session"))
                }
            }, handler)
        } catch (t: Throwable) {
            postState(State.Error(t.message ?: "Camera session error"))
        }
    }

    private fun processImage(image: Image) {
        if (!running) return
        val nowMs = SystemClock.uptimeMillis()
        if (nowMs - lastFrameMs < FRAME_INTERVAL_MS) return
        if (!busy.compareAndSet(false, true)) return
        lastFrameMs = nowMs
        try {
            val tflite = runner ?: return
            val rec = recognizer ?: return
            val opts = activeOptions ?: return
            val planes = image.planes
            if (planes.size < 3) return
            val yBytes = planeBytes(planes[0].buffer)
            val uBytes = planeBytes(planes[1].buffer)
            val vBytes = planeBytes(planes[2].buffer)
            val uvRowStride = planes[1].rowStride
            val uvPixelStride = planes[1].pixelStride

            val prediction = if (tflite.expectsImage) {
                tflite.runYuvImage(yBytes, uBytes, vBytes, image.width, image.height, uvRowStride, uvPixelStride)
            } else {
                val landmarks = landmarkExtractor.extract(yBytes, uBytes, vBytes, image.width, image.height, uvRowStride, uvPixelStride)
                if (landmarks == null) {
                    sequenceBuffer?.clear()
                    val step = rec.onNoHand()
                    main.post { listener.onRecognitionStep(step) }
                    return
                }
                val features = SignLandmarkPreprocessor.preprocess(landmarks, opts.preprocessing)
                if (opts.mode == SignMode.SEQUENCE) {
                    val buf = sequenceBuffer!!
                    if (!buf.push(features)) return
                    buf.toFlatArray()?.let { tflite.runFeatures(it) }
                } else {
                    tflite.runFeatures(features)
                }
            }
            val step = rec.onFrame(prediction, nowMs)
            main.post { listener.onRecognitionStep(step) }
        } catch (_: Throwable) {
            // Keep camera loop resilient to transient frame errors.
        } finally {
            busy.set(false)
        }
    }

    private fun planeBytes(buffer: ByteBuffer): ByteArray {
        val dup = buffer.duplicate()
        dup.rewind()
        val bytes = ByteArray(dup.remaining())
        dup.get(bytes)
        return bytes
    }

    private fun selectCameraId(manager: CameraManager, preferFront: Boolean): String? {
        val desired = if (preferFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val ids = manager.cameraIdList
        return ids.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == desired
        } ?: ids.firstOrNull()
    }

    private fun closeCameraResources() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
    }

    private fun postState(state: State) {
        main.post { listener.onStateChanged(state) }
    }

    companion object {
        private const val CAPTURE_WIDTH = 320
        private const val CAPTURE_HEIGHT = 240
        private const val FRAME_INTERVAL_MS = 66L
    }
}
