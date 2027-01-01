package straps.message

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import kotlin.math.abs

private val threadPattern = Regex("[0-9a-f]{32}")
private fun member(node: ObjectNode, name: String): ObjectNode = node.get(name).also { require(it is ObjectNode) } as ObjectNode
private fun count(node: ObjectNode, name: String) = StrictJson.long(node, name, 0..Chunk.MAX_SENT_AT)
private fun text(node: ObjectNode, name: String, limit: Int) = StrictJson.string(node, name).also { require(StrictJson.utf8(it).size <= limit) }
private fun array(node: ObjectNode, name: String, sizes: IntRange): List<JsonNode> = node.get(name).let { list ->
    require(list != null && list.isArray && list.size() in sizes)
    list.toList()
}

data class MachineSystem(val os: String, val kernel: String, val arch: String, val cpu: String, val cores: Long, val memory: Long, val boot: Long) {
    companion object {
        private const val MAX_TEXT = 128

        fun parse(node: ObjectNode) = MachineSystem(text(node, "os", MAX_TEXT), text(node, "kernel", MAX_TEXT), text(node, "arch", MAX_TEXT), text(node, "cpu", MAX_TEXT),
            count(node, "cores"), count(node, "memory"), count(node, "boot"))
    }
}

data class MachineInfo(val host: String?, val system: MachineSystem?, val live: Boolean) {
    companion object {
        private const val MAX_HOST = 255
        val NONE = MachineInfo(null, null, false)

        fun parse(body: ObjectNode) = MachineInfo(runCatching { text(body, "host", MAX_HOST) }.getOrNull(),
            runCatching { MachineSystem.parse(member(body, "system")) }.getOrNull(), body.path("live").booleanValue())
    }
}

data class Usage(val used: Long, val total: Long) {
    companion object {
        fun parse(node: ObjectNode) = Usage(count(node, "used"), count(node, "total"))
    }
}

data class MachineProcess(val pid: Long, val name: String, val cpu: Long, val memory: Long)
data class SessionProcesses(val thread: String, val processes: List<MachineProcess>)

data class Sample(
    val at: Long, val cpu: Int, val cores: List<Int>, val load: List<Double>, val memory: Usage, val swap: Usage, val rx: Long, val tx: Long,
    val sessions: List<SessionProcesses>, val cut: Long
) {
    companion object {
        const val SECTION = "stats"
        const val MAX_CORES = 256
        const val MAX_PROCESSES = 20
        const val MAX_DIFFERENCE = 360_000L
        private const val MAX_NAME = 64

        private fun percent(value: JsonNode?): Int {
            require(value != null && value.isIntegralNumber && value.canConvertToInt() && value.intValue() in 0..100)
            return value.intValue()
        }

        private fun process(node: JsonNode): MachineProcess {
            require(node is ObjectNode)
            return MachineProcess(count(node, "pid"), text(node, "name", MAX_NAME), count(node, "cpu"), count(node, "memory"))
        }

        fun parse(body: ObjectNode): Sample {
            val load = array(body, "load", 3..3).map { value -> value.also { require(it.isNumber) }.doubleValue().also { require(it.isFinite() && it >= 0) } }
            val network = member(body, "network")
            val sessions = array(body, "sessions", 0..MAX_PROCESSES).map { item ->
                require(item is ObjectNode)
                SessionProcesses(StrictJson.string(item, "thread").also { require(threadPattern.matches(it)) }, array(item, "processes", 0..MAX_PROCESSES).map(::process))
            }
            require(sessions.sumOf { it.processes.size } <= MAX_PROCESSES)
            return Sample(count(body, "at"), percent(body.get("cpu")), array(body, "cores", 0..MAX_CORES).map(::percent), load, Usage.parse(member(body, "memory")),
                Usage.parse(member(body, "swap")), count(network, "rx"), count(network, "tx"), sessions, count(body, "cut"))
        }
    }
}

internal class StatsSlot {
    private var number: Int? = null
    private var id: String? = null
    private val seen = mutableSetOf<String>()
    private var sentAt: Long? = null
    private var held: Pair<String, Sample>? = null

    @Synchronized fun number() = number
    @Synchronized fun known(n: Int, mid: String) = mid in seen || number == n && id == mid

    @Synchronized fun offer(n: Int, mid: String, section: Section, now: Long): Sample? {
        if (number == n && id == mid) return held?.takeIf { it.first == mid }?.second
        seen.add(mid)
        val mark = sentAt
        val follows = mark == null || section.sentAt > mark || mark - now > EndpointClient.AHEAD_MS
        val sample = if (follows) runCatching { Sample.parse(section.body) }.getOrNull()?.takeIf { abs(it.at - now) <= Sample.MAX_DIFFERENCE } else null
        if (sample == null) return null
        number = n
        id = mid
        sentAt = section.sentAt
        held = mid to sample
        return sample
    }

    @Synchronized fun skip(n: Int, mid: String): Boolean {
        if (number != n) return false
        seen.add(mid)
        return true
    }

    @Synchronized fun release(n: Int) { if (number == n) clear() }
    @Synchronized fun retain(numbers: Set<Int>, ids: Set<String>) {
        if (number !in numbers) clear()
        seen.retainAll(ids)
    }

    private fun clear() {
        number = null
        id = null
        held = null
    }
}

enum class Watch { SENT, PENDING, UNKNOWN, UNSEEN, UNSUPPORTED, LIMIT, STOPPED }

internal class StatsRead(val mid: String?, val stats: Boolean, val sample: Sample?)

internal interface StatsRoute {
    fun number(): Int?
    fun list(): List<Pair<Int, String>>
    fun read(n: Int): StatsRead
}
