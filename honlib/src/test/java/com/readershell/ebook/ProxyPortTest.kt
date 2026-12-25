package com.readershell.ebook

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.readershell.core.CloudClient
import com.readershell.core.Credentials
import com.readershell.core.ProxyServer
import fi.iki.elonen.NanoHTTPD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ProxyPortTest {
    /** Another app on the device had the port, and the app closed itself at every start. */
    @Test fun anotherAppOnTheUsualPortIsNoProblem() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cfg = EbookConfig("http://127.0.0.1:9")
        val cloud = CloudClient(cfg, object : Credentials { override val password: String? = null })
        val router = object : ProxyServer.Router {
            override fun route(session: NanoHTTPD.IHTTPSession) = NanoHTTPD.newFixedLengthResponse("here")
        }
        fun start(usual: Int) = ProxyServer.startOnFreePort(usual) { ProxyServer(ctx, cfg, cloud, ctx.assets, router, port = it) }
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { other ->
            val p = start(other.localPort)
            assertNotEquals(other.localPort, p.listeningPort)
            assertEquals("here", URL("http://127.0.0.1:${p.listeningPort}/").readText())
            p.stop()
            val usual = p.listeningPort.takeIf { it > 0 } ?: ServerSocket(0).use { it.localPort }
            start(usual).run { assertEquals("the usual one when it is free", usual, listeningPort); stop() }
        }
    }
}
