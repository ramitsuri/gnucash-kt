package com.ramitsuri.gnucashreports.writer.file

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

private val worldReadablePermissions = PosixFilePermissions.fromString("rw-r--r--")

internal fun writeAtomic(dir: Path, fileName: String, content: String) {
    Files.createDirectories(dir)
    val targetFile = dir.resolve(fileName)
    val tmpFile = Files.createTempFile(dir, "$fileName.", ".tmp")
    try {
        Files.writeString(tmpFile, content)
        // createTempFile defaults to 0600, which blocks nginx (www-data) from serving output files.
        try {
            Files.setPosixFilePermissions(tmpFile, worldReadablePermissions)
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem
        }
        try {
            Files.move(
                tmpFile,
                targetFile,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmpFile, targetFile, StandardCopyOption.REPLACE_EXISTING)
        }
    } catch (e: Throwable) {
        try {
            Files.deleteIfExists(tmpFile)
        } catch (_: Exception) {
        }
        throw e
    }
}
