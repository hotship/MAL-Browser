package com.shixu.minibrowser.shortcut

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.shixu.minibrowser.data.BrowserDatabase
import com.shixu.minibrowser.browserDataAvailable

class ShortcutPinnedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val shortcutId = intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_ID) ?: return
        if (!context.browserDataAvailable()) return
        BrowserDatabase(context).use { db ->
            db.markPinConfirmed(shortcutId)
        }
    }
}
