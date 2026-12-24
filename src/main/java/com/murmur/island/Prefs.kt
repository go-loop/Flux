package com.murmur.island

import android.content.Context
import android.content.SharedPreferences

/** Single SharedPreferences file used by the setup screen, the overlay service and the WebView UI. */
object Prefs {
    fun of(c: Context): SharedPreferences = c.getSharedPreferences("murmur", Context.MODE_PRIVATE)

    const val EDGE = "e"             // docked edge: t | b | l | r
    const val CENTER = "c"           // centre of the island along that edge, 0..1 of the screen length
    const val DEFAULT_MODE = "def"   // 0 capsule, 1 peek, 2 expanded
    const val LAST_MODE = "lm"       // mode to come back to after the line is swiped away
    const val SIZES = "sz"           // JSON: per mode + orientation [widthRem, heightRem]  (remembered manual resizes)
    const val HIDDEN = "hid"         // collapsed to a line at the screen edge
    const val PREV_EDGE = "pe"       // where the island was before it was collapsed
    const val PREV_CENTER = "pc"
    const val AUTO = "auto"          // pause on headphone disconnect, resume on reconnect
}
