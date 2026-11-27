package app.dalkak.store

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Writes [text] to [target] only when [target] does not exist, and never replaces a file that does.
 * Returns false when the file was already there. The content is complete before the name appears:
 * a hard link of the finished temporary file is the no-replace step (rename would replace on POSIX).
 * Where the file system cannot link, the existence check and the move are the fallback; callers that
 * need more than that hold their own lock.
 */
internal fun atomicCreate(target: File, text: String): Boolean {
    val parent = requireNotNull(target.parentFile)
    if (!parent.isDirectory && !parent.mkdirs()) throw IOException("저장 폴더를 만들 수 없습니다.")
    val temporary = File.createTempFile(".${target.name}.", ".tmp", parent)
    try {
        FileOutputStream(temporary).use { output ->
            output.write(text.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        return try {
            Files.createLink(target.toPath(), temporary.toPath())
            true
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            false
        } catch (_: UnsupportedOperationException) {
            moveIfAbsent(temporary, target)
        } catch (_: IOException) {
            moveIfAbsent(temporary, target)
        }
    } finally {
        temporary.delete()
    }
}

private fun moveIfAbsent(temporary: File, target: File): Boolean {
    if (target.exists()) return false
    Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    return true
}

internal fun atomicWrite(target: File, text: String) {
    val parent = requireNotNull(target.parentFile)
    if (!parent.isDirectory && !parent.mkdirs()) throw IOException("저장 폴더를 만들 수 없습니다.")
    val temporary = File.createTempFile(".${target.name}.", ".tmp", parent)
    try {
        FileOutputStream(temporary).use { output ->
            output.write(text.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temporary.delete()
    }
}
