package com.murmur.island

import android.content.Context
import android.content.SharedPreferences

/** Single SharedPreferences file used by the setup screen, the overlay service and the WebView UI. */
object Prefs {
    fun of(c: Context): SharedPreferences = c.getSharedPreferences("murmur", Context.MODE_PRIVATE)

    // keys
    const val EDGE = "e"        // docked edge: t | b | l | r
    const val OFFSET = "o"      // position along that edge, 0..1
    const val DEFAULT_MODE = "def"   // 0 capsule, 1 peek, 2 expanded
    const val SIZES = "sz"      // JSON: per mode + orientation [widthRem, heightRem]
    const val HIDDEN = "hid"    // island is tucked away at the screen edge
    const val AUTO = "auto"     // pause on headphone disconnect, resume on reconnect
}
