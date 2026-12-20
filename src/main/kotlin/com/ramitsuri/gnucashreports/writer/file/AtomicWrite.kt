package com.ramitsuri.gnucashreports.writer.file

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal fun writeAtomic(dir: Path, fileName: String, content: String) {
    Files.createDirectories(dir)
    val targetFile = dir.resolve(fileName)
    val tmpFile = dir.resolve("$fileName.tmp")
    Files.writeString(tmpFile, content)
    try {
        Files.move(
            tmpFile,
            targetFile,
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    } catch (e: AtomicMoveNotSupportedException) {
        Files.move(tmpFile, targetFile, StandardCopyOption.REPLACE_EXISTING)
    } catch (e: IOException) {
        if (Files.exists(tmpFile)) {
            try {
                Files.delete(tmpFile)
            } catch (_: Exception) {
            }
        }
        throw e
    }
}
