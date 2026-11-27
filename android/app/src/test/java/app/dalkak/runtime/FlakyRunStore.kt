package app.dalkak.runtime

import app.dalkak.engine.run.RunRecord
import app.dalkak.store.RunKind
import app.dalkak.store.RunStore
import app.dalkak.store.SaveResult
import java.io.IOException

/** A [RunStore] whose writes (by record kind) and existence checks can be made to fail, for the cases of a sick disk. */
class FlakyRunStore(private val inner: RunStore) : RunStore by inner {
    @Volatile var failSaveKinds: Set<RunKind> = emptySet()
    @Volatile var failHas = false

    /** The next this many saves fail. */
    val failNextSaves = java.util.concurrent.atomic.AtomicInteger()

    /** Runs before each save (a test can hold one here). */
    @Volatile var beforeSave: (RunRecord) -> Unit = {}

    override fun saveIfAbsent(record: RunRecord, yamlHash: String?, kind: RunKind): SaveResult {
        beforeSave(record)
        if (kind in failSaveKinds || failNextSaves.getAndUpdate { maxOf(0, it - 1) } > 0) throw IOException("injected write failure")
        return inner.saveIfAbsent(record, yamlHash, kind)
    }

    @Volatile var failDelete = false

    override fun deleteMacro(macroId: String) {
        if (failDelete) throw IOException("injected delete failure")
        inner.deleteMacro(macroId)
    }

    override fun has(macroId: String, runId: String): Boolean {
        if (failHas) throw IOException("injected list failure")
        return inner.has(macroId, runId)
    }
}

/** A macro folder whose deletes can be made to fail. */
class FlakyMacros(private val inner: app.dalkak.store.MacroSource) : app.dalkak.store.MacroSource by inner {
    @Volatile var failDelete = false

    override fun delete(id: String): Boolean {
        if (failDelete && inner.idsOnDisk()?.contains(id) == true) throw IOException("injected delete failure")
        return inner.delete(id)
    }
}
