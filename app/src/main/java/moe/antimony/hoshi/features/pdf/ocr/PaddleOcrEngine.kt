package moe.antimony.hoshi.features.pdf.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import com.sun.jna.Memory
import java.io.File
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Lets one page run at a time across all engines and keeps at most one engine loaded. Two model
 * packs side by side, or two pages at once, can exhaust memory while a book switches packs.
 */
private object OcrRuntime {
    private val mutex = Mutex()

    // Only used while holding the mutex.
    private var active: PaddleOcrEngine? = null

    val environment: OrtEnvironment by lazy {
        OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR, "hoshi-ocr").apply {
            // The manifest also removes ONNX Runtime's telemetry provider, which starts the uploader.
            setTelemetry(false)
        }
    }

    /** Requests cancelled while waiting for their turn never run. */
    suspend fun <T> exclusive(block: suspend CoroutineScope.() -> T): T =
        mutex.withLock { withContext(Dispatchers.Default, block) }

    fun activate(engine: PaddleOcrEngine) {
        if (active !== engine) active?.closeModels()
        active = engine
    }
}

internal class OcrModelSource(val detector: File, val recognizer: File, val dictionary: () -> ByteArray, val params: () -> String)

/** PaddleOCR (DB detection, CTC recognition) on ONNX Runtime. Models load on the first request. */
internal class PaddleOcrEngine(
    override val identifier: String,
    private val source: OcrModelSource,
    private val threads: Int,
    /** Overrides the pack's detector input limit, for measurements. */
    private val detectionLimit: Int? = null,
) : OcrEngine {
    private class Models(
        val detector: DbTextDetector,
        val recognizer: CtcTextRecognizer,
        val resources: List<AutoCloseable>,
    )

    // Only used while OcrRuntime grants exclusive access.
    private var models: Models? = null

    override suspend fun recognize(bitmap: Bitmap): List<OcrLine> = recognizeTimed(bitmap).lines

    suspend fun recognizeTimed(bitmap: Bitmap): OcrResult = OcrRuntime.exclusive {
        try {
            val start = TimeSource.Monotonic.markNow()
            val models = loadModels()
            val loaded = start.elapsedNow()
            ensureActive()
            val image = PixelImage.from(bitmap)
            val boxes = models.detector.detect(image)
            val detected = start.elapsedNow()
            val lines = models.recognizer.recognize(image, boxes)
            val recognized = start.elapsedNow()
            OcrResult(
                lines,
                OcrTimings(
                    loadMillis = loaded.inWholeMilliseconds,
                    detectionMillis = (detected - loaded).inWholeMilliseconds,
                    recognitionMillis = (recognized - detected).inWholeMilliseconds,
                ),
            )
        } catch (error: OrtException) {
            closeModels()
            throw OcrException("Text recognition failed", error)
        } catch (error: OutOfMemoryError) {
            closeModels()
            throw OcrException("Not enough memory for text recognition", error)
        }
    }

    override suspend fun release() = OcrRuntime.exclusive { closeModels() }

    fun closeModels() {
        models?.resources?.asReversed()?.forEach(AutoCloseable::close)
        models = null
    }

    private fun loadModels(): Models {
        OcrRuntime.activate(this)
        models?.let { return it }
        if (!source.detector.isFile || !source.recognizer.isFile) throw OcrException("The OCR model is not installed")
        val params = OcrParams.parse(source.params())
        val dictionary = parseOcrDictionary(source.dictionary())
        val resources = mutableListOf<AutoCloseable>()
        try {
            fun runners(file: File, count: Int, threadsPerRun: Int): List<OcrModelRunner> {
                val session = openSession(file, threadsPerRun).also { resources += it }
                return List(count) { OcrModelRunner(OcrRuntime.environment, session).also { resources += it } }
            }
            val detection = detectionLimit?.let { params.det.copy(limitSideLen = it) } ?: params.det
            return Models(
                DbTextDetector(runners(source.detector, count = 1, threadsPerRun = threads).single(), detection),
                CtcTextRecognizer(runners(source.recognizer, count = threads, threadsPerRun = 1), params.rec, dictionary),
                resources,
            ).also { models = it }
        } catch (error: Throwable) {
            resources.asReversed().forEach(AutoCloseable::close)
            throw error
        }
    }

    private fun openSession(file: File, threads: Int): OrtSession = OrtSession.SessionOptions().use { options ->
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        options.setIntraOpNumThreads(threads)
        OcrRuntime.environment.createSession(file.absolutePath, options)
    }
}

/**
 * Runs a model with a single float input and output, reusing its buffers. Several runners can
 * share a session, but each belongs to one thread at a time.
 */
internal class OcrModelRunner(private val environment: OrtEnvironment, private val session: OrtSession) : AutoCloseable {
    private val inputName = session.inputNames.first()
    private val outputName = session.outputNames.first()
    private val inputBuffer = NativeFloats()
    private val outputBuffer = NativeFloats()

    /** A buffer of exactly [size] floats for the next run, with leftover contents of earlier runs. */
    fun input(size: Int): FloatBuffer = inputBuffer.take(size)

    /** Passes [read] a copy of the output. */
    fun <T> run(inputShape: LongArray, read: (LongArray, FloatBuffer) -> T): T = runOptions().use { options ->
        inputTensor(inputShape).use { input ->
            session.run(mapOf(inputName to input), setOf(outputName), options).use { result ->
                val output = result.get(0) as OnnxTensor
                read(output.info.shape, output.floatBuffer)
            }
        }
    }

    /**
     * Writes an output of known shape straight into the reused buffer. Recognition output takes
     * about 20 MB per line, too much to copy to the Java heap each time.
     */
    fun runPinned(inputShape: LongArray, outputShape: LongArray): FloatBuffer {
        val buffer = outputBuffer.take(outputShape.elements())
        runOptions().use { options ->
            inputTensor(inputShape).use { input ->
                OnnxTensor.createTensor(environment, buffer, outputShape).use { output ->
                    session.run(mapOf(inputName to input), emptySet(), mapOf(outputName to output), options).close()
                }
            }
        }
        return buffer
    }

    private fun inputTensor(shape: LongArray): OnnxTensor =
        OnnxTensor.createTensor(environment, inputBuffer.take(shape.elements()), shape)

    // Hands the arena back after each run instead of holding the peak of the largest page.
    private fun runOptions() = OrtSession.RunOptions().apply {
        addRunConfigEntry("memory.enable_memory_arena_shrinkage", "cpu:0")
    }

    private fun LongArray.elements() = fold(1L, Long::times).toInt()

    override fun close() {
        inputBuffer.close()
        outputBuffer.close()
    }
}

/** Grows as needed. Android's own direct buffers count against the Java heap limit. */
private class NativeFloats : AutoCloseable {
    private var memory: Memory? = null

    fun take(size: Int): FloatBuffer {
        val bytes = size.toLong() * Float.SIZE_BYTES
        val current = memory?.takeIf { it.size() >= bytes } ?: run {
            close()
            Memory(bytes).also { memory = it }
        }
        return current.getByteBuffer(0, bytes).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }

    override fun close() {
        memory?.close()
        memory = null
    }
}
