package moe.antimony.hoshi.features.pdf.upscale

import android.content.Context
import java.io.File
import java.io.IOException
import kotlin.math.abs

/** Vulkan compute, see `cpp/upscale/engine.h`. Handles belong to one thread at a time. */
internal object UpscaleNative {
    init {
        System.loadLibrary("hoshiupscale_jni")
    }

    external fun create(weights: ByteArray, pipelineCache: ByteArray?): Long
    external fun begin(handle: Long, pixels: IntArray, paddedWidth: Int, paddedHeight: Int)
    external fun run(handle: Long, x: Int, y: Int, width: Int, height: Int)
    external fun finish(handle: Long)
    external fun read(handle: Long, output: ByteArray)
    external fun pipelineCache(handle: Long): ByteArray
    external fun close(handle: Long)
}

internal class VulkanTileEngine private constructor(private var handle: Long) : UpscaleTileEngine {
    override fun begin(pixels: IntArray, paddedWidth: Int, paddedHeight: Int) =
        native { UpscaleNative.begin(handle, pixels, paddedWidth, paddedHeight) }

    override fun run(tile: UpscaleTile) = native { UpscaleNative.run(handle, tile.x, tile.y, tile.width, tile.height) }

    override fun finish() = native { UpscaleNative.finish(handle) }

    override fun read(output: ByteArray) = native { UpscaleNative.read(handle, output) }

    override fun close() {
        if (handle != 0L) UpscaleNative.close(handle)
        handle = 0
    }

    /** Drivers can compile the shaders and still compute nonsense, so a small known tile has to come out right. */
    private fun checkResult(expected: ByteArray) {
        val pixels = IntArray(TEST_SIZE * TEST_SIZE) { (expected[it].toInt() and 0xff) * 0x010101 or (0xff shl 24) }
        val padded = TEST_SIZE + 2 * UpscaleTiler.PADDING
        begin(UpscaleTiler.pad(pixels, TEST_SIZE, TEST_SIZE), padded, padded)
        run(UpscaleTile(0, 0, TEST_SIZE, TEST_SIZE))
        finish()
        val output = ByteArray(pixels.size * UpscaleTiler.SCALE * UpscaleTiler.SCALE)
        read(output)
        val total = output.indices.sumOf { abs((output[it].toInt() and 0xff) - (expected[pixels.size + it].toInt() and 0xff)) }
        if (total > output.size * MAX_TEST_DIFFERENCE) throw UpscaleException("The GPU computes wrong results")
    }

    companion object {
        /** Part of the names of cached pages. Raise it when the model or the pipeline changes their contents. */
        const val MODEL_IDENTIFIER = "animevideov3-2x-1"

        private const val WEIGHTS = "upscale/animevideov3-luma.f16"

        /** A grey tile followed by its result from the original network. */
        private const val TEST_TILE = "upscale/animevideov3-test.gray"
        private const val TEST_SIZE = 64
        private const val MAX_TEST_DIFFERENCE = 2

        fun create(context: Context): VulkanTileEngine {
            fun asset(path: String) = context.assets.open(path).use { it.readBytes() }
            // Android empties this directory when the app or the system is updated.
            val cacheFile = File(context.codeCacheDir, "upscale-pipelines")
            val cached = try {
                cacheFile.takeIf(File::isFile)?.readBytes()
            } catch (_: IOException) {
                null
            }
            val engine = VulkanTileEngine(native { UpscaleNative.create(asset(WEIGHTS), cached) })
            try {
                engine.checkResult(asset(TEST_TILE))
                if (cached == null) cacheFile.writeBytes(native { UpscaleNative.pipelineCache(engine.handle) })
            } catch (_: IOException) {
                // Only the next start gets slower.
            } catch (error: UpscaleException) {
                engine.close()
                throw error
            }
            return engine
        }

        private inline fun <T> native(block: () -> T): T = try {
            block()
        } catch (error: IllegalStateException) {
            throw UpscaleException(error.message ?: "The GPU failed", error)
        }
    }
}
