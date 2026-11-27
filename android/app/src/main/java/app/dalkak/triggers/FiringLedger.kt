package app.dalkak.triggers

import app.dalkak.engine.run.RunStatus
import app.dalkak.store.RunKind
import app.dalkak.store.atomicWrite
import app.dalkak.store.removeStaleTemporaries
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.logging.Logger
import org.json.JSONArray
import org.json.JSONObject

/** The ledger file could not be read (I/O error, permission): what it holds is unknown, which is not the same as empty or damaged. */
class LedgerReadException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * One alarm the app has promised to wait for, one per registration. [firingId] names the one firing this
 * slot waits for; the alarm set for the slot carries that id.
 */
data class AlarmSlot(
    val key: String,
    val macroId: String,
    val index: Int,
    val revision: String,
    val macroVersion: String,
    val typeId: String,
    val hour: Int,
    val minute: Int,
    val intervalMillis: Long,
    val dueMillis: Long,
    val firingId: String,
    val exact: Boolean,
) {
    /** The slot for the firing after this one. [exactNow] is whether an exact alarm can be set now. */
    fun after(nowMillis: Long, zone: ZoneId, exactNow: Boolean = exact, firing: String = newFiringId()): AlarmSlot {
        val next = if (typeId == "time.at") {
            TriggerTime.nextAt(Instant.ofEpochMilli(nowMillis), zone, hour, minute).toEpochMilli()
        } else nowMillis + intervalMillis
        return copy(dueMillis = next, firingId = firing, exact = typeId == "time.at" && exactNow)
    }

    companion object {
        fun newFiringId(): String = UUID.randomUUID().toString()

        fun of(reg: Registration, dueMillis: Long, exact: Boolean, firing: String = newFiringId()): AlarmSlot {
            val at = reg.spec as? TriggerSpec.At
            val every = reg.spec as? TriggerSpec.Every
            return AlarmSlot(
                reg.key, reg.macroId, reg.index, reg.revision, reg.macroVersion, reg.spec.typeId,
                at?.hour ?: 0, at?.minute ?: 0, every?.intervalMillis ?: 0L, dueMillis, firing, at != null && exact,
            )
        }

        fun firstDue(reg: Registration, nowMillis: Long, zone: ZoneId): Long = when (val spec = reg.spec) {
            is TriggerSpec.At -> TriggerTime.nextAt(Instant.ofEpochMilli(nowMillis), zone, spec.hour, spec.minute).toEpochMilli()
            is TriggerSpec.Every -> nowMillis + spec.intervalMillis
            else -> error("not an alarm trigger")
        }
    }
}

/** A firing moves one way only: arrived, queued, running, done. */
enum class Stage { ARRIVED, QUEUED, RUNNING, DONE }

/** What a firing came to, written with [Stage.DONE] so its record can be made again after a restart. */
data class Outcome(
    val kind: RunKind,
    val status: RunStatus,
    val startedAtMillis: Long,
    val endedAtMillis: Long,
    /** The start of the failure reason, or the whole sentence of a record the app writes itself. */
    val reason: String?,
)

/** A firing that was accepted and has not left the ledger yet. */
data class Firing(
    val id: String,
    val macroId: String,
    /** The macro's generation when the firing was accepted: a macro deleted and made again under the same id is another one. */
    val generation: Long,
    val macroVersion: String,
    val typeId: String,
    /** The trigger definition of an alarm firing; null for other triggers. */
    val revision: String?,
    val stage: Stage,
    val arrivedAtMillis: Long,
    /** The process that accepted it. A firing of another process is what a process that died left. */
    val session: String,
    val dueMillis: Long? = null,
    val yamlHash: String? = null,
    val outcome: Outcome? = null,
    /** The macro was deleted while this firing ran: it leaves without a record. */
    val orphaned: Boolean = false,
    /**
     * A boot firing of a macro whose file could not be read at that boot: whether it has a boot trigger is not
     * known. It waits; once the file can be read it is settled ("not started" if it is an enabled boot macro, gone otherwise).
     */
    val provisional: Boolean = false,
    /** The `source` of a `manual` trigger (`widget`, `tile`): where a one-tap run came from. Survives a restart, so a recovered firing still tells. */
    val source: String? = null,
)

/**
 * Everything the ledger holds, as one immutable value. The functions here are the transitions: each
 * returns the new state, or null when the transition is refused (a step back, a repeat, an unknown id).
 */
data class LedgerState(
    val slots: Map<String, AlarmSlot> = emptyMap(),
    val firings: Map<String, Firing> = emptyMap(),
    /** The device boot counter whose `boot.completed` firings were made; null before the first start. */
    val bootCount: Int? = null,
    val generations: Map<String, Long> = emptyMap(),
    /** When a damaged ledger file was put aside (shown by the status check for a day). */
    val damagedAtMillis: Long? = null,
    /**
     * Macros whose deletion has begun and not ended (id to the generation being deleted). Once written the mark
     * is final: the macro counts as deleted (not listed, no plan, its firings neither accepted nor started, its
     * records not written, the id not made again) and file and records are removed, tried again until they go.
     * The mark is cleared only by the transition that sees both gone ([forgetMacro]).
     */
    val deleting: Map<String, Long> = emptyMap(),
) {
    fun generation(macroId: String): Long = generations[macroId] ?: 0L

    /**
     * Adds a firing. Null when the id is already there (the existing one stays: one id never enters the
     * queue twice), when the macro has been deleted since the caller's plan was made (another generation), or
     * while its deletion is going on.
     */
    fun accept(firing: Firing): LedgerState? {
        require(ID.matches(firing.id) && MACRO_ID.matches(firing.macroId) && firing.macroId.length <= MAX_MACRO_ID) { "올바르지 않은 발동입니다." }
        if (firing.id in firings || firing.generation != generation(firing.macroId) || firing.macroId in deleting) return null
        require((firing.stage == Stage.DONE) == (firing.outcome != null)) { "끝난 발동만 결과를 가집니다." }
        return copy(firings = firings + (firing.id to firing))
    }

    /**
     * Moves a firing forward to [to] (not to [Stage.DONE]: see [finish]). Null for an absent id, a step back, a
     * repeat, or a macro whose deletion is going on. [macroVersion] and [yamlHash] are what is about to run.
     */
    fun advance(id: String, to: Stage, yamlHash: String? = null, macroVersion: String? = null): LedgerState? {
        require(to != Stage.DONE)
        val firing = firings[id] ?: return null
        // An orphaned firing is RUNNING already, and a deletion removes every firing that has not started while it
        // moves the generation on: the stage check alone refuses those. A deletion that has begun is checked here.
        if (firing.stage >= to || firing.macroId in deleting) return null
        return copy(firings = firings + (id to firing.copy(
            stage = to, yamlHash = yamlHash ?: firing.yamlHash, macroVersion = macroVersion ?: firing.macroVersion,
        )))
    }

    /**
     * Writes the firing's outcome. A firing whose macro was deleted while it ran leaves instead (no record).
     * Null for an absent id or one that is done already.
     */
    fun finish(id: String, outcome: Outcome): LedgerState? {
        val firing = firings[id] ?: return null
        if (firing.stage == Stage.DONE) return null
        if (firing.orphaned) return copy(firings = firings - id)
        return copy(firings = firings + (id to firing.copy(stage = Stage.DONE, outcome = outcome, provisional = false)))
    }

    /** The firing leaves: its record is on disk, or its macro is gone. */
    fun remove(id: String): LedgerState? = if (id in firings) copy(firings = firings - id) else null

    /** The first step of a deletion, and a final one: from now on the macro is deleted as far as everything else is concerned. */
    fun beginDeletion(macroId: String): LedgerState = copy(deleting = deleting + (macroId to generation(macroId)))

    /**
     * The last step of a deletion (file and records are gone): its slots and the firings that did not start
     * go, a firing that [session] is running stays until it ends (then leaves without a record), and the
     * macro's generation moves on. A running firing of another process is one a process that died left: nobody
     * will end it, so it goes too.
     */
    fun forgetMacro(macroId: String, session: String): LedgerState = copy(
        deleting = deleting - macroId,
        slots = slots.filterValues { it.macroId != macroId },
        firings = firings.mapNotNull { (id, firing) ->
            when {
                firing.macroId != macroId -> id to firing
                firing.stage == Stage.RUNNING && firing.session == session -> id to firing.copy(orphaned = true)
                else -> null
            }
        }.toMap(),
        generations = generations + (macroId to generation(macroId) + 1),
    )

    /**
     * At a start, with the macro folder known: the generations of macros that are not on disk any more go (the
     * table would otherwise grow with every deleted id). A new process has no plan from before a deletion, so
     * nothing can come back with the old generation.
     */
    fun pruneGenerations(liveMacroIds: Set<String>): LedgerState? {
        val kept = generations.filterKeys { it in liveMacroIds || it in deleting || firings.values.any { f -> f.macroId == it } }
        return if (kept.size == generations.size) null else copy(generations = kept)
    }

    companion object {
        val ID = Regex("[A-Za-z0-9-]{1,128}")
        val MACRO_ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")

        /** The record store's limit for a macro id: a firing it could not record is never accepted. */
        const val MAX_MACRO_ID = 64

        /**
         * At most this many firings are in the ledger. Firings that wait for the queue are limited per macro; what
         * can pile up is outcomes whose record cannot be written. Past this, new firings are refused and the user is told.
         */
        const val MAX_FIRINGS = 500
    }
}

/** The one file of the ledger. [read] returns null only when the file is confirmed absent and throws when it cannot be read. */
interface LedgerFile {
    fun read(): String?
    fun write(text: String)

    /** Moves a damaged file out of the way (one copy is kept). */
    fun putAside()

    /** When a damaged file was last put aside, as the disk still shows it (so the status check sees it after a restart too). */
    fun putAsideAtMillis(): Long? = null
}

class DiskLedgerFile(private val directory: File) : LedgerFile {
    private val file = File(directory, "ledger.json")
    private val broken = File(directory, "ledger.broken.json")

    init {
        // Nothing here may throw: a folder that cannot be made is found by the first read or write, which the
        // runtime turns into "held". The write makes the folder (atomicWrite).
        removeStaleTemporaries(directory)
    }

    override fun read(): String? {
        // notExists is true only when the file is known to be absent; a stat that fails is "unknown" and the read below throws.
        if (Files.notExists(file.toPath())) return null
        return try {
            file.readText(Charsets.UTF_8)
        } catch (failure: IOException) {
            throw LedgerReadException("발동 장부를 읽을 수 없습니다.", failure)
        }
    }

    override fun write(text: String) = atomicWrite(file, text)

    override fun putAside() {
        Files.move(file.toPath(), broken.toPath(), StandardCopyOption.REPLACE_EXISTING)
        // The move keeps the damaged file's own time; the time of putting it aside is what the status check shows.
        broken.setLastModified(System.currentTimeMillis())
    }

    override fun putAsideAtMillis(): Long? = broken.lastModified().takeIf { it > 0L }
}

/**
 * The firing ledger: alarm slots, the firings in progress and the boot counter, in one file. Every change is
 * one transaction ([transact]): under one lock the new state is made from the state in memory, the whole file
 * is replaced atomically, and only when that write succeeded does memory change. Memory is always what the disk
 * holds. The file is read once ([load]); until it could be read the state is unknown and nothing can change.
 */
class FiringLedger(private val file: LedgerFile, private val now: () -> Long = System::currentTimeMillis) {
    enum class Load {
        /** The state was known before this call. */
        KNOWN,

        /** Read now (or confirmed absent: an empty ledger). */
        LOADED,

        /** The file was read to the end and was not a valid ledger: it was put aside and an empty ledger started. */
        LOADED_AFTER_DAMAGE,

        /** The file could not be read, or a damaged file could not be put aside. */
        UNKNOWN,
    }

    private val lock = Any()

    @Volatile
    private var state: LedgerState? = null

    /** The state in memory (the same as on disk), or null while it is unknown. */
    fun current(): LedgerState? = state

    /** When a damaged ledger was last put aside: from the state, or from the file put aside when the state could not say. */
    fun damagedAtMillis(): Long? = listOfNotNull(state?.damagedAtMillis, runCatching { file.putAsideAtMillis() }.getOrNull()).maxOrNull()

    fun load(): Load = synchronized(lock) {
        if (state != null) return Load.KNOWN
        val text = try {
            file.read()
        } catch (failure: Exception) {
            // IOException and anything else the disk throws (a SecurityException for a folder): unknown, held.
            LOGGER.warning("발동 장부를 읽지 못했습니다(상태를 알 수 없음): ${failure.message}")
            return Load.UNKNOWN
        }
        if (text == null) {
            state = LedgerState()
            return Load.LOADED
        }
        val decoded = try {
            LedgerJson.decode(text)
        } catch (failure: Exception) {
            null
        }
        if (decoded != null) {
            state = decoded
            return Load.LOADED
        }
        LOGGER.warning("발동 장부가 망가져 따로 치워 둡니다.")
        try {
            file.putAside()
        } catch (failure: Exception) {
            // Not moved: the damaged file is still where the ledger is. Starting empty now would overwrite it later.
            LOGGER.warning("망가진 발동 장부를 치우지 못했습니다.")
            return Load.UNKNOWN
        }
        val fresh = LedgerState(damagedAtMillis = now())
        state = try {
            file.write(LedgerJson.encode(fresh))
            fresh
        } catch (failure: Exception) {
            // The file is gone, so an empty state is what the disk says; the damage is not kept beyond this process.
            LedgerState()
        }
        Load.LOADED_AFTER_DAMAGE
    }

    /**
     * One transition. [change] makes the new state and a result from the current one; it must not do anything
     * else. When the new state differs it is written; [afterCommit] then runs, still under the lock, with the
     * committed state (alarms are set there, so the last alarm set for a slot is always the one on disk).
     * Throws [LedgerReadException] while the state is unknown and [IOException] when the write fails; then
     * neither memory nor disk changed.
     */
    fun <T> transact(change: (LedgerState) -> Pair<LedgerState, T>, afterCommit: (LedgerState, T) -> Unit = { _, _ -> }): T =
        synchronized(lock) {
            val before = state ?: throw LedgerReadException("발동 장부를 아직 읽지 못했습니다.")
            val (after, result) = change(before)
            if (after != before) {
                file.write(LedgerJson.encode(after))
                state = after
            }
            afterCommit(after, result)
            result
        }

    private companion object {
        val LOGGER: Logger = Logger.getLogger(FiringLedger::class.java.name)
    }
}

/** The ledger file's format. Every field is checked on reading: a value out of range makes the whole file damaged. */
internal object LedgerJson {
    private const val VERSION = 1

    fun encode(state: LedgerState): String = JSONObject().apply {
        put("version", VERSION)
        put("bootCount", state.bootCount ?: JSONObject.NULL)
        put("damagedAt", state.damagedAtMillis ?: JSONObject.NULL)
        put("generations", JSONObject().apply { state.generations.toSortedMap().forEach { (id, n) -> put(id, n) } })
        put("deleting", JSONObject().apply { state.deleting.toSortedMap().forEach { (id, n) -> put(id, n) } })
        put("slots", JSONArray().apply { state.slots.values.sortedBy { it.key }.forEach { put(slot(it)) } })
        put("firings", JSONArray().apply { state.firings.values.sortedBy { it.arrivedAtMillis }.forEach { put(firing(it)) } })
    }.toString()

    private fun slot(slot: AlarmSlot) = JSONObject().apply {
        put("key", slot.key)
        put("macroId", slot.macroId)
        put("index", slot.index)
        put("revision", slot.revision)
        put("macroVersion", slot.macroVersion)
        put("typeId", slot.typeId)
        put("hour", slot.hour)
        put("minute", slot.minute)
        put("intervalMillis", slot.intervalMillis)
        put("dueMillis", slot.dueMillis)
        put("firingId", slot.firingId)
        put("exact", slot.exact)
    }

    private fun firing(firing: Firing) = JSONObject().apply {
        put("id", firing.id)
        put("macroId", firing.macroId)
        put("generation", firing.generation)
        put("macroVersion", firing.macroVersion)
        put("typeId", firing.typeId)
        put("revision", firing.revision ?: JSONObject.NULL)
        put("stage", firing.stage.name)
        put("arrivedAt", firing.arrivedAtMillis)
        put("session", firing.session)
        put("dueMillis", firing.dueMillis ?: JSONObject.NULL)
        put("yamlHash", firing.yamlHash ?: JSONObject.NULL)
        put("orphaned", firing.orphaned)
        put("provisional", firing.provisional)
        put("source", firing.source ?: JSONObject.NULL)
        put("outcome", firing.outcome?.let { outcome ->
            JSONObject().apply {
                put("kind", outcome.kind.name)
                put("status", outcome.status.name)
                put("startedAt", outcome.startedAtMillis)
                put("endedAt", outcome.endedAtMillis)
                put("reason", outcome.reason ?: JSONObject.NULL)
            }
        } ?: JSONObject.NULL)
    }

    fun decode(text: String): LedgerState {
        val json = JSONObject(text)
        check(json.getInt("version") == VERSION)
        val generations = json.getJSONObject("generations").let { map ->
            map.keys().asSequence().associateWith { id -> map.getLong(id).also { check(it >= 0) } }
        }
        generations.keys.forEach { check(LedgerState.MACRO_ID.matches(it)) }
        val deleting = json.getJSONObject("deleting").let { map ->
            map.keys().asSequence().associateWith { id -> map.getLong(id).also { check(it >= 0 && LedgerState.MACRO_ID.matches(id)) } }
        }
        val slots = json.getJSONArray("slots").objects().map(::readSlot)
        check(slots.map { it.key }.toSet().size == slots.size)
        val firings = json.getJSONArray("firings").objects().map(::readFiring)
        check(firings.map { it.id }.toSet().size == firings.size)
        return LedgerState(
            slots.associateBy { it.key },
            firings.associateBy { it.id },
            json.optNullableLong("bootCount")?.let { Math.toIntExact(it) },
            generations,
            json.optNullableLong("damagedAt"),
            deleting,
        )
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun JSONObject.optNullableLong(key: String): Long? = if (isNull(key)) null else getLong(key)

    private fun JSONObject.optNullableString(key: String): String? = if (isNull(key)) null else getString(key)

    private fun readSlot(json: JSONObject): AlarmSlot {
        val slot = AlarmSlot(
            json.getString("key"), json.getString("macroId"), json.getInt("index"), json.getString("revision"),
            json.getString("macroVersion"), json.getString("typeId"), json.getInt("hour"), json.getInt("minute"),
            json.getLong("intervalMillis"), json.getLong("dueMillis"), json.getString("firingId"), json.getBoolean("exact"),
        )
        check(LedgerState.MACRO_ID.matches(slot.macroId) && slot.index >= 0 && slot.key == "${slot.macroId}#${slot.index}")
        check(LedgerState.ID.matches(slot.firingId))
        when (slot.typeId) {
            "time.at" -> check(slot.hour in 0..23 && slot.minute in 0..59)
            "time.every" -> check(slot.intervalMillis >= MIN_EVERY_MILLIS && !slot.exact)
            else -> error("not an alarm slot")
        }
        return slot
    }

    private fun readFiring(json: JSONObject): Firing {
        val stage = Stage.valueOf(json.getString("stage"))
        val outcome = if (json.isNull("outcome")) null else json.getJSONObject("outcome").let { o ->
            Outcome(
                RunKind.valueOf(o.getString("kind")), RunStatus.valueOf(o.getString("status")),
                o.getLong("startedAt"), o.getLong("endedAt"), o.optNullableString("reason"),
            )
        }
        val firing = Firing(
            json.getString("id"), json.getString("macroId"), json.getLong("generation"), json.getString("macroVersion"),
            json.getString("typeId"), json.optNullableString("revision"), stage, json.getLong("arrivedAt"),
            json.getString("session"), json.optNullableLong("dueMillis"), json.optNullableString("yamlHash"), outcome,
            json.getBoolean("orphaned"), json.getBoolean("provisional"),
            // A ledger written before this field has none.
            json.optNullableString("source"),
        )
        check(firing.source == null || firing.source.length <= 32)
        check(LedgerState.ID.matches(firing.id) && LedgerState.MACRO_ID.matches(firing.macroId) && firing.generation >= 0)
        check((stage == Stage.DONE) == (outcome != null))
        check(!firing.orphaned || stage == Stage.RUNNING)
        check(!firing.provisional || stage == Stage.ARRIVED)
        return firing
    }
}
