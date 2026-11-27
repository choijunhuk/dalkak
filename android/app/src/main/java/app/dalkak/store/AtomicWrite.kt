package app.dalkak.store

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Writes [text] to [target] only when [target] does not exist, and never replaces anything that does.
 * Returns false when the name was taken. The content is complete before the name appears: a hard link of
 * the finished temporary file is the no-replace step. Where the file system cannot link, the name is
 * taken with an exclusive create (`CREATE_NEW`) and the content written into it; a crash in that window
 * leaves a file that is not a readable record, which the caller treats as absent. [link] is a seam for tests.
 */
internal fun atomicCreate(
    target: File,
    text: String,
    link: (java.nio.file.Path, java.nio.file.Path) -> Unit = { name, existing -> Files.createLink(name, existing) },
    /** Test seam: one write call. A channel may write less than asked. */
    write: (java.nio.channels.FileChannel, java.nio.ByteBuffer) -> Int = { channel, buffer -> channel.write(buffer) },
): Boolean {
    val parent = requireNotNull(target.parentFile)
    if (!parent.isDirectory && !parent.mkdirs()) throw IOException("저장 폴더를 만들 수 없습니다.")
    val temporary = File.createTempFile(".${target.name}.", ".tmp", parent)
    try {
        FileOutputStream(temporary).use { output ->
            output.write(text.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        return try {
            link(target.toPath(), temporary.toPath())
            true
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            false
        } catch (_: UnsupportedOperationException) {
            createExclusively(target, text, write)
        } catch (_: IOException) {
            createExclusively(target, text, write)
        }
    } finally {
        temporary.delete()
    }
}

private fun createExclusively(
    target: File,
    text: String,
    write: (java.nio.channels.FileChannel, java.nio.ByteBuffer) -> Int,
): Boolean = try {
    java.nio.channels.FileChannel.open(
        target.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE,
    ).use { channel ->
        val buffer = java.nio.ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8))
        // A write may take only part of the buffer: success is only when all of it is in.
        while (buffer.hasRemaining()) write(channel, buffer)
        channel.force(true)
    }
    true
} catch (_: java.nio.file.FileAlreadyExistsException) {
    false
}

/**
 * Removes files that a crashed write left behind (`.<name>.<random>.tmp`) from [folder]. Only files
 * older than a minute go, so a write that is going on in this process is never touched.
 */
internal fun removeStaleTemporaries(folder: File, nowMillis: Long = System.currentTimeMillis()) {
    folder.listFiles { f -> f.isFile && f.name.startsWith(".") && f.name.endsWith(".tmp") && nowMillis - f.lastModified() > 60_000L }
        ?.forEach { it.delete() }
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
