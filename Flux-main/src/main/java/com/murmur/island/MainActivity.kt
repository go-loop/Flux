package com.murmur.island

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

// ───────────── setup screen ─────────────
class MainActivity : Activity() {
    private lateinit var col: LinearLayout

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 96, 64, 64)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        build()
        if (Settings.canDrawOverlays(this)) startOverlay(null)
    }

    private fun startOverlay(action: String?) {
        try {
            startForegroundService(Intent(this, OverlayService::class.java).apply { if (action != null) setAction(action) })
        } catch (e: Exception) {}
    }

    private fun perms(): Array<String> {
        val l = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) l.add("android.permission.POST_NOTIFICATIONS")
        if (Build.VERSION.SDK_INT >= 31) l.add("android.permission.BLUETOOTH_CONNECT")
        return l.toTypedArray()
    }

    private fun row(label: String, ok: Boolean, go: () -> Unit) {
        col.addView(Button(this).apply {
            text = (if (ok) "✓  " else "Allow:  ") + label
            isAllCaps = false
            isEnabled = !ok
            setOnClickListener { go() }
        })
    }

    private fun action(label: String, go: () -> Unit) {
        col.addView(Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { go() }
        })
    }

    private fun build() {
        col.removeAllViews()
        col.addView(TextView(this).apply { text = "Murmur"; textSize = 44f })
        col.addView(TextView(this).apply {
            text = "Grant these once. The island then floats over every app, shows only Spotify, and returns by itself after a restart.\n\n" +
                "• Tap the capsule to open it. Swipe sideways to skip a track.\n" +
                "• Hold the capsule, then drag it to any edge.\n" +
                "• Drag any edge of the island to resize its width and height separately.\n" +
                "• In the expanded view, long-press Capsule, Peek or Full to make it your default.\n" +
                "• Swipe it toward the screen edge to tuck it away. Swipe the little edge tab inward, or use the notification, to bring it back.\n"
            textSize = 15f
        })
        val pkg = Uri.parse("package:$packageName")
        row("Display over other apps", Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg))
        }
        val listener = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?.contains(packageName) == true
        row("Media access (to see what Spotify is playing)", listener) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        row("Notifications & Bluetooth (headphone detection and battery)",
            perms().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(perms(), 1)
        }
        val pm = getSystemService(PowerManager::class.java)
        row("Run in background without limits", pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg))
        }

        val sp = Prefs.of(this)
        action((if (sp.getBoolean(Prefs.AUTO, true)) "✓  " else "○  ") + "Pause when headphones disconnect, resume when they return") {
            sp.edit().putBoolean(Prefs.AUTO, !sp.getBoolean(Prefs.AUTO, true)).apply()
            build()
        }
        action("Bring the island back") { startOverlay(OverlayService.ACTION_SHOW) }
        action("Reset size, position and default mode") { startOverlay(OverlayService.ACTION_RESET) }

        col.addView(TextView(this).apply {
            text = "\nEverything stays on this device. The only network request is the lyrics lookup, which sends the track title, artist, album and length to lrclib.net."
            textSize = 13f
        })
    }

    override fun onRequestPermissionsResult(r: Int, p: Array<out String>, g: IntArray) = build()
}

class MediaListener : NotificationListenerService() {
    override fun onListenerConnected() {
        if (Settings.canDrawOverlays(this)) {
            try { startForegroundService(Intent(this, OverlayService::class.java)) } catch (e: Exception) {}
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Settings.canDrawOverlays(c)) {
            try { c.startForegroundService(Intent(c, OverlayService::class.java)) } catch (e: Exception) {}
        }
    }
}
