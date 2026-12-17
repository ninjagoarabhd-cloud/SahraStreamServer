package com.sahra4ever

import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.routing.*

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        install(Compression) {
            gzip {
                priority = 1.0
                minimumSize(1024)
            }
        }
        routing {
            registerApiRoutes()
        }
    }.start(wait = true)
}
