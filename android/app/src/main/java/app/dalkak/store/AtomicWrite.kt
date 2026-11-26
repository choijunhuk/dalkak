package app.dalkak.store

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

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
