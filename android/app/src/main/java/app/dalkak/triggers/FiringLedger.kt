package app.dalkak.triggers

import app.dalkak.store.atomicWrite
import app.dalkak.store.removeStaleTemporaries
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.logging.Logger
import org.json.JSONArray
import org.json.JSONObject

/** A ledger file could not be read (I/O error, permission): what it holds is unknown, which is not the same as empty or damaged. */
class LedgerReadException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * One alarm the app has promised to wait for. It is on disk, one per registration, so a process that
 * knows nothing (a fresh start, a receiver woken by the alarm) can still say what the alarm was for
 * and when the next one is due. [firingId] names the one firing this slot is waiting for.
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

/** "This firing arrived." Written before anything else is done with a trigger. */
data class Arrival(
    val firingId: String,
    val macroId: String,
    val macroVersion: String,
    val typeId: String,
    /** The trigger definition the firing was made for; null for triggers that are not waited for by alarm. */
    val revision: String?,
    val arrivedAtMillis: Long,
    /** The firing never arrived: the app made this mark itself when it found the alarm overdue. */
    val missed: Boolean = false,
)

/** What [FiringLedger.arrive] did: [written] is false when [FiringLedger.arrive] was told to skip a firing that has a mark. */
data class ArriveResult(val written: Boolean, val next: AlarmSlot?)

/**
 * The disk side of the firing ledger: the alarm slots (what is waited for) and the arrival marks
 * (what arrived and has no final record yet). Reads and writes are atomic file replacements, so a
 * process that dies leaves either the old or the new content. Nothing here needs Android.
 */
class FiringLedger(
    private val directory: File,
    /** Test seam: runs right after an arrival mark is on disk, before the slot is moved. */
    private val afterMarkWritten: () -> Unit = {},
) {
    private val marksDirectory = File(directory, "arrived")
    private val scheduleFile = File(directory, "schedule.json")
    private val stateFile = File(directory, "state.json")

    init {
        if (!marksDirectory.isDirectory && !marksDirectory.mkdirs()) throw IOException("발동 장부 폴더를 만들 수 없습니다.")
        removeStaleTemporaries(directory)
        removeStaleTemporaries(marksDirectory)
    }

    // ---- slots --------------------------------------------------------------------------------

    @Synchronized
    fun slots(): Map<String, AlarmSlot> = readSlots()

    @Synchronized
    fun slot(key: String): AlarmSlot? = readSlots()[key]

    /** Changes the slots as one step: nothing else reads or writes them while [change] runs. */
    @Synchronized
    fun <T> updateSlots(change: (MutableMap<String, AlarmSlot>) -> T): T {
        val slots = readSlots().toMutableMap()
        val result = change(slots)
        writeSlots(slots)
        return result
    }

    // ---- arrivals -----------------------------------------------------------------------------

    /**
     * Records that a firing arrived and, when [advance] is given and the slot of [Arrival.firingId] is
     * still waiting for it, moves the slot to the next firing in the same step. Returns what was written and the new slot.
     */
    @Synchronized
    fun arrive(arrival: Arrival, advance: ((AlarmSlot) -> AlarmSlot)? = null, ifAbsent: Boolean = false): ArriveResult {
        if (ifAbsent && markMayExist(arrival.firingId)) return ArriveResult(false, null)
        atomicWrite(markFile(arrival.firingId), JSONObject().apply {
            put("firingId", arrival.firingId)
            put("macroId", arrival.macroId)
            put("macroVersion", arrival.macroVersion)
            put("typeId", arrival.typeId)
            put("revision", arrival.revision ?: JSONObject.NULL)
            put("arrivedAt", arrival.arrivedAtMillis)
            put("missed", arrival.missed)
        }.toString())
        afterMarkWritten()
        if (advance == null) return ArriveResult(true, null)
        val slots = readSlots().toMutableMap()
        val current = slots.values.firstOrNull { it.firingId == arrival.firingId } ?: return ArriveResult(true, null)
        val next = advance(current)
        slots[current.key] = next
        writeSlots(slots)
        return ArriveResult(true, next)
    }

    /** True only when the mark file is there. A stat that fails says nothing: see [markMayExist]. */
    @Synchronized
    fun hasMark(firingId: String): Boolean = markFile(firingId).isFile

    /** False only when the mark is confirmed absent: a mark that may be there ("unknown") counts as there. */
    @Synchronized
    fun markMayExist(firingId: String): Boolean = !Files.notExists(markFile(firingId).toPath())

    /**
     * The marks in three kinds: [marks] (read, valid), [corrupt] (read to the end and not a valid mark:
     * proven damage) and [unreadable] (the read failed: unknown). The ids of the last two are file names.
     */
    class MarkScan(val marks: List<Arrival>, val corrupt: List<File>, val unreadable: Set<String>)

    /** Throws [LedgerReadException] when the folder cannot be listed: then no mark is known. */
    @Synchronized
    fun scanMarks(): MarkScan {
        val files = marksDirectory.listFiles { f -> f.name.endsWith(".json") }
            ?: throw LedgerReadException("도착 표시 폴더를 읽을 수 없습니다.")
        val marks = mutableListOf<Arrival>()
        val corrupt = mutableListOf<File>()
        val unreadable = mutableSetOf<String>()
        for (file in files) {
            val text = try {
                file.readText(Charsets.UTF_8)
            } catch (failure: IOException) {
                LOGGER.warning("도착 표시를 읽지 못했습니다(상태를 알 수 없음): ${file.name}")
                unreadable += file.name.removeSuffix(".json")
                continue
            }
            try {
                val json = JSONObject(text)
                val mark = Arrival(
                    json.getString("firingId"), json.getString("macroId"), json.getString("macroVersion"),
                    json.getString("typeId"), if (json.isNull("revision")) null else json.getString("revision"),
                    json.getLong("arrivedAt"), json.optBoolean("missed", false),
                )
                if (file.name == "${mark.firingId}.json") marks += mark else corrupt += file
            } catch (failure: Exception) {
                corrupt += file
            }
        }
        return MarkScan(marks.sortedBy { it.arrivedAtMillis }, corrupt, unreadable)
    }

    fun marks(): List<Arrival> = scanMarks().marks

    /**
     * Removes mark files that were read to the end and are not valid marks (or whose name is not their
     * firing id): they can never be settled. A file that could not be read is NOT removed: it may be fine.
     * Returns how many were removed; each is logged and counted as ledger damage.
     */
    @Synchronized
    fun discardCorruptMarks(): Int {
        var removed = 0
        for (file in scanMarks().corrupt) {
            if (file.delete()) {
                LOGGER.warning("망가진 도착 표시를 치웠습니다: ${file.name}")
                noteDamage()
                removed++
            } else LOGGER.warning("망가진 도착 표시를 치우지 못했습니다: ${file.name}")
        }
        return removed
    }

    /** The arrival mark goes away once the firing has its final record. */
    @Synchronized
    fun resolve(firingId: String) {
        // deleteIfExists tells "was not there" from "could not delete"; File.exists() reads both as false.
        Files.deleteIfExists(markFile(firingId).toPath())
    }

    // ---- boot ---------------------------------------------------------------------------------

    /**
     * Called for every `BOOT_COMPLETED`. It is a real boot when the device's boot counter differs from
     * the last one seen; then the boot is pending until [finishBoot]. Android 15 also sends the
     * broadcast when a force-stopped app is opened again, with the same counter.
     */
    @Synchronized
    fun beginBoot(bootCount: Int?): Boolean {
        val state = readState()
        val seen = if (state.has("bootCount")) state.getInt("bootCount") else null
        if (bootCount == null || bootCount == seen) return false
        state.put("bootCount", bootCount)
        state.put("bootPending", bootCount)
        atomicWrite(stateFile, state.toString())
        return true
    }

    /** The boot counter of a device whose counter has never been seen (first start of the app). */
    @Synchronized
    fun rememberBootIfUnknown(bootCount: Int?) {
        val state = readState()
        if (bootCount == null || state.has("bootCount")) return
        state.put("bootCount", bootCount)
        atomicWrite(stateFile, state.toString())
    }

    /** The boot counter whose `boot.completed` firings have not all been made yet. */
    @Synchronized
    fun pendingBoot(): Int? = readState().let { if (it.has("bootPending")) it.getInt("bootPending") else null }

    @Synchronized
    fun finishBoot() {
        val state = readState()
        if (!state.has("bootPending")) return
        state.remove("bootPending")
        atomicWrite(stateFile, state.toString())
    }

    // ---- damage -------------------------------------------------------------------------------

    /** How many damaged ledger files were put aside at or after [sinceMillis] (the count is kept with the time of the last one). */
    @Synchronized
    fun damageSince(sinceMillis: Long): Int = readState().let { if (it.optLong("damageAt", 0L) >= sinceMillis) it.optInt("damageCount", 0) else 0 }

    /** True once per new damage: the caller tells the user. */
    @Synchronized
    fun takeDamageNotice(): Boolean {
        val state = readState()
        if (!state.optBoolean("damageNotice", false)) return false
        state.remove("damageNotice")
        return try {
            atomicWrite(stateFile, state.toString())
            true
        } catch (failure: IOException) {
            false
        }
    }

    /** Counts one damaged ledger file (and has the user told once). */
    @Synchronized
    fun recordDamage() = noteDamage()

    private fun noteDamage() {
        try {
            val state = readState()
            val last = state.optLong("damageAt", 0L)
            // A new burst starts a new count; the count is the damage of the last 24 hours.
            val now = System.currentTimeMillis()
            state.put("damageCount", if (now - last > DAY_MILLIS) 1 else state.optInt("damageCount", 0) + 1)
            state.put("damageAt", now)
            state.put("damageNotice", true)
            atomicWrite(stateFile, state.toString())
        } catch (failure: IOException) {
            LOGGER.warning("장부 손상을 적지 못했습니다.")
        }
    }

    // ---- files --------------------------------------------------------------------------------

    /**
     * The ledger state. An absent file is an empty state; a file that cannot be read is "unknown" and
     * throws [LedgerReadException]; a file read to the end that is not valid is damage: put aside, counted.
     */
    private fun readState(): JSONObject {
        if (Files.notExists(stateFile.toPath())) return JSONObject()
        val text = try {
            stateFile.readText(Charsets.UTF_8)
        } catch (failure: IOException) {
            throw LedgerReadException("장부 상태를 읽을 수 없습니다.", failure)
        }
        return try {
            JSONObject(text)
        } catch (failure: Exception) {
            LOGGER.warning("장부 상태가 망가져 따로 치워 둡니다.")
            putAside(stateFile, "state.broken.json")
            noteDamage()
            JSONObject()
        }
    }

    private fun putAside(file: File, name: String) {
        try {
            Files.move(file.toPath(), File(directory, name).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } catch (failure: IOException) {
            LOGGER.warning("망가진 장부 파일을 치우지 못했습니다: ${file.name}")
        }
    }

    private fun readSlots(): Map<String, AlarmSlot> {
        if (Files.notExists(scheduleFile.toPath())) return emptyMap()
        val text = try {
            scheduleFile.readText(Charsets.UTF_8)
        } catch (failure: IOException) {
            // Unknown, not damaged: nothing is moved or replaced, the caller must not act on a schedule it cannot see.
            throw LedgerReadException("알람 일정을 읽을 수 없습니다.", failure)
        }
        return try {
            val array = JSONArray(text)
            (0 until array.length()).map { array.getJSONObject(it) }.map { json ->
                AlarmSlot(
                    json.getString("key"), json.getString("macroId"), json.getInt("index"), json.getString("revision"),
                    json.getString("macroVersion"), json.getString("typeId"), json.getInt("hour"), json.getInt("minute"),
                    json.getLong("intervalMillis"), json.getLong("dueMillis"), json.getString("firingId"), json.getBoolean("exact"),
                )
            }.associateBy { it.key }
        } catch (failure: Exception) {
            // Read to the end and not a valid schedule: damage. It is put aside (one copy) and counted; the plan
            // builds the slots again. Firings that waited in it cannot be named, so the user is told in general.
            LOGGER.warning("알람 일정이 망가져 따로 치워 둡니다.")
            putAside(scheduleFile, "schedule.broken.json")
            noteDamage()
            emptyMap()
        }
    }

    private fun writeSlots(slots: Map<String, AlarmSlot>) {
        val array = JSONArray()
        slots.values.sortedBy { it.key }.forEach { slot ->
            array.put(JSONObject().apply {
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
            })
        }
        atomicWrite(scheduleFile, array.toString())
    }

    private fun markFile(firingId: String): File {
        require(ID.matches(firingId)) { "올바른 발동 id가 아닙니다." }
        return File(marksDirectory, "$firingId.json")
    }

    private companion object {
        val LOGGER: Logger = Logger.getLogger(FiringLedger::class.java.name)
        val ID = Regex("[A-Za-z0-9-]+")
        const val DAY_MILLIS = 24L * 3600_000L
    }
}
