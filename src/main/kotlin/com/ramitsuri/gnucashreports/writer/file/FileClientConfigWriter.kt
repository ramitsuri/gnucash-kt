package com.ramitsuri.gnucashreports.writer.file

import com.ramitsuri.gnucashreports.model.ClientConfig
import com.ramitsuri.gnucashreports.writer.ClientConfigWriter
import java.nio.file.Paths
import kotlinx.serialization.json.Json

class FileClientConfigWriter(
    private val basePath: String,
    json: Json,
) : ClientConfigWriter {
    private val jsonWithDefaults = Json(from = json) {
        encodeDefaults = true
    }

    override fun write(clientConfig: ClientConfig) {
        val dir = Paths.get(basePath)
        val clientConfigJson = jsonWithDefaults.encodeToString(
            serializer = ClientConfig.serializer(),
            value = clientConfig,
        )
        val fileName = "client_config.json"
        writeAtomic(dir, fileName, clientConfigJson)
    }
}
