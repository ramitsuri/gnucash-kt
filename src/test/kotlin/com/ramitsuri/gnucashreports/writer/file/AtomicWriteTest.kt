package com.ramitsuri.gnucashreports.writer.file

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AtomicWriteTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = File.createTempFile("test_atomic_write_", "").apply {
            delete()
            mkdir()
        }
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun testAtomicWriteCreatesTargetFileAndCleansUpTmp() {
        val fileName = "test_output.json"
        val content = """{"hello": "world"}"""

        writeAtomic(tempDir.toPath(), fileName, content)

        val targetFile = File(tempDir, fileName)
        val tmpFile = File(tempDir, "$fileName.tmp")

        assertTrue(targetFile.exists())
        assertFalse(tmpFile.exists())
        assertEquals(content, targetFile.readText())
        val perms = Files.getPosixFilePermissions(targetFile.toPath())
        assertTrue(PosixFilePermission.GROUP_READ in perms)
        assertTrue(PosixFilePermission.OTHERS_READ in perms)
    }

    @Test
    fun testAtomicWriteOverwritesExistingFileCleanly() {
        val fileName = "test_output.json"
        val initialContent = """{"version": 1}"""
        val newContent = """{"version": 2}"""

        val targetFile = File(tempDir, fileName)
        targetFile.writeText(initialContent)

        writeAtomic(tempDir.toPath(), fileName, newContent)

        val tmpFile = File(tempDir, "$fileName.tmp")

        assertTrue(targetFile.exists())
        assertFalse(tmpFile.exists())
        assertEquals(newContent, targetFile.readText())
    }
}
