package com.readershell.ebook

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.readershell.core.CloudClient
import com.readershell.core.ProgressQueue
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The device's clocks, apart so that tests can set them. */
interface DeviceClock {
    /** What the device believes the time is. May be wrong, and may jump. */
    fun wall(): Long
    /** Counts on while the device sleeps, and starts again when it restarts. */
    fun sinceBoot(): Long
    fun boot(): Int

    class Real(private val ctx: Context) : DeviceClock {
        override fun wall() = System.currentTimeMillis()
        override fun sinceBoot() = SystemClock.elapsedRealtime()
        override fun boot() = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }
}

/**
 * Reading places and bookmarks, between the web pages and the server.
 *
 * With a connection the server decides, and its answer goes back unchanged: the
 * entry it stored, or a refusal with the newer place another device saved. This
 * never says a place is saved on the server when it isn't.
 *
 * Without one, a place is kept here and sent later with how long ago it was
 * read, so that the server can tell which of two places was read last.
 *
 * One row per book. The row holds the place as the pages see it, plus what is
 * ours alone, under names starting with "_":
 *   _base, _first  what the server held when this device last heard from it
 *   _boot, _since, _wall  when the place was read, by each clock
 *   _idle    the page was only shown again, not read
 *   _reset   the book has to be reset on the server first
 *
 * A place kept here gets a token of our own as its `last_opened`, recognizable
 * by its nine decimals. The pages hand it back as `base` like any other, and
 * [baseOf] puts back what the server knows.
 */
class PlaceMirror(
    private val cloud: CloudClient,
    private val places: ProgressQueue,
    private val marks: ProgressQueue,
    private val cloudBaseUrl: String,
    private val cache: File,
    private val clock: DeviceClock,
) {
    class Answer(val code: Int, val body: JSONObject)

    /** Called when something has to wait for the server. */
    @Volatile var onWaiting: (() -> Unit)? = null

    // Held while talking to the server, so that saves arrive in reading order.
    private val sending = ReentrantLock()

    private enum class Sent { ACCEPTED, REFUSED, KEPT, UNREACHABLE }
    private class Reply(val sent: Sent, val body: JSONObject? = null)

    // ---- Places ----

    fun save(raw: String): Answer {
        val asked = parse(raw) ?: JSONObject()
        val book = asked.optString("book_id")
        if (book.isEmpty()) return bad("book_id required")
        return sending.withLock {
            // What was read earlier goes first. The server has to judge it on its
            // own, before it can judge the page being read now.
            val before = row(book)
            val outOfReach = before != null && before.dirty &&
                send(book, before.place, live = false).sent == Sent.UNREACHABLE
            val held = row(book)
            val place = JSONObject().put("cfi", asked.opt("cfi")).put("percent", asked.opt("percent"))
            baseOf(asked, held?.place).let { (base, first) -> place.put("_base", base ?: JSONObject.NULL).put("_first", first) }
            if (held != null && held.dirty && held.place.optBoolean("_reset")) place.put("_reset", true)
            place.put("last_opened", token(place, held?.place))
            stampRead(place, held, asked, book)
            store(book, place, dirty = true)
            val live = !asked.has("age")
            val reply = if (outOfReach) Reply(Sent.UNREACHABLE) else send(book, place, live)
            when (reply.sent) {
                Sent.ACCEPTED, Sent.REFUSED -> Answer(if (reply.sent == Sent.ACCEPTED) 200 else 409, reply.body!!)
                else -> {
                    onWaiting?.invoke()
                    Answer(200, JSONObject().put("ok", true).put("book_id", book).put("entry", shown(place))
                        .put("queued", true).put("synced", false))
                }
            }
        }
    }

    /** Forget a book's place here and on the server, now or when it can be reached. */
    fun reset(raw: String): Answer {
        val book = parse(raw)?.optString("book_id").orEmpty()
        if (book.isEmpty()) return bad("book_id required")
        sending.withLock {
            store(book, JSONObject().put("_reset", true), dirty = true)
            if (send(book, row(book)!!.place, live = false).sent != Sent.ACCEPTED) onWaiting?.invoke()
        }
        return Answer(200, JSONObject().put("ok", true).put("book_id", book))
    }

    /** Every place and bookmark: the server's, with what it hasn't got yet on top. */
    fun all(): JSONObject {
        var fresh: JSONObject? = null
        // Opening a book waits for this. If a save is stuck on a slow server,
        // what is here will do.
        if (sending.tryLock(2, TimeUnit.SECONDS)) {
            try { if (sendWaiting() != null) fresh = fetch() } finally { sending.unlock() }
        }
        val answer = fresh ?: cached() ?: JSONObject()
        val books = answer.optJSONObject("books") ?: JSONObject().also { answer.put("books", it) }
        for (r in places.all()) {
            val place = parse(r.payload) ?: continue
            val server = books.optJSONObject(r.key)
            when {
                r.dirty && !place.has("cfi") && !place.has("percent") -> books.remove(r.key)
                r.dirty -> books.put(r.key, shown(place))
                // The server is the authority. A book it no longer lists was reset.
                fresh != null -> if (server == null) places.delete(r.key)
                server == null || isAfter(place.optString("last_opened"), server.optString("last_opened")) ->
                    books.put(r.key, shown(place))
            }
        }
        val all = answer.optJSONObject("bookmarks") ?: JSONObject().also { answer.put("bookmarks", it) }
        for (book in marks.dirtyRows().mapNotNull { parse(it.payload)?.optString("book_id") }.toSet()) {
            val list = withWaitingMarks(book, all.optJSONArray(book))
            if (list.length() > 0) all.put(book, list) else all.remove(book)
        }
        return answer
    }

    // ---- Bookmarks ----

    fun bookmark(raw: String): Answer {
        val asked = parse(raw) ?: JSONObject()
        val book = asked.optString("book_id"); val cfi = asked.optString("cfi")
        if (book.isEmpty() || cfi.isEmpty()) return bad("book_id and cfi required")
        val key = "$book|$cfi"
        return sending.withLock {
            marks.upsert(key, asked, clock.wall().toDouble(), dirty = true)
            val reply = sendMark(key, asked)
            if (reply.sent == Sent.ACCEPTED) return@withLock Answer(200, reply.body!!)
            onWaiting?.invoke()
            Answer(200, JSONObject().put("ok", true).put("book_id", book).put("queued", true)
                .put("bookmarks", withWaitingMarks(book, cached()?.optJSONObject("bookmarks")?.optJSONArray(book))))
        }
    }

    // ---- Sending ----

    fun isWaiting() = places.dirtyRows().isNotEmpty() || marks.dirtyRows().isNotEmpty()

    /** Send everything the server hasn't got. Returns how many it answered for. */
    fun flush(): Int = sending.withLock { sendWaiting() ?: 0 }

    /** Null when the server is out of reach: the rest would wait just as long. */
    private fun sendWaiting(): Int? {
        var done = 0
        for (r in places.dirtyRows()) {
            val place = parse(r.payload)
            if (place == null) { places.delete(r.key); continue }
            when (send(r.key, place, live = false).sent) {
                Sent.UNREACHABLE -> return null
                Sent.KEPT -> {}
                else -> done++
            }
        }
        for (r in marks.dirtyRows()) {
            val mark = parse(r.payload)
            if (mark == null) { marks.delete(r.key); continue }
            when (sendMark(r.key, mark).sent) {
                Sent.UNREACHABLE -> return null
                Sent.ACCEPTED -> done++
                else -> {}
            }
        }
        return done
    }

    /** Offer a place to the server and record what it said. */
    private fun send(book: String, place: JSONObject, live: Boolean): Reply {
        if (place.optBoolean("_reset")) {
            val reply = post("/api/progress/reset", JSONObject().put("book_id", book)) { it.optBoolean("ok") }
            if (reply.sent != Sent.ACCEPTED) return reply
            if (!place.has("cfi") && !place.has("percent")) { places.delete(book); return reply }
            place.remove("_reset")
            place.put("_base", JSONObject.NULL).put("_first", true)
            store(book, place, dirty = true)
        }
        val body = JSONObject().put("book_id", book).put("cfi", place.opt("cfi")).put("percent", place.opt("percent"))
            .put("base", place.opt("_base") ?: JSONObject.NULL).put("first", place.optBoolean("_first"))
        // A page that was only shown again is not a later read than another device's.
        if (!live && !place.optBoolean("_idle")) body.put("age", age(place))
        val reply = post("/api/progress", body) { it.optJSONObject("entry") != null }
        val entry = reply.body?.optJSONObject("entry") ?: return reply
        if (reply.sent == Sent.ACCEPTED || reply.sent == Sent.REFUSED) {
            val kept = JSONObject(entry.toString())
            // After a refusal the pages still show the old place. Until they take
            // the new one, what they save must keep being refused.
            kept.put("_base", if (reply.sent == Sent.ACCEPTED) entry.opt("last_opened") else place.opt("_base"))
            kept.put("_first", reply.sent == Sent.REFUSED && place.optBoolean("_first"))
            store(book, kept, dirty = false)
        }
        return reply
    }

    private fun sendMark(key: String, mark: JSONObject): Reply {
        val reply = post("/api/bookmarks", mark) { it.optJSONArray("bookmarks") != null }
        if (reply.sent == Sent.ACCEPTED) {
            marks.delete(key)
            val all = cached() ?: JSONObject().put("books", JSONObject())
            val lists = all.optJSONObject("bookmarks") ?: JSONObject().also { all.put("bookmarks", it) }
            lists.put(mark.optString("book_id"), reply.body!!.getJSONArray("bookmarks"))
            remember(all)
        }
        return reply
    }

    /**
     * Only an answer shaped like HonLib's counts. A hotel's sign-in page or a
     * tunnel's error can arrive with any status, and must not pass for a save.
     */
    private fun post(path: String, body: JSONObject, valid: (JSONObject) -> Boolean): Reply = try {
        cloud.execute {
            Request.Builder().url(cloudBaseUrl + path)
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        }.use { resp ->
            val answer = parse(resp.body?.string())?.takeIf(valid)
            when {
                answer == null -> Reply(Sent.KEPT)
                resp.isSuccessful -> Reply(Sent.ACCEPTED, answer)
                resp.code == 409 && answer.optBoolean("stale") -> Reply(Sent.REFUSED, answer)
                else -> Reply(Sent.KEPT)
            }
        }
    } catch (e: Exception) {
        Log.i(TAG, "POST $path: no answer (${e.message})")
        Reply(Sent.UNREACHABLE)
    }

    private fun fetch(): JSONObject? = try {
        cloud.execute { Request.Builder().url("$cloudBaseUrl/api/progress").get().build() }.use { resp ->
            if (!resp.isSuccessful) null
            else parse(resp.body?.string())?.takeIf { it.optJSONObject("books") != null }?.also(::remember)
        }
    } catch (e: Exception) {
        Log.i(TAG, "GET /api/progress: no answer (${e.message})")
        null
    }

    private fun cached(): JSONObject? =
        if (cache.isFile) parse(cache.readText())?.takeIf { it.optJSONObject("books") != null } else null

    private fun remember(all: JSONObject) {
        val tmp = File(cache.path + ".tmp")
        tmp.writeText(all.toString())
        tmp.renameTo(cache)
    }

    // ---- What a place stands for ----

    private class Held(val place: JSONObject, val dirty: Boolean)

    private fun row(book: String): Held? =
        places.get(book)?.let { r -> parse(r.payload)?.let { Held(it, r.dirty) } }

    private fun store(book: String, place: JSONObject, dirty: Boolean) =
        places.upsert(book, place, clock.wall().toDouble(), dirty)

    /** The server's token behind the one the pages sent, and whether they saw no place at all. */
    private fun baseOf(asked: JSONObject, held: JSONObject?): Pair<String?, Boolean> {
        val base = asked.text("base")
        if (base != null && !OURS.containsMatchIn(base)) return base to false
        if (base == null) return null to asked.optBoolean("first")
        // One of our tokens with nothing left to say what it stood for. Claim to
        // know of no place, so that the server refuses rather than overwrites.
        if (held == null) return null to true
        return held.text("_base") to (held.optBoolean("_first") || held.text("_base") == null)
    }

    /** Record when this was read, unless the page is the one we already had. */
    private fun stampRead(place: JSONObject, held: Held?, asked: JSONObject, book: String) {
        val cfi = place.text("cfi")
        val same = cfi != null && held != null && held.place.text("cfi") == cfi
        if (same && held!!.dirty) {
            for (k in listOf("_boot", "_since", "_wall", "_idle")) if (held.place.has(k)) place.put(k, held.place.get(k))
            return
        }
        val server = cached()?.optJSONObject("books")?.optJSONObject(book)
        place.put("_idle", same || (held == null && cfi != null && server?.text("cfi") == cfi))
        val ago = (asked.optDouble("age", 0.0).takeIf { it >= 0 } ?: 0.0) * 1000
        place.put("_boot", clock.boot()).put("_since", clock.sinceBoot() - ago.toLong()).put("_wall", clock.wall() - ago.toLong())
    }

    /** Seconds since a place was read, or -1 when neither clock can tell. */
    private fun age(place: JSONObject): Double {
        if (!place.has("_since")) return -1.0
        val since = if (place.optInt("_boot") == clock.boot()) clock.sinceBoot() - place.getLong("_since")
                    else clock.wall() - place.getLong("_wall")
        return if (since >= 0) since / 1000.0 else -1.0
    }

    /** A token of our own, later than every one the pages can have for this book. */
    private fun token(place: JSONObject, held: JSONObject?): String {
        val known = listOfNotNull(place.text("_base"), held?.text("last_opened")).mapNotNull(::time)
        val at = (known + Instant.ofEpochMilli(clock.wall() - 1)).max().toEpochMilli() + 1
        return Instant.ofEpochMilli(at).toString().substringBefore('Z').substringBefore('.') +
            ".%03d000001Z".format(Locale.US, at % 1000)
    }

    private fun withWaitingMarks(book: String, have: JSONArray?): JSONArray {
        val list = (0 until (have?.length() ?: 0)).mapNotNull { have!!.optJSONObject(it) }.toMutableList()
        for (r in marks.dirtyRows()) {
            val m = parse(r.payload)?.takeIf { it.optString("book_id") == book } ?: continue
            list.removeAll { it.optString("cfi") == m.optString("cfi") }
            if (m.optBoolean("bookmarked")) list += JSONObject().put("cfi", m.optString("cfi"))
                .put("percent", m.optDouble("percent", 0.0)).put("label", m.text("label") ?: "Bookmark")
                .put("created_at", Instant.ofEpochMilli(r.updated.toLong()).toString())
        }
        return JSONArray(list)
    }

    private fun shown(place: JSONObject) = JSONObject(place.toString()).apply {
        keys().asSequence().filter { it.startsWith("_") }.toList().forEach(::remove)
    }

    private fun isAfter(a: String, b: String): Boolean = (time(a) ?: Instant.EPOCH).isAfter(time(b) ?: Instant.EPOCH)
    private fun time(s: String): Instant? = try { OffsetDateTime.parse(s).toInstant() } catch (_: Exception) { null }
    private fun parse(s: String?): JSONObject? = try { JSONObject(s ?: "") } catch (_: Exception) { null }
    private fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).ifEmpty { null }
    private fun bad(why: String) = Answer(400, JSONObject().put("ok", false).put("error", why))

    companion object {
        private const val TAG = "ReaderShellPlaces"
        private val OURS = Regex("\\.\\d{9}Z$")
    }
}
