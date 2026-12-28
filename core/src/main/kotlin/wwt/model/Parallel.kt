package wwt.model

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** A small fixed pool for per-example work. */
class Parallel(val threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 16)) : AutoCloseable {
    private val pool = if (threads > 1) {
        Executors.newFixedThreadPool(threads) { r -> Thread(r, "train").apply { isDaemon = true } }
    } else {
        null
    }

    /** Runs [body] for each index; `worker` identifies a private slot below [threads]. */
    fun forEach(n: Int, body: (index: Int, worker: Int) -> Unit) {
        val p = pool
        if (p == null || n < 2) {
            for (i in 0 until n) body(i, 0)
            return
        }
        val next = AtomicInteger()
        val tasks = (0 until minOf(threads, n)).map { w ->
            Callable {
                while (true) {
                    val i = next.getAndIncrement()
                    if (i >= n) break
                    body(i, w)
                }
            }
        }
        p.invokeAll(tasks).forEach { it.get() }
    }

    override fun close() {
        pool?.shutdown()
    }
}
