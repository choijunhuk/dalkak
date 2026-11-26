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

class MacroStore(private val directory: File) {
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
     * Ids of the macro files on disk, or null when the directory could not be read.
     * Callers that delete by absence (orphan run records) must treat null as "unknown",
     * not as "no macros": an I/O error must never look like an empty list.
     */
    fun idsOnDisk(): Set<String>? = directory.listFiles()
        ?.asSequence()
        ?.filter { it.isFile && it.name.endsWith(".yaml") }
        ?.map { it.name.removeSuffix(".yaml") }
        ?.filter { it.length <= 64 && ID.matches(it) }
        ?.toSet()

    fun load(id: String): StoredMacro? = loadFile(file(id))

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
            require(load(previousId) != null) { "기존 매크로를 찾을 수 없습니다." }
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

    private fun loadFile(file: File): StoredMacro? {
        if (!file.isFile || !file.name.endsWith(".yaml")) return null
        val id = file.name.removeSuffix(".yaml")
        if (!ID.matches(id)) return null
        if (file.length() > 256L * 1024L) return null
        val yaml = try { file.readText(Charsets.UTF_8) } catch (_: Exception) { return null }
        val parsed = MacroParser().parse(yaml) as? ParseResult.Success ?: return null
        if (parsed.document.metadata.id != id) return null
        if (MacroValidator.validate(parsed.document).any { it.severity == Severity.ERROR }) return null
        return StoredMacro(yaml, parsed.document)
    }

    private companion object {
        val ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    }
}
