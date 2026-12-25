package com.readershell.ebook

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/** A real HonLib server, started from the checkout beside this one. */
class RealHonLib : AutoCloseable {
    private val home = Files.createTempDirectory("honlib").toFile()
    private val port = ServerSocket(0).use { it.localPort }
    val url = "http://127.0.0.1:$port"
    private val http = OkHttpClient()
    private val log = File(home, "log")
    private val process: Process

    init {
        File(home, "books").mkdirs()
        val code = "from wsgi import app; app.run('127.0.0.1', $port, threaded=True)"
        process = ProcessBuilder(System.getProperty("honlib.python"), "-c", code)
            .directory(File(System.getProperty("honlib.dir")!!))
            .redirectErrorStream(true).redirectOutput(log)
            .apply {
                environment() += mapOf(
                    "EBOOK_LIB_CONFIG_DIR" to File(home, "config").path,
                    "EBOOK_LIB_FOLDER" to File(home, "books").path,
                    "EBOOK_LIB_STAGING" to File(home, "staging").path,
                    "EBOOK_LIB_NO_PASSWORD" to "1", "EBOOK_LIB_NO_BROWSER" to "1",
                    "PYTHONDONTWRITEBYTECODE" to "1",
                )
            }.start()
        val end = System.currentTimeMillis() + 20_000
        while (runCatching { get("/api/progress") }.isFailure) {
            check(process.isAlive && System.currentTimeMillis() < end) { "HonLib did not start:\n${log.readText()}" }
            Thread.sleep(50)
        }
    }

    val books = File(home, "books")

    /** Put a small real EPUB in the library. */
    fun addBook(path: String, title: String) {
        val file = File(books, path).apply { parentFile!!.mkdirs() }
        val made = ProcessBuilder(System.getProperty("honlib.python"), "tests/fixtures/make_split_chapter_epub.py", file.path,
            "--title", title, "--author", "Ann Author", "--identifier", "urn:test:$title")
            .directory(File(System.getProperty("honlib.dir")!!)).redirectErrorStream(true).start()
        check(made.waitFor() == 0) { made.inputStream.bufferedReader().readText() }
    }

    fun rescan() { post("/api/library/refresh", JSONObject()) }

    fun get(path: String): JSONObject =
        http.newCall(Request.Builder().url(url + path).build()).execute().use { JSONObject(it.body!!.string()) }

    fun post(path: String, body: JSONObject): Pair<Int, JSONObject> = http.newCall(
        Request.Builder().url(url + path).post(body.toString().toRequestBody("application/json".toMediaType())).build(),
    ).execute().use { it.code to JSONObject(it.body!!.string()) }

    fun place(book: String): JSONObject? = get("/api/progress").getJSONObject("books").optJSONObject(book)
    fun marks(book: String): List<String> = get("/api/progress").getJSONObject("bookmarks").optJSONArray(book)
        ?.let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("cfi") } }.orEmpty()

    override fun close() { process.destroyForcibly().waitFor(); home.deleteRecursively() }
}

/** The connection between a device and the server, and the ways it goes wrong. */
class Connection(private val target: String) : AutoCloseable {
    enum class State { UP, DOWN, ANSWER_LOST, HOTEL_WIFI, TUNNEL_ERROR, BOOKS_CUT_OFF, BOOKS_DAMAGED }

    @Volatile var state = State.UP
    val seen = CopyOnWriteArrayList<String>()
    private val http = OkHttpClient.Builder().followRedirects(false).build()
    private val gate = MockWebServer()
    val url get() = gate.url("/").toString().trimEnd('/')

    init {
        gate.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += "${request.method} ${request.path}"
                return when (state) {
                    State.UP -> forward(request)
                    State.BOOKS_CUT_OFF, State.BOOKS_DAMAGED -> forward(request, spoil = request.path!!.endsWith("/file"))
                    State.DOWN -> gone()
                    State.ANSWER_LOST -> { forward(request); gone() }
                    State.HOTEL_WIFI -> MockResponse().setHeader("Content-Type", "text/html").setBody("<h1>Welcome</h1>")
                    State.TUNNEL_ERROR -> MockResponse().setResponseCode(502).setBody("bad gateway")
                }
            }
        }
        gate.start()
    }

    private fun gone() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    private fun forward(r: RecordedRequest, spoil: Boolean = false): MockResponse {
        val body = if (r.method == "POST") r.body.readByteArray().toRequestBody(r.getHeader("Content-Type")?.toMediaType()) else null
        val ask = Request.Builder().url(target + r.path).method(r.method!!, body)
        r.getHeader("Range")?.let { ask.header("Range", it); seen += "Range $it" }
        return http.newCall(ask.build()).execute().use {
            val bytes = it.body!!.bytes()
            if (spoil && state == State.BOOKS_DAMAGED) bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte()
            MockResponse().setResponseCode(it.code)
                .setHeader("Content-Type", it.header("Content-Type") ?: "text/plain").setBody(okio.Buffer().write(bytes))
                .apply { it.header("Content-Range")?.let { v -> setHeader("Content-Range", v) } }
                .apply { if (spoil && state == State.BOOKS_CUT_OFF) setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        }
    }

    override fun close() = gate.shutdown()
}
