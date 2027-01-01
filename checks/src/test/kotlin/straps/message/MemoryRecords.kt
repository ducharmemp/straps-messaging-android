package straps.message

class MemoryRecords : RecordStore {
    private data class Tables(
        val records: LinkedHashMap<Pair<String, String>, StoredRecord> = linkedMapOf(), val threads: LinkedHashMap<Pair<String, String>, StoredThread> = linkedMapOf(),
        val sections: LinkedHashMap<Pair<String, String>, StoredSection> = linkedMapOf(), val parts: MutableMap<String, List<StreamPart>> = mutableMapOf(),
        val inbound: MutableMap<String, Inbound> = mutableMapOf(), var retained: Long = 0, val alerted: MutableSet<Pair<String, String>> = mutableSetOf(),
        val closed: MutableSet<StoredClosure> = sortedSetOf(compareBy({ it.pair }, { it.thread }, { it.request })), val skipped: MutableMap<String, Set<String>> = mutableMapOf()
    ) {
        fun clone() = Tables(LinkedHashMap(records), LinkedHashMap(threads), LinkedHashMap(sections), parts.toMutableMap(), inbound.toMutableMap(), retained, alerted.toMutableSet(),
            closed.toSortedSet(compareBy({ it.pair }, { it.thread }, { it.request })), skipped.toMutableMap())
    }
    private var tables = Tables()
    private var depth = 0
    var failing = false
    var failingInserts = false
    var missing = false
    var transactions = 0
    var reads = 0
    var sectionWrites = 0
    var skippedWrites = 0

    @Synchronized override fun open(create: Boolean) {
        check(create || !missing) { "record store missing" }
        missing = false
    }

    private fun <T> access(work: Tables.() -> T): T {
        check(!failing) { "record store failure" }
        return tables.work()
    }

    @Synchronized override fun <T> transaction(work: () -> T): T {
        if (depth > 0) return work()
        val before = access { clone() }
        depth++
        transactions++
        try { return work() } catch (error: Throwable) { tables = before; throw error } finally { depth-- }
    }

    @Synchronized override fun records() = access { reads++; records.values.toList() }
    @Synchronized override fun recordThreads(pair: String) = access { records.values.filter { it.pair == pair }.mapNotNull { it.thread }.toSet() }
    @Synchronized override fun insert(record: StoredRecord) = access {
        check(!failingInserts) { "record insert failure" }
        records.putIfAbsent(record.pair to record.id, record) == null
    }
    @Synchronized override fun markRead(pair: String, ids: Set<String>) = access {
        for (id in ids) records.computeIfPresent(pair to id) { _, row -> row.copy(unread = false) }
    }
    @Synchronized override fun markUnread(pair: String, ids: Set<String>) = access {
        for (id in ids) records.computeIfPresent(pair to id) { _, row -> row.copy(unread = true) }
    }
    @Synchronized override fun markAlerted(pair: String, id: String) = access { alerted.add(pair to id) }
    @Synchronized override fun deleteReceivedBefore(time: Long, kept: Set<Pair<String, String>>) = access {
        records.entries.removeIf { it.value.receivedAt < time && it.key !in kept }
        alerted.retainAll(records.keys)
        closed.removeIf { closure -> records.values.none { it.pair == closure.pair && it.thread == closure.thread } }; Unit
    }
    @Synchronized override fun closed() = access { closed.toList() }
    @Synchronized override fun close(closure: StoredClosure) = access { closed.add(closure); Unit }
    @Synchronized override fun skipped(pair: String) = access { skipped[pair].orEmpty() }
    @Synchronized override fun replaceSkipped(pair: String, ids: Set<String>) = access { skippedWrites++; skipped[pair] = ids }
    fun alerted(pair: String) = access { alerted.filter { it.first == pair }.map { it.second }.toSet() }
    @Synchronized override fun threads() = access { threads.values.toList() }
    @Synchronized override fun putThread(thread: StoredThread) = access { threads[thread.pair to thread.thread] = thread }
    @Synchronized override fun deleteThread(pair: String, thread: String) = access { threads.remove(pair to thread); Unit }
    @Synchronized override fun sections() = access { sections.values.toList() }
    @Synchronized override fun putSection(section: StoredSection) = access { sectionWrites++; sections[section.pair to section.name] = section }
    @Synchronized override fun parts(pair: String) = access { parts[pair].orEmpty() }
    @Synchronized override fun replaceParts(pair: String, parts: List<StreamPart>) = access { this.parts[pair] = parts }
    @Synchronized override fun inbound(pair: String) = access { inbound[pair] ?: Inbound(0, emptySet()) }
    @Synchronized override fun putInbound(pair: String, inbound: Inbound) = access { this.inbound[pair] = inbound }
    @Synchronized override fun pairs() = access {
        (records.keys.map { it.first } + threads.keys.map { it.first } + sections.keys.map { it.first } + parts.filterValues { it.isNotEmpty() }.keys + inbound.keys +
            alerted.map { it.first } + closed.map { it.pair } + skipped.filterValues { it.isNotEmpty() }.keys).toSet()
    }
    @Synchronized override fun deletePair(pair: String) = access {
        records.keys.removeIf { it.first == pair }; threads.keys.removeIf { it.first == pair }; sections.keys.removeIf { it.first == pair }
        parts.remove(pair); inbound.remove(pair); alerted.removeIf { it.first == pair }; closed.removeIf { it.pair == pair }; skipped.remove(pair); Unit
    }
    override var retained: Long
        @Synchronized get() = access { retained }
        @Synchronized set(value) = access { retained = value }
}
