package com.readershell.ebook

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Finds a newer version of this app on its release page, and downloads it for
 * Android's own installer.
 *
 * A release belongs to this app when it has the file named [manifestName], which
 * says what the APK next to it is. The APK has to match the hash in there, be
 * this very app and be signed by the same key. Android checks the last two once
 * more. Nothing about the reader or the library is sent: this is a plain request
 * to a public page, without the library's address, password or cookies.
 */
class AppUpdater(
    private val ctx: Context,
    private val feed: String,
    private val manifestName: String,
    private val current: Int,
    private val now: () -> Long = System::currentTimeMillis,
    private val inspect: (File) -> Apk? = { inspectApk(ctx, it) },
) {
    class Release(val code: Int, val name: String, val notes: String, val url: String, val size: Long, val sha: String)
    class Apk(val packageName: String, val code: Int, val signedLikeThis: Boolean)
    /** Its message is meant to be shown. */
    class Refused(message: String) : IOException(message)

    private val prefs = ctx.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    private val http = OkHttpClient()
    private val dir = File(ctx.cacheDir, "updates")

    /** The newer version found last, if this isn't it by now. */
    fun available(): Release? = try {
        prefs.getString("release", null)?.let { JSONObject(it) }?.let(::release)?.takeIf { it.code > current }
    } catch (_: Exception) { null }

    /** What to show unasked: a newer version that wasn't put off. */
    fun toOffer(): Release? = available()?.takeIf { it.code > prefs.getInt("later", 0) }

    /** Say no more about this version. The next one is offered again. */
    fun later(r: Release) = prefs.edit().putInt("later", r.code).apply()

    /** True when it was looked up, or was not long ago. */
    @Synchronized
    fun check(force: Boolean = false): Boolean {
        val age = now() - prefs.getLong("checked", 0)
        if (!force && age in 0 until EVERY_MS) return true
        return try {
            val found = find()
            prefs.edit().putLong("checked", now()).putString("release", found?.toString()).apply()
            if (available() == null) dir.deleteRecursively()
            true
        } catch (_: Exception) { false }
    }

    private fun find(): JSONObject? {
        val releases = JSONArray(get(feed))
        for (i in 0 until releases.length()) {
            val assets = releases.getJSONObject(i).optJSONArray("assets") ?: continue
            val urls = (0 until assets.length()).map(assets::getJSONObject)
                .associate { it.getString("name") to it.getString("browser_download_url") }
            val manifest = JSONObject(get(urls[manifestName] ?: continue))
            if (manifest.optInt("minSdk") > Build.VERSION.SDK_INT) continue
            manifest.put("url", urls[manifest.getString("apk")] ?: continue)
            release(manifest)  // throws when something is missing
            return manifest
        }
        return null
    }

    private fun release(m: JSONObject) = Release(
        m.getInt("versionCode"), m.getString("versionName"), m.optString("notes"),
        m.getString("url"), m.getLong("size"), m.getString("sha256"),
    )

    private fun get(url: String): String = http.newCall(Request.Builder().url(url).build()).execute().use {
        if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
        it.body!!.string()
    }

    /** Download and check it. [progress] is told how much of 100 is done. */
    @Synchronized
    fun download(r: Release, cancelled: () -> Boolean = { false }, progress: (Int) -> Unit = {}): File {
        dir.mkdirs()
        val apk = File(dir, "${r.sha}.apk")
        dir.listFiles()?.forEach { if (it != apk) it.delete() }
        if (!apk.isFile) {
            val part = File(dir, "part")
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            http.newCall(Request.Builder().url(r.url).build()).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                part.outputStream().use { out ->
                    val source = resp.body!!.byteStream()
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) throw IOException("cancelled")
                        val n = source.read(buffer)
                        if (n < 0) break
                        done += n
                        if (done > r.size) break
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                        progress((done * 100 / r.size).toInt())
                    }
                }
            }
            if (done != r.size || digest.digest().joinToString("") { "%02x".format(it) } != r.sha) {
                part.delete()
                // Or the release was replaced: look it up again before the next try.
                prefs.edit().remove("checked").apply()
                throw Refused("The update arrived damaged. Try again.")
            }
            if (!part.renameTo(apk)) throw IOException("could not keep the update")
        }
        val app = inspect(apk)
        if (app == null || app.packageName != ctx.packageName || app.code != r.code || !app.signedLikeThis) {
            apk.delete()
            throw Refused("This update isn't from HonLib, so it was not installed.")
        }
        return apk
    }

    /** Opens Android's installer, which asks before it replaces the app. */
    fun installer(apk: File): Intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", apk), "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    companion object {
        private const val EVERY_MS = 6 * 60 * 60 * 1000L

        @Suppress("DEPRECATION")
        private fun inspectApk(ctx: Context, apk: File): Apk? {
            val pm = ctx.packageManager
            val flag = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            fun signers(p: android.content.pm.PackageInfo) =
                (if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else p.signatures)?.toSet()
            val other = pm.getPackageArchiveInfo(apk.path, flag) ?: return null
            val theirs = signers(other)
            // Some versions of Android don't tell for a file. The installer still checks.
            val same = theirs.isNullOrEmpty() || theirs == signers(pm.getPackageInfo(ctx.packageName, flag))
            return Apk(other.packageName, other.versionCode, same)
        }
    }
}
