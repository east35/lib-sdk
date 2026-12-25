package com.readershell.core

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * Cloud HTTP client. Owns the session cookie jar, performs /login on demand,
 * retries once on 401. All cloud traffic in the shell goes through here.
 */
class CloudClient(
    private val config: AppConfig,
    private val auth: Credentials,
    /** Whether this is the test app; null where test servers do not exist. */
    testApp: Boolean? = null,
    private val onPasswordRefused: () -> Unit = {},
) {
    private val jar = object : CookieJar {
        private val store = mutableMapOf<String, List<Cookie>>()
        @Synchronized override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            store[url.host] = cookies
        }
        @Synchronized override fun loadForRequest(url: HttpUrl): List<Cookie> =
            store[url.host].orEmpty()
    }

    private val client = OkHttpClient.Builder()
        .cookieJar(jar)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val guard = testApp?.let { ServerGuard(config.cloudBaseUrl, it, client) }

    /** Throws [WrongServerException] when test and real would be mixed. */
    fun checkServer() { guard?.check() }

    /** Execute a cloud request, logging in transparently on 401. Caller closes the Response. */
    fun execute(reqBuilder: () -> Request): Response {
        checkServer()
        return send(reqBuilder).also { guard?.observe(it) }
    }

    private fun send(reqBuilder: () -> Request): Response {
        val session = signedIn
        val first = client.newCall(reqBuilder()).execute()
        if (first.code != 401 || !signIn(session)) return first
        first.close()
        return client.newCall(reqBuilder()).execute()
    }

    /** The server said no to the stored password. Asking again won't change that. */
    @Volatile var passwordRefused = false
        private set
    @Volatile private var signedIn = 0
    // Compared with nanoTime, which can be negative.
    private var notBefore = System.nanoTime()

    /**
     * Sign in, unless another request just did. One refusal is enough: every
     * further try with the same wrong password makes its owner wait longer. A
     * new password comes with a new client.
     */
    @Synchronized
    private fun signIn(session: Int): Boolean {
        if (signedIn != session) return true
        val pwd = auth.password ?: return false
        if (passwordRefused || System.nanoTime() < notBefore) return false
        val req = Request.Builder().url("${config.cloudBaseUrl}/login")
            .post(FormBody.Builder().add("password", pwd).build()).build()
        client.newCall(req).execute().use { resp ->
            // Signing in leads on to the library. A wrong password shows the
            // sign-in page again, which is a success as far as HTTP goes.
            val stillAsking = resp.request.url.encodedPath.endsWith("/login")
            when {
                resp.code == 429 -> {
                    val wait = resp.header("Retry-After")?.toLongOrNull() ?: 60
                    notBefore = System.nanoTime() + TimeUnit.SECONDS.toNanos(wait)
                }
                resp.isSuccessful && stillAsking -> {
                    passwordRefused = true
                    onPasswordRefused()
                }
                resp.isSuccessful -> { signedIn++; return true }
            }
            return false
        }
    }
}
