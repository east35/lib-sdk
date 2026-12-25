package com.readershell.ebook

import android.util.Log
import com.readershell.core.CloudClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The books kept on this device, in the app's own storage.
 *
 * The server's list says what every book's file contains, by its SHA-256. Files
 * are kept under that name, so a book that was renamed or moved needs no new
 * download, and one that arrived damaged can't be mistaken for the real one.
 *
 * Every book is kept unless the reader removed it here, or chose to pick books
 * by hand. A book is known by its `key`, which survives its file being renamed
 * and edited.
 *
 * [refresh] is told about each list the server sends. [sync] then does the work.
 */
class BookShelf(
    private val dir: File,
    private val cloud: CloudClient,
    private val cloudBaseUrl: String,
    /** Whether books may be downloaded now, which costs data on a phone plan. */
    private val mayDownload: () -> Boolean,
    private val freeSpace: () -> Long = { dir.usableSpace },
    private val onSaved: (id: String) -> Unit = {},
) {
    private class Book(val id: String, val key: String, val sha: String, val size: Long, val opened: String)

    enum class State { DONE, WAITING_FOR_WIFI, NO_ANSWER, FULL }

    class Status(val every: Boolean, val saved: Int, val wanted: Int, val bytes: Long, val state: State, val gone: Int)

    private val stateFile = File(dir, "shelf.json")
    private val data = Any()          // guards everything below, never held for long
    private val working = ReentrantLock()  // one sync at a time

    private var books: Map<String, Book> = emptyMap()
    private var every = true
    private val removed = mutableSetOf<String>()
    private val picked = mutableSetOf<String>()
    private val files = mutableMapOf<String, String>()  // sha -> key, for what is on disk
    private val keepAnyway = mutableSetOf<String>()     // gone from the library, but the reader said to keep it
    private var gone = 0
    @Volatile private var state = State.DONE

    init {
        dir.mkdirs()
        try {
            val s = JSONObject(stateFile.readText())
            every = s.optBoolean("every", true)
            s.optJSONArray("removed").each(removed::add)
            s.optJSONArray("picked").each(picked::add)
            s.optJSONArray("keepAnyway").each(keepAnyway::add)
            s.optJSONObject("files")?.let { f -> f.keys().forEach { if (file(it).isFile) files[it] = f.getString(it) } }
        } catch (_: Exception) { /* first start, or a state to build again from the list */ }
    }

    // ---- What the pages and the setup screen ask ----

    fun isKept(id: String): Boolean = synchronized(data) { books[id]?.let(::wanted) ?: false }
    fun isSaved(id: String): Boolean = saved(id) != null

    /** The file for exactly this version of the book. */
    fun saved(id: String): File? = synchronized(data) {
        val book = books[id] ?: return null
        if (book.sha in files) file(book.sha).takeIf { it.isFile } else null
    }

    /** An earlier version, for when the server can't be reached for the new one. */
    fun older(id: String): File? = synchronized(data) {
        val book = books[id] ?: return null
        files.entries.firstOrNull { it.value == book.key }?.let { file(it.key) }?.takeIf { it.isFile }
    }

    fun status(): Status = synchronized(data) {
        val want = books.values.filter(::wanted)
        Status(every, want.count { it.sha in files }, want.size, files.keys.sumOf { file(it).length() }, state, gone)
    }

    /** Keep or remove one book. Null when there is no such book. */
    fun keep(id: String, keep: Boolean): Boolean? = synchronized(data) {
        val book = books[id] ?: return null
        if (keep) { removed -= book.key; picked += book.key } else { removed += book.key; picked -= book.key }
        tidy()
        save()
        keep
    }

    fun keepEvery(on: Boolean) = synchronized(data) {
        // Switching to picking by hand starts from what is here.
        if (every && !on) picked += books.values.filter { it.sha in files && wanted(it) }.map { it.key }
        every = on
        tidy()
        save()
    }

    /** The answer to [Status.gone]: many books left the library at once. */
    fun removeGone(yes: Boolean) = synchronized(data) {
        val keys = goneKeys()
        if (yes) keys.forEach(::drop) else keepAnyway += keys
        gone = 0
        save()
    }

    // ---- Keeping up with the library ----

    /** Take in the server's list. Only [fresh] ones say that a book is gone. */
    fun refresh(library: JSONObject, fresh: Boolean) = synchronized(data) {
        val list = library.optJSONArray("books") ?: return@synchronized
        val next = (0 until list.length()).mapNotNull { i ->
            val b = list.optJSONObject(i) ?: return@mapNotNull null
            val sha = b.optString("sha256"); val id = b.optString("id")
            if (id.isEmpty() || !SHA.matches(sha)) return@mapNotNull null
            Book(id, b.optString("key").ifEmpty { id }, sha, b.optLong("size"), if (b.isNull("last_opened")) "" else b.optString("last_opened"))
        }
        // No usable books: a server too old to say, or a library folder that
        // isn't there just now. Neither means that every book is gone.
        if (next.isEmpty()) return@synchronized
        books = next.associateBy { it.id }
        if (fresh && next.size == list.length()) {
            val keys = goneKeys()
            if (keys.size > ASK_ABOVE) gone = keys.size else { keys.forEach(::drop); gone = 0 }
            tidy()
            save()
        }
    }

    /**
     * Download what is missing, books being read first. Stops at [cancelled], and
     * where it stopped it goes on next time. False when it should be tried again.
     */
    fun sync(cancelled: () -> Boolean = { false }): Boolean = working.withLock {
        var all = true
        while (!cancelled()) {
            val book = synchronized(data) {
                books.values.filter { wanted(it) && it.sha !in files && it.sha !in skip }.maxByOrNull { it.opened }
            } ?: break
            if (!mayDownload()) { state = State.WAITING_FOR_WIFI; return@withLock false }
            if (freeSpace() < book.size - part(book.sha).length() + SPARE_SPACE) { state = State.FULL; return@withLock true }
            try {
                if (download(book, cancelled)) {
                    synchronized(data) { files[book.sha] = book.key; tidy(); save() }
                    onSaved(book.id)
                } else if (!cancelled()) { skip += book.sha; all = false }
            } catch (e: IOException) {
                Log.i(TAG, "download stopped: ${e.message}")
                state = State.NO_ANSWER
                skip.clear()
                return@withLock false
            }
        }
        skip.clear()
        state = if (all) State.DONE else State.NO_ANSWER
        all && !cancelled()
    }

    // Files that didn't match the list, for the rest of one sync.
    private val skip = mutableSetOf<String>()

    /** False when what arrived isn't the file the list describes. */
    private fun download(book: Book, cancelled: () -> Boolean): Boolean {
        val part = part(book.sha)
        if (part.length() > book.size) part.delete()
        val have = part.length()
        if (have < book.size || !part.isFile) cloud.execute {
            Request.Builder().url("$cloudBaseUrl/api/book/${book.id}/file")
                .apply { if (have > 0) header("Range", "bytes=$have-") }.build()
        }.use { resp ->
            if (resp.code == 416) { part.delete(); return false }
            if (resp.code == 404) return false
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            // A network that wants a sign-in first answers with a page of its own.
            if (resp.header("Content-Type")?.startsWith("application/epub") != true) throw IOException("not a book")
            val goesOn = resp.code == 206 && resp.header("Content-Range")?.startsWith("bytes $have-") == true
            if (resp.code == 206 && !goesOn) { part.delete(); return false }
            FileOutputStream(part, goesOn).use { out ->
                val buffer = ByteArray(64 * 1024)
                val source = resp.body!!.byteStream()
                var length = if (goesOn) have else 0L
                while (true) {
                    if (cancelled()) return false
                    val n = source.read(buffer)
                    if (n < 0) break
                    length += n
                    // A sign-in page or another file: no need to take all of it.
                    if (length > book.size) { out.close(); part.delete(); return false }
                    out.write(buffer, 0, n)
                }
                out.fd.sync()
            }
        }
        if (part.length() < book.size) throw IOException("the connection ended early")
        if (hash(part) != book.sha) { part.delete(); return false }
        return part.renameTo(file(book.sha))
    }

    // ---- Under the lock ----

    private fun wanted(b: Book) = if (every) b.key !in removed else b.key in picked

    private fun goneKeys(): Set<String> {
        val here = books.values.mapTo(mutableSetOf()) { it.key }
        return files.values.filterTo(mutableSetOf()) { it !in here && it !in keepAnyway }
    }

    private fun drop(key: String) {
        files.filterValues { it == key }.keys.toList().forEach { file(it).delete(); files -= it }
    }

    /** Delete what the reader doesn't keep, and versions that have been replaced. */
    private fun tidy() {
        val byKey = books.values.groupBy { it.key }
        for ((sha, key) in files.toMap()) {
            val now = byKey[key] ?: continue
            val replaced = now.none { it.sha == sha } && now.all { it.sha in files }
            if (now.none(::wanted) || replaced) { file(sha).delete(); files -= sha }
        }
        val current = books.values.mapTo(mutableSetOf()) { it.sha }
        dir.listFiles { f -> f.name.endsWith(".part") }?.forEach { if (it.name.removeSuffix(".part") !in current) it.delete() }
    }

    private fun save() {
        val tmp = File(dir, "shelf.json.tmp")
        tmp.writeText(JSONObject().put("every", every).put("removed", JSONArray(removed)).put("picked", JSONArray(picked))
            .put("keepAnyway", JSONArray(keepAnyway)).put("files", JSONObject(files as Map<*, *>)).toString())
        tmp.renameTo(stateFile)
    }

    private fun file(sha: String) = File(dir, "$sha.epub")
    private fun part(sha: String) = File(dir, "$sha.part")

    private fun hash(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; md.update(buffer, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun JSONArray?.each(take: (String) -> Unit) { if (this != null) for (i in 0 until length()) take(getString(i)) }

    companion object {
        private const val TAG = "ReaderShellBooks"
        private const val ASK_ABOVE = 25
        /** Left free, so that a full device can still save places. */
        const val SPARE_SPACE = 200L * 1024 * 1024
        private val SHA = Regex("[0-9a-f]{64}")
    }
}
