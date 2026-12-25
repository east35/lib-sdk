package com.readershell.core

import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Signs in the way HonLib does: on to the library, or the same page again. */
class SignInTest {
    private var tries = 0
    private var locked = false
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val inside = request.getHeader("Cookie") == "s=1"
                return when {
                    request.path == "/login" && request.method == "POST" -> {
                        tries++
                        when {
                            locked -> MockResponse().setResponseCode(429).setHeader("Retry-After", "300")
                            request.body.readUtf8() == "password=right" ->
                                MockResponse().setResponseCode(302).setHeader("Location", "/").setHeader("Set-Cookie", "s=1")
                            else -> MockResponse().setBody("Incorrect credentials.")
                        }
                    }
                    inside -> MockResponse().setBody("library")
                    else -> MockResponse().setResponseCode(401)
                }
            }
        }
        start()
    }
    @After fun stop() = server.shutdown()

    private fun client(password: String, refused: () -> Unit = {}) = CloudClient(object : AppConfig {
        override val cloudBaseUrl = server.url("/").toString().trimEnd('/')
        override val authPasswordKey = ""
        override fun contentIdFor(relativePosixPath: String) = ""
        override val indexedExtensions = emptySet<String>()
        override val proxyPort = 0
    }, object : Credentials { override val password = password }, onPasswordRefused = refused)

    private fun CloudClient.ask(times: Int) = (1..times).map {
        execute { Request.Builder().url(server.url("/api/library")).build() }.use { it.code }
    }

    @Test fun theRightPasswordSignsInOnce() {
        assertEquals(listOf(200, 200, 200), client("right").ask(3))
        assertEquals(1, tries)
    }

    @Test fun aWrongPasswordIsTriedOnceAndReported() {
        var told = 0
        val client = client("wrong") { told++ }
        assertEquals(listOf(401, 401, 401, 401), client.ask(4))
        assertEquals(1, tries)
        assertEquals(1, told)
        assertTrue(client.passwordRefused)
    }

    @Test fun beingToldToWaitIsNotAWrongPassword() {
        locked = true
        val client = client("right")
        client.ask(3)
        assertEquals(1, tries)
        assertEquals(false, client.passwordRefused)
    }
}
