package app.dalkak.outbox

import app.dalkak.triggers.LedgerState

/**
 * May the run [runId] of [macroId] still put a request in the queue? Only while the ledger knows the run as a live
 * firing of the macro's current generation: a macro whose deletion has begun, a run that the deletion cut off (the
 * firing is orphaned) and a run of an older generation of the id are all refused, and so is an unreadable ledger.
 */
fun admitsRun(state: LedgerState?, macroId: String, runId: String): Boolean {
    val firing = state?.firings?.get(runId) ?: return false
    return !firing.orphaned && firing.macroId == macroId && macroId !in state.deleting &&
        firing.generation == state.generation(macroId)
}
