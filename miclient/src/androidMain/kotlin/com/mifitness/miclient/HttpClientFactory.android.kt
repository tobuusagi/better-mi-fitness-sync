package com.mifitness.miclient

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import java.util.concurrent.TimeUnit

actual fun createPlatformHttpClient(strict: Boolean): HttpClient = HttpClient(OkHttp) {
    followRedirects = !strict
    install(HttpTimeout) {
        connectTimeoutMillis = 15_000
        requestTimeoutMillis = 60_000
        socketTimeoutMillis = 30_000
    }
    engine {
        config {
            retryOnConnectionFailure(!strict)
            if (strict) {
                followRedirects(false)
                followSslRedirects(false)
            }
            connectTimeout(15, TimeUnit.SECONDS)
            readTimeout(30, TimeUnit.SECONDS)
            writeTimeout(30, TimeUnit.SECONDS)
        }
    }
}
