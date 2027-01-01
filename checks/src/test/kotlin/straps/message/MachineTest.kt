package straps.message

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertTrue
import org.junit.Test
import straps.message.android.LiveMachine
import straps.message.android.LiveMachines
import straps.message.android.LiveStatus
import straps.message.android.LiveView
import straps.message.android.MachineText
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MachineTest {
    private fun checked(name: String, condition: Boolean) = assertTrue(name, if (System.getProperty("counterfactual") == name) !condition else condition)
    private val store = PairingTest.MemoryStore()
    private val records = MemoryRecords()
    private val relay = PairingTest().Mailboxes()
    private val a = Pairing("app", "https://relay.example", "1".repeat(32), Credentials("2".repeat(32), "3".repeat(64), "4".repeat(64)),
        Credentials("5".repeat(32), "6".repeat(64), "7".repeat(64)))
    private val thread = "f".repeat(32)
    private var clock = 1_800_000_000_000L
    private var elapsed = 1_000_000L
    private fun id(n: Int) = "%032x".format(n)
    private fun open() = EndpointClient(store, records, relay::connect) { clock }
    private fun reserved() = StrictJson.parse(store.snapshot!!)["pairs"][0]["reserved"].longValue()
    private fun json(text: String) = StrictJson.tree(text)
    private val system = """{"os":"NixOS 26.05","kernel":"6.18.65","arch":"x86_64","cpu":"Ryzen 9","cores":32,"memory":68719476736,"boot":1799990000000}"""
    private fun machineBody(live: Boolean = true) = json("""{"host":"rincewind","instances":[],"system":$system${if (live) ",\"live\":true" else ""}}""")
    private fun statsBody(cpu: Int = 23, sessions: String = """[{"thread":"$thread","processes":[{"pid":4242,"name":"cargo","cpu":312,"memory":1048576}]}]""", at: Long = clock) = json(
        """{"at":$at,"cpu":$cpu,"cores":[1,100],"load":[0.5,1,2.25],"memory":{"used":1024,"total":4096},"swap":{"used":0,"total":0},"network":{"rx":2048,"tx":10},"sessions":$sessions,"cut":3}""")
    private fun machine(live: Boolean = true, age: Long = 5) = relay.section(a, 1, "machine", clock, machineBody(live), age = age)
    private fun stats(n: Int, sentAt: Long, cpu: Int = 23, mid: String = id(50_000 + sentAt.toInt())) = relay.section(a, n, "stats", clock + sentAt, statsBody(cpu), mid = mid)
    private fun post(client: EndpointClient): Chunk {
        val mid = relay.requests.last { it.startsWith("POST /") }.substringAfter("POST /")
        return Codec.decodeChunk(Codec.key(a.send.key), Context(a.pair, a.send.route, mid, "app-to-editor"), relay.posted.getValue(a.send.route)).also { check(client.pairs().size == 1) }
    }
    private fun live(client: EndpointClient, send: (() -> Boolean) -> Watch = { client.watch(a.pair, it) }, failed: (Exception) -> Unit = {}) = LiveMachine(client.stats(a), send, { elapsed }, failed)
    private fun requests(work: () -> Unit): List<String> {
        relay.requests.clear()
        work()
        return relay.requests.toList()
    }

    init { open().use { it.addPair("A", StrictJson.bytes(a.json()), null, true) } }

    @Test fun machineRules() {
        val info = MachineInfo.parse(machineBody())
        checked("machineParsed", info == MachineInfo("rincewind", MachineSystem("NixOS 26.05", "6.18.65", "x86_64", "Ryzen 9", 32, 68719476736, 1799990000000), true))
        checked("machineNoSystem", MachineInfo.parse(json("""{"host":"old","instances":[]}""")) == MachineInfo("old", null, false))
        fun rejected(change: (ObjectNode) -> Unit) = MachineInfo.parse(machineBody().also { change(it["system"] as ObjectNode) }) == MachineInfo("rincewind", null, true)
        val cases = mapOf<String, (ObjectNode) -> Unit>("Missing" to { it.remove("kernel") }, "Long" to { it.put("cpu", "x".repeat(129)) }, "Number" to { it.put("os", 5) },
            "Cores" to { it.put("cores", "32") }, "Memory" to { it.put("memory", -1) }, "Boot" to { it.put("boot", 1.5) })
        for ((name, change) in cases) checked("machineRejects$name", rejected(change))
        checked("machineLimit", !rejected { it.put("cpu", "x".repeat(128)) })
        checked("machineLiveForm", !MachineInfo.parse(machineBody().put("live", "true")).live)
        checked("machineHostForm", MachineInfo.parse(machineBody().put("host", 5)).let { it.host == null && it.system != null })
        machine()
        open().use { client ->
            checked("machineEmpty", client.history().machines == mapOf(a.pair to MachineInfo.NONE))
            val turn = client.poll(a.pair, null)
            checked("machineHistory", turn.changed && client.history().machines == mapOf(a.pair to info))
        }
    }

    @Test fun statsRules() {
        val sample = Sample.parse(statsBody())
        checked("statsParsed", sample == Sample(1800000000000, 23, listOf(1, 100), listOf(0.5, 1.0, 2.25), Usage(1024, 4096), Usage(0, 0), 2048, 10,
            listOf(SessionProcesses(thread, listOf(MachineProcess(4242, "cargo", 312, 1048576)))), 3))
        checked("statsUnknownMember", Sample.parse(statsBody().put("later", true)) == sample)
        fun accepts(change: (ObjectNode) -> Unit) = runCatching { Sample.parse(statsBody().also(change)) }.isSuccess
        fun process(node: ObjectNode) = node["sessions"][0]["processes"][0] as ObjectNode
        fun fill(node: ObjectNode, count: Int) = node.putArray("cores").also { list -> repeat(count) { list.add(1) } }
        fun crowd(node: ObjectNode, count: Int) {
            val one = process(node).deepCopy()
            node.putArray("sessions").also { list ->
                repeat(2) { half -> list.addObject().put("thread", id(half)).putArray("processes").also { rows -> repeat(count / 2 + if (half == 0) count % 2 else 0) { rows.add(one) } } }
            }
        }
        checked("statsLimits", accepts { fill(it, 256) } && accepts { crowd(it, 20) } && accepts { process(it).put("name", "é".repeat(32)) } && accepts { it.put("cpu", 0) } && accepts { it.put("cpu", 100) })
        val members = listOf("at", "cpu", "cores", "load", "memory", "swap", "network", "sessions", "cut")
        for (name in members) {
            checked("statsRejects-missing-$name", !accepts { it.remove(name) })
            checked("statsRejects-text-$name", !accepts { it.put(name, "1") })
        }
        val cases = mapOf<String, (ObjectNode) -> Unit>("cpu-high" to { it.put("cpu", 101) }, "cpu-negative" to { it.put("cpu", -1) }, "cpu-fraction" to { it.put("cpu", 1.5) },
            "core-high" to { it.putArray("cores").add(101) }, "core-count" to { fill(it, 257) }, "load-count" to { it.putArray("load").add(1).add(2) },
            "load-negative" to { it.putArray("load").add(1).add(2).add(-1) }, "load-text" to { it.putArray("load").add(1).add(2).add("3") }, "memory-used" to { (it["memory"] as ObjectNode).remove("used") },
            "swap-total" to { (it["swap"] as ObjectNode).put("total", -1) }, "network-rx" to { (it["network"] as ObjectNode).put("rx", 0.5) }, "network-tx" to { (it["network"] as ObjectNode).remove("tx") },
            "thread" to { (it["sessions"][0] as ObjectNode).put("thread", "x") }, "processes" to { (it["sessions"][0] as ObjectNode).remove("processes") }, "pid" to { process(it).put("pid", "1") },
            "name" to { process(it).put("name", "é".repeat(33)) }, "process-cpu" to { process(it).put("cpu", -1) }, "process-memory" to { process(it).remove("memory") }, "process-count" to { crowd(it, 21) },
            "cut-negative" to { it.put("cut", -1) })
        for ((name, change) in cases) checked("statsRejects-$name", !accepts(change))
    }

    @Test fun text() {
        checked("machineBytes", listOf(0L, 1023, 1024, 1536, 1048575, 68719476736).map(MachineText::bytes) == listOf("0 B", "1023 B", "1.0 KiB", "1.5 KiB", "1.0 MiB", "64.0 GiB"))
        checked("machineUptime", listOf(59_000L, 3_660_000, 90_000_000).map(MachineText::uptime) == listOf("Up 0 min", "Up 1 h 1 min", "Up 1 d 1 h") && MachineText.uptime(-1) == null)
        checked("machineNameShown", MachineText.shown("a\n\u202eb é") == "a\uFFFD\uFFFDb é")
        checked("machineNameCodePoints", MachineText.shown("a\uDB40\uDC41\uD83D\uDE00") == "a\uFFFD\uD83D\uDE00")
        checked("machineUsage", MachineText.usage("Memory", Usage(1024, 2048)) == "Memory 1.0 KiB of 2.0 KiB" && MachineText.usage("Swap", Usage(0, 0)) == "Swap none")
        checked("machinePercent", MachineText.percent(Usage(1, 4)) == 25 && MachineText.percent(Usage(0, 0)) == 0 && MachineText.percent(Usage(9, 4)) == 100)
        val samples = listOf(Sample.parse(statsBody(80)), Sample.parse(statsBody(20)))
        checked("machineCpuHistory", MachineText.cpuHistory(samples) == "CPU history, 2 samples: latest 20%, highest 80%")
        checked("machineNetworkHistory", MachineText.networkHistory(samples) == "Network history, 2 samples: receive latest 2.0 KiB/s, highest 2.0 KiB/s; transmit latest 10 B/s, highest 10 B/s")
        checked("machineCoresText", MachineText.cores(listOf(1, 100)) == "Use per core: 1%, 100%")
        checked("machineCutText", MachineText.cut(1) == "1 more process not shown" && MachineText.cut(3) == "3 more processes not shown")
    }

    @Test fun watchGate() {
        open().use { client ->
            fun skipped(expected: Watch): Boolean {
                val before = reserved()
                return requests { check(client.watch(a.pair) { true } == expected) { "expected $expected" } }.isEmpty() && reserved() == before
            }
            checked("watchUnknown", skipped(Watch.UNKNOWN))
            machine(live = false)
            client.poll(a.pair, null)
            checked("watchUnsupported", skipped(Watch.UNSUPPORTED))
            clock += 1000
            machine()
            client.poll(a.pair, null)
            clock += 174_999
            checked("watchAgeLimit", client.watch(a.pair) { true } == Watch.SENT)
            clock += 1
            checked("watchUnseen", skipped(Watch.UNSEEN))
            clock -= 175_000
            relay.beforeResponse = { if (it.startsWith("POST")) throw IOException("offline") }
            runCatching { client.send(a.pair, "session.send", thread, StrictJson.objectNode().put("text", "waiting")) }
            relay.beforeResponse = {}
            checked("watchPending", client.pending(a.pair) != null && skipped(Watch.PENDING))
        }
        val full = StrictJson.parse(store.snapshot!!).also { (it["pairs"][0] as ObjectNode).put("reserved", Chunk.MAX_SEQ).remove("pending") }
        store.snapshot = StrictJson.bytes(full)
        open().use { client ->
            client.poll(a.pair, null)
            checked("watchLimit", client.watch(a.pair) { true } == Watch.LIMIT && reserved() == Chunk.MAX_SEQ)
        }
    }

    @Test fun watchSend() {
        machine()
        open().use { client ->
            client.poll(a.pair, null)
            var saved = 0L
            relay.beforeResponse = { if (it.startsWith("POST")) saved = reserved() }
            val sent = requests { client.watch(a.pair) { true } }
            checked("watchReservedFirst", sent.size == 1 && saved == 1L)
            val chunk = post(client)
            val record = Records.parse(chunk.data).single()
            checked("watchRecord", chunk.seq == 1L && chunk.sentAt == clock && chunk.part == 1 && chunk.total == 1 && record["type"].textValue() == "machine.watch" && !record.has("thread") &&
                record["body"] == StrictJson.objectNode() && record["at"].longValue() == clock)
            checked("watchNoRow", client.history().records.isEmpty() && client.pending(a.pair) == null)
            relay.beforeResponse = { if (it.startsWith("POST")) throw IOException("offline") }
            val error = runCatching { client.watch(a.pair) { true } }.exceptionOrNull()
            relay.beforeResponse = {}
            checked("watchFailure", error is IOException && reserved() == 2L && client.pending(a.pair) == null && client.history().records.isEmpty() && requests { client.retry() }.isEmpty())
            val started = CountDownLatch(1); val release = CountDownLatch(1); val first = AtomicBoolean(true)
            relay.beforeResponse = { if (it.startsWith("POST") && first.getAndSet(false)) { started.countDown(); check(release.await(10, SECONDS)) } }
            val hanging = FutureTask { client.watch(a.pair) { true } }
            Thread(hanging).start()
            check(started.await(10, SECONDS))
            val send = FutureTask { client.send(a.pair, "session.send", thread, StrictJson.objectNode().put("text", "during")) }
            Thread(send).start()
            val done = runCatching { send.get(5, SECONDS) }.isSuccess
            checked("watchUnlocked", done && !hanging.isDone && post(client).seq == 4L && client.pending(a.pair) == null && reserved() == 4L)
            release.countDown()
            check(hanging.get(10, SECONDS) == Watch.SENT)
            val sending = CountDownLatch(1); val finish = CountDownLatch(1); val active = AtomicBoolean(true)
            relay.beforeResponse = { if (it.startsWith("POST")) { sending.countDown(); check(finish.await(10, SECONDS)) } }
            val slow = FutureTask { client.send(a.pair, "session.send", thread, StrictJson.objectNode().put("text", "slow")) }
            Thread(slow).start()
            check(sending.await(10, SECONDS))
            val late = FutureTask { client.watch(a.pair, active::get) }
            val waiting = Thread(late).also { it.start() }
            check(await { waiting.state == Thread.State.BLOCKED })
            active.set(false)
            val posts = requests {
                finish.countDown()
                slow.get(10, SECONDS)
                late.get(10, SECONDS)
            }
            relay.beforeResponse = {}
            checked("watchStopped", late.get() == Watch.STOPPED && reserved() == 5L && posts.none { it.startsWith("POST") })
        }
        val client = open()
        client.poll(a.pair, null)
        store.failSaves = true
        val failures = mutableListOf<Exception>()
        val live = live(client, failed = failures::add)
        live.renew { true }
        checked("watchSaveReported", failures.singleOrNull() is StorageException)
        val note = live.view().note(null)
        live.renew { true }
        elapsed += 5000
        live.renew { true }
        val text = "Waiting for live data. The phone could not save its state. Free storage, then force stop Straps Messages in Android settings and reopen it."
        checked("watchSaveNote", note == text && live.view().note(null) == text)
        checked("watchSaveFailure", requests { runCatching { client.watch(a.pair) { true } } }.isEmpty() && runCatching { client.pairs() }.isFailure)
        client.close()
    }

    @Test fun pollStats() {
        machine()
        stats(4, 0)
        open().use { client ->
            client.poll(a.pair, null)
            checked("pollStatsKept", client.stats(a).number() == 4 && records.sections().map { it.name } == listOf("machine"))
            stats(4, 2000)
            val writes = records.sectionWrites to records.skippedWrites
            var turn: Turn? = null
            val read = requests { turn = client.poll(a.pair, null) }
            checked("pollStatsNoWrites", writes == records.sectionWrites to records.skippedWrites && records.skipped(a.pair).isEmpty())
            checked("pollStatsUnchanged", "GET /slots/4" in read && turn!!.let { !it.changed && it.error == null })
            checked("pollStatsNotReread", "GET /slots/4" !in requests { client.poll(a.pair, null) })
            stats(4, 1000)
            val older = requests { client.poll(a.pair, null) } + requests { client.poll(a.pair, null) }
            checked("pollStatsOlder", older.count { it == "GET /slots/4" } == 1 && client.stats(a).read(4).sample == null)
            relay.slots.getValue(a.receive.route)[4] = relay.Stored(id(901), "not-an-envelope", 0)
            val broken = requests { client.poll(a.pair, null) } + requests { client.poll(a.pair, null) }
            checked("pollStatsUndecodable", broken.count { it == "GET /slots/4" } == 1)
            checked("pollStatsRejectedNoWrites", writes == records.sectionWrites to records.skippedWrites)
            relay.section(a, 6, "notes", clock, StrictJson.objectNode().put("n", 1))
            relay.slots.getValue(a.receive.route).remove(4)
            client.poll(a.pair, null)
            checked("pollStatsReleased", client.stats(a).number() == null)
            val before = records.sectionWrites
            stats(6, 3000)
            val vacated = client.poll(a.pair, null)
            stats(6, 4000)
            val after = client.poll(a.pair, null)
            checked("pollStatsVacates", records.sectionWrites == before + 1 && records.sections().single { it.name == "notes" }.let { it.slot == null && it.raw == null } && vacated.changed && !after.changed)
            relay.section(a, 6, "notes", clock + 1, StrictJson.objectNode().put("n", 2))
            client.poll(a.pair, null)
            checked("pollStatsReplaced", client.stats(a).number() == null && records.sections().single { it.name == "notes" }.slot == 6)
            stats(6, 4500)
            client.stats(a).read(6)
            val known = requests { client.poll(a.pair, null) }
            checked("pollStatsVacatesKnown", "GET /slots/6" !in known && records.sections().single { it.name == "notes" }.slot == null)
            relay.slots.getValue(a.receive.route).remove(6)
            stats(7, 5000)
            client.poll(a.pair, null)
            check(client.stats(a).number() == 7)
            client.removePair(a.pair)
            checked("pollStatsPairRemoved", client.stats(a).number() == null)
        }
    }

    @Test fun sampleTime() {
        machine()
        fun put(sentAt: Long, cpu: Int, difference: Long) = relay.section(a, 4, "stats", clock + sentAt, statsBody(cpu, at = clock + difference), mid = id(50_000 + sentAt.toInt()))
        open().use { client ->
            val route = client.stats(a)
            fun read() = route.read(4).sample?.cpu
            put(1000, 1, -360_001)
            val old = read()
            put(2000, 2, -360_000)
            checked("statsOldDropped", old == null && read() == 2)
            put(9000, 3, 360_001)
            val ahead = read()
            put(3000, 4, 360_000)
            checked("statsAheadDropped", ahead == null && read() == 4)
            relay.slots.getValue(a.receive.route).remove(4)
            client.poll(a.pair, null)
            check(route.number() == null)
            put(2500, 5, 0)
            val older = read()
            put(3500, 6, 0)
            checked("statsMarkKept", older == null && read() == 6)
        }
    }

    @Test fun olderStatsSlotDoesNotReplaceNewer() {
        machine()
        stats(2, 10)
        stats(3, 9)
        open().use { client ->
            val writes = records.sectionWrites
            fun reads(n: Int, turns: Int = 3) = requests { repeat(turns) { client.poll(a.pair, null) } }.count { it == "GET /slots/$n" }
            client.poll(a.pair, null)
            val kept = client.stats(a).number()
            checked("slotNewerKept", kept == 2 && records.sectionWrites == writes + 1)
            checked("slotAcceptedOnce", reads(2) == 0)
            checked("slotOlderOnce", reads(3) == 0 && records.skipped(a.pair).isEmpty())
            val older = relay.slots.getValue(a.receive.route).remove(3)!!
            client.poll(a.pair, null)
            relay.slots.getValue(a.receive.route)[3] = older
            checked("slotOlderForgotten", reads(3) == 1)
            relay.section(a, 3, "stats", clock + 15, statsBody(at = clock - 360_001), mid = id(70_000))
            checked("slotDroppedOnce", requests { repeat(3) { client.poll(a.pair, null) } }.filter { it.startsWith("GET /slots/") } == listOf("GET /slots/3"))
            relay.slots.getValue(a.receive.route).remove(3)
            relay.slots.getValue(a.receive.route)[4] = older
            stats(2, 16)
            client.poll(a.pair, null)
            relay.slots.getValue(a.receive.route)[2] = relay.Stored(id(901), "not-an-envelope", 0)
            val reader = live(client)
            val searched = requests { repeat(5) { reader.read { true } } }
            checked("slotOlderNotFollowed", client.stats(a).number() == 2 && searched.count { it == "GET /slots/2" } == 1 && searched.count { it == "GET /slots/4" } == 1)
            stats(2, 7_200_001)
            client.poll(a.pair, null)
            stats(2, 20, cpu = 8)
            client.poll(a.pair, null)
            checked("slotFastClockReplaced", client.stats(a).read(2).sample?.cpu == 8)
            stats(2, 7_200_000)
            client.poll(a.pair, null)
            stats(2, 30, cpu = 9)
            client.poll(a.pair, null)
            checked("slotFastClockLimit", client.stats(a).read(2).sample == null)
        }
    }

    @Test fun readerMovesToNewerSlot() {
        machine()
        stats(2, 10)
        open().use { client ->
            val live = live(client)
            live.read { true }
            stats(4, 11, cpu = 7)
            client.poll(a.pair, null)
            checked("readerNewerSlot", requests { live.read { true } } == listOf("GET /slots/4"))
            checked("readerNewerSlotFirst", live.view().samples.isEmpty())
            stats(4, 12, cpu = 8)
            live.read { true }
            checked("readerNewerSlotSamples", live.view().samples.map { it.cpu } == listOf(8))
        }
    }

    @Test fun readerRecovers() {
        machine()
        stats(5, 0)
        open().use { client ->
            client.poll(a.pair, null)
            val live = live(client) { Watch.SENT }
            relay.slotStatus = 500
            relay.readStatus = 500
            repeat(5) { live.read { true } }
            val wait = live.read { true }
            relay.slotStatus = null
            relay.readStatus = null
            live.renew { true }
            elapsed += wait
            stats(5, wait, cpu = 1)
            elapsed += live.read { true }
            stats(5, wait + 2000, cpu = 2)
            live.read { true }
            checked("readerRecovers", wait < 58_000 && live.view().let { it.status == LiveStatus.LIVE && it.samples.map { s -> s.cpu } == listOf(2) })
        }
    }

    private fun recovery(outage: LongRange): Long? {
        val relay = PairingTest().Mailboxes()
        val start = elapsed
        val first = clock
        var published = 0L
        var count = 0
        var recovered: Long? = null
        EndpointClient(PairingTest.MemoryStore(), MemoryRecords(), relay::connect) { clock }.use { client ->
            client.addPair("A", StrictJson.bytes(a.json()), null, true)
            val live = live(client, {
                if (elapsed - start in outage) throw IOException("offline")
                published = elapsed - start + 60_000
                Watch.SENT
            })
            var read = 0L
            var renew = 0L
            for (time in 0L..200_000L step 100) {
                elapsed = start + time
                clock = first + time
                if (time % 2000 == 500L && time < published) relay.section(a, 5, "stats", clock, statsBody(), mid = id(90_000 + count++))
                relay.slotStatus = if (time in outage) 503 else null
                if (time >= renew) renew = time + live.renew { true }
                if (time >= read) read = time + live.read { true }
                if (time > outage.last && recovered == null && live.view().status == LiveStatus.LIVE) recovered = time - outage.last
            }
        }
        return recovered
    }

    @Test fun readerOutage() {
        val times = listOf(45_100L..82_000L, 45_100L..140_000L, 46_000L..86_000L, 48_000L..140_000L, 20_000L..110_000L).map(::recovery)
        checked("renewAfterOutage", times.all { it != null && it <= 60_000 })
    }

    @Test fun outageText() {
        open().use { client ->
            val sender = Sender { Watch.SENT }
            val live = live(client, sender)
            live.read { true }
            live.renew { true }
            relay.slotStatus = 500
            live.read { true }
            relay.slotStatus = null
            live.read { true }
            elapsed += 44_999
            live.renew { true }
            checked("renewFailedReadText", sender.count == 1 && live.view().let { it.status == LiveStatus.WAITING && it.note(null) == "Waiting for live data" })
            elapsed += 1
            live.renew { true }
            val sent = sender.count
            elapsed += 19_999
            val waiting = live.view().status
            elapsed += 1
            checked("renewAcceptedClearsFailure", sent == 2 && waiting == LiveStatus.WAITING && live.view().status == LiveStatus.SILENT)
        }
    }

    private fun stored(n: Int) = relay.slots.getValue(a.receive.route).getValue(n)

    @Test fun lateOlderSample() {
        machine()
        stats(3, 0)
        open().use { client ->
            client.poll(a.pair, null)
            val live = live(client)
            live.read { true }
            stats(3, 10, cpu = 2)
            val started = CountDownLatch(1); val release = CountDownLatch(1); val first = AtomicBoolean(true)
            relay.afterResponse = { if (it == "GET /slots/3" && first.getAndSet(false)) { started.countDown(); check(release.await(10, SECONDS)) } }
            val late = FutureTask { live.read { true } }
            Thread(late).start()
            check(started.await(10, SECONDS))
            stats(3, 20, cpu = 3)
            client.poll(a.pair, null)
            release.countDown()
            late.get(10, SECONDS)
            relay.afterResponse = {}
            checked("lateSampleNotShown", live.view().samples.isEmpty())
            live.read { true }
            checked("lateSampleKeepsNewer", live.view().let { it.status == LiveStatus.LIVE && it.samples.map { s -> s.cpu } == listOf(3) })
            stats(3, 30, cpu = 4)
            live.read { true }
            checked("lateSampleNext", live.view().samples.map { it.cpu } == listOf(3, 4))
        }
    }

    @Test fun alternatingSamples() {
        machine()
        stats(3, 0)
        open().use { client ->
            val live = live(client)
            live.read { true }
            val old = stored(3)
            stats(3, 10, cpu = 2)
            val current = stored(3)
            fun alternate() = repeat(3) {
                for (item in listOf(old, current)) {
                    relay.slots.getValue(a.receive.route)[3] = item
                    live.read { true }
                }
            }
            alternate()
            checked("alternatingOnce", live.view().samples.map { it.cpu } == listOf(2))
            stats(3, 20, cpu = 3)
            val baseline = stored(3)
            relay.readStatus = 500
            live.read { true }
            relay.readStatus = null
            live.read { true }
            relay.slots.getValue(a.receive.route)[3] = old
            live.read { true }
            relay.slots.getValue(a.receive.route)[3] = baseline
            live.read { true }
            checked("alternatingBaseline", live.view().samples.map { it.cpu } == listOf(2))
            relay.readStatus = 500
            live.read { true }
            relay.readStatus = null
            relay.slots.getValue(a.receive.route)[3] = old
            live.read { true }
            relay.slots.getValue(a.receive.route)[3] = baseline
            live.read { true }
            checked("alternatingAfterFailure", live.view().samples.map { it.cpu } == listOf(2))
            relay.slots.getValue(a.receive.route)[3] = relay.Stored(id(901), "not-an-envelope", 0)
            client.poll(a.pair, null)
            relay.slots.getValue(a.receive.route)[3] = baseline
            checked("undecodableKeepsSample", client.stats(a).read(3).sample?.cpu == 3)
        }
    }

    @Test fun lateStatsResponse() {
        machine()
        stats(5, 0)
        open().use { client ->
            client.poll(a.pair, null)
            val started = CountDownLatch(1); val release = CountDownLatch(1); val first = AtomicBoolean(true)
            relay.afterResponse = { if (it == "GET /slots/5" && first.getAndSet(false)) { started.countDown(); check(release.await(10, SECONDS)) } }
            val late = FutureTask { client.stats(a).read(5) }
            Thread(late).start()
            check(started.await(10, SECONDS))
            relay.slots.getValue(a.receive.route).remove(1)
            relay.section(a, 5, "machine", clock + 1, machineBody(), age = 5)
            client.poll(a.pair, null)
            check(records.sections().single { it.name == "machine" }.slot == 5)
            release.countDown()
            val read = late.get(10, SECONDS)
            relay.afterResponse = {}
            checked("lateNumberKept", read.stats && read.sample == null && client.stats(a).number() == null)
            relay.slots.getValue(a.receive.route)[5] = relay.Stored(id(901), "not-an-envelope", 0)
            client.poll(a.pair, null)
            checked("lateSectionKept", records.sections().single { it.name == "machine" }.slot == 5 && client.history().machines.getValue(a.pair).host == "rincewind")
        }
    }

    @Test fun lateAcceptedResponse() {
        machine()
        stats(3, 0)
        open().use { client ->
            client.poll(a.pair, null)
            stats(3, 10)
            val started = CountDownLatch(1); val release = CountDownLatch(1); val first = AtomicBoolean(true)
            relay.afterResponse = { if (it == "GET /slots/3" && first.getAndSet(false)) { started.countDown(); check(release.await(10, SECONDS)) } }
            val late = FutureTask { client.stats(a).read(3) }
            Thread(late).start()
            check(started.await(10, SECONDS))
            relay.slots.getValue(a.receive.route).remove(1)
            relay.section(a, 3, "machine", clock + 1, machineBody(), age = 5)
            client.poll(a.pair, null)
            release.countDown()
            check(late.get(10, SECONDS).sample != null && client.stats(a).number() == 3)
            relay.afterResponse = {}
            fun kept() = records.sections().single { it.name == "machine" }.slot == 3 && client.history().let { it.machines.getValue(a.pair).host == "rincewind" && a.pair in it.machineAge }
            client.poll(a.pair, null)
            val forgotten = client.stats(a).number() == null && kept()
            client.poll(a.pair, null)
            client.poll(a.pair, null)
            checked("lateSlotForgotten", forgotten && client.stats(a).number() == null && kept())
            relay.slots.getValue(a.receive.route)[3] = relay.Stored(id(901), "not-an-envelope", 5)
            client.poll(a.pair, null)
            client.poll(a.pair, null)
            checked("lateAcceptedSectionKept", kept())
            stats(3, 20)
            client.stats(a).read(3)
            client.poll(a.pair, null)
            checked("lateSlotStatsAgain", client.stats(a).number() == 3 && records.sections().single { it.name == "machine" }.slot == null)
        }
    }

    private fun lateDuringPoll(listedFirst: Boolean, name: String, replace: () -> Unit) {
        machine()
        stats(3, 0)
        open().use { client ->
            client.poll(a.pair, null)
            stats(3, 10)
            val started = CountDownLatch(1); val release = CountDownLatch(1); val reads = AtomicInteger()
            val late = FutureTask { client.stats(a).read(3) }
            relay.afterResponse = {
                if (it == "GET /slots" && listedFirst) replace()
                if (it == "GET /slots/3") when (reads.incrementAndGet()) {
                    1 -> { started.countDown(); check(release.await(10, SECONDS)) }
                    2 -> { release.countDown(); check(late.get(10, SECONDS).sample != null && client.stats(a).number() == 3) }
                }
            }
            Thread(late).start()
            check(started.await(10, SECONDS))
            if (!listedFirst) replace()
            client.poll(a.pair, null)
            check(reads.get() == 2)
            relay.afterResponse = {}
            fun kept() = client.stats(a).number() == null && records.sections().single { it.name == "machine" }.slot == 3 && client.history().machines.getValue(a.pair).host == "rincewind"
            checked(name, kept() && (1..3).all { client.poll(a.pair, null); kept() })
        }
    }
    private fun moveMachine(sentAt: Long) {
        relay.slots.getValue(a.receive.route).remove(1)
        relay.section(a, 3, "machine", clock + sentAt, machineBody(), age = 5)
    }

    @Test fun lateResponseDuringPoll() = lateDuringPoll(false, "latePollSectionKept") { moveMachine(1) }
    @Test fun lateResponseAfterListing() = lateDuringPoll(true, "latePollListedStatsKept") { moveMachine(1) }

    @Test fun lateResponseBeforeRejected() {
        relay.section(a, 3, "machine", clock, machineBody(), age = 5)
        open().use { client ->
            client.poll(a.pair, null)
            stats(3, 10)
            check(client.stats(a).read(3).sample != null)
            relay.slots.getValue(a.receive.route)[3] = relay.Stored(id(901), "not-an-envelope", 5)
            val kept = (1..3).all { client.poll(a.pair, null); records.sections().single { it.name == "machine" }.slot == 3 }
            checked("lateRejectedSectionKept", kept && client.stats(a).number() == null)
        }
    }

    @Test fun droppedSamples() {
        machine()
        relay.section(a, 2, "notes", clock, StrictJson.objectNode())
        fun put(n: Int, step: Int, at: Long) = relay.section(a, n, "stats", clock + step, statsBody(step, at = at), mid = id(80_000 + 16 * step + n))
        put(5, 1, clock - 360_001)
        put(6, 1, clock - 360_001)
        open().use { client ->
            val live = live(client)
            val first = requests { live.read { true } }
            checked("droppedFirstTurn", first == listOf("GET /slots", "GET /slots/1", "GET /slots/2", "GET /slots/5", "GET /slots/6"))
            val turns = (2..6).map { step ->
                put(5, step, clock - 360_001)
                requests { live.read { true } }
            }
            checked("droppedOneRequest", turns.all { it == listOf("GET /slots/5") })
            checked("droppedNoNumber", client.stats(a).number() == null && live.view().samples.isEmpty())
            val polls = (7..9).map { step ->
                put(5, step, clock - 360_001)
                requests { client.poll(a.pair, null) }.count { it == "GET /slots/5" }
            }
            checked("droppedPollOnce", polls == listOf(1, 1, 1))
            put(6, 10, clock)
            client.poll(a.pair, null)
            val moved = requests { live.read { true } }
            put(6, 11, clock)
            live.read { true }
            checked("droppedMovesToAccepted", moved == listOf("GET /slots/6") && live.view().samples.map { it.cpu } == listOf(11))
            put(5, 12, clock - 360_001)
            put(6, 12, clock)
            checked("droppedSkippedForAccepted", requests { live(EndpointClient(PairingTest.MemoryStore(store.snapshot), MemoryRecords(), relay::connect) { clock }).read { true } } ==
                listOf("GET /slots", "GET /slots/1", "GET /slots/2", "GET /slots/5", "GET /slots/6"))
        }
    }

    @Test fun readerFailure() {
        machine()
        stats(5, 0)
        open().use { client ->
            val live = live(client)
            live.read { true }
            stats(5, 1000, cpu = 1)
            live.read { true }
            relay.readStatus = 500
            live.read { true }
            relay.readStatus = null
            stats(5, 2000, cpu = 2)
            live.read { true }
            checked("readerFailureFirst", live.view().samples.map { it.cpu } == listOf(1))
            stats(5, 3000, cpu = 3)
            live.read { true }
            checked("readerFailureNext", live.view().samples.map { it.cpu } == listOf(1, 3))
            relay.slots.getValue(a.receive.route).remove(5)
            live.read { true }
            live.read { true }
            relay.slotStatus = 500
            live.read { true }
            relay.slotStatus = null
            stats(5, 4000, cpu = 4)
            live.read { true }
            checked("readerListingFailureFirst", live.view().samples.map { it.cpu } == listOf(1, 3))
        }
    }

    private class ListedRoute(var listed: List<Pair<Int, String>>) : StatsRoute {
        val reads = mutableListOf<Int>()
        override fun number(): Int? = null
        override fun list() = listed
        override fun read(n: Int): StatsRead { reads.add(n); return StatsRead(null, false, null) }
    }

    @Test fun readerStops() {
        val route = ListedRoute((1..4).map { it to "id$it" })
        val live = LiveMachine(route, { Watch.SENT })
        live.read { false }
        checked("readerStopsAfterList", route.reads.isEmpty())
        live.read { route.reads.size < 2 }
        checked("readerStopsBetweenSlots", route.reads == listOf(1, 2))
        live.read { true }
        checked("readerResumesSlots", route.reads == listOf(1, 2, 3, 4))
        route.listed = emptyList()
        live.read { true }
        route.listed = listOf(1 to "id1")
        live.read { true }
        checked("readerForgetsGone", route.reads == listOf(1, 2, 3, 4, 1))
    }

    @Test fun readerStoppedListing() {
        machine()
        relay.section(a, 2, "notes", clock, StrictJson.objectNode())
        stats(3, 0)
        open().use { client ->
            val live = live(client)
            live.read { false }
            live.read { true }
            checked("readerStoppedNotLive", live.view().samples.isEmpty() && client.stats(a).number() == 3)
        }
    }

    @Test fun olderAppStats() {
        machine()
        stats(4, 0)
        records.putSection(StoredSection(a.pair, "stats", clock - 1000, 4, id(900), "{}"))
        open().use { client ->
            client.poll(a.pair, null)
            stats(4, 2000)
            val before = records.sectionWrites
            client.poll(a.pair, null)
            checked("pollStatsStoredRow", records.sectionWrites == before && records.sections().single { it.name == "stats" } == StoredSection(a.pair, "stats", clock - 1000, null, null, null))
        }
    }

    @Test fun readerDiscovery() {
        machine()
        relay.section(a, 2, "notes", clock, StrictJson.objectNode())
        relay.slots.getValue(a.receive.route)[3] = relay.Stored(id(901), "not-an-envelope", 0)
        open().use { client ->
            val live = live(client)
            val writes = records.sectionWrites to records.skippedWrites
            val first = requests { check(live.read { true } == 2000L) }
            checked("readerLists", first == listOf("GET /slots", "GET /slots/1", "GET /slots/2", "GET /slots/3"))
            checked("readerOthersOnce", requests { live.read { true } } == listOf("GET /slots"))
            stats(5, 0)
            checked("readerDiscovers", requests { live.read { true } } == listOf("GET /slots", "GET /slots/5"))
            checked("readerFirstNew", live.view().let { it.status == LiveStatus.LIVE && it.samples.size == 1 })
            checked("readerFollows", requests { live.read { true } } == listOf("GET /slots/5"))
            checked("readerNoWrites", writes == records.sectionWrites to records.skippedWrites && records.sections().isEmpty())
            relay.section(a, 5, "notes", clock + 1, StrictJson.objectNode())
            check(client.stats(a).number() == 5)
            stats(6, 2000)
            val moved = requests { check(live.read { true } == 2000L) }
            checked("readerOtherReleased", client.stats(a).number() == null)
            checked("readerOtherName", moved == listOf("GET /slots/5") && requests { live.read { true } } == listOf("GET /slots", "GET /slots/6") && live.view().samples.size == 2)
            for ((status, sentAt) in listOf(204 to 4000L, 404 to 6000L)) {
                relay.readStatus = status
                val empty = requests { check(live.read { true } == 2000L) }
                relay.readStatus = null
                stats(6, sentAt)
                checked("readerEmpty$status", empty == listOf("GET /slots/6") && requests { live.read { true } } == listOf("GET /slots", "GET /slots/6"))
            }
            relay.slots.getValue(a.receive.route)[6] = relay.Stored(id(902), "not-an-envelope", 0)
            val broken = requests { check(live.read { true } == 2000L) }
            checked("readerUndecodable", broken == listOf("GET /slots/6") && requests { live.read { true } } == listOf("GET /slots") && "GET /slots/6" !in requests { client.poll(a.pair, null) })
            stats(6, 8000)
            live.read { true }
            checked("readerKnownSlot", requests { live(client).read { true } } == listOf("GET /slots/6"))
        }
    }

    @Test fun readerFreshness() {
        machine()
        stats(5, 0)
        open().use { client ->
            client.poll(a.pair, null)
            val live = live(client)
            live.read { true }
            live.read { true }
            checked("readerWaiting", live.view().let { it.status == LiveStatus.WAITING && it.samples.isEmpty() && it.note(null) == "Waiting for live data" })
            stats(5, 2000, cpu = 40)
            live.read { true }
            checked("readerLive", live.view().let { it.status == LiveStatus.LIVE && it.samples.map { s -> s.cpu } == listOf(40) && it.note(null) == "Live" })
            elapsed += 9_999
            live.read { true }
            val before = live.view().status
            elapsed += 1
            checked("readerStopped", before == LiveStatus.LIVE && live.view().let { it.status == LiveStatus.STOPPED && it.samples.size == 1 && it.note(null) == "Live data stopped" })
            relay.section(a, 5, "stats", clock + 3000, statsBody().put("cpu", 200), mid = id(60_001))
            live.read { true }
            checked("readerMalformed", live.view().let { it.status == LiveStatus.STOPPED && it.samples.size == 1 } && client.stats(a).number() == 5)
            stats(5, 1000, cpu = 50)
            live.read { true }
            checked("readerOlder", live.view().samples.map { it.cpu } == listOf(40))
            stats(5, 2000, cpu = 40)
            live.read { true }
            checked("readerReplay", live.view().let { it.status == LiveStatus.STOPPED && it.samples.size == 1 })
            stats(5, 4000, cpu = 60)
            client.poll(a.pair, null)
            live.read { true }
            checked("readerAfterPoll", live.view().let { it.status == LiveStatus.LIVE && it.samples.map { s -> s.cpu } == listOf(40, 60) })
            for (i in 1..70) {
                stats(5, 4000L + i * 2000, cpu = i)
                live.read { true }
            }
            checked("readerHistory", live.view().samples.map { it.cpu } == (11..70).toList())
        }
    }

    @Test fun readerBackoff() {
        machine()
        open().use { client ->
            val live = live(client)
            relay.slotStatus = 500
            val delays = (1..6).map { live.read { true } }
            checked("readerBackoff", delays == listOf(5_000L, 10_000, 20_000, 40_000, 40_000, 40_000))
            checked("readerErrorNote", live.view().note(null) == "Waiting for live data. The relay returned HTTP 500")
            relay.slotStatus = 401
            live.read { true }
            checked("readerNotApproved", live.view().note(null) == "Waiting for live data. Not approved on relay yet")
            relay.slotStatus = null
            val recovered = live.read { true }
            relay.slotStatus = 500
            checked("readerBackoffReset", recovered == 2_000L && live.read { true } == 5_000L)
        }
    }

    private class Sender(var result: () -> Watch) : (() -> Boolean) -> Watch {
        var count = 0
        override fun invoke(active: () -> Boolean): Watch { count++; return result() }
    }

    @Test fun renewal() {
        open().use { client ->
            stats(5, 0)
            val sender = Sender { Watch.UNSEEN }
            val live = live(client, sender)
            fun after(millis: Long): Int { elapsed += millis; live.renew { true }; return sender.count }
            live.read { true }
            checked("renewAtOnce", after(0) == 1)
            checked("renewRetrySkipped", after(4_999) == 1 && after(1) == 2)
            sender.result = { throw IOException("offline") }
            check(after(5_000) == 3)
            checked("renewRetryFailed", after(4_999) == 3 && after(1) == 4)
            checked("renewFailureNote", live.view().note(null) == "Waiting for live data. The relay did not answer")
            elapsed += 60_000
            checked("renewNotSilentUnsent", live.view().status == LiveStatus.WAITING)
            sender.result = { Watch.SENT }
            check(after(0) == 5)
            elapsed += 19_999
            val waiting = live.view().status
            elapsed += 1
            checked("renewSilentNote", waiting == LiveStatus.WAITING && live.view().let { it.status == LiveStatus.SILENT &&
                it.note(null) == "No live data yet. Restart Neovim on this machine, or check that this phone's clock is right." })
            checked("renewSilentInterval", after(25_000) == 5 && after(254_999) == 5 && after(1) == 6)
            checked("renewSilentStays", live.view().status == LiveStatus.SILENT)
            elapsed += 50_000
            stats(5, 2000)
            live.read { true }
            checked("renewSampleRestores", after(0) == 7)
            elapsed += 1
            stats(5, 4000)
            live.read { true }
            checked("renewInterval", after(44_998) == 7 && after(1) == 8)
            sender.result = { Watch.STOPPED }
            checked("renewStopped", after(300_000) == 9 && after(1_000) == 10 && live.view().note(null).startsWith("Live data stopped"))
            checked("renewReopened", live(client, sender).view().let { it.status == LiveStatus.WAITING && it.samples.isEmpty() })
        }
    }

    @Test fun notes() {
        fun note(blocked: Watch?, status: LiveStatus = LiveStatus.WAITING, unseen: String? = null, error: Exception? = null) = LiveView(status, emptyList(), blocked, error).note(unseen)
        checked("notePending", note(Watch.PENDING) == "Waiting for live data. A saved submission is pending for this machine. Retry it in Settings to get live data.")
        checked("noteUnsupported", note(Watch.UNSUPPORTED) == "Waiting for live data. The helper on this machine does not send live data. Update the helper and restart Neovim there.")
        checked("noteUnseen", note(Watch.UNSEEN, LiveStatus.STOPPED, "Editor not seen for 4 min") == "Live data stopped. Editor not seen for 4 min")
        checked("noteUnknown", note(Watch.UNKNOWN) == "Waiting for live data. No status from this machine yet")
        checked("noteLimit", note(Watch.LIMIT) == "Waiting for live data. This pair reached its send limit. Remove the machine and pair it again.")
        checked("noteBlockedFirst", note(Watch.UNKNOWN, error = RelayException(401)) == "Waiting for live data. No status from this machine yet")
        checked("noteLive", note(Watch.PENDING, LiveStatus.LIVE) == "Live")
        checked("noteSilentCause", note(null, LiveStatus.SILENT, error = RelayException(401)) == "Waiting for live data. Not approved on relay yet")
    }

    private fun await(condition: () -> Boolean): Boolean {
        val end = System.nanoTime() + 5_000_000_000
        while (System.nanoTime() < end) { if (condition()) return true; Thread.sleep(5) }
        return condition()
    }
    private fun running() = Thread.getAllStackTraces().keys.filter { it.name == "live-${a.pair}" || it.name == "watch-${a.pair}" }

    private class CountedRoute(val delay: Long = 0) : StatsRoute {
        val reads = AtomicInteger(); val running = AtomicInteger(); val overlap = AtomicBoolean()
        override fun number() = 0
        override fun list() = emptyList<Pair<Int, String>>()
        override fun read(n: Int): StatsRead {
            if (running.incrementAndGet() > 1) overlap.set(true)
            reads.incrementAndGet()
            try { Thread.sleep(delay) } finally { running.decrementAndGet() }
            return StatsRead(null, true, null)
        }
    }

    @Test fun threads() {
        val paused = AtomicBoolean(true)
        val release = CountDownLatch(1)
        val route = CountedRoute()
        var given: (() -> Boolean)? = null
        val machines = LiveMachines(paused::get) { LiveMachine(route, { active -> given = active; release.await(); Watch.SENT }) }
        machines.sync(listOf(a))
        Thread.sleep(200)
        checked("livePaused", route.reads.get() == 0 && running().size == 2)
        paused.set(false)
        checked("liveHangingWatch", await { route.reads.get() >= 2 } && release.count == 1L)
        machines.sync(listOf(a))
        checked("liveThreadsOnce", running().size == 2 && machines.view(a.pair) != null)
        val active = given!!
        val running = active()
        paused.set(true)
        checked("livePausedActive", running && !active())
        paused.set(false)
        machines.sync(emptyList())
        checked("liveStoppedActive", !active())
        release.countDown()
        val stopped = await { running().isEmpty() }
        val reads = route.reads.get()
        Thread.sleep(2_200)
        checked("liveStops", stopped && route.reads.get() == reads && machines.view(a.pair) == null)
        val slow = CountedRoute(300)
        val reopened = LiveMachines({ false }) { LiveMachine(slow, { Watch.SENT }) }
        reopened.sync(listOf(a))
        check(await { slow.running.get() == 1 })
        reopened.sync(emptyList())
        reopened.sync(listOf(a))
        checked("liveOneRequest", await { slow.reads.get() == 2 } && !slow.overlap.get())
        reopened.sync(emptyList())
        check(await { running().isEmpty() })
        val broken = AtomicBoolean(true)
        val later = CountedRoute()
        val restarted = LiveMachines({ false }) { LiveMachine(object : StatsRoute by later {
            override fun read(n: Int): StatsRead = if (broken.getAndSet(false)) throw AssertionError("expected by liveRunnerRestarted") else later.read(n)
        }, { Watch.SENT }) }
        restarted.sync(listOf(a))
        check(await { running().none { it.name.startsWith("live-") } })
        restarted.sync(listOf(a))
        checked("liveRunnerRestarted", await { later.reads.get() > 0 && running().size == 2 })
        restarted.sync(emptyList())
        check(await { running().isEmpty() })
    }
}
