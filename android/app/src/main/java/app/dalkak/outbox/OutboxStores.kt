package app.dalkak.outbox

import app.dalkak.store.atomicCreate
import app.dalkak.store.atomicWrite
import app.dalkak.store.removeStaleTemporaries
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.logging.Logger

private const val HEAD_BUFFER = 4096

private val SAFE_ID = Regex("[A-Za-z0-9-]{1,80}")
private val MACRO_ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")

private val LOGGER: Logger = Logger.getLogger("Outbox")

/**
 * The queue on disk: one file `<id>.json` per waiting request, created atomically. The folder is made (and old
 * temporary files are swept) on first use, not when this object is made: that is on a background thread, where the
 * first use happens, and not on the main thread of a receiver.
 */
open class OutboxStore(
    private val directory: File,
    /** Test seam: how a file is opened for reading. */
    private val open: (File) -> InputStream = { it.inputStream() },
) {
    private val ready by lazy {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("전송 대기열 폴더를 만들 수 없습니다.")
        removeStaleTemporaries(directory)
    }

    private fun file(id: String): File {
        require(SAFE_ID.matches(id)) { "올바른 전송 id가 아닙니다." }
        ready
        return File(directory, "$id.json")
    }

    /** False when the id is taken. */
    open fun create(item: OutboxItem): Boolean = atomicCreate(file(item.id), OutboxJson.encode(item))

    /** [item] must be a whole item (from [load]): the file is written again with its body. */
    fun update(item: OutboxItem) = atomicWrite(file(item.id), OutboxJson.encode(item))

    fun exists(id: String): Boolean = file(id).isFile

    fun delete(id: String) {
        val target = file(id)
        if (target.exists() && !target.delete()) throw IOException("대기열 항목을 지울 수 없습니다.")
    }

    /** The whole item with its body, or null when it is gone or cannot be read. */
    open fun load(id: String): OutboxItem? {
        val f = file(id)
        return try {
            open(f).use { it.readBytes() }.toString(Charsets.UTF_8).let(OutboxJson::decode).takeIf { it.id == id }
        } catch (_: java.io.FileNotFoundException) {
            null
        } catch (failure: IOException) {
            throw failure
        } catch (_: Exception) {
            LOGGER.warning("읽을 수 없는 대기열 항목이 있습니다: ${f.name}")
            null
        }
    }

    /**
     * In the order the requests were made. Without bodies: only the first line of each file is read. A file that cannot
     * be read is left out here (it is never sent and never deleted by a read).
     */
    fun list(): List<OutboxItem> = (directory.also { ready }.listFiles { f -> f.isFile && f.name.endsWith(".json") && !f.name.startsWith(".") }
        ?: throw IOException("전송 대기열 폴더를 읽을 수 없습니다."))
        .mapNotNull { f ->
            try {
                open(f).use { input ->
                    input.reader(Charsets.UTF_8).buffered(HEAD_BUFFER).readLine()?.let(OutboxJson::decodeHead)
                }?.takeIf { "${it.id}.json" == f.name }
            } catch (_: Exception) {
                LOGGER.warning("읽을 수 없는 대기열 항목이 있습니다: ${f.name}")
                null
            }
        }
        .sortedWith(compareBy({ it.seq }, { it.id }))

    /** Throws when a file of the macro cannot be removed: the deletion of the macro is then tried again. */
    fun deleteMacro(macroId: String) {
        list().filter { it.macroId == macroId }.forEach { delete(it.id) }
    }
}

/**
 * How queued requests ended, next to the run's record: `runs/<macro>/<run id>.<delivery id>.delivery.json`. One file
 * per delivery, written once when it ends, so no two writers share a file. The run record itself is not changed.
 */
open class DeliveryStore(
    private val runsDirectory: File,
    /**
     * Whether the record folder of a macro may be made when it is not there. A macro that was deleted must not get its
     * folder back from a late result; the folder of a live macro that has no record yet may be made.
     */
    private val mayCreateFolder: (macroId: String) -> Boolean = { true },
) {
    private fun folder(macroId: String): File {
        require(macroId.length <= 64 && MACRO_ID.matches(macroId)) { "올바른 매크로 id가 아닙니다." }
        return File(runsDirectory, macroId)
    }

    private fun file(macroId: String, runId: String, id: String): File {
        require(SAFE_ID.matches(runId) && SAFE_ID.matches(id)) { "올바른 id가 아닙니다." }
        return File(folder(macroId), "$runId.$id.delivery.json")
    }

    fun has(item: OutboxItem): Boolean = has(item.macroId, item.runId, item.id)

    fun has(macroId: String, runId: String, id: String): Boolean = file(macroId, runId, id).isFile

    open fun write(result: DeliveryResult) {
        val target = file(result.macroId, result.runId, result.id)
        if (target.parentFile?.isDirectory != true &&!mayCreateFolder(result.macroId)) throw IOException("지워진 매크로의 기록 폴더는 다시 만들지 않습니다.")
        atomicWrite(target, OutboxJson.encode(result))
    }

    fun forRun(macroId: String, runId: String): List<DeliveryResult> {
        require(SAFE_ID.matches(runId)) { "올바른 실행 id가 아닙니다." }
        val files = folder(macroId).listFiles { f -> f.isFile && f.name.startsWith("$runId.") && f.name.endsWith(DELIVERY_SUFFIX) }
            ?: return emptyList()
        return files.mapNotNull(::read).filter { it.runId == runId && it.macroId == macroId }.sortedBy { it.finishedAtMillis }
    }

    /** Every delivery that ended in failure for [macroIds], oldest first. */
    fun failed(macroIds: Collection<String>): List<DeliveryResult> = macroIds.flatMap { id ->
        folder(id).listFiles { f -> f.isFile && f.name.endsWith(DELIVERY_SUFFIX) }.orEmpty().mapNotNull(::read)
    }.filter { it.state == DeliveryState.FAILED }.sortedBy { it.finishedAtMillis }

    private fun read(file: File): DeliveryResult? = try {
        OutboxJson.decodeResult(file.readText(Charsets.UTF_8)).takeIf { file.name == "${it.runId}.${it.id}$DELIVERY_SUFFIX" }
    } catch (_: Exception) {
        null
    }

    companion object {
        const val DELIVERY_SUFFIX = ".delivery.json"
    }
}
