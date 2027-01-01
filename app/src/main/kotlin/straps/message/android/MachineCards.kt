package straps.message.android

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.TextView
import straps.message.History
import straps.message.MachineInfo
import straps.message.Sample

internal class MachineCards(
    private val activity: Activity, dark: Boolean, private val surface: Int, private val ink: Int, private val muted: Int, private val track: Int,
    private val label: (String, Int, Int, Boolean) -> TextView
) {
    private val receive = Color.parseColor(if (dark) "#9C8CF0" else "#5142B6")
    private val transmit = Color.parseColor(if (dark) "#D9783B" else "#C2571A")
    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density + 0.5f).toInt()
    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun spaced(top: Int) = LayoutParams(-1, -2).apply { topMargin = dp(top) }
    private fun TextView.show(value: String?) {
        visibility = if (value == null) View.GONE else View.VISIBLE
        if (value != null && !value.contentEquals(text)) text = value
    }

    private inner class Line {
        val name = label("", 14, ink, false).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val detail = label("", 13, muted, false)
        val root = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(name, LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(detail)
        }
    }

    private inner class Card(pair: String) {
        private val name = label("", 18, ink, true)
        private val host = label("", 14, ink, false)
        private val identity = label("", 13, muted, false)
        private val hardware = label("", 13, muted, false)
        private val uptime = label("", 13, muted, false)
        private val seen = label("", 13, muted, false)
        private val note = label("Waiting for live data", 13, muted, true).apply { tag = "live:$pair" }
        private val metrics = column().apply { tag = "metrics:$pair"; visibility = View.GONE }
        private val cpu = heading()
        private val cpuMeter = meter("cpu:$pair")
        private val cores = CoresView(activity, track, receive).apply { tag = "cores:$pair" }.also { metrics.addView(it, spaced(6)) }
        private val cpuGraph = graph("cpu-history:$pair", listOf(receive), 8)
        private val memory = heading()
        private val memoryMeter = meter("memory:$pair")
        private val swap = heading()
        private val swapMeter = meter("swap:$pair")
        private val load = heading()
        private val network = heading()
        private val scale = label("", 13, muted, false).also { metrics.addView(it, spaced(2)) }
        private val legend = LinearLayout(activity).apply {
            key("Receive", receive)
            key("Transmit", transmit)
        }.also { metrics.addView(it, spaced(4)) }
        private val networkGraph = graph("network-history:$pair", listOf(receive, transmit), 4)
        private val processes = column().apply { tag = "processes:$pair" }.also { metrics.addView(it, spaced(12)) }
        private val lines = mutableListOf<Line>()
        private val cut = label("", 13, muted, false).apply { tag = "cut:$pair" }.also { metrics.addView(it, spaced(4)) }
        private var info = MachineInfo.NONE
        private var unseen: String? = null
        private var latest: Sample? = null
        val root = column().apply {
            tag = "machine:$pair"
            background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(18).toFloat() }
            setPadding(dp(14), dp(12), dp(14), dp(14))
            for (view in listOf(name, host, identity, hardware, uptime, seen)) addView(view)
            addView(note, spaced(6))
            addView(metrics)
        }

        private fun heading() = label("", 14, ink, false).also { metrics.addView(it, spaced(12)) }
        private fun meter(id: String) = MeterView(activity, track, receive).apply { tag = id }.also { metrics.addView(it, spaced(4)) }
        private fun graph(id: String, colors: List<Int>, top: Int) = GraphView(activity, track, colors).apply { tag = id }.also { metrics.addView(it, spaced(top)) }
        private fun LinearLayout.key(value: String, color: Int) {
            gravity = Gravity.CENTER_VERTICAL
            addView(View(activity).apply { setBackgroundColor(color) }, LayoutParams(dp(14), dp(3)))
            addView(label(value, 12, muted, false), LayoutParams(-2, -2).apply { marginStart = dp(6); marginEnd = dp(14) })
        }

        fun describe(title: String, next: MachineInfo, age: Long?) {
            info = next
            unseen = age?.let(Conversations::unseen)
            name.show(title)
            host.show(next.host?.let(MachineText::shown))
            identity.show(next.system?.let(MachineText::identity))
            hardware.show(next.system?.let(MachineText::hardware))
            seen.show(unseen)
            runtime()
        }

        private fun runtime() = uptime.show(info.system?.let { MachineText.uptime((latest?.at ?: System.currentTimeMillis()) - it.boot) })

        fun show(live: LiveView?, title: (String) -> String) {
            note.show(live?.note(unseen) ?: "Waiting for live data")
            val samples = live?.samples.orEmpty()
            metrics.visibility = if (samples.isEmpty()) View.GONE else View.VISIBLE
            metrics.alpha = if (live?.status == LiveStatus.LIVE) 1f else 0.55f
            val sample = samples.lastOrNull()
            latest = sample
            runtime()
            if (sample != null) measure(samples, sample, title)
        }

        private fun measure(samples: List<Sample>, sample: Sample, title: (String) -> String) {
            cpu.show("CPU ${sample.cpu}%")
            cpuMeter.show(sample.cpu, "CPU ${sample.cpu}%")
            cores.show(sample.cores, MachineText.cores(sample.cores))
            cpuGraph.show(listOf(samples.map { it.cpu.toLong() }), 100, MachineText.cpuHistory(samples))
            for ((text, bar, value) in listOf(Triple(memory, memoryMeter, "Memory" to sample.memory), Triple(swap, swapMeter, "Swap" to sample.swap))) {
                val description = MachineText.usage(value.first, value.second)
                text.show(description)
                bar.show(MachineText.percent(value.second), description)
                bar.visibility = if (value.second.total == 0L) View.GONE else View.VISIBLE
            }
            load.show(MachineText.load(sample.load))
            network.show(MachineText.network(sample))
            val highest = samples.maxOf { maxOf(it.rx, it.tx) }
            scale.show("Graph top ${MachineText.bytes(highest)}/s")
            networkGraph.show(listOf(samples.map { it.rx }, samples.map { it.tx }), maxOf(highest, 1), MachineText.networkHistory(samples))
            list(sample, title)
            cut.show(if (sample.cut == 0L) null else MachineText.cut(sample.cut))
        }

        private fun list(sample: Sample, title: (String) -> String) {
            val rows = sample.sessions.flatMap { session -> listOf(title(session.thread) to null) + session.processes.map { MachineText.shown(it.name) to MachineText.process(it) } }
                .ifEmpty { listOf("No processes from Straps sessions" to null) }
            while (lines.size < rows.size) lines.add(Line().also { processes.addView(it.root, spaced(4)) })
            lines.forEachIndexed { index, line ->
                val row = rows.getOrNull(index)
                line.root.visibility = if (row == null) View.GONE else View.VISIBLE
                if (row == null) return@forEachIndexed
                line.name.show(row.first)
                line.name.paint.isFakeBoldText = row.second == null
                line.detail.show(row.second)
            }
        }
    }

    private val cards = linkedMapOf<String, Card>()
    val root = column()

    fun update(history: History) {
        if (cards.keys.toList() != history.machines.keys.toList()) {
            cards.keys.retainAll(history.machines.keys)
            root.removeAllViews()
            for (pair in history.machines.keys) root.addView(cards.getOrPut(pair) { Card(pair) }.root, spaced(8))
            val ordered = history.machines.keys.associateWith { cards.getValue(it) }
            cards.clear()
            cards.putAll(ordered)
        }
        for ((pair, card) in cards) card.describe(history.labels[pair].orEmpty(), history.machines.getValue(pair), history.machineAge[pair])
    }

    fun show(live: (String) -> LiveView?, title: (String, String) -> String) {
        for ((pair, card) in cards) card.show(live(pair)) { title(pair, it) }
    }

    fun clear() {
        cards.clear()
        root.removeAllViews()
    }
}
