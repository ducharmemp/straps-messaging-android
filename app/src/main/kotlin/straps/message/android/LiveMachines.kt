package straps.message.android

import straps.message.Pairing
import straps.message.RelayException
import straps.message.Sample
import straps.message.StatsRead
import straps.message.StatsRoute
import straps.message.StorageException
import straps.message.Watch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal fun reason(error: Exception) = (error as? RelayException)?.takeIf { it.status == 401 }?.let { "Not approved on relay yet" } ?: error.javaClass.simpleName

internal enum class LiveStatus { WAITING, LIVE, STOPPED, SILENT }

internal class LiveView(val status: LiveStatus, val samples: List<Sample>, private val blocked: Watch?, private val error: Exception?) {
    fun note(unseen: String?): String {
        val cause = when {
            blocked == Watch.PENDING -> "A saved submission is pending for this machine. Retry it in Settings to get live data."
            blocked == Watch.UNKNOWN -> "No status from this machine yet"
            blocked == Watch.UNSEEN -> unseen ?: "Editor not seen for 3 min"
            blocked == Watch.UNSUPPORTED -> "The helper on this machine does not send live data. Update the helper and restart Neovim there."
            blocked == Watch.LIMIT -> "This pair reached its send limit. Remove the machine and pair it again."
            error is StorageException -> "The phone could not save its state. Free storage, then force stop Straps Messages in Android settings and reopen it."
            error is RelayException -> if (error.status == 401) reason(error) else "The relay returned HTTP ${error.status}"
            error != null -> "The relay did not answer"
            else -> null
        }
        return when {
            status == LiveStatus.LIVE -> "Live"
            status == LiveStatus.STOPPED -> listOfNotNull("Live data stopped", cause).joinToString(". ")
            status == LiveStatus.SILENT && cause == null -> "No live data yet. Restart Neovim on this machine, or check that this phone's clock is right."
            else -> listOfNotNull("Waiting for live data", cause).joinToString(". ")
        }
    }
}

internal class LiveMachine(
    private val route: StatsRoute, private val send: (() -> Boolean) -> Watch, private val clock: () -> Long = { System.nanoTime() / 1_000_000 }, private val failed: (Exception) -> Unit = {}
) {
    private var slot = route.number()
    private val others = mutableSetOf<String>()
    private var delay = 0L
    private var settled = false
    private var newest: String? = null
    private var samples = emptyList<Sample>()
    private var sampledAt: Long? = null
    private var unanswered: Long? = null
    private var accepted: Long? = null
    private var retryAt: Long? = null
    private var blocked: Watch? = null
    private var sendError: Exception? = null
    private var readError: Exception? = null

    fun read(active: () -> Boolean): Long {
        try {
            val newer = route.number()
            if (slot != null && newer != null && newer != slot) {
                slot = newer
                settled = false
            }
            slot?.let(::follow) ?: discover(active)
            delay = 0
            synchronized(this) { readError = null }
            return PERIOD
        } catch (error: Exception) {
            delay = if (delay == 0L) FIRST_DELAY else minOf(delay * 2, LAST_DELAY)
            settled = false
            synchronized(this) {
                readError = error
                unanswered = null
            }
            return delay
        }
    }

    private fun follow(n: Int) {
        val read = route.read(n)
        if (read.stats) observe(read) else {
            slot = null
            read.mid?.let(others::add)
        }
    }

    private fun discover(active: () -> Boolean) {
        val listed = route.list()
        others.retainAll(listed.map { it.second }.toSet())
        var found: Pair<Int, StatsRead>? = null
        for ((n, id) in listed) {
            if (id in others) continue
            if (!active()) return
            val read = route.read(n)
            if (read.stats) {
                val number = route.number()
                if (number == n || number == null && found == null) found = n to read
                if (number == n) break
            }
            others.addAll(listOfNotNull(id, read.mid))
        }
        found?.let { (n, read) ->
            slot = n
            return observe(read)
        }
        settled = true
    }

    @Synchronized private fun observe(read: StatsRead) {
        val fresh = settled
        settled = true
        if (read.sample == null || read.mid == newest) return
        newest = read.mid
        if (!fresh) return
        samples = (samples + read.sample).takeLast(SAMPLES)
        sampledAt = clock()
        unanswered = null
    }

    private fun silent(now: Long) = unanswered.let { it != null && now - it >= SILENT_AFTER }

    private fun due(now: Long): Long {
        retryAt?.let { return it }
        val last = accepted ?: return now
        return last + if (silent(now)) SILENT_RENEWAL else RENEWAL
    }

    fun renew(active: () -> Boolean): Long {
        val wait = synchronized(this) { clock().let { due(it) - it } }
        if (wait > 0) return minOf(wait, CHECK)
        var error: Exception? = null
        val result = try { send(active) } catch (failure: Exception) { failure.also { error = it }; null }
        if (result == Watch.STOPPED) return CHECK
        synchronized(this) {
            val now = clock()
            blocked = result.takeIf { it != Watch.SENT }
            sendError = error
            retryAt = if (result == Watch.SENT) null else now + RETRY
            if (result == Watch.SENT) {
                accepted = now
                if (unanswered == null) unanswered = now
            }
        }
        error?.let(failed)
        return CHECK
    }

    @Synchronized fun view(): LiveView {
        val now = clock()
        val sampled = sampledAt
        val status = when {
            sampled != null -> if (now - sampled < STOPPED_AFTER) LiveStatus.LIVE else LiveStatus.STOPPED
            silent(now) -> LiveStatus.SILENT
            else -> LiveStatus.WAITING
        }
        return LiveView(status, samples, blocked, sendError ?: readError)
    }

    companion object {
        const val PERIOD = 2_000L
        const val RETRY = 5_000L
        const val FIRST_DELAY = 5_000L
        const val LAST_DELAY = 40_000L
        const val RENEWAL = 45_000L
        const val SILENT_RENEWAL = 300_000L
        const val SILENT_AFTER = 20_000L
        const val STOPPED_AFTER = 10_000L
        const val CHECK = 1_000L
        const val SAMPLES = 60
    }
}

internal class LiveMachines(private val paused: () -> Boolean, private val open: (Pairing) -> LiveMachine) {
    private inner class Runner(name: String, private var previous: Thread?, private val step: (() -> Boolean) -> Long) : Thread(name) {
        @Volatile private var active = true
        private val signal = Semaphore(0)

        init { isDaemon = true }

        override fun run() {
            previous?.join()
            previous = null
            while (active) signal.tryAcquire(if (paused()) LiveMachine.CHECK else step { active && !paused() }, TimeUnit.MILLISECONDS)
        }

        fun finish() {
            active = false
            signal.release()
        }
    }
    private class Entry(val live: LiveMachine, val runners: List<Runner>)

    private val entries = mutableMapOf<String, Entry>()
    private val latest = mutableMapOf<String, Runner>()

    private fun runner(name: String, step: (() -> Boolean) -> Long) = Runner(name, latest[name]?.takeIf { it.isAlive }, step).also {
        latest[name] = it
        it.start()
    }

    @Synchronized fun sync(pairs: List<Pairing>) {
        val wanted = pairs.associateBy { it.pair }
        entries.filter { (pair, entry) -> pair !in wanted || entry.runners.any { !it.isAlive } }.forEach { (pair, entry) ->
            entries.remove(pair)
            entry.runners.forEach { it.finish() }
        }
        latest.values.removeIf { !it.isAlive }
        for ((pair, pairing) in wanted) if (pair !in entries) {
            val live = open(pairing)
            entries[pair] = Entry(live, listOf(runner("live-$pair", live::read), runner("watch-$pair", live::renew)))
        }
    }

    @Synchronized fun view(pair: String): LiveView? = entries[pair]?.live?.view()
}
