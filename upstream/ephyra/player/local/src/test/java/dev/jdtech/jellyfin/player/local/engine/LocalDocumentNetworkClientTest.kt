package dev.jdtech.jellyfin.player.local.engine

import java.io.IOException
import java.net.Proxy
import okhttp3.Request
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class LocalDocumentNetworkClientTest {
    @Test fun localSessionsReuseDedicatedClientAndTransportResources() {
        val client = LocalDocumentNetworkClient.instance
        assertSame(client, LocalDocumentNetworkClient.instance)
        val derived = client.newBuilder().build()
        assertSame(client.connectionPool, derived.connectionPool)
        assertSame(client.dispatcher, derived.dispatcher)
        assertNull(client.cache)
    }

    @Test fun originalClientRejectsHttpAndHttps() {
        val client = LocalDocumentNetworkClient.instance
        for (url in listOf("http://127.0.0.1:1/media", "https://127.0.0.1:1/media")) {
            val error = assertFailsWith<IOException> {
                client.newCall(Request.Builder().url(url).build()).execute().use { error("network response") }
            }
            assertEquals("Network media is disabled in local document preview", error.message)
        }
    }

    @Test fun derivedMediaClientRejectsBeforeDns() {
        val client = LocalDocumentNetworkClient.instance.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .dns { error("DNS must not run for local media") }
            .build()
        for (url in listOf("http://fixture.invalid/media", "https://fixture.invalid/media")) {
            val error = assertFailsWith<IOException> {
                client.newCall(Request.Builder().url(url).build()).execute().use { error("network response") }
            }
            assertEquals("Network media is disabled in local document preview", error.message)
        }
    }
}
