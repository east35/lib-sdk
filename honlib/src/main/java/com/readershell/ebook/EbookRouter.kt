package com.readershell.ebook

import android.content.Context
import android.util.Log
import com.readershell.core.CloudClient
import com.readershell.core.ProgressQueue
import fi.iki.elonen.NanoHTTPD
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

/**
 * Per-spec §5 ebook routing. Endpoint shapes confirmed against
 * HonLib app.py (https://github.com/east35/HonLib):
 *   /api/library, /api/book/<id>/file, /api/book/<id>/cover, /api/progress,
 *   /api/journal/sync, /api/journal/<kind>/<id>
 *
 * Answers /file and /cover from this device when they are here (see
 * [BookShelf]), says in /api/library which books those are, and
 * leaves places and bookmarks to [PlaceMirror]. Cloud fallback is the proxy's
 * default passthrough — this router returns null for anything it doesn't
 * intentionally handle.
 */
class EbookRouter(
    private val ctx: Context,
    private val cloud: CloudClient,
    private val shelf: BookShelf,
    queue: ProgressQueue,
    private val cloudBaseUrl: String,
    journalStore: ProgressQueue = ProgressQueue(ctx, "ebook_journal"),
    bookmarkStore: ProgressQueue = ProgressQueue(ctx, "ebook_bookmarks"),
    clock: DeviceClock = DeviceClock.Real(ctx),
    /** Where this server's lists are kept. Each server has its own. */
    private val home: File = ctx.filesDir,
    /** The server sent a new list of books. */
    private val onLibrary: () -> Unit = {},
) : com.readershell.core.ProxyServer.Router {

    /** Local copy of journals and passages; see [JournalMirror]. */
    private val journal = JournalMirror(ctx, cloud, journalStore, cloudBaseUrl, home.name)

    private val libraryCacheFile: File by lazy { File(home, "library_cache.json") }

    /** Places and bookmarks, and their unsent changes; see [PlaceMirror]. */
    private val places = PlaceMirror(
        cloud, queue, bookmarkStore, cloudBaseUrl, File(home, "progress_cache.json"), clock,
    )
    private val coverCacheDir: File by lazy {
        File(home, "cover_cache").apply { mkdirs() }
    }

    companion object {
        private const val TAG = "ReaderShellRouter"
        private val KEEP_BOOK = Regex("^/api/device/book/([0-9a-f]+)$")
        private val JOURNAL_DOC = Regex("^/api/journal/(journals|passages)/([A-Za-z0-9][A-Za-z0-9-]{7,63})$")
    }

    override fun route(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response? {
        val uri = session.uri
        if (uri.startsWith("/api/")) Log.i(TAG, "${session.method} $uri")
        return when {
            uri == "/api/library" && session.method == NanoHTTPD.Method.GET ->
                handleLibrary()
            uri.startsWith("/api/book/") && uri.endsWith("/file") ->
                handleBookFile(uri.removePrefix("/api/book/").removeSuffix("/file"))
            uri.startsWith("/api/book/") && uri.endsWith("/cover") ->
                handleBookCover(uri.removePrefix("/api/book/").removeSuffix("/cover"))
            uri == "/api/progress" && session.method == NanoHTTPD.Method.GET ->
                answer(PlaceMirror.Answer(200, places.all()))
            uri == "/api/progress" && session.method == NanoHTTPD.Method.POST ->
                answer(places.save(readBody(session)))
            uri == "/api/progress/reset" && session.method == NanoHTTPD.Method.POST ->
                answer(places.reset(readBody(session)))
            uri == "/api/bookmarks" && session.method == NanoHTTPD.Method.POST ->
                answer(places.bookmark(readBody(session)))
            uri == "/api/library/refresh" && session.method == NanoHTTPD.Method.POST ->
                handleLibraryRefresh(session)
            uri == "/api/journal/sync" && session.method == NanoHTTPD.Method.GET ->
                handleJournalSync(session)
            session.method == NanoHTTPD.Method.POST && JOURNAL_DOC.matches(uri) ->
                handleJournalPut(session, uri)
            session.method == NanoHTTPD.Method.POST && KEEP_BOOK.matches(uri) ->
                handleKeep(session, KEEP_BOOK.matchEntire(uri)!!.groupValues[1])
            // Journal export and search are not mirrored: they fall through to
            // cloud and need a connection.
            else -> null
        }
    }

    init { cachedJson(libraryCacheFile)?.let { shelf.refresh(JSONObject(it), fresh = false) } }

    private fun handleLibrary(): NanoHTTPD.Response = libraryResponse(freshLibrary())

    /** Fetch the list and tell the shelf. Null when the server didn't send one. */
    fun freshLibrary(): String? = fetchCloudJson("/api/library", libraryCacheFile)?.also(::tellShelf)

    private fun tellShelf(library: String) {
        shelf.refresh(JSONObject(library), fresh = true)
        onLibrary()
    }

    /**
     * Both /api/library and /api/library/refresh return the SAME shape: the full
     * { folder, books, groups } payload. The web UI feeds either response
     * straight into setLibraryData(), so refresh MUST return a library — a bare
     * status object like {"ok":true} makes the UI render an empty library
     * ("No EPUBs found"). Keep this the single place that shapes the response.
     */
    private fun libraryResponse(fresh: String?): NanoHTTPD.Response {
        // Without a list there is nothing to show. An empty one would look as if
        // every book were gone; an error offers to try again.
        val source = fresh ?: cachedJson(libraryCacheFile) ?: return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "application/json; charset=utf-8",
            """{"ok":false,"error":"Your library can't be reached. Connect once to see your books here."}""",
        )
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "application/json; charset=utf-8",
            withDeviceState(source),
        )
    }

    /**
     * GET a JSON endpoint from cloud, caching the body only when the response
     * is both successful and actually JSON. An error page (a tunnel's plain
     * "404 page not found", a login redirect, an nginx 502 body) is a non-empty
     * 200-adjacent body that will happily write to disk and then be served back
     * as application/json forever, defeating the offline fallbacks below. A
     * body we can't parse is not a response — treat it as no response at all.
     */
    private fun fetchCloudJson(path: String, cacheFile: File): String? = try {
        val req = Request.Builder().url("$cloudBaseUrl$path").get().build()
        val resp = cloud.execute { req }
        val body = resp.body?.string()
        val ok = resp.isSuccessful
        val code = resp.code
        resp.close()
        when {
            !ok -> { Log.w(TAG, "GET $path: cloud returned HTTP $code — not caching"); null }
            body.isNullOrEmpty() -> null
            !isLibrary(body) -> {
                Log.w(TAG, "GET $path: cloud body is not JSON (${body.take(40)}) — not caching")
                null
            }
            else -> { cacheFile.writeText(body); body }
        }
    } catch (e: Exception) {
        Log.i(TAG, "GET $path failed (offline?): ${e.message}")
        null
    }

    /**
     * Read a cache file, but only trust it if it still parses. Caches written
     * by older builds (before fetchCloudJson validated) can hold error text;
     * drop those instead of serving them until the end of time.
     */
    private fun cachedJson(cacheFile: File): String? {
        if (!cacheFile.exists()) return null
        val text = cacheFile.readText()
        if (isJson(text)) return text
        Log.w(TAG, "${cacheFile.name} holds non-JSON — discarding poisoned cache")
        cacheFile.delete()
        return null
    }

    private fun isLibrary(s: String): Boolean = try {
        JSONObject(s).optJSONArray("books") != null
    } catch (_: Exception) { false }

    private fun isJson(s: String): Boolean = try {
        JSONObject(s); true
    } catch (_: Exception) { false }

    /** What the pages need to know about this device: saved here, and to be kept here. */
    private fun withDeviceState(json: String): String = try {
        val obj = JSONObject(json)
        val lists = mutableListOf(obj.optJSONArray("books") ?: JSONArray())
        obj.optJSONArray("groups")?.let { g -> for (i in 0 until g.length()) g.optJSONObject(i)?.optJSONArray("books")?.let(lists::add) }
        for (books in lists) for (i in 0 until books.length()) {
            val b = books.getJSONObject(i)
            val id = b.optString("id")
            b.put("offline", shelf.isSaved(id)).put("kept", shelf.isKept(id))
        }
        obj.toString()
    } catch (_: Exception) { json }

    private fun handleKeep(session: NanoHTTPD.IHTTPSession, id: String): NanoHTTPD.Response {
        val keep = try { JSONObject(readBody(session)).getBoolean("keep") } catch (_: Exception) { null }
        val kept = keep?.let { shelf.keep(id, it) }
            ?: return answer(PlaceMirror.Answer(404, JSONObject().put("ok", false).put("error", "Book not found")))
        if (kept) onLibrary()
        return answer(PlaceMirror.Answer(200, JSONObject().put("ok", true).put("kept", kept)))
    }

    /** From this device when it has the book. Otherwise from the server, without keeping it. */
    private fun handleBookFile(id: String): NanoHTTPD.Response? {
        shelf.saved(id)?.let { return epub(it) }
        val older = shelf.older(id) ?: return null
        // A newer version is on its way. Better the one from before than none.
        return try {
            cloud.execute { Request.Builder().url("$cloudBaseUrl/api/book/$id/file").get().build() }.use { resp ->
                val bytes = resp.takeIf { it.isSuccessful }?.body?.bytes() ?: return epub(older)
                NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, "application/epub+zip", java.io.ByteArrayInputStream(bytes), bytes.size.toLong(),
                )
            }
        } catch (_: Exception) { epub(older) }
    }

    private fun epub(file: File) = NanoHTTPD.newFixedLengthResponse(
        NanoHTTPD.Response.Status.OK, "application/epub+zip", FileInputStream(file), file.length(),
    )

    /** Fetch a cover ahead of time, so that a book saved here also looks right offline. */
    fun saveCover(id: String) { handleBookCover(id)?.close() }

    /**
     * Cover cache: each book's cover image is fetched from cloud once and
     * persisted under filesDir/cover_cache/<id>. After that, every request
     * serves from disk — survives reinstalls (well, app-data wipes), works
     * offline, and never hits cloud again for the same id.
     */
    private fun handleBookCover(id: String): NanoHTTPD.Response? {
        val safeId = id.filter { it.isLetterOrDigit() }
        if (safeId.isEmpty()) return null
        val cached = File(coverCacheDir, safeId)
        if (cached.isFile && cached.length() > 0) {
            val mime = sniffImageMime(cached) ?: "image/jpeg"
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, mime, FileInputStream(cached), cached.length(),
            )
        }
        // Cache miss → fetch from cloud and persist.
        return try {
            val req = Request.Builder().url("$cloudBaseUrl/api/book/$id/cover").get().build()
            val resp = cloud.execute { req }
            val bytes = resp.body?.bytes()
            val mime = resp.header("content-type") ?: "image/jpeg"
            val ok = resp.isSuccessful && mime.startsWith("image/")
            resp.close()
            if (ok && bytes != null && bytes.isNotEmpty()) {
                cached.writeBytes(bytes)
                NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, mime,
                    java.io.ByteArrayInputStream(bytes), bytes.size.toLong(),
                )
            } else null  // fall through (will hit cloud passthrough → 404)
        } catch (e: Exception) {
            Log.i(TAG, "cover fetch failed for $id (offline?): ${e.message}")
            null
        }
    }

    private fun cachedCoverFor(id: String): File? {
        val safeId = id.filter { it.isLetterOrDigit() }
        if (safeId.isEmpty()) return null
        val f = File(coverCacheDir, safeId)
        return if (f.isFile && f.length() > 0) f else null
    }

    private fun sniffImageMime(f: File): String? {
        val head = ByteArray(8)
        FileInputStream(f).use { it.read(head) }
        return when {
            head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() -> "image/jpeg"
            head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() -> "image/png"
            head[0] == 'G'.code.toByte() && head[1] == 'I'.code.toByte() -> "image/gif"
            head[0] == 'R'.code.toByte() && head[1] == 'I'.code.toByte() -> "image/webp"
            else -> null
        }
    }

    /**
     * Journals and passages are answered from the local copy, which is brought
     * up to date with cloud first whenever cloud can be reached. The web UI
     * polls this while a journal is open, so it must answer promptly offline.
     */
    private fun handleJournalSync(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val since = session.queryParameterString
            ?.split('&')
            ?.firstOrNull { it.startsWith("since=") }
            ?.removePrefix("since=")
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "application/json; charset=utf-8",
            journal.sync(since).toString(),
        )
    }

    /**
     * A highlight, note, tag or journal change. Written to the local copy
     * first, so it is safe whatever the network does, then offered to cloud.
     */
    private fun handleJournalPut(session: NanoHTTPD.IHTTPSession, uri: String): NanoHTTPD.Response {
        val (kind, id) = JOURNAL_DOC.matchEntire(uri)!!.destructured
        val result = journal.put(kind, id, readBody(session))
            ?: return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                "application/json",
                """{"ok":false,"error":"invalid document"}""",
            )
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "application/json; charset=utf-8",
            result.toString(),
        )
    }

    /**
     * Hooked into the existing "Refresh library" button. Flushes any dirty
     * progress rows we couldn't push at write-time, then returns a full library
     * payload — the web UI feeds this response straight into setLibraryData(),
     * exactly like /api/library, so it MUST carry { books, groups }. A status
     * object here empties the library on screen.
     *
     * Online: the cloud's refresh returns a fresh payload; cache and return it.
     * Offline: fall back to the last good cache. Never
     * blow away the cache on a failed refresh — that's how a transient outage
     * turned into an empty library.
     */
    private fun handleLibraryRefresh(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        flushDirty()
        val body = readBody(session)
        val cloudPayload: String? = try {
            val req = Request.Builder()
                .url("$cloudBaseUrl/api/library/refresh")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            val resp = cloud.execute { req }
            val s = resp.body?.string().orEmpty()
            val ok = resp.isSuccessful
            resp.close()
            when {
                !ok -> { Log.w(TAG, "library/refresh: cloud HTTP ${resp.code} — using local library"); null }
                !isLibrary(s) -> {
                    Log.w(TAG, "library/refresh: cloud body not JSON — using local library"); null
                }
                else -> { libraryCacheFile.writeText(s); tellShelf(s); s }
            }
        } catch (e: Exception) {
            Log.i(TAG, "library/refresh cloud forward failed (offline?): ${e.message}")
            null
        }

        return libraryResponse(cloudPayload)
    }

    /**
     * Push every dirty queue row to cloud, progress and journal alike. Returns
     * count successfully synced.
     */
    fun flushDirty(): Int {
        val n = journal.flushDirty() + places.flush()
        if (n > 0) Log.i(TAG, "flushDirty: pushed $n row(s)")
        return n
    }

    fun isWaiting() = journal.isWaiting() || places.isWaiting()

    /** Called when something has to wait for the server. */
    fun onWaiting(tell: () -> Unit) { places.onWaiting = tell; journal.onWaiting = tell }

    private fun answer(a: PlaceMirror.Answer) = NanoHTTPD.newFixedLengthResponse(
        NanoHTTPD.Response.Status.lookup(a.code), "application/json; charset=utf-8", a.body.toString(),
    )

    private fun readBody(session: NanoHTTPD.IHTTPSession): String {
        val len = session.headers["content-length"]?.toIntOrNull() ?: return ""
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = session.inputStream.read(buf, read, len - read)
            if (n <= 0) break
            read += n
        }
        return String(buf, Charsets.UTF_8)
    }
}
