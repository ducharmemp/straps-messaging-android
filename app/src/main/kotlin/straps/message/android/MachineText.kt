package straps.message.android

import straps.message.MachineProcess
import straps.message.MachineSystem
import straps.message.Sample
import straps.message.Usage
import java.util.Locale

internal object MachineText {
    private val units = listOf("KiB", "MiB", "GiB", "TiB", "PiB")

    fun bytes(count: Long): String {
        if (count < 1024) return "$count B"
        var value = count / 1024.0
        var unit = 0
        while (value >= 1023.95 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return String.format(Locale.ROOT, "%.1f %s", value, units[unit])
    }

    fun uptime(millis: Long): String? {
        if (millis < 0) return null
        val minutes = millis / 60_000
        val (days, hours) = minutes / 1440 to minutes / 60 % 24
        return when {
            days > 0 -> "Up $days d $hours h"
            hours > 0 -> "Up $hours h ${minutes % 60} min"
            else -> "Up $minutes min"
        }
    }

    fun shown(text: String) = StringBuilder().also { shown ->
        text.codePoints().forEach { shown.appendCodePoint(if (Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt()) 0xFFFD else it) }
    }.toString()

    fun identity(system: MachineSystem) = shown("${system.os} · ${system.kernel} · ${system.arch}")
    fun hardware(system: MachineSystem) = shown("${system.cpu} · ${system.cores} ${if (system.cores == 1L) "core" else "cores"} · ${bytes(system.memory)}")
    fun usage(name: String, usage: Usage) = if (usage.total == 0L) "$name none" else "$name ${bytes(usage.used)} of ${bytes(usage.total)}"
    fun percent(usage: Usage) = if (usage.total == 0L) 0 else (usage.used.toDouble() / usage.total * 100).toInt().coerceIn(0, 100)
    fun cores(cores: List<Int>) = "Use per core: " + cores.joinToString(", ") { "$it%" }
    fun load(load: List<Double>) = "Load " + load.joinToString(" · ") { String.format(Locale.ROOT, "%.2f", it) }
    fun network(sample: Sample) = "Network receive ${bytes(sample.rx)}/s · transmit ${bytes(sample.tx)}/s"
    fun process(process: MachineProcess) = "PID ${process.pid} · ${process.cpu}% · ${bytes(process.memory)}"
    fun cut(count: Long) = if (count == 1L) "1 more process not shown" else "$count more processes not shown"
    fun cpuHistory(samples: List<Sample>) = "CPU history, ${samples.size} samples: latest ${samples.last().cpu}%, highest ${samples.maxOf { it.cpu }}%"
    fun networkHistory(samples: List<Sample>) = "Network history, ${samples.size} samples: receive latest ${bytes(samples.last().rx)}/s, highest ${bytes(samples.maxOf { it.rx })}/s; " +
        "transmit latest ${bytes(samples.last().tx)}/s, highest ${bytes(samples.maxOf { it.tx })}/s"
}
