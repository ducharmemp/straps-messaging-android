package straps.message.android

import straps.message.SessionState
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal class Poller(
    private val pairs: () -> Set<String>, private val paused: () -> Boolean, private val turn: (String) -> Boolean,
    private val failed: (String, Exception?) -> Unit, private val firstDelay: Long = 5_000, private val lastDelay: Long = 60_000,
    private val idle: Long = 1_000
) {
    private inner class Route(val pair: String) : Thread("poll-$pair") {
        @Volatile var active = true
        val signal = Semaphore(0)

        private fun pause(millis: Long) { signal.tryAcquire(millis, TimeUnit.MILLISECONDS) }

        override fun run() {
            try { poll() } finally { synchronized(this@Poller) { if (routes[pair] === this) routes.remove(pair) } }
        }

        private fun poll() {
            var delay = 0L
            while (active) {
                signal.drainPermits()
                if (paused()) { pause(idle); continue }
                val started = System.nanoTime()
                try {
                    val received = turn(pair)
                    delay = 0
                    failed(pair, null)
                    if (!received && System.nanoTime() - started < idle * 1_000_000) pause(idle)
                } catch (error: Exception) {
                    if (!active) return
                    failed(pair, error)
                    delay = if (delay == 0L) firstDelay else minOf(delay * 2, lastDelay)
                    pause(delay)
                }
            }
        }
    }

    private val routes = mutableMapOf<String, Route>()

    @Synchronized fun sync() {
        val wanted = pairs()
        routes.keys.filter { it !in wanted }.forEach { pair -> routes.remove(pair)?.let { it.active = false; it.signal.release() } }
        for (pair in wanted - routes.keys) routes[pair] = Route(pair).also { it.isDaemon = true; it.start() }
    }

    fun confirmed(state: SessionState) { if (state is SessionState.Paired) sync() }

    @Synchronized fun wake() = routes.values.forEach { it.signal.release() }

    @Synchronized fun polling(): Set<String> = routes.keys.toSet()
}
