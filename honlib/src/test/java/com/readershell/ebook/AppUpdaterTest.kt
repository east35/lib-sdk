package com.readershell.ebook

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AppUpdaterTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val web = MockWebServer()
    private val files = mutableMapOf<String, ByteArray>()
    private val releases = mutableListOf<JSONObject>()
    private val apk = ByteArray(200_000) { it.toByte() }
    private var clock = 1_000_000_000L
    private var signed = true
    private var apkCode = 6

    @Before fun start() {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/feed") return MockResponse().setBody(JSONArray(releases).toString())
                val body = files[request.path] ?: return MockResponse().setResponseCode(404)
                return MockResponse().setBody(Buffer().write(body))
            }
        }
        web.start()
    }
    @After fun stop() = web.shutdown()

    private fun updater(current: Int = 5, feed: String = "/feed") = AppUpdater(ctx, web.url(feed).toString(), "honlib-test.json", current,
        { clock }, { AppUpdater.Apk(ctx.packageName, apkCode, signed) })

    /** Newest first, as GitHub lists them. */
    private fun publish(code: Int, manifest: String = "honlib-test.json", minSdk: Int = 26) {
        val sha = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
        files["/$code/a.apk"] = apk
        files["/$code/$manifest"] = JSONObject().put("versionCode", code).put("versionName", "0.$code").put("minSdk", minSdk)
            .put("apk", "a.apk").put("size", apk.size).put("sha256", sha).toString().toByteArray()
        releases.add(0, JSONObject().put("assets", JSONArray(listOf(manifest, "a.apk").map {
            JSONObject().put("name", it).put("browser_download_url", web.url("/$code/$it").toString())
        })))
    }

    @Test fun aNewerVersionIsOfferedAndArrivesWhole() {
        publish(6)
        val u = updater()
        assertEquals(true, u.check())
        assertArrayEquals(apk, u.download(u.toOffer()!!).readBytes())
        assertNull("nothing left to offer once it is installed", updater(current = 6).toOffer())
    }

    @Test fun theSameOlderAndOtherAppsVersionsAreNot() {
        publish(4); publish(5)
        publish(9, manifest = "honlib.json"); publish(9, manifest = "galib.json"); publish(8, minSdk = 99)
        val u = updater()
        u.check()
        assertNull(u.available())
    }

    @Test fun puttingOffLastsUntilTheNextVersion() {
        publish(6)
        val u = updater()
        u.check(); u.later(u.toOffer()!!)
        assertNull(u.toOffer())
        assertEquals("still there for who looks for it", 6, u.available()!!.code)
        publish(7)
        clock += 7 * 60 * 60 * 1000L
        u.check()
        assertEquals(7, u.toOffer()!!.code)
    }

    @Test fun aDamagedOrForeignUpdateIsNeverInstalled() {
        publish(6)
        val u = updater()
        u.check()
        files["/6/a.apk"] = apk.copyOf().also { it[5] = 99 }
        assertThrows(AppUpdater.Refused::class.java) { u.download(u.available()!!) }
        files["/6/a.apk"] = apk
        signed = false
        assertThrows(AppUpdater.Refused::class.java) { u.download(u.available()!!) }
        signed = true; apkCode = 5
        assertThrows(AppUpdater.Refused::class.java) { u.download(u.available()!!) }
        assertEquals(0, File(ctx.cacheDir, "updates").listFiles()!!.size)
    }

    @Test fun aReplacedReleaseIsLookedUpAgain() {
        publish(6)
        val u = updater()
        u.check()
        apk[5] = 99
        assertThrows(AppUpdater.Refused::class.java) { u.download(u.available()!!) }
        releases.clear(); publish(6)
        u.check()
        assertArrayEquals(apk, u.download(u.available()!!).readBytes())
    }

    @Test fun noAnswerForgetsNothingAndIsTriedAgain() {
        publish(6)
        updater().check()
        clock += 7 * 60 * 60 * 1000L
        val broken = updater(feed = "/gone")
        assertEquals(false, broken.check())
        assertEquals(6, broken.available()!!.code)
        val before = web.requestCount
        assertEquals(true, updater().check())
        assertEquals(before + 2, web.requestCount)
        updater().check()
        assertEquals("not again so soon", before + 2, web.requestCount)
    }

    @Test fun nothingButThePageIsAskedFor() {
        publish(6)
        updater().check()
        val asked = web.takeRequest()
        assertNull(asked.getHeader("Cookie")); assertNull(asked.getHeader("Authorization"))
    }
}
