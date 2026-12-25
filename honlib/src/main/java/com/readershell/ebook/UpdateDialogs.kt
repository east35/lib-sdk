package com.readershell.ebook

import android.app.Activity
import android.app.AlertDialog

/** The questions and the progress around installing an update. */
object UpdateDialogs {
    fun offer(activity: Activity, updater: AppUpdater, release: AppUpdater.Release, onClosed: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle("Version ${release.name} is ready")
            .setMessage(release.notes.ifEmpty { "Your books and places stay as they are." })
            .setPositiveButton("Update") { _, _ -> install(activity, updater, release) }
            .setNegativeButton("Not this version") { _, _ -> updater.later(release) }
            .setOnDismissListener { onClosed() }
            .show()
    }

    fun install(activity: Activity, updater: AppUpdater, release: AppUpdater.Release) {
        var cancelled = false
        val waiting = AlertDialog.Builder(activity).setTitle("Downloading version ${release.name}").setMessage("0%")
            .setNegativeButton("Cancel") { _, _ -> cancelled = true }
            .setCancelable(false).show()
        fun onScreen(run: () -> Unit) = activity.runOnUiThread { if (!activity.isFinishing && !activity.isDestroyed) run() }
        Thread {
            var shown = 0
            val problem = try {
                val apk = updater.download(release, { cancelled || activity.isDestroyed }) {
                    // An e-ink screen flashes for each change, so not for every percent.
                    if (it >= shown + 10) { shown = it; onScreen { waiting.setMessage("$it%") } }
                }
                onScreen { if (!cancelled) activity.startActivity(updater.installer(apk)) }
                null
            } catch (e: AppUpdater.Refused) {
                e.message
            } catch (_: Exception) {
                "The update couldn't be downloaded. Check your connection and try again."
            }
            onScreen {
                waiting.dismiss()
                if (problem != null && !cancelled) AlertDialog.Builder(activity).setMessage(problem).setPositiveButton("OK", null).show()
            }
        }.start()
    }
}
