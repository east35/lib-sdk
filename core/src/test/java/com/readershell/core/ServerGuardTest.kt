package com.readershell.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.IOException

class ServerGuardTest {
    private lateinit var server: MockWebServer
    private val client = OkHttpClient()

    @Before fun start() { server = MockWebServer().also { it.start() } }
    @After fun stop() { server.shutdown() }

    private fun guard(testApp: Boolean) =
        ServerGuard(server.url("/").toString().trimEnd('/'), testApp, client)
    private fun real() = MockResponse().setBody("sign in")
    private fun test() = real().setHeader(ServerGuard.HEADER, "1")

    @Test fun matchingServersAreAcceptedAndAskedOnce() {
        for ((app, answer) in listOf(true to test(), false to real())) {
            val before = server.requestCount
            server.enqueue(answer)
            guard(app).apply { check(); check() }
            assertEquals(before + 1, server.requestCount)
        }
    }

    @Test fun theTestAppRefusesARealLibrary() {
        server.enqueue(real())
        assertThrows(WrongServerException::class.java) { guard(true).check() }
    }

    @Test fun theRealAppRefusesATestLibrary() {
        server.enqueue(test())
        assertThrows(WrongServerException::class.java) { guard(false).check() }
    }

    @Test fun anErrorPageProvesNothing() {
        val guard = guard(false)
        server.enqueue(MockResponse().setResponseCode(502))
        assertThrows(IOException::class.java) { guard.check() }
        server.enqueue(test())
        assertThrows(WrongServerException::class.java) { guard.check() }
    }

    @Test fun aServerThatChangesIsCheckedAgain() {
        val guard = guard(true)
        server.enqueue(test())
        guard.check()
        server.enqueue(real())
        client.newCall(Request.Builder().url(server.url("/")).build()).execute().use(guard::observe)
        server.enqueue(real())
        assertThrows(WrongServerException::class.java) { guard.check() }
    }
}
