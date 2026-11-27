package app.dalkak.store

import app.dalkak.withoutHttpRequestPayloads
import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.StepRecord
import app.dalkak.engine.run.StepStatus
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.util.Locale
import java.util.logging.Logger

/**
 * Why a record exists. [NORMAL] records come from the engine. The others are written by the app when a
 * run did not complete the normal way, so a trigger that fired always leaves a trace.
 */
enum class RunKind {
    NORMAL,

    /** The process died while the run was waiting or running. */
    INTERRUPTED,

    /** The trigger fired but the macro could not be started (unreadable, invalid). */
    NOT_STARTED,

    /** The trigger fired but the macro's queue was full or the trigger came too often. */
    DROPPED,

    /** The run was due while the device was off. */
    MISSED,
}

/** What [RunStore.saveIfAbsent] did. */
enum class SaveResult { SAVED, ALREADY_EXISTED }

interface RunStore {
    fun save(record: RunRecord, yamlHash: String?, kind: RunKind = RunKind.NORMAL)

    /**
     * Saves the record only when the macro has no record with this run id, as one step: the last line of
     * defence for "one record per firing". The record already there is never replaced.
     */
    fun saveIfAbsent(record: RunRecord, yamlHash: String?, kind: RunKind = RunKind.NORMAL): SaveResult

    /** True when the macro has a record (of any kind) with this run id. */
    fun has(macroId: String, runId: String): Boolean
    fun listSummaries(macroId: String, limit: Int = 10): List<RunSummary>
    fun history(macroId: String, offset: Int, limit: Int): RunPage
    fun load(macroId: String, runId: String): StoredRun?
    fun countStartedBetween(macroId: String, start: Instant, end: Instant): Int
    fun deleteMacro(macroId: String)
    fun listSystemIssuesSince(macroId: String, since: Instant): List<RunSummary>
}

private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)

private fun readKind(json: JSONObject): RunKind =
    if (json.has("kind")) RunKind.valueOf(json.getString("kind").uppercase()) else RunKind.NORMAL

data class StoredRun(val record: RunRecord, val yamlHash: String?, val kind: RunKind = RunKind.NORMAL)
data class RunPage(val records: List<RunSummary>, val nextOffset: Int?)

data class RunSummary(
    val id: String,
    val macroId: String,
    val macroVersion: String,
    val triggerType: String,
    val startedAt: Instant,
    val endedAt: Instant,
    val status: RunStatus,
    val dryRun: Boolean,
    val failureReason: String?,
    val yamlHash: String?,
    val kind: RunKind = RunKind.NORMAL,
)

class JsonRunStore(
    private val directory: File,
    /**
     * Asked at every pruning: says whether a run id is still in the firing ledger (a firing whose record may be
     * written again after a restart). Such a record is never pruned. If this throws (the ledger is unknown),
     * nothing is pruned.
     */
    private val protect: () -> (String) -> Boolean = { { false } },
    private val pruneDelete: (File) -> Boolean = File::delete,
) : RunStore {
    init {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("실행 기록 폴더를 만들 수 없습니다.")
        removeStaleTemporaries(directory)
        directory.listFiles()?.filter(File::isDirectory)?.forEach { removeStaleTemporaries(it); reconcile(it) }
    }

    @Synchronized
    fun save(record: RunRecord) = save(record, null, RunKind.NORMAL)

    @Synchronized
    override fun save(record: RunRecord, yamlHash: String?, kind: RunKind) {
        val folder = folder(record.macroId)
        require(RUN_ID.matches(record.id)) { "올바른 실행 id가 아닙니다." }
        val file = File(folder, fileName(record))
        atomicWrite(file, RunRecordJson.encode(record, yamlHash, kind))
        writeSummary(file, record, yamlHash, kind)
        prune(folder, keep = file)
    }

    /**
     * The full record is the result. A summary that cannot be written does not take the record back (that
     * would turn a finished run into "interrupted"): it is written again at the next start ([reconcile]) or
     * when the history asks for it ([summaryFor]).
     */
    private fun writeSummary(file: File, record: RunRecord, yamlHash: String?, kind: RunKind) {
        try {
            atomicWrite(summaryFile(file), summaryJson(summary(record, yamlHash, kind)))
        } catch (failure: IOException) {
            LOGGER.warning("실행 기록 요약을 쓰지 못했습니다. 기록은 남깁니다: ${file.name}: ${failure.message}")
        }
    }

    @Synchronized
    override fun saveIfAbsent(record: RunRecord, yamlHash: String?, kind: RunKind): SaveResult {
        val folder = folder(record.macroId)
        require(RUN_ID.matches(record.id)) { "올바른 실행 id가 아닙니다." }
        // Every store object of this folder in the process takes the same lock: the check and the create are one step.
        synchronized(processLock(folder)) {
            if (hasIn(folder, record.id)) return SaveResult.ALREADY_EXISTED
            val file = File(folder, fileName(record))
            val text = RunRecordJson.encode(record, yamlHash, kind)
            if (!atomicCreate(file, text)) {
                // The name is taken, by something that is not a readable record of this id (hasIn said no): a half
                // written file of a crash is replaced, anything else (a folder) fails the save so it is tried again.
                if (!file.isFile || !file.delete() || !atomicCreate(file, text)) throw IOException("기록 파일 이름을 쓸 수 없습니다: ${file.name}")
            }
            writeSummary(file, record, yamlHash, kind)
            // The record just saved stays even when it is older than the newest 200: it is the proof that
            // this firing has its result. The next save's pruning is the one that may remove it.
            prune(folder, keep = file)
            return SaveResult.SAVED
        }
    }

    /** Throws [IOException] when the folder cannot be listed: "unknown" is never read as "none". */
    @Synchronized
    override fun has(macroId: String, runId: String): Boolean {
        require(RUN_ID.matches(runId)) { "올바른 실행 id가 아닙니다." }
        return hasIn(folder(macroId), runId)
    }

    /** A readable record file of [runId]. A file of that name that cannot be read is not a record. */
    private fun hasIn(folder: File, runId: String): Boolean {
        // Only a folder confirmed absent means "no record"; exists()/isFile read a failed stat as "not there".
        if (Files.notExists(folder.toPath())) return false
        // A name whose stat fails is read below, and that read failing is "unknown", not "absent": only a name proven
        // to be a folder is passed over (isFile would also pass over the ones it could not look at).
        val files = folder.listFiles { file -> FILE_NAME.matches(file.name) && !Files.isDirectory(file.toPath()) }
            ?: throw IOException("실행 기록 폴더를 읽을 수 없습니다.")
        return files.any { file ->
            FILE_NAME.matchEntire(file.name)?.groupValues?.get(4) == runId && readStrict(file)?.record?.id == runId
        }
    }

    @Synchronized
    fun list(macroId: String? = null): List<RunRecord> {
        val folders = if (macroId == null) directory.listFiles()?.filter(File::isDirectory).orEmpty() else listOf(folder(macroId))
        return folders.asSequence().flatMap { retainedFiles(it).asSequence() }
            .mapNotNull { file -> read(file)?.record }
            .sortedWith(compareByDescending<RunRecord> { it.startedAt }.thenByDescending { it.id })
            .toList()
    }

    @Synchronized
    override fun listSummaries(macroId: String, limit: Int): List<RunSummary> = history(macroId, 0, limit).records

    @Synchronized
    override fun history(macroId: String, offset: Int, limit: Int): RunPage {
        require(offset >= 0 && limit > 0)
        val folder = folder(macroId)
        val files = retainedFiles(folder).asReversed().drop(offset)
        return RunPage(
            files.take(limit).mapNotNull { summaryFor(it) },
            (offset + limit).takeIf { files.size > limit },
        )
    }

    @Synchronized
    override fun load(macroId: String, runId: String): StoredRun? {
        require(RUN_ID.matches(runId)) { "올바른 실행 id가 아닙니다." }
        return retainedFiles(folder(macroId)).firstOrNull { FILE_NAME.matchEntire(it.name)?.groupValues?.get(4) == runId }?.let(::read)
    }

    @Synchronized
    override fun countStartedBetween(macroId: String, start: Instant, end: Instant): Int {
        val startMillis = start.toEpochMilli()
        val endMillis = end.toEpochMilli()
        return retainedFiles(folder(macroId)).count { file ->
            val millis = file.name.substringBefore('.').toLongOrNull()
            // A record whose summary is missing (its write failed) still counts when the full record reads.
            millis != null && millis >= startMillis && millis < endMillis && (summaryFile(file).isFile || read(file) != null)
        }
    }

    @Synchronized
    fun listUnreviewedFailures(macroIds: Set<String>, reviewedIds: Set<String>): List<RunSummary> =
        macroIds.asSequence().flatMap { id ->
            retainedFiles(folder(id)).asReversed().asSequence()
                .filter { file -> FILE_NAME.matchEntire(file.name)?.groupValues?.get(3) == "F" }
                .filter { file -> FILE_NAME.matchEntire(file.name)?.groupValues?.get(4) !in reviewedIds }
                .take(10).mapNotNull { summaryFor(it) }
        }.filter { it.status == RunStatus.FAILED && it.id !in reviewedIds }
            .sortedWith(compareByDescending<RunSummary> { it.endedAt }.thenByDescending { it.id })
            .toList()

    /** Newest first. Reads only the small summary files, newest back to [since]. */
    @Synchronized
    override fun listSystemIssuesSince(macroId: String, since: Instant): List<RunSummary> {
        val sinceMillis = since.toEpochMilli()
        return retainedFiles(folder(macroId)).asReversed().asSequence()
            .takeWhile { (it.name.substringBefore('.').toLongOrNull() ?: 0L) >= sinceMillis }
            .mapNotNull { summaryFor(it) }
            .filter { it.kind != RunKind.NORMAL }
            .toList()
    }

    @Synchronized
    override fun deleteMacro(macroId: String) {
        val folder = folder(macroId)
        if (!folder.exists()) return
        folder.listFiles()?.forEach { file ->
            if (!file.delete()) throw IOException("실행 기록을 지울 수 없습니다.")
        }
        if (!folder.delete()) throw IOException("실행 기록 폴더를 지울 수 없습니다.")
    }

    @Synchronized
    fun deleteOrphans(liveMacroIds: Set<String>) {
        directory.listFiles()?.filter(File::isDirectory)?.forEach { folder ->
            if (folder.name !in liveMacroIds && folder.name.length <= 64 && MACRO_ID.matches(folder.name)) {
                try { deleteMacro(folder.name) } catch (failure: IOException) {
                    LOGGER.warning("삭제된 매크로의 실행 기록 정리에 실패했습니다: ${folder.name}: ${failure.message}")
                }
            }
        }
    }

    private fun folder(id: String): File {
        require(id.length <= 64 && MACRO_ID.matches(id)) { "올바른 매크로 id가 아닙니다." }
        return File(directory, id)
    }

    private fun reconcile(folder: File) {
        folder.listFiles { file -> file.isFile && file.extension == "json" && !file.name.endsWith(".summary.json") }
            ?.forEach { file ->
                try {
                    if (!FILE_NAME.matches(file.name)) {
                        val stored = read(file) ?: return@forEach
                        if (file.name != "${stored.record.id}.json") return@forEach
                        val safe = stored.record.withoutHttpRequestPayloads()
                        val migrated = File(folder, fileName(safe))
                        atomicWrite(file, RunRecordJson.encode(safe, stored.yamlHash, stored.kind))
                        atomicWrite(migrated, RunRecordJson.encode(safe, stored.yamlHash, stored.kind))
                        atomicWrite(summaryFile(migrated), summaryJson(summary(safe, stored.yamlHash, stored.kind)))
                        if (!file.delete()) LOGGER.warning("기존 실행 기록 정리에 실패했습니다: ${file.name}")
                    } else if (!summaryFile(file).isFile) {
                        read(file)?.let { stored ->
                            val safe = stored.record.withoutHttpRequestPayloads()
                            atomicWrite(file, RunRecordJson.encode(safe, stored.yamlHash, stored.kind))
                            atomicWrite(summaryFile(file), summaryJson(summary(safe, stored.yamlHash, stored.kind)))
                        }
                    }
                } catch (failure: IOException) {
                    LOGGER.warning("실행 기록 복구를 다음 시작에 다시 시도합니다: ${file.name}: ${failure.message}")
                }
            }
        prune(folder)
    }

    private fun prune(folder: File, keep: File? = null) {
        val old = recordFiles(folder).asReversed().drop(200).filter { it != keep }
        if (old.isEmpty()) {
            pruneSidecars(folder)
            return
        }
        val recoverable = try {
            protect()
        } catch (failure: Exception) {
            LOGGER.warning("복구 원천을 알 수 없어 오래된 기록 정리를 미룹니다: ${failure.javaClass.simpleName}")
            return
        }
        old.filter { it != keep && FILE_NAME.matchEntire(it.name)?.groupValues?.get(4)?.let(recoverable) != true }.forEach { file ->
            if (pruneDelete(file)) {
                if (!pruneDelete(summaryFile(file)) && summaryFile(file).exists())
                    LOGGER.warning("오래된 실행 기록 요약을 지울 수 없습니다: ${file.name}")
            } else LOGGER.warning("오래된 실행 기록을 지울 수 없습니다: ${file.name}")
        }
        pruneSidecars(folder)
    }

    /** Summaries whose record is gone (they are rebuilt from a record, never the other way round). */
    private fun pruneSidecars(folder: File) {
        folder.listFiles { file -> file.isFile && file.name.endsWith(".summary.json") }?.forEach { sidecar ->
            val record = File(folder, sidecar.name.removeSuffix(".summary.json") + ".json")
            if (FILE_NAME.matches(record.name) && Files.notExists(record.toPath()) && !pruneDelete(sidecar))
                LOGGER.warning("남은 실행 기록 요약을 지울 수 없습니다: ${sidecar.name}")
        }
        pruneDeliveries(folder)
    }

    /**
     * Delivery results (`<run id>.<delivery id>.delivery.json`) of runs whose record is gone. A run still in the
     * ledger, or a result less than a day old, stays: the record of a long run is written after its deliveries.
     */
    private fun pruneDeliveries(folder: File) {
        val deliveries = folder.listFiles { file -> file.isFile && file.name.endsWith(".delivery.json") }.orEmpty()
        if (deliveries.isEmpty()) return
        val runIds = recordFiles(folder).mapNotNull { FILE_NAME.matchEntire(it.name)?.groupValues?.get(4) }.toSet()
        val now = System.currentTimeMillis()
        val orphans = deliveries.filter { it.name.substringBefore('.') !in runIds && now - it.lastModified() > 24L * 3_600_000L }
        if (orphans.isEmpty()) return
        val recoverable = try {
            protect()
        } catch (failure: Exception) {
            return
        }
        orphans.filter { !recoverable(it.name.substringBefore('.')) }.forEach { file ->
            if (!pruneDelete(file)) LOGGER.warning("오래된 전송 결과를 지울 수 없습니다: ${file.name}")
        }
    }

    private fun recordFiles(folder: File): List<File> = folder.listFiles { file ->
        file.isFile && FILE_NAME.matches(file.name)
    }?.sortedBy { it.name } ?: emptyList()

    private fun retainedFiles(folder: File): List<File> = recordFiles(folder).takeLast(200)

    private fun fileName(record: RunRecord): String = fileName(record.startedAt, record.status, record.id)

    private fun fileName(startedAt: Instant, status: RunStatus, id: String): String =
        String.format(Locale.US, "%019d.%06d-%s-%s.json", startedAt.toEpochMilli(),
            startedAt.nano % 1_000_000,
            when (status) {
                RunStatus.SUCCESS -> 'S'
                RunStatus.FAILED -> 'F'
                RunStatus.SKIPPED -> 'K'
                RunStatus.CANCELLED -> 'C'
            }, id)

    private fun summaryFile(file: File) = File(file.parentFile, file.name.removeSuffix(".json") + ".summary.json")

    private fun summary(record: RunRecord, yamlHash: String?, kind: RunKind) = RunSummary(
        record.id, record.macroId, record.macroVersion, record.triggerType,
        record.startedAt, record.endedAt, record.status, record.dryRun,
        if (record.status == RunStatus.FAILED) record.errorMessage
            ?: record.steps.lastOrNull { it.errorMessage != null }?.errorMessage
            ?: record.steps.lastOrNull { it.attemptErrors.isNotEmpty() }?.attemptErrors?.lastOrNull()
        else null,
        yamlHash,
        kind,
    )

    private fun summaryJson(summary: RunSummary) = JSONObject().apply {
        put("id", summary.id)
        put("macroId", summary.macroId)
        put("macroVersion", summary.macroVersion)
        put("triggerType", summary.triggerType)
        put("startedAt", summary.startedAt.toString())
        put("endedAt", summary.endedAt.toString())
        put("status", summary.status.name.lowercase())
        put("dryRun", summary.dryRun)
        put("failureReason", summary.failureReason ?: JSONObject.NULL)
        put("yamlHash", summary.yamlHash ?: JSONObject.NULL)
        if (summary.kind != RunKind.NORMAL) put("kind", summary.kind.name.lowercase())
    }.toString()

    /** The summary of a record file. A summary that is missing (its write failed) is made again from the record. */
    private fun summaryFor(recordFile: File): RunSummary? {
        val sidecar = summaryFile(recordFile)
        if (Files.notExists(sidecar.toPath())) {
            return read(recordFile)?.let { stored ->
                val safe = stored.record.withoutHttpRequestPayloads()
                writeSummary(recordFile, safe, stored.yamlHash, stored.kind)
                summary(safe, stored.yamlHash, stored.kind)
            }
        }
        // A summary that cannot be read must not hide the run: the full record says the same.
        return readSummary(sidecar) ?: read(recordFile)?.let { stored ->
            summary(stored.record.withoutHttpRequestPayloads(), stored.yamlHash, stored.kind)
        }
    }

    private fun readSummary(file: File): RunSummary? = try {
        val json = JSONObject(file.readText(Charsets.UTF_8))
        val summary = RunSummary(
            json.getString("id"), json.getString("macroId"), json.getString("macroVersion"),
            json.getString("triggerType"), Instant.parse(json.getString("startedAt")),
            Instant.parse(json.getString("endedAt")), RunStatus.valueOf(json.getString("status").uppercase()),
            json.getBoolean("dryRun"), json.nullableString("failureReason"), json.nullableString("yamlHash"),
            readKind(json),
        )
        summary.takeIf {
            it.macroId == file.parentFile?.name &&
                file.name == summaryFile(File(file.parentFile, fileName(it.startedAt, it.status, it.id))).name
        }
    } catch (_: Exception) {
        null
    }

    /**
     * A record file in three kinds: the record (read, valid), null (read to the end and not a valid record
     * of this folder: proven damage) or an [IOException] (the read failed: unknown, never "no record").
     */
    private fun readStrict(file: File): StoredRun? {
        val text = file.readText(Charsets.UTF_8)
        return try {
            RunRecordJson.decodeStored(text).takeIf {
                it.record.macroId == file.parentFile?.name &&
                    (file.name == "${it.record.id}.json" || file.name == fileName(it.record))
            }
        } catch (_: Exception) {
            null
        }
    }

    /** For lists on screen: a record that cannot be read is left out here. Nothing that decides about a firing uses this. */
    private fun read(file: File): StoredRun? = try {
        RunRecordJson.decodeStored(file.readText(Charsets.UTF_8)).takeIf {
            it.record.macroId == file.parentFile?.name &&
                (file.name == "${it.record.id}.json" || file.name == fileName(it.record))
        }
    } catch (_: Exception) { null }

    private companion object {
        private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

        fun processLock(folder: File): Any = locks.getOrPut(folder.canonicalPath) { Any() }

        val LOGGER: Logger = Logger.getLogger(JsonRunStore::class.java.name)
        val MACRO_ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
        val RUN_ID = Regex("[A-Za-z0-9-]+")
        val FILE_NAME = Regex("([0-9]{19})\\.([0-9]{6})-([SFCK])-([A-Za-z0-9-]+)\\.json")
    }
}

object RunRecordJson {
    fun encode(record: RunRecord, yamlHash: String? = null, kind: RunKind = RunKind.NORMAL): String =
        encodeRecord(record, preserveNumberTypes = true, yamlHash = yamlHash, kind = kind)

    fun forClipboard(record: RunRecord, yamlHash: String? = null): String =
        encodeRecord(record, preserveNumberTypes = false, yamlHash = yamlHash)

    fun forClipboardIfSmall(record: RunRecord, yamlHash: String? = null, maxBytes: Int = 256 * 1024): String? =
        forClipboard(record, yamlHash).takeIf { it.toByteArray(Charsets.UTF_8).size <= maxBytes }

    private fun encodeRecord(
        record: RunRecord,
        preserveNumberTypes: Boolean,
        yamlHash: String?,
        kind: RunKind = RunKind.NORMAL,
    ): String = JSONObject().apply {
        put("id", record.id)
        put("macroId", record.macroId)
        put("macroVersion", record.macroVersion)
        put("triggerType", record.triggerType)
        put("startedAt", record.startedAt.toString())
        put("endedAt", record.endedAt.toString())
        put("status", record.status.name.lowercase())
        put("dryRun", record.dryRun)
        put("errorMessage", record.errorMessage ?: JSONObject.NULL)
        put("droppedStepCount", record.droppedStepCount)
        if (yamlHash != null) put("yamlHash", yamlHash)
        if (kind != RunKind.NORMAL) put("kind", kind.name.lowercase())
        put("steps", JSONArray().apply {
            record.steps.forEach { step ->
                put(JSONObject().apply {
                    put("path", step.path)
                    put("typeId", step.typeId)
                    put("status", step.status.name.lowercase())
                    put("attempts", step.attempts)
                    put("elapsedMillis", step.elapsedMillis)
                    put("input", jsonMap(step.input, preserveNumberTypes))
                    put("output", jsonMap(step.output, preserveNumberTypes))
                    put("errorMessage", step.errorMessage ?: JSONObject.NULL)
                    put("attemptErrors", JSONArray(step.attemptErrors))
                })
            }
        })
    }.toString()

    fun decode(json: String): RunRecord = decodeStored(json).record

    fun decodeStored(json: String): StoredRun = JSONObject(json).let { value ->
        val steps = value.getJSONArray("steps")
        val record = RunRecord(
            id = value.getString("id"),
            macroId = value.getString("macroId"),
            macroVersion = value.getString("macroVersion"),
            triggerType = value.getString("triggerType"),
            startedAt = Instant.parse(value.getString("startedAt")),
            endedAt = Instant.parse(value.getString("endedAt")),
            status = RunStatus.valueOf(value.getString("status").uppercase()),
            steps = List(steps.length()) { index ->
                val step = steps.getJSONObject(index)
                val errors = step.getJSONArray("attemptErrors")
                StepRecord(
                    path = step.getString("path"),
                    typeId = step.getString("typeId"),
                    status = StepStatus.valueOf(step.getString("status").uppercase()),
                    attempts = step.getInt("attempts"),
                    elapsedMillis = step.getLong("elapsedMillis"),
                    input = readMap(step.getJSONObject("input")),
                    output = readMap(step.getJSONObject("output")),
                    errorMessage = step.nullableString("errorMessage"),
                    attemptErrors = List(errors.length()) { errors.getString(it) },
                )
            },
            dryRun = value.getBoolean("dryRun"),
            errorMessage = value.nullableString("errorMessage"),
            droppedStepCount = value.getInt("droppedStepCount"),
        )
        StoredRun(record, value.nullableString("yamlHash"), readKind(value))
    }

    fun fields(values: Map<String, Any?>): String = jsonMap(values, preserveNumberTypes = false).toString(2)

    private fun jsonMap(values: Map<String, Any?>, preserveNumberTypes: Boolean = true): JSONObject = JSONObject().apply {
        values.forEach { (key, value) -> put(key, jsonValue(value, preserveNumberTypes)) }
    }

    private fun jsonValue(value: Any?, preserveNumberTypes: Boolean): Any = when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> {
            val items = value.entries.associate { (key, item) -> key.toString() to item }
            val encoded = jsonMap(items, preserveNumberTypes)
            if (preserveNumberTypes && (items.keys == setOf("__dalkak_map") ||
                    items.keys == setOf("__dalkak_number", "value"))) {
                JSONObject().put("__dalkak_map", encoded)
            } else encoded
        }
        is List<*> -> JSONArray().apply { value.forEach { put(jsonValue(it, preserveNumberTypes)) } }
        is Long -> if (preserveNumberTypes) number("long", value) else value
        is Double -> if (preserveNumberTypes) number("double", value) else if (value.isFinite()) value else value.toString()
        is Float -> if (preserveNumberTypes) number("float", value) else value
        is java.math.BigDecimal -> if (preserveNumberTypes) number("decimal", value) else value
        is java.math.BigInteger -> if (preserveNumberTypes) number("integer", value) else value
        is Byte -> if (preserveNumberTypes) number("byte", value) else value
        is Short -> if (preserveNumberTypes) number("short", value) else value
        else -> value
    }

    private fun number(type: String, value: Number): JSONObject =
        JSONObject().put("__dalkak_number", type).put("value", value.toString())

    private fun readMap(value: JSONObject): Map<String, Any?> = value.keys().asSequence()
        .associateWith { key -> readValue(value.get(key)) }

    private fun readValue(value: Any): Any? = when (value) {
        JSONObject.NULL -> null
        is JSONObject -> {
            if (value.length() == 1 && value.has("__dalkak_map")) {
                readMap(value.getJSONObject("__dalkak_map"))
            } else if (value.length() == 2 && value.has("__dalkak_number") && value.has("value")) {
                val raw = value.getString("value")
                when (value.getString("__dalkak_number")) {
                    "long" -> raw.toLong()
                    "double" -> raw.toDouble()
                    "float" -> raw.toFloat()
                    "decimal" -> raw.toBigDecimal()
                    "integer" -> raw.toBigInteger()
                    "byte" -> raw.toByte()
                    "short" -> raw.toShort()
                    else -> readMap(value)
                }
            } else readMap(value)
        }
        is JSONArray -> List(value.length()) { readValue(value.get(it)) }
        else -> value
    }
}
