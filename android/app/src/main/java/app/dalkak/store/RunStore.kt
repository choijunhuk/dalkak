package app.dalkak.store

import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.StepRecord
import app.dalkak.engine.run.StepStatus
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant

interface RunStore {
    fun save(record: RunRecord)
    fun list(macroId: String? = null): List<RunRecord>
}

class JsonRunStore(private val directory: File) : RunStore {
    init {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("실행 기록 폴더를 만들 수 없습니다.")
    }

    @Synchronized
    override fun save(record: RunRecord) {
        val folder = folder(record.macroId)
        require(RUN_ID.matches(record.id)) { "올바른 실행 id가 아닙니다." }
        atomicWrite(File(folder, "${record.id}.json"), RunRecordJson.encode(record))
        folder.listFiles { file -> file.isFile && file.extension == "json" }
            ?.mapNotNull { file -> read(file)?.let { it to file } }
            ?.sortedWith(compareByDescending<Pair<RunRecord, File>> { it.first.startedAt }.thenByDescending { it.first.id })
            ?.drop(200)
            ?.forEach { (_, file) -> check(file.delete()) { "오래된 실행 기록을 지울 수 없습니다." } }
    }

    @Synchronized
    override fun list(macroId: String?): List<RunRecord> {
        val folders = if (macroId == null) {
            directory.listFiles()?.filter(File::isDirectory).orEmpty()
        } else {
            listOf(folder(macroId))
        }
        return folders.asSequence()
            .flatMap { folder -> folder.listFiles { file -> file.isFile && file.extension == "json" }?.asSequence() ?: emptySequence() }
            .mapNotNull(::read)
            .sortedWith(compareByDescending<RunRecord> { it.startedAt }.thenByDescending { it.id })
            .toList()
    }

    private fun folder(id: String): File {
        require(MACRO_ID.matches(id)) { "올바른 매크로 id가 아닙니다." }
        return File(directory, id)
    }

    private fun read(file: File): RunRecord? = try {
        RunRecordJson.decode(file.readText(Charsets.UTF_8)).takeIf { file.name == "${it.id}.json" }
    } catch (_: Exception) {
        null
    }

    private companion object {
        val MACRO_ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
        val RUN_ID = Regex("[A-Za-z0-9-]+")
    }
}

object RunRecordJson {
    fun encode(record: RunRecord): String = encodeRecord(record, preserveNumberTypes = true)

    fun forClipboard(record: RunRecord): String = encodeRecord(record, preserveNumberTypes = false)

    private fun encodeRecord(record: RunRecord, preserveNumberTypes: Boolean): String = JSONObject().apply {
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

    fun decode(json: String): RunRecord = JSONObject(json).let { value ->
        val steps = value.getJSONArray("steps")
        RunRecord(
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
    }

    fun fields(values: Map<String, Any?>): String = jsonMap(values, preserveNumberTypes = false).toString(2)

    private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)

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
