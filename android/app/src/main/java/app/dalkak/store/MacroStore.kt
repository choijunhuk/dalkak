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

data class MacroListing(val macros: List<StoredMacro>, val broken: List<BrokenMacro>)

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
}

class MacroStore(private val directory: File) : MacroSource {
    init {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("매크로 저장 폴더를 만들 수 없습니다.")
    }

    fun list(): List<StoredMacro> = directory.listFiles()
        ?.asSequence()
        ?.filter { it.isFile && it.extension == "yaml" }
        ?.mapNotNull { loadFile(it) }
        ?.sortedBy { it.document.metadata.name }
        ?.toList()
        ?: emptyList()

    /**
     * Every `<id>.yaml`: the ones that can run and the ones that cannot (with the reason). Throws [IOException]
     * when the folder cannot be listed: an unknown inventory must not look like "no macros".
     */
    fun listAll(): MacroListing {
        val files = directory.listFiles()?.filter { it.isFile && it.name.endsWith(".yaml") && ID.matches(it.name.removeSuffix(".yaml")) }
            ?: throw IOException("매크로 폴더를 읽을 수 없습니다.")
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
    override fun idsOnDisk(): Set<String>? = directory.listFiles()
        ?.asSequence()
        ?.filter { it.isFile && it.name.endsWith(".yaml") }
        ?.map { it.name.removeSuffix(".yaml") }
        ?.filter { it.length <= 64 && ID.matches(it) }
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
        val target = file(id)
        if (previousId != null) {
            require(previousId == id) { "저장된 매크로의 id는 바꿀 수 없습니다. 복제를 사용하세요." }
            // A file that cannot run may be saved over with a fixed text, so the file can be repaired in the editor.
            require(file(previousId).isFile) { "기존 매크로를 찾을 수 없습니다." }
        }
        require(!target.exists() || previousId == id) { "같은 id의 매크로가 이미 있습니다." }
        atomicWrite(target, yaml)
        return StoredMacro(yaml, parsed.document)
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val target = file(id)
        if (!target.exists()) return false
        if (!target.delete()) throw IOException("매크로 파일을 지울 수 없습니다.")
        return true
    }

    @Synchronized
    fun duplicate(id: String, newId: String, newName: String): StoredMacro {
        val source = requireNotNull(load(id)) { "매크로를 찾을 수 없습니다." }
        val copy = source.document.copy(metadata = source.document.metadata.copy(id = newId, name = newName))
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

    private fun inspect(file: File): LoadResult {
        if (!file.isFile || !file.name.endsWith(".yaml")) return LoadResult.Missing
        val id = file.name.removeSuffix(".yaml")
        if (!ID.matches(id)) return LoadResult.Missing
        fun broken(yaml: String?, reason: BrokenReason, detail: String? = null) =
            LoadResult.Broken(BrokenMacro(id, yaml, reason, detail))
        if (file.length() > 256L * 1024L) return broken(null, BrokenReason.TOO_LARGE)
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
