package app.dalkak.runtime

import app.dalkak.triggers.FiringLedger

/**
 * Everything that can still call a firing id back after its record is written: an arrival mark, a journal
 * entry, the current firing of an alarm slot, a pending boot. The record of such an id must not be pruned
 * by the 200-record limit: without it a restart would see "no record" and run the firing again.
 * [snapshot] throws when any of the sources cannot be read, and the pruning then waits.
 */
class RecoverySources(private val ledger: FiringLedger, private val journal: RunJournal) {
    fun snapshot(): (String) -> Boolean {
        val ids = HashSet<String>()
        val entries = journal.scan()
        ids += entries.entries.map { it.runId }
        ids += entries.unreadable
        ids += entries.corrupt
        val marks = ledger.scanMarks()
        ids += marks.marks.map { it.firingId }
        ids += marks.unreadable
        ids += marks.corrupt.map { it.name.removeSuffix(".json") }
        ledger.slots().values.forEach { ids += it.firingId }
        val pending = ledger.pendingBoot()
        return { id -> id in ids || (pending != null && id.startsWith("boot-$pending-")) }
    }
}
