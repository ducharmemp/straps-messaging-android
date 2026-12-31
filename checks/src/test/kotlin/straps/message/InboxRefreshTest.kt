package straps.message

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertTrue
import org.junit.Test
import straps.message.android.ConversationKey
import straps.message.android.Conversations
import straps.message.android.InboxRefresh
import straps.message.android.Newest
import straps.message.android.Poller
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class InboxRefreshTest {
    private fun checked(name: String, condition: Boolean) = assertTrue(name, if (System.getProperty("counterfactual") == name) !condition else condition)
    private val store = PairingTest.MemoryStore()
    private val records = MemoryRecords()
    private val relay = PairingTest().Mailboxes()
    private val pair = Pairing("app", "https://relay.example", "1".repeat(32), Credentials("2".repeat(32), "3".repeat(64), "4".repeat(64)),
        Credentials("5".repeat(32), "6".repeat(64), "7".repeat(64)))
    private val second = Pairing("app", pair.origin, "a".repeat(32), Credentials("b".repeat(32), "c".repeat(64), "d".repeat(64)),
        Credentials("e".repeat(32), "f".repeat(64), "0".repeat(64)))
    private val thread = "8".repeat(32)
    private val child = "9".repeat(32)
    private val key = Conversations.sessionKey(pair.pair, thread)
    private val alerts = mutableListOf<Pair<ConversationKey, String>>()
    private val now = 1_800_000_000_000L
    private fun open() = EndpointClient(store, records, relay::connect) { now }
    private val known = mutableSetOf<String>()
    private fun refreshed(client: EndpointClient) = InboxRefresh.turn(client, pair.pair, null, known) { k, title -> alerts.add(k to title) }
    private fun turn(client: EndpointClient) = refreshed(client).turn
    private fun item(target: String, parent: String? = null, open: List<String>? = null, asOf: Long = now): ObjectNode = StrictJson.objectNode().put("thread", target).put("title", "Private task")
        .put("status", "idle").put("as_of", asOf).also { node -> parent?.let { node.put("parent", it) }; open?.let { ids -> node.putArray("open").also { list -> ids.forEach(list::add) } } }
    private fun listed(n: Int, sentAt: Long, vararg items: ObjectNode, cut: Int = 0) =
        relay.section(pair, 0, "sessions", sentAt, StrictJson.objectNode().also { it.putArray("items").addAll(items.toList()); it.put("cut", cut) }, mid = id(7000 + n))
    private fun chat(client: EndpointClient, k: ConversationKey = key) = Conversations.group(client.history()).getValue(k)
    private fun id(n: Int) = "%032x".format(n)
    private fun message(n: Int, target: String = thread, role: String = "assistant") =
        Sealer.record("session.message", id(n), target, now, StrictJson.objectNode().put("role", role).put("text", "Private text"))
    private fun prompt(n: Int, request: Int, kind: String, target: String = thread) = Sealer.record("session.prompt", id(n), target, now,
        StrictJson.objectNode().put("request", id(request)).put("kind", kind).put("text", "Private action").put("free", true).also { it.putArray("choices").add("Allow") })
    private fun info(n: Int, target: String, parent: String): ObjectNode =
        Sealer.record("session.info", id(n), target, now, StrictJson.objectNode().put("title", "Private task").put("parent", parent))

    init {
        open().use { it.addPair("Private label", StrictJson.bytes(pair.json()), null, true) }
    }

    @Test fun alertTitles() {
        open().use { client ->
            relay.queue(pair, 1, message(1))
            turn(client)
            checked("alertMessage", alerts == listOf(key to "New message"))
            checked("alertPrivate", alerts.none { (_, title) -> "Private" in title })
            alerts.clear()
            relay.queue(pair, 2, message(2), prompt(3, 20, "permission"))
            turn(client)
            checked("alertPermission", alerts == listOf(key to "Permission request"))
            alerts.clear()
            relay.queue(pair, 3, prompt(4, 21, "question"), message(5))
            turn(client)
            checked("alertQuestion", alerts == listOf(key to "Question"))
            alerts.clear()
            relay.queue(pair, 4, message(6), message(7))
            turn(client)
            checked("alertOncePerConversation", alerts == listOf(key to "New message"))
            alerts.clear()
            val before = setOf(id(1), id(2), id(3), id(4), id(5), id(6), id(7))
            fun unread() = records.records().filter { it.unread }.map { it.id }.toSet()
            relay.queue(pair, 5, info(8, child, thread), message(9, child))
            turn(client)
            checked("alertChildMessageQuiet", alerts.isEmpty() && unread() == before + id(9))
            relay.queue(pair, 6, Sealer.record("org.task", id(10), null, now, StrictJson.objectNode()))
            turn(client)
            checked("alertQuietTypes", alerts.isEmpty() && unread() == before + id(9))
            relay.queue(pair, 7, message(12, role = "user"))
            val own = turn(client)
            checked("alertUserQuiet", alerts.isEmpty() && own.fresh == setOf(id(12)) && chat(client).rows.last().id == id(12))
            checked("alertUserRead", unread() == before + id(9))
            relay.queue(pair, 8, Sealer.record("session.closed", id(11), thread, now, StrictJson.objectNode().put("request", id(21)).put("text", "")))
            turn(client)
            checked("alertClosed", alerts == listOf(key to "New message") && unread() == before + id(9) + id(11))
            alerts.clear()
            relay.queue(pair, 9, prompt(13, 22, "permission", child))
            turn(client)
            relay.queue(pair, 10, prompt(14, 23, "question", child))
            turn(client)
            checked("alertChildPrompt", alerts == listOf(Conversations.sessionKey(pair.pair, child) to "Subagent permission request", Conversations.sessionKey(pair.pair, child) to "Subagent question"))
            alerts.clear()
            relay.queue(pair, 10, message(15), mid = id(600))
            relay.queue(pair, 11, message(1))
            turn(client)
            checked("alertNoneForStale", alerts.isEmpty())
            relay.queue(pair, 12, message(16))
            relay.beforeResponse = { if (it == "DELETE") throw IOException("ack failed") }
            val failed = turn(client)
            checked("alertBeforeAckError", failed.error is IOException && alerts == listOf(key to "New message"))
        }
    }

    @Test fun alertSections() {
        val childKey = Conversations.sessionKey(pair.pair, child)
        val late = "a".repeat(32)
        val lateKey = Conversations.sessionKey(pair.pair, late)
        open().use { client ->
            listed(1, now - 1000, item(thread))
            turn(client)
            relay.queue(pair, 1, info(1, child, thread), prompt(2, 20, "permission", child))
            turn(client)
            val early = Conversations.group(client.history()).getValue(childKey)
            checked("alertEarlyChildPrompt", alerts == listOf(childKey to "Subagent permission request"))
            checked("alertEarlyChildOpen", early.state == "unknown" && early.requests().map { it.id } == listOf(id(2)) && early.parent == thread)
            alerts.clear()
            listed(2, now + 1000, item(thread))
            turn(client)
            relay.queue(pair, 2, info(3, late, thread), prompt(4, 21, "question", late))
            turn(client)
            val ended = Conversations.group(client.history()).getValue(lateKey)
            checked("alertEndedQuiet", alerts.isEmpty() && ended.state == "ended" && ended.requests().isEmpty())
            listed(3, now + 2000, item(thread), item(late, thread, listOf(id(21))))
            val reopened = refreshed(client)
            checked("alertReopened", alerts == listOf(lateKey to "Subagent question") && reopened.turn.fresh.isEmpty() &&
                Conversations.group(client.history()).getValue(lateKey).requests().map { it.id } == listOf(id(4)))
            alerts.clear()
            listed(4, now + 3000, item(thread), item(late, thread, listOf(id(21))))
            checked("alertReopenedOnce", turn(client).changed && alerts.isEmpty())
        }
    }

    @Test fun alertAfterReadFailure() {
        val late = "a".repeat(32)
        val lateKey = Conversations.sessionKey(pair.pair, late)
        open().use { client ->
            listed(1, now + 1000, item(thread))
            turn(client)
            relay.queue(pair, 1, info(1, late, thread), prompt(2, 21, "question", late))
            turn(client)
            val quiet = alerts.isEmpty() && chat(client, lateKey).requests().isEmpty()
            listed(2, now + 2000, item(thread), item(late, thread, listOf(id(21))))
            relay.beforeResponse = { if (it.startsWith("GET ?max")) throw IOException("read failed") }
            val failed = runCatching { refreshed(client) }.exceptionOrNull()
            relay.beforeResponse = {}
            val stored = alerts.isEmpty() && chat(client, lateKey).requests().map { it.id } == listOf(id(2))
            val later = refreshed(client)
            checked("alertAfterReadFailure", quiet && failed is IOException && stored && later.turn.changed && later.turn.fresh.isEmpty() &&
                later.snapshot?.history?.sessions?.get(pair.pair)?.sentAt == now + 2000 && alerts == listOf(lateKey to "Subagent question"))
            val idle = refreshed(client)
            checked("alertReadFailureOnce", !idle.turn.changed && idle.snapshot == null && alerts.size == 1)
        }
    }

    @Test fun alertSlotExpired() {
        open().use { client ->
            listed(1, now + 1000)
            turn(client)
            relay.queue(pair, 1, prompt(1, 20, "permission"), prompt(2, 21, "question"))
            turn(client)
            val ended = alerts.isEmpty() && chat(client).let { it.state == "ended" && it.requests().isEmpty() && it.rows.size == 2 }
            relay.section(pair, 1, "org", now, StrictJson.objectNode().put("later", true))
            turn(client)
            relay.slots.getValue(pair.receive.route).clear()
            val gone = refreshed(client)
            val kept = records.sections().single { it.name == "sessions" }
            checked("alertSlotExpired", ended && chat(client).let { it.state == "ended" && it.requests().isEmpty() } && alerts.isEmpty() && kept.slot == null && kept.slotId == null &&
                kept.raw == """{"items":[],"cut":0}""" && kept.sentAt == now + 1000)
            checked("sectionOtherGone", gone.turn.changed && records.sections().single { it.name == "org" } == StoredSection(pair.pair, "org", now, null, null, null))
            checked("sectionExpiredOnce", !turn(client).changed)
            relay.section(pair, 0, "org", now + 1, StrictJson.objectNode().put("later", false))
            val taken = turn(client)
            checked("sectionSlotTaken", taken.changed && chat(client).let { it.state == "ended" && it.requests().isEmpty() } && alerts.isEmpty() &&
                records.sections().map { Triple(it.name, it.slot, it.raw) }.toSet() == setOf(Triple("org", 0, """{"later":false}"""), Triple("sessions", null, """{"items":[],"cut":0}""")))
            listed(2, now + 2000, item(thread, open = listOf(id(21)), asOf = now + 1))
            turn(client)
            checked("sectionExpiredReplaced", chat(client).requests().map { it.id } == listOf(id(2)) && alerts == listOf(key to "Question") && records.sections().single { it.name == "sessions" }.slot == 0)
        }
    }

    @Test fun alertStored() {
        open().use { client ->
            listed(1, now + 1000)
            turn(client)
            relay.queue(pair, 1, prompt(1, 20, "permission"))
            turn(client)
            checked("alertEndedRootPrompt", alerts.isEmpty() && chat(client).let { it.state == "ended" && it.requests().isEmpty() } &&
                records.records().single().unread && records.alerted(pair.pair).isEmpty())
            client.markRead(pair.pair, setOf(id(1)))
            listed(2, now + 2000, item(thread, open = listOf(id(20))))
            relay.beforeResponse = { if (it.startsWith("GET ?max")) throw IOException("read failed") }
            check(runCatching { refreshed(client) }.exceptionOrNull() is IOException && alerts.isEmpty() && !records.records().single().unread)
            relay.beforeResponse = {}
        }
        known.clear()
        open().use { client ->
            val first = refreshed(client)
            val shown = first.snapshot?.let { Conversations.group(it.history).getValue(key) }
            checked("alertOpenedFirstTurn", !first.turn.changed && alerts == listOf(key to "Permission request") && shown?.requests()?.map { it.id } == listOf(id(1)))
            checked("alertOpenedUnread", shown != null && shown.rows.single().unread && InboxRefresh.keepAlert(shown) && records.alerted(pair.pair) == setOf(id(1)))
            alerts.clear()
            client.markRead(pair.pair, setOf(id(1)))
        }
        known.clear()
        open().use { client ->
            val first = refreshed(client)
            val open = first.snapshot?.let { Conversations.group(it.history).getValue(key).requests().map { row -> row.id } }
            listed(3, now + 3000, item(thread, open = listOf(id(20))))
            val listedAgain = turn(client)
            checked("alertRestartQuiet", open == listOf(id(1)) && listedAgain.changed && alerts.isEmpty() && !records.records().single().unread)
        }
    }

    @Test fun alertOpenedLater() {
        open().use { client ->
            listed(1, now + 1000)
            turn(client)
            relay.queue(pair, 1, prompt(1, 20, "permission"))
            val arrived = turn(client)
            val quiet = arrived.fresh == setOf(id(1)) && alerts.isEmpty() && chat(client).requests().isEmpty()
            listed(2, now + 2000, item(thread, open = listOf(id(20))))
            turn(client)
            checked("alertOpenedLaterOnce", quiet && alerts == listOf(key to "Permission request") && chat(client).requests().map { it.id } == listOf(id(1)))
            alerts.clear()
            relay.queue(pair, 2, prompt(2, 21, "question"), Sealer.record("session.closed", id(3), thread, now, StrictJson.objectNode().put("request", id(21)).put("text", "")))
            turn(client)
            checked("alertRootPromptClosedInBatch", alerts == listOf(key to "New message") && chat(client).requests().map { it.id } == listOf(id(1)))
        }
    }

    @Test fun alertClosedStays() {
        open().use { client ->
            listed(1, now - 1000, item(thread, open = listOf(id(20))))
            turn(client)
            relay.queue(pair, 1, prompt(1, 20, "permission"))
            turn(client)
            val opened = alerts == listOf(key to "Permission request") && chat(client).requests().map { it.id } == listOf(id(1)) && records.closed().isEmpty()
            alerts.clear()
            listed(2, now + 1000, item(thread, open = emptyList(), asOf = now + 1))
            turn(client)
            relay.queue(pair, 2, prompt(2, 21, "question"))
            turn(client)
            val closed = opened && alerts.isEmpty() && chat(client).requests().isEmpty()
            checked("promptClosureStored", closed && records.closed() == listOf(StoredClosure(pair.pair, thread, id(20)), StoredClosure(pair.pair, thread, id(21))))
            listed(3, now + 2000, item(thread, asOf = now + 2))
            val omitted = turn(client)
            checked("promptClosedOpenOmitted", closed && omitted.changed && chat(client).requests().isEmpty() && alerts.isEmpty())
            listed(4, now + 3000, cut = 1)
            val dropped = turn(client)
            checked("promptClosedItemDropped", closed && dropped.changed && chat(client).let { it.state == "unknown" && it.requests().isEmpty() } && alerts.isEmpty())
            relay.queue(pair, 3, prompt(3, 22, "question"))
            turn(client)
            checked("promptOpenAfterClosure", chat(client).requests().map { it.id } == listOf(id(3)) && alerts == listOf(key to "Question"))
        }
        open().use { client -> checked("promptClosureReloaded", chat(client).requests().map { it.id } == listOf(id(3)) && client.history().closed.size == 2) }
    }

    @Test fun snapshots() {
        open().use { client ->
            val before = client.snapshot()
            val reads = records.reads
            relay.queue(pair, 1, message(1))
            val changed = refreshed(client)
            checked("refreshOneRead", records.reads == reads + 1 && changed.snapshot?.history?.records?.map { it.id } == listOf(id(1)) && changed.snapshot?.pairs?.single()?.label == "Private label")
            val idle = refreshed(client)
            checked("refreshIdleNoRead", records.reads == reads + 1 && idle.snapshot == null && !idle.turn.changed)
            val after = client.snapshot()
            checked("snapshotOrder", before.order < changed.snapshot!!.order && changed.snapshot!!.order < after.order && before.history.records.isEmpty())
            val newest = Newest()
            checked("snapshotNewest", newest.offer(after) === after && newest.offer(before) === after && newest.offer(changed.snapshot!!) === after && newest.offer(client.snapshot()) !== after)
        }
    }

    @Test fun requestCount() {
        open().use { client ->
            client.addPair("Second", StrictJson.bytes(second.json()), null, true)
            for (count in listOf(0, 1, 5, 19)) {
                relay.requests.clear()
                for (machine in listOf(pair, second)) {
                    val start = records.inbound(machine.pair).seq
                    (1..count).forEach { relay.queue(machine, start + it, message((start + it).toInt() + if (machine === second) 1000 else 0), mid = id((start + it).toInt() + 5000)) }
                    val turn = client.poll(machine.pair, 8)
                    check(turn.fresh.size == count && turn.error == null)
                }
                println("requestCount machines=2 messages=$count requests=${relay.requests.size} ${relay.requests.groupingBy { it.substringBefore('?') }.eachCount()}")
                checked("requestCount$count", relay.requests.size == if (count == 0) 4 else 6)
            }
        }
    }

    private fun await(condition: () -> Boolean): Boolean {
        val end = System.nanoTime() + 5_000_000_000
        while (System.nanoTime() < end) { if (condition()) return true; Thread.sleep(5) }
        return condition()
    }

    @Test fun pollerRoutes() {
        val wanted = CopyOnWriteArrayList(listOf("a", "b"))
        val running = AtomicInteger(); val overlap = AtomicBoolean(); val turns = CopyOnWriteArrayList<String>()
        val busy = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        val poller = Poller({ wanted.toSet() }, { false }, { pair ->
            if (busy.put(pair, true) == true) overlap.set(true)
            running.incrementAndGet(); turns.add(pair); Thread.sleep(20); running.decrementAndGet(); busy[pair] = false
            true
        }, { _, _ -> }, idle = 10)
        poller.sync(); poller.sync()
        checked("pollerThreadPerPair", await { turns.count { it == "a" } >= 3 && turns.count { it == "b" } >= 3 } && poller.polling() == setOf("a", "b") &&
            Thread.getAllStackTraces().keys.count { it.name == "poll-a" } == 1)
        checked("pollerRouteExclusive", !overlap.get())
        wanted.remove("b")
        poller.sync()
        Thread.sleep(60)
        val after = turns.count { it == "b" }
        Thread.sleep(150)
        checked("pollerStopsRemoved", turns.count { it == "b" } == after && poller.polling() == setOf("a") && await { Thread.getAllStackTraces().keys.none { it.name == "poll-b" } })
        wanted.clear(); poller.sync()
        checked("pollerStopsAll", await { Thread.getAllStackTraces().keys.none { it.name.startsWith("poll-") } })
    }

    @Test fun pollerPauseAndBackoff() {
        val paused = AtomicBoolean(true); val turns = AtomicInteger()
        val wanted = CopyOnWriteArrayList(listOf("a"))
        val idle = Poller({ wanted.toSet() }, paused::get, { turns.incrementAndGet(); true }, { _, _ -> }, idle = 10)
        idle.sync()
        Thread.sleep(150)
        checked("pollerPaused", turns.get() == 0)
        paused.set(false)
        checked("pollerResumes", await { turns.get() > 0 })
        wanted.clear(); idle.sync()

        val times = CopyOnWriteArrayList<Long>(); val reports = CopyOnWriteArrayList<String>()
        val failing = AtomicBoolean(true)
        wanted.add("a")
        val poller = Poller({ wanted.toSet() }, { false }, { times.add(System.nanoTime()); if (failing.get() && times.size <= 5) throw IOException("offline"); false },
            { _, error -> reports.add(error?.message ?: "ok") }, firstDelay = 40, lastDelay = 150, idle = 10)
        poller.sync()
        check(await { times.size >= 7 })
        wanted.clear(); poller.sync()
        val gaps = times.zipWithNext { x, y -> (y - x) / 1_000_000 }
        println("pollerBackoff gaps=$gaps")
        checked("pollerBackoff", gaps[0] >= 40 && gaps[1] >= 80 && gaps[2] >= 150 && gaps[3] >= 150 && gaps[3] < 300 && gaps[1] < 150)
        checked("pollerBackoffReset", gaps[5] < 40 && reports.take(6) == listOf("offline", "offline", "offline", "offline", "offline", "ok"))

        val slow = CopyOnWriteArrayList<Long>()
        wanted.add("a")
        val waking = Poller({ wanted.toSet() }, { false }, { slow.add(System.nanoTime()); throw IOException("offline") }, { _, _ -> }, firstDelay = 60_000, idle = 10)
        waking.sync()
        check(await { slow.size == 1 })
        Thread.sleep(50)
        val before = slow.size
        waking.wake()
        checked("pollerWake", before == 1 && await { slow.size == 2 })
        wanted.clear(); waking.sync()
    }

    @Test fun pollerThrowable() {
        val wanted = CopyOnWriteArrayList(listOf("a"))
        val turns = AtomicInteger()
        val poller = Poller({ wanted.toSet() }, { false }, { if (turns.incrementAndGet() == 1) throw StackOverflowError("test error") else false }, { _, _ -> }, idle = 10)
        poller.sync()
        val left = await { poller.polling().isEmpty() } && turns.get() == 1
        Thread.sleep(50)
        val stopped = turns.get() == 1
        poller.sync()
        checked("pollerThrowable", left && stopped && poller.polling() == setOf("a") && await { turns.get() >= 3 })
        wanted.clear(); poller.sync()
    }

    @Test fun pollerIdleSpacing() {
        val times = CopyOnWriteArrayList<Long>()
        val wanted = CopyOnWriteArrayList(listOf("a"))
        val poller = Poller({ wanted.toSet() }, { false }, { times.add(System.nanoTime()); false }, { _, _ -> }, idle = 50)
        poller.sync()
        check(await { times.size >= 4 })
        wanted.clear(); poller.sync()
        checked("pollerIdleSpacing", times.zipWithNext { x, y -> (y - x) / 1_000_000 }.take(3).all { it >= 50 })
    }
}
