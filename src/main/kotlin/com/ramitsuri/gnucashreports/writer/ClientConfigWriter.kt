package com.ramitsuri.gnucashreports.writer

import com.ramitsuri.gnucashreports.model.ClientConfig

interface ClientConfigWriter {
    fun write(clientConfig: ClientConfig)
}
