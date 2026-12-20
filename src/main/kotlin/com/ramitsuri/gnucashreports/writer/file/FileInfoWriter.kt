package com.ramitsuri.gnucashreports.writer.file

import com.ramitsuri.gnucashreports.model.Info
import com.ramitsuri.gnucashreports.writer.InfoWriter
import java.nio.file.Paths
import kotlinx.serialization.json.Json

class FileInfoWriter(
    private val basePath: String,
    private val json: Json,
) : InfoWriter {
    override fun write(info: Info) {
        val dir = Paths.get(basePath)
        val infoJson = json.encodeToString(Info.serializer(), info)
        val fileName = "info.json"
        writeAtomic(dir, fileName, infoJson)
    }
}
