package com.readershell.ebook

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.readershell.core.CloudClient
import com.readershell.core.Credentials
import com.readershell.core.ProgressQueue
import com.readershell.core.ProxyServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ServerSocket

/**
 * Every way a place could get lost, as the web pages and a phone would do it: the
 * real relay, a real HonLib server, and a connection between them that drops.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PlacesOnTwoDevicesTest {
    private lateinit var server: RealHonLib
    private lateinit var link: Connection
    private lateinit var proxy: ProxyServer
    private lateinit var router: EbookRouter
    private val http = OkHttpClient()
    private var port = 0
    private val clock = object : DeviceClock {
        var wall = System.currentTimeMillis(); var since = 1_000_000L; var boots = 1
        override fun wall() = wall
        override fun sinceBoot() = since
        override fun boot() = boots
        fun pass(seconds: Long) { wall += seconds * 1000; since += seconds * 1000 }
    }

    @Before fun start() {
        server = RealHonLib()
        link = Connection(server.url)
        startApp()
    }

    /** Also a restart: a new relay over what the last one left on the device. */
    private fun startApp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        port = ServerSocket(0).use { it.localPort }
        val real = EbookConfig(link.url)
        val cfg = object : com.readershell.core.AppConfig by real { override val proxyPort = port }
        val cloud = CloudClient(cfg, object : Credentials { override val password = "x" })
        router = EbookRouter(ctx, cloud, BookShelf(java.io.File(ctx.filesDir, "books"), cloud, cfg.cloudBaseUrl, { true }), ProgressQueue(ctx, "two_devices"), cfg.cloudBaseUrl, clock = clock)
        proxy = ProxyServer(ctx, cfg, cloud, ctx.assets, router).also { it.start() }
    }

    @After fun stop() { proxy.stop(); link.close(); server.close() }

    private fun phone(cfi: String, percent: Double) {
        val base = server.place(BOOK)?.getString("last_opened")
        val (code, _) = server.post("/api/progress", place(cfi, percent, base))
        assertEquals(200, code)
    }

    /** What the pages in the app do: save with the token they hold, and take the new one. */
    private inner class Pages {
        var base: String? = null
        fun open() = call("/api/progress", null).second.getJSONObject("books").optJSONObject(BOOK)
            .also { base = it?.optString("last_opened")?.ifEmpty { null } }
        fun turnTo(cfi: String, percent: Double): Int {
            val (code, body) = call("/api/progress", place(cfi, percent, base))
            base = body.optJSONObject("entry")?.optString("last_opened")?.ifEmpty { null }
            return code
        }
    }

    private fun place(cfi: String, percent: Double, base: String?) = JSONObject().put("book_id", BOOK)
        .put("cfi", cfi).put("percent", percent).put("base", base ?: JSONObject.NULL).put("first", false)

    private fun call(path: String, body: JSONObject?): Pair<Int, JSONObject> {
        val b = Request.Builder().url("http://127.0.0.1:$port$path")
        if (body != null) b.post(body.toString().toRequestBody("application/json".toMediaType()))
        return http.newCall(b.build()).execute().use { it.code to JSONObject(it.body!!.string()) }
    }

    @Test fun aSleepingReaderCannotOverwriteThePhone() {
        phone("morning", 0.10)
        val reader = Pages()
        reader.open()
        reader.turnTo("morning-2", 0.11)
        phone("afternoon", 0.50)
        reader.turnTo("morning-3", 0.12)
        assertEquals("afternoon", server.place(BOOK)!!.getString("cfi"))
    }

    @Test fun aLaterOfflineReadReachesTheServer() {
        phone("a", 0.10)
        val reader = Pages()
        reader.open()
        phone("b", 0.20)
        link.state = Connection.State.DOWN
        reader.turnTo("c", 0.30)
        link.state = Connection.State.UP
        router.flushDirty()
        assertEquals("c", server.place(BOOK)!!.getString("cfi"))
    }

    /** Read at 10% together, then the phone reads on to 50%. */
    private fun apart(): Pages {
        phone("start", 0.10)
        val reader = Pages().also { it.open() }
        assertEquals(200, reader.turnTo("start-2", 0.11))
        return reader
    }
    private fun onServer() = server.place(BOOK)!!.getString("cfi")

    @Test fun aRefusalReachesThePagesWithTheNewerPlace() {
        val reader = apart()
        phone("phone", 0.50)
        val (code, body) = call("/api/progress", place("old", 0.12, reader.base))
        assertEquals(409, code)
        assertEquals("phone", body.getJSONObject("entry").getString("cfi"))
        reader.base = body.getJSONObject("entry").getString("last_opened")
        assertEquals(200, reader.turnTo("onward", 0.51))
        assertEquals("onward", onServer())
    }

    @Test fun aChainOfOfflinePagesArrivesAsItsLastPage() {
        val reader = apart()
        link.state = Connection.State.DOWN
        for (i in 1..5) { assertEquals(200, reader.turnTo("p$i", 0.1 + i / 100.0)); clock.pass(60) }
        link.state = Connection.State.UP
        // Turning a page, not a flush, is what finds the server again.
        assertEquals(200, reader.turnTo("p6", 0.17))
        assertEquals("p6", onServer())
        assertEquals(false, router.isWaiting())
    }

    @Test fun anEarlierOfflineReadLosesToALaterOneOnThePhone() {
        val reader = apart()
        link.state = Connection.State.DOWN
        reader.turnTo("offline", 0.30)
        clock.pass(3600)
        phone("phone", 0.20)
        link.state = Connection.State.UP
        router.flushDirty()
        assertEquals("phone", onServer())
        // Further on than the place that won, so it can still be gone back to.
        assertEquals("offline", server.place(BOOK)!!.getJSONObject("replaced").getString("cfi"))
        // The pages still show the old place, and must not save over the new one.
        assertEquals(409, reader.turnTo("offline-2", 0.31))
        assertEquals("phone", reader.open()!!.getString("cfi"))
    }

    @Test fun aLaterOfflineReadWinsAndTheOtherPlaceIsKept() {
        val reader = apart()
        phone("phone", 0.60)
        link.state = Connection.State.DOWN
        reader.turnTo("offline", 0.30)
        link.state = Connection.State.UP
        assertEquals("offline", reader.open()!!.getString("cfi"))
        assertEquals("offline", onServer())
        assertEquals("phone", server.place(BOOK)!!.getJSONObject("replaced").getString("cfi"))
    }

    @Test fun aWrongClockChangesNothing() {
        for (years in listOf(-30L, 30L)) {
            clock.wall = System.currentTimeMillis() + years * 365 * 86_400_000
            server.post("/api/progress/reset", JSONObject().put("book_id", BOOK))
            val reader = apart()
            link.state = Connection.State.DOWN
            reader.turnTo("offline", 0.30)
            clock.since += 3_600_000 // an hour, whatever the clock on the wall does
            phone("phone", 0.20)
            link.state = Connection.State.UP
            router.flushDirty()
            assertEquals("$years years", "phone", onServer())
            assertEquals("$years years", "phone", reader.open()!!.getString("cfi"))
        }
    }

    @Test fun aRestartOfTheAppOrTheDeviceKeepsWhatWaits() {
        val reader = apart()
        link.state = Connection.State.DOWN
        reader.turnTo("offline", 0.30)
        proxy.stop(); startApp()
        assertEquals("offline", reader.open()!!.getString("cfi"))
        clock.boots++; clock.since = 5_000; clock.wall += 60_000
        reader.turnTo("offline-2", 0.31)
        proxy.stop(); startApp()
        link.state = Connection.State.UP
        router.flushDirty()
        assertEquals("offline-2", onServer())
    }

    @Test fun afterARestartWithAClockThatWentBackNothingIsOverwritten() {
        val reader = apart()
        link.state = Connection.State.DOWN
        reader.turnTo("offline", 0.30)
        clock.boots++; clock.since = 5_000; clock.wall -= 86_400_000
        phone("phone", 0.20)
        link.state = Connection.State.UP
        router.flushDirty()
        assertEquals("phone", onServer())
        assertEquals("offline", server.place(BOOK)!!.getJSONObject("replaced").getString("cfi"))
    }

    @Test fun aSaveWhoseAnswerGotLostIsNotAConflict() {
        val reader = apart()
        link.state = Connection.State.ANSWER_LOST
        assertEquals(200, reader.turnTo("lost", 0.12))
        assertEquals("lost", onServer())
        link.state = Connection.State.UP
        assertEquals(200, reader.turnTo("next", 0.13))
        assertEquals("next", onServer())
        assertEquals(false, server.place(BOOK)!!.has("replaced"))
    }

    @Test fun aSignInPageOrTunnelErrorIsNotASave() {
        val reader = apart()
        for (state in listOf(Connection.State.HOTEL_WIFI, Connection.State.TUNNEL_ERROR)) {
            link.state = state
            val (code, body) = call("/api/progress", place("at-$state", 0.2, reader.base))
            assertEquals(200, code)
            assertEquals(false, body.getBoolean("synced"))
            reader.base = body.getJSONObject("entry").getString("last_opened")
            assertEquals(true, router.isWaiting())
        }
        link.state = Connection.State.UP
        router.flushDirty()
        assertEquals("at-TUNNEL_ERROR", onServer())
    }

    @Test fun onlyShowingAPageAgainIsNotReading() {
        val reader = apart()
        phone("phone", 0.50)
        link.state = Connection.State.DOWN
        reader.turnTo("start-2", 0.11)
        link.state = Connection.State.UP
        router.flushDirty()
        assertEquals("phone", onServer())
    }

    @Test fun aBookFirstOpenedOfflineDoesNotHideAPlaceItNeverSaw() {
        link.state = Connection.State.DOWN
        val body = place("fresh", 0.01, null).put("first", true)
        assertEquals(200, call("/api/progress", body).first)
        clock.pass(600)
        phone("phone", 0.50)
        link.state = Connection.State.UP
        router.flushDirty()
        assertEquals("phone", onServer())
    }

    @Test fun aResetMadeOfflineArrivesAndTheBookCanStartOver() {
        val reader = apart()
        link.state = Connection.State.DOWN
        call("/api/progress/reset", JSONObject().put("book_id", BOOK))
        assertEquals(null, reader.open())
        call("/api/progress", place("again", 0.01, null).put("first", true))
        link.state = Connection.State.UP
        router.flushDirty()
        assertEquals("again", onServer())
        assertEquals(false, server.place(BOOK)!!.has("replaced"))
    }

    @Test fun aBookResetElsewhereStaysReset() {
        val reader = apart()
        server.post("/api/progress/reset", JSONObject().put("book_id", BOOK))
        assertEquals(null, reader.open())
        assertEquals(null, server.place(BOOK))
    }

    @Test fun bookmarksMadeOfflineShowAtOnceAndArrive() {
        fun mark(cfi: String, on: Boolean) = call("/api/bookmarks", JSONObject().put("book_id", BOOK)
            .put("cfi", cfi).put("bookmarked", on).put("percent", 0.2).put("label", "Here")).second.getJSONArray("bookmarks").length()
        fun shown() = call("/api/progress", null).second.getJSONObject("bookmarks").optJSONArray(BOOK)?.length() ?: 0
        assertEquals(1, mark("one", true))
        link.state = Connection.State.DOWN
        assertEquals(2, mark("two", true))
        assertEquals(1, mark("one", false))
        proxy.stop(); startApp()
        assertEquals(1, shown())
        link.state = Connection.State.UP
        assertEquals(1, shown())
        assertEquals(listOf("two"), server.marks(BOOK))
        assertEquals(false, router.isWaiting())
    }

    companion object { const val BOOK = "abcdef0123456789" }
}
