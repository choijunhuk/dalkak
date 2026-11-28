package app.dalkak.store

import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.Severity
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult
import java.io.File
import java.io.IOException

data class StoredMacro(val yaml: String, val document: MacroDoc)

enum class BrokenReason { TOO_LARGE, UNREADABLE, NOT_PARSEABLE, ID_MISMATCH, INVALID }

/**
 * A `<id>.yaml` file that is on disk but cannot run. [yaml] is the raw text when it could be read, so
 * the code editor can open it. [detail] is the first problem in the engine's words (line included).
 */
data class BrokenMacro(val id: String, val yaml: String?, val reason: BrokenReason, val detail: String?)

data class MacroListing(val macros: List<StoredMacro>, val broken: List<BrokenMacro>) {
    /** The listing without the ids [isDeleted] says are deleted (a file of a deletion that is not finished may still be on disk). */
    fun without(isDeleted: (String) -> Boolean) =
        MacroListing(macros.filterNot { isDeleted(it.document.metadata.id) }, broken.filterNot { isDeleted(it.id) })
}

/** What reading one file gave. Triggers use this to say why a macro could not start. */
sealed interface LoadResult {
    data class Loaded(val macro: StoredMacro) : LoadResult
    data class Broken(val broken: BrokenMacro) : LoadResult
    data object Missing : LoadResult
}

/** What running needs from the macro files. [MacroStore] is the one on disk. */
interface MacroSource {
    fun load(id: String): StoredMacro?
    fun loadResult(id: String): LoadResult

    /** Ids of the macro files there, or null when that cannot be told: never an empty set for "unknown". */
    fun idsOnDisk(): Set<String>?

    /** Deletes the file. False when there was none; throws [IOException] when it could not be deleted. */
    fun delete(id: String): Boolean
}

/**
 * [blocked] says a macro may not be turned on (the market blocked it). It is checked here, where every way of turning
 * a macro on ends (the switch, the editor, `macro.enable`), so no path forgets it.
 */
class MacroStore(private val directory: File, private val blocked: (String) -> Boolean = { false }) : MacroSource {
    init {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("매크로 저장 폴더를 만들 수 없습니다.")
    }

    fun list(): List<StoredMacro> = files()?.mapNotNull { loadFile(it) }?.sortedBy { it.document.metadata.name } ?: emptyList()

    /**
     * The `<id>.yaml` files, chosen by name alone: a name whose lookup fails is still a file that may hold a
     * macro ("unknown"), never "no macro". Null when the folder cannot be listed.
     */
    private fun files(): List<File>? =
        directory.listFiles { file -> file.name.endsWith(".yaml") && ID.matches(file.name.removeSuffix(".yaml")) && file.name.length <= 64 + 5 }
            ?.toList()

    /**
     * Every `<id>.yaml`: the ones that can run and the ones that cannot (with the reason). Throws [IOException]
     * when the folder cannot be listed: an unknown inventory must not look like "no macros".
     */
    fun listAll(): MacroListing {
        val files = files() ?: throw IOException("매크로 폴더를 읽을 수 없습니다.")
        val loaded = files.map { inspect(it) }
        return MacroListing(
            loaded.filterIsInstance<LoadResult.Loaded>().map { it.macro }.sortedBy { it.document.metadata.name },
            loaded.filterIsInstance<LoadResult.Broken>().map { it.broken }.sortedBy { it.id },
        )
    }

    /**
     * Ids of the macro files on disk, or null when the directory could not be read.
     * Callers that delete by absence (orphan run records) must treat null as "unknown",
     * not as "no macros": an I/O error must never look like an empty list.
     */
    override fun idsOnDisk(): Set<String>? = files()
        ?.filter { !java.nio.file.Files.isDirectory(it.toPath()) }
        ?.map { it.name.removeSuffix(".yaml") }
        ?.toSet()

    override fun load(id: String): StoredMacro? = loadFile(file(id))

    override fun loadResult(id: String): LoadResult = inspect(file(id))

    fun brokenFile(id: String): BrokenMacro? = (inspect(file(id)) as? LoadResult.Broken)?.broken

    @Synchronized
    fun save(yaml: String, previousId: String? = null): StoredMacro {
        val parsed = MacroParser().parse(yaml)
        require(parsed is ParseResult.Success) { "YAML 형식을 확인하세요." }
        val issue = MacroValidator.validate(parsed.document).firstOrNull { it.severity == Severity.ERROR }
        require(issue == null) { "${issue?.line}행: ${issue?.message}" }

        val id = parsed.document.metadata.id
        require(!(parsed.document.metadata.enabled && blocked(id))) { "마켓에서 차단된 매크로는 켤 수 없습니다." }
        val target = file(id)
        if (previousId != null) {
            require(previousId == id) { "저장된 매크로의 id는 바꿀 수 없습니다. 복제를 사용하세요." }
            // A file that cannot run may be saved over with a fixed text, so the file can be repaired in the editor.
            require(file(previousId).isFile) { "기존 매크로를 찾을 수 없습니다." }
        }
        // Only a name confirmed free is new: a file that cannot be looked at may be a macro.
        require(java.nio.file.Files.notExists(target.toPath()) || previousId == id) { "같은 id의 매크로가 이미 있습니다." }
        atomicWrite(target, yaml)
        return StoredMacro(yaml, parsed.document)
    }

    @Synchronized
    /** False when there was no file; throws [IOException] when it could not be deleted (or looked at). */
    override fun delete(id: String): Boolean = java.nio.file.Files.deleteIfExists(file(id).toPath())

    @Synchronized
    fun duplicate(id: String, newId: String, newName: String, off: Boolean = false): StoredMacro {
        val source = requireNotNull(load(id)) { "매크로를 찾을 수 없습니다." }
        val metadata = source.document.metadata.copy(id = newId, name = newName)
        val copy = source.document.copy(metadata = if (off) metadata.copy(enabled = false) else metadata)
        return save(MacroWriter().write(copy))
    }

    @Synchronized
    fun setEnabled(id: String, enabled: Boolean): StoredMacro {
        val source = requireNotNull(load(id)) { "매크로를 찾을 수 없습니다." }
        if (source.document.metadata.enabled == enabled) return source
        val position = source.document.positions["enabled"]
        val updated = if (position == null) {
            MacroWriter().write(source.document.copy(metadata = source.document.metadata.copy(enabled = enabled)))
        } else {
            val lines = source.yaml.split('\n')
            val offset = lines.take(position.line - 1).sumOf { it.length + 1 } + position.column - 1
            val scalar = source.yaml.substring(offset).let { tail ->
                listOf("true", "false").firstOrNull { tail.startsWith(it, ignoreCase = true) }
            }
            if (scalar == null) {
                MacroWriter().write(source.document.copy(metadata = source.document.metadata.copy(enabled = enabled)))
            } else {
                source.yaml.replaceRange(offset, offset + scalar.length, enabled.toString())
            }
        }
        return save(updated, id)
    }

    private fun file(id: String): File {
        require(ID.matches(id)) { "올바른 매크로 id를 입력하세요." }
        return File(directory, "$id.yaml")
    }

    private fun loadFile(file: File): StoredMacro? = (inspect(file) as? LoadResult.Loaded)?.macro

    /**
     * One file in three kinds: [LoadResult.Missing] only when it is confirmed absent (or is a folder), the macro,
     * or [LoadResult.Broken] (unreadable is one of its reasons: a lookup or a read that failed is "unknown").
     */
    private fun inspect(file: File): LoadResult {
        if (!file.name.endsWith(".yaml")) return LoadResult.Missing
        val id = file.name.removeSuffix(".yaml")
        if (!ID.matches(id)) return LoadResult.Missing
        val path = file.toPath()
        if (java.nio.file.Files.notExists(path) || java.nio.file.Files.isDirectory(path)) return LoadResult.Missing
        fun broken(yaml: String?, reason: BrokenReason, detail: String? = null) =
            LoadResult.Broken(BrokenMacro(id, yaml, reason, detail))
        val size = try {
            java.nio.file.Files.size(path)
        } catch (_: Exception) {
            return broken(null, BrokenReason.UNREADABLE)
        }
        if (size > 256L * 1024L) return broken(null, BrokenReason.TOO_LARGE)
        val yaml = try { file.readText(Charsets.UTF_8) } catch (_: Exception) { return broken(null, BrokenReason.UNREADABLE) }
        val parsed = MacroParser().parse(yaml)
        if (parsed !is ParseResult.Success) {
            val first = (parsed as ParseResult.Failure).errors.firstOrNull()
            return broken(yaml, BrokenReason.NOT_PARSEABLE, first?.let { "${it.position.line}행: ${it.message}" })
        }
        if (parsed.document.metadata.id != id) return broken(yaml, BrokenReason.ID_MISMATCH, parsed.document.metadata.id)
        val issue = MacroValidator.validate(parsed.document).firstOrNull { it.severity == Severity.ERROR }
        if (issue != null) return broken(yaml, BrokenReason.INVALID, "${issue.line}행: ${issue.message}")
        return LoadResult.Loaded(StoredMacro(yaml, parsed.document))
    }

    private companion object {
        val ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    }
}
