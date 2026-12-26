package com.infohub.app.ui

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import com.infohub.app.InfoHubApp
import com.infohub.app.R

/**
 * Transparent bridge activity launched by the desktop widget's quick-clip button.
 * Reads the clipboard inside onWindowFocusChanged(true) to comply with Android 10+
 * background clipboard access restrictions, enqueues idempotently, and exits immediately.
 */
class QuickClipBridgeActivity : Activity() {

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true

        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val raw = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
            ?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) {
            Toast.makeText(this, getString(R.string.clipboard_empty_toast), Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val app = application as InfoHubApp
        app.executor.execute {
            app.repository.enqueueSharedText(raw)
            app.repository.processPendingClipsQueue()
        }
        Toast.makeText(this, getString(R.string.widget_clip_queued), Toast.LENGTH_SHORT).show()
        finish()
    }
}
