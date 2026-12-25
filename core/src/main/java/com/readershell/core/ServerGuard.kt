package com.readershell.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/** The address belongs to the wrong kind of server. Nothing was sent to it. */
class WrongServerException(message: String) : IOException(message)

/**
 * Keeps test and real libraries apart. A test server marks every answer with
 * [HEADER]. The test app talks only to a server with that mark, and the ordinary
 * app only to one without it, so a place read during a test can't reach a real
 * library through a mistyped address.
 *
 * [check] asks for the sign-in page before anything else goes out, the password
 * included. Only a proper answer counts: an error page from a tunnel says
 * nothing about the server behind it.
 */
class ServerGuard(
    private val baseUrl: String,
    private val testApp: Boolean,
    private val client: OkHttpClient,
) {
    @Volatile private var checked = false

    @Synchronized
    fun check() {
        if (checked) return
        client.newCall(Request.Builder().url("$baseUrl/login").get().build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("The library answered ${resp.code}")
            if (isTest(resp) != testApp) throw wrong()
            checked = true
        }
    }

    /** What answers at an address can change, so every answer is looked at too. */
    fun observe(resp: Response) {
        if (isTest(resp) != testApp) checked = false
    }

    private fun isTest(resp: Response) = resp.header(HEADER) == "1"

    private fun wrong() = WrongServerException(
        if (testApp) "HonLib Test only connects to a test library. This address is not one."
        else "This address is a test library. Use the HonLib Test app for it.",
    )

    companion object { const val HEADER = "X-HonLib-Test" }
}
