package com.readershell.ebook

import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.readershell.core.CloudClient
import com.readershell.core.Credentials
import com.readershell.core.WrongServerException
import okhttp3.Request
import java.text.Normalizer

/** The library's address and password, and which of its books this device keeps. */
class SetupActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var books: TextView
    private lateinit var every: CheckBox
    private val app get() = application as EbookApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        findViewById<TextView>(R.id.title).text = applicationInfo.loadLabel(packageManager)
        val address = findViewById<EditText>(R.id.cloud_url)
        val password = findViewById<EditText>(R.id.password)
        val save = findViewById<Button>(R.id.save)
        status = findViewById(R.id.status)
        books = findViewById(R.id.books_status)
        every = findViewById(R.id.keep_every)

        address.setText(app.prefs.getString(EbookApp.KEY_CLOUD_URL, null)?.ifEmpty { null } ?: BuildConfig.DEFAULT_CLOUD_URL)
        password.setText(app.auth.password ?: "")
        every.setOnClickListener {
            app.shelf?.keepEvery(every.isChecked)
            app.saveBooks()
            showBooks()
        }

        save.setOnClickListener {
            val url = addressOf(address.text.toString())
            address.setText(url)
            val pwd = password.text.toString()
            if (url.length < 12) { status.text = "Enter your library's address."; return@setOnClickListener }
            if (pwd.isEmpty()) { status.text = "Enter your library's password."; return@setOnClickListener }
            save.isEnabled = false
            status.text = "Connecting\u2026"
            Thread {
                val problem = check(url, pwd)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    save.isEnabled = true
                    if (problem != null) status.text = problem else done(url, pwd)
                }
            }.start()
        }
    }

    companion object {
        /** The address as meant. The keyboards of some e-readers type the wide
         * signs of Chinese, such as a colon that looks almost the same. */
        fun addressOf(typed: String): String =
            Normalizer.normalize(typed, Normalizer.Form.NFKC).filterNot { it.isWhitespace() }.replace('\u3002', '.').trimEnd('/')
                .let { if (it.contains("://")) it else "https://$it" }
    }

    /** What is wrong with this address and password, or null. Nothing is stored yet. */
    private fun check(url: String, pwd: String): String? {
        val cloud = try {
            CloudClient(EbookConfig(url), object : Credentials { override val password = pwd }, testApp = BuildConfig.TEST_APP)
        } catch (_: IllegalArgumentException) { return "That isn't an address." }
        return try {
            cloud.execute { Request.Builder().url("$url/api/config").build() }.use { resp ->
                when {
                    resp.isSuccessful -> null
                    cloud.passwordRefused -> "The password isn't right."
                    resp.code == 401 -> "The library asks to wait before trying another password."
                    else -> "No library answers at that address."
                }
            }
        } catch (e: WrongServerException) {
            e.message
        } catch (_: IllegalArgumentException) {
            "That isn't an address."
        } catch (_: Exception) {
            "The library can't be reached. Check the address and your connection."
        }
    }

    private fun done(url: String, pwd: String) {
        app.prefs.edit().putString(EbookApp.KEY_CLOUD_URL, url).apply()
        app.auth.password = pwd
        app.reload()
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        finish()
    }

    // The count goes up while books arrive.
    private val again = Runnable { showBooks() }

    private fun showBooks() {
        books.removeCallbacks(again)
        val s = app.shelf?.status()
        every.isEnabled = s != null
        every.isChecked = s?.every ?: true
        books.text = when {
            s == null -> ""
            s.wanted == 0 -> "No books saved on this device yet."
            else -> "${s.saved} of ${s.wanted} books saved, ${Formatter.formatShortFileSize(this, s.bytes)}." + when (s.state) {
                BookShelf.State.FULL -> " This device is almost full."
                BookShelf.State.WAITING_FOR_WIFI -> " The rest will follow on Wi-Fi."
                BookShelf.State.NO_ANSWER -> " The library stopped answering. It will be tried again."
                BookShelf.State.DONE -> ""
            }
        }
        if (s != null && s.saved < s.wanted) books.postDelayed(again, 2_000)
    }

    private fun showVersion(checked: Boolean? = null) {
        val release = app.appUpdater.available()
        findViewById<TextView>(R.id.version).text = "Version ${BuildConfig.VERSION_NAME}." + when {
            release != null -> " Version ${release.name} is ready."
            checked == true -> " This is the newest."
            checked == false -> " Updates can't be looked up right now."
            else -> ""
        }
        val button = findViewById<Button>(R.id.update)
        button.isEnabled = true
        button.text = if (release != null) "Update" else "Look for updates"
        button.setOnClickListener {
            if (release != null) UpdateDialogs.install(this, app.appUpdater, release) else {
                button.isEnabled = false
                app.checkForNewApp(force = true) { if (!isDestroyed) showVersion(it) }
            }
        }
    }

    override fun onResume() { super.onResume(); showBooks(); showVersion() }
    override fun onPause() { books.removeCallbacks(again); super.onPause() }
}
