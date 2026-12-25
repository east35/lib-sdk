package com.readershell.ebook

import com.readershell.core.AppConfig
import com.readershell.core.CloudClient
import com.readershell.core.Credentials
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/** Books on the device, from a real HonLib server over a connection that drops. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BookShelfTest {
    private lateinit var server: RealHonLib
    private lateinit var link: Connection
    private lateinit var shelf: BookShelf
    private val dir = Files.createTempDirectory("shelf").toFile()
    private var wifi = true
    private var free = Long.MAX_VALUE

    @Before fun start() {
        server = RealHonLib()
        link = Connection(server.url)
        server.addBook("A/one.epub", "One"); server.addBook("A/two.epub", "Two"); server.addBook("B/three.epub", "Three")
        shelf = open()
        look()
    }

    @After fun stop() { link.close(); server.close(); dir.deleteRecursively() }

    private fun open() = BookShelf(dir, CloudClient(object : AppConfig by EbookConfig(link.url) {},
        object : Credentials { override val password = "x" }), link.url, { wifi }, { free })

    private fun list(): JSONArray { server.rescan(); return server.get("/api/library").getJSONArray("books") }
    private fun look() = shelf.refresh(JSONObject().put("books", list()), fresh = true)
    private fun id(title: String) = list().let { l -> (0 until l.length()).map { l.getJSONObject(it) }.first { it.getString("title") == title }.getString("id") }
    private fun onDisk() = dir.listFiles { f -> f.name.endsWith(".epub") }!!.size
    private fun downloads() = link.seen.count { it.endsWith("/file") }

    @Test fun everyBookArrivesUntouchedAndOnlyOnce() {
        assertEquals(true, shelf.sync())
        assertEquals(3, onDisk())
        assertArrayEquals(File(server.books, "A/one.epub").readBytes(), shelf.saved(id("One"))!!.readBytes())
        look(); shelf.sync()
        shelf = open(); look(); shelf.sync()
        assertEquals(3, downloads())
    }

    @Test fun aDownloadThatWasCutOffGoesOnWhereItStopped() {
        link.state = Connection.State.BOOKS_CUT_OFF
        assertEquals(false, shelf.sync())
        assertEquals(0, onDisk())
        val part = dir.listFiles { f -> f.name.endsWith(".part") }!!.single()
        val had = part.length()
        assertNotEquals(0L, had)
        link.state = Connection.State.UP
        shelf = open(); look()
        assertEquals(true, shelf.sync())
        assertEquals(listOf("Range bytes=$had-"), link.seen.filter { it.startsWith("Range") })
        assertArrayEquals(File(server.books, "B/three.epub").readBytes(), shelf.saved(id("Three"))!!.readBytes())
    }

    @Test fun aDamagedBookOrASignInPageIsNeverKept() {
        for (state in listOf(Connection.State.BOOKS_DAMAGED, Connection.State.HOTEL_WIFI, Connection.State.TUNNEL_ERROR)) {
            link.state = state
            assertEquals("$state", false, shelf.sync())
            assertEquals("$state", 0, onDisk())
        }
        link.state = Connection.State.UP
        assertEquals(true, shelf.sync())
        assertEquals(3, onDisk())
    }

    @Test fun aRenamedBookIsNotDownloadedAgain() {
        shelf.sync()
        File(server.books, "A/one.epub").renameTo(File(server.books, "B/renamed.epub"))
        look(); shelf.sync()
        assertEquals(3, downloads())
        assertEquals(true, shelf.isSaved(id("One")))
    }

    @Test fun aChangedBookIsReplacedAndTheOldOneServesUntilThen() {
        shelf.sync()
        val before = shelf.saved(id("One"))!!.readBytes()
        // Same book, other contents: what editing its details does.
        ProcessBuilder(System.getProperty("honlib.python"), "-c",
            "import library,sys; library.write_book_metadata(sys.argv[1], series='Changed')", File(server.books, "A/one.epub").path)
            .directory(File(System.getProperty("honlib.dir")!!)).start().waitFor()
        look()
        assertNull(shelf.saved(id("One")))
        assertArrayEquals(before, shelf.older(id("One"))!!.readBytes())
        shelf.sync()
        assertArrayEquals(File(server.books, "A/one.epub").readBytes(), shelf.saved(id("One"))!!.readBytes())
        assertEquals(3, onDisk())
    }

    @Test fun aBookRemovedHereStaysRemovedUntilAskedFor() {
        shelf.sync()
        shelf.keep(id("Two"), false)
        assertEquals(2, onDisk())
        File(server.books, "A/two.epub").renameTo(File(server.books, "A/2.epub"))
        shelf = open(); look(); shelf.sync()
        assertEquals(2, onDisk())
        shelf.keep(id("Two"), true); shelf.sync()
        assertEquals(3, onDisk())
    }

    @Test fun pickingByHandSavesOnlyWhatIsPicked() {
        shelf.keepEvery(false)
        shelf.sync()
        assertEquals(0, onDisk())
        shelf.keep(id("Three"), true); shelf.sync()
        assertEquals(1, onDisk())
        shelf = open(); look(); shelf.sync()
        assertEquals(1, onDisk())
        shelf.keepEvery(true); shelf.sync()
        assertEquals(3, onDisk())
        // Back to picking: nothing that is here goes away.
        shelf.keepEvery(false)
        assertEquals(3, onDisk())
    }

    @Test fun aBookThatLeavesTheLibraryLeavesTheDevice() {
        shelf.sync()
        File(server.books, "A/one.epub").delete()
        look()
        assertEquals(2, onDisk())
    }

    @Test fun anEmptyOrOldListRemovesNothing() {
        shelf.sync()
        shelf.refresh(JSONObject().put("books", JSONArray()), fresh = true)
        assertEquals(3, onDisk())
        shelf.refresh(JSONObject("""{"books":[{"id":"abc","title":"From an older server"}]}"""), fresh = true)
        assertEquals(3, onDisk())
        val one = JSONArray().put(list().getJSONObject(0))
        shelf.refresh(JSONObject().put("books", one), fresh = false)
        assertEquals(3, onDisk())
    }

    @Test fun manyBooksAreRemovedOnlyAfterAsking() {
        val real = list()
        val many = JSONArray(real.toString())
        for (i in 1..27) {
            val bytes = "book $i".toByteArray()
            val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            File(dir, "$sha.epub").writeBytes(bytes)
            many.put(JSONObject().put("id", "id$i").put("key", "k$i").put("sha256", sha).put("size", bytes.size))
        }
        val files = JSONObject().apply { for (i in 3 until many.length()) put(many.getJSONObject(i).getString("sha256"), many.getJSONObject(i).getString("key")) }
        File(dir, "shelf.json").writeText(JSONObject().put("every", true).put("files", files).toString())
        shelf = open()
        shelf.refresh(JSONObject().put("books", many), fresh = true)
        shelf.sync()
        assertEquals(30, onDisk())
        look()
        assertEquals(27, shelf.status().gone)
        assertEquals(30, onDisk())
        shelf.removeGone(false); look()
        assertEquals(0, shelf.status().gone)
        assertEquals(30, onDisk())
    }

    @Test fun withoutWifiOrRoomNothingIsDownloaded() {
        wifi = false
        assertEquals(false, shelf.sync())
        assertEquals(BookShelf.State.WAITING_FOR_WIFI, shelf.status().state)
        wifi = true; free = BookShelf.SPARE_SPACE
        shelf.sync()
        assertEquals(BookShelf.State.FULL, shelf.status().state)
        assertEquals(0, onDisk())
        free = Long.MAX_VALUE
        assertEquals(true, shelf.sync())
        assertEquals(BookShelf.State.DONE, shelf.status().state)
    }
}
