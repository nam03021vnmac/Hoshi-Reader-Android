package moe.antimony.hoshi.features.pdf

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Lets one page model run at a time. Upscaling hands over to waiting text recognition between tiles. */
internal class PageInferenceGate {
    private val mutex = Mutex()
    private val waitingRecognitions = AtomicInteger()

    suspend fun <T> recognize(block: suspend () -> T): T {
        waitingRecognitions.incrementAndGet()
        var waiting = true
        try {
            return mutex.withLock {
                waitingRecognitions.decrementAndGet()
                waiting = false
                block()
            }
        } finally {
            if (waiting) waitingRecognitions.decrementAndGet()
        }
    }

    /** [block] calls the function it gets at points where it can wait, passing how to finish its running work. */
    suspend fun <T> upscale(block: suspend (handOver: suspend (finish: () -> Unit) -> Unit) -> T): T {
        mutex.lock()
        var held = true
        try {
            return block { finish ->
                if (waitingRecognitions.get() > 0) {
                    finish()
                    mutex.unlock()
                    held = false
                    // The mutex is fair, so the waiting recognition runs first.
                    mutex.lock()
                    held = true
                }
            }
        } finally {
            if (held) mutex.unlock()
        }
    }

    companion object {
        val shared = PageInferenceGate()
    }
}
