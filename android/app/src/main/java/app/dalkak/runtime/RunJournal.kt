package app.dalkak.runtime

import app.dalkak.store.atomicWrite
import app.dalkak.store.removeStaleTemporaries
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.util.logging.Logger

/**
 * The write-ahead note of a run. An entry is written before a run is accepted and removed only after
 * its final record is on disk, so a process that dies in between leaves an entry the next start finds.
 */
class RunJournal(
    private val directory: File,
    /** Test seam: runs before an entry is written, outside the journal's lock. */
    private val beforeWrite: (Entry) -> Unit = {},
) {
    enum class Stage { QUEUED, RUNNING }

    data class Entry(
        val runId: String,
        val macroId: String,
        val macroVersion: String,
        val triggerType: String,
        val acceptedAt: Instant,
        val stage: Stage,
        val yamlHash: String?,
    )

    init {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("실행 일지 폴더를 만들 수 없습니다.")
        removeStaleTemporaries(directory)
    }

    fun write(entry: Entry) {
        beforeWrite(entry)
        writeLocked(entry)
    }

    @Synchronized
    private fun writeLocked(entry: Entry) = atomicWrite(file(entry.runId), JSONObject().apply {
        put("runId", entry.runId)
        put("macroId", entry.macroId)
        put("macroVersion", entry.macroVersion)
        put("triggerType", entry.triggerType)
        put("acceptedAt", entry.acceptedAt.toString())
        put("stage", entry.stage.name.lowercase())
        put("yamlHash", entry.yamlHash ?: JSONObject.NULL)
    }.toString())

    @Synchronized
    fun finish(runId: String) {
        // deleteIfExists tells "was not there" from "could not delete"; File.exists() reads both as false.
        Files.deleteIfExists(file(runId).toPath())
    }

    @Synchronized
    fun deleteMacro(macroId: String) {
        list().filter { it.macroId == macroId }.forEach { finish(it.runId) }
    }

    /**
     * What the journal says, in three kinds: [entries] (read and valid), [corrupt] (the file was read to
     * the end and is not a valid entry: proven damage) and [unreadable] (the read failed: unknown). Ids
     * are the file names. Throws [IOException] when the folder cannot be listed: then nothing is known.
     */
    class Scan(val entries: List<Entry>, val corrupt: Set<String>, val unreadable: Set<String>)

    @Synchronized
    fun scan(): Scan {
        val files = directory.listFiles { f -> f.name.endsWith(".json") && RUN_ID.matches(f.name.removeSuffix(".json")) }
            ?: throw IOException("실행 일지 폴더를 읽을 수 없습니다.")
        val entries = mutableListOf<Entry>()
        val corrupt = mutableSetOf<String>()
        val unreadable = mutableSetOf<String>()
        for (file in files) {
            val id = file.name.removeSuffix(".json")
            val text = try {
                file.readText(Charsets.UTF_8)
            } catch (failure: IOException) {
                LOGGER.warning("실행 일지를 읽지 못했습니다(상태를 알 수 없음): ${file.name}")
                unreadable += id
                continue
            }
            try {
                val json = JSONObject(text)
                val entry = Entry(
                    json.getString("runId"), json.getString("macroId"), json.getString("macroVersion"),
                    json.getString("triggerType"), Instant.parse(json.getString("acceptedAt")),
                    Stage.valueOf(json.getString("stage").uppercase()),
                    if (json.isNull("yamlHash")) null else json.getString("yamlHash"),
                )
                if (entry.runId == id) entries += entry else corrupt += id
            } catch (failure: Exception) {
                LOGGER.warning("망가진 실행 일지입니다: ${file.name}")
                corrupt += id
            }
        }
        return Scan(entries.sortedBy { it.acceptedAt }, corrupt, unreadable)
    }

    /** The valid entries. Throws [IOException] when the folder cannot be listed. Entries that could not be read are not here: use [scan]. */
    fun list(): List<Entry> = scan().entries

    private fun file(runId: String): File {
        require(RUN_ID.matches(runId)) { "올바른 실행 id가 아닙니다." }
        return File(directory, "$runId.json")
    }

    private companion object {
        val LOGGER: Logger = Logger.getLogger(RunJournal::class.java.name)
        val RUN_ID = Regex("[A-Za-z0-9-]+")
    }
}
