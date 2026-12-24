package com.murmur.island

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import org.json.JSONArray
import org.json.JSONObject

/** Known headphone families. The brand decides which companion app "noise control" opens. */
enum class Brand(val key: String, val label: String, val pkg: String?, val app: String) {
    SONY("sony", "Sony", "com.sony.songpal.mdr", "Sony | Sound Connect"),
    SOUNDCORE("soundcore", "Soundcore", "com.oceanwing.soundcore", "Soundcore"),
    GENERIC("generic", "", null, "");

    companion object {
        // WH-CH720N, WH-1000XM5, WF-1000XM4, LinkBuds …
        private val sony = Regex("(?i)(^|[^a-z])(wh|wf)-?[a-z]{0,2}\\d|sony|linkbuds|\\bmdr-")
        // "Soundcore Life Q30", "soundcore Space One", "Liberty 4 NC", older "Anker …" names
        private val soundcore = Regex("(?i)soundcore|anker|\\bliberty\\b|\\blife ?(q|p|a|note|dot|u)\\d|\\bspace ?(one|q|a|nc)\\b")

        fun detect(name: String): Brand = when {
            sony.containsMatchIn(name) -> SONY
            soundcore.containsMatchIn(name) -> SOUNDCORE
            else -> GENERIC
        }
    }
}

data class Hp(
    val connected: Boolean,
    val name: String,
    val addr: String,
    val battery: Int,
    val brand: Brand,
    val wired: Boolean
) {
    /** Changes whenever a different device takes over, or the same device (dis)connects. */
    val key: String get() = if (connected) "$addr|$name" else "-"
}

object Headphones {
    val NONE = Hp(false, "", "", -1, Brand.GENERIC, false)

    /** Battery levels pushed by the system's BATTERY_LEVEL_CHANGED broadcast, by device address. */
    val bat = HashMap<String, Int>()

    // last connection event, polled by the UI through MediaHelper.json()
    @Volatile var seq = 0
    @Volatile private var evType = ""
    @Volatile private var evPaused = false
    @Volatile private var evResumed = false

    fun record(type: String, paused: Boolean, resumed: Boolean) {
        evType = type; evPaused = paused; evResumed = resumed; seq++
    }

    fun eventJson(): JSONObject = JSONObject().put("s", seq).put("t", evType).put("p", evPaused).put("r", evResumed)

    /** 2 = Bluetooth (classic or LE audio), 1 = wired / USB headset, 0 = not headphones. */
    private fun kind(t: Int): Int = when {
        t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> 2
        Build.VERSION.SDK_INT >= 31 && t == AudioDeviceInfo.TYPE_BLE_HEADSET -> 2
        t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_USB_HEADSET -> 1
        else -> 0
    }

    fun current(c: Context): Hp {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val best = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { kind(it.type) != 0 }
            .sortedWith(
                compareByDescending<AudioDeviceInfo> { kind(it.type) }
                    .thenByDescending { Brand.detect(it.productName?.toString().orEmpty()) != Brand.GENERIC }
            )
            .firstOrNull() ?: return NONE
        val wired = kind(best.type) == 1
        val name = if (wired) "Wired headphones" else best.productName?.toString().orEmpty().ifEmpty { "Headphones" }
        val addr = if (!wired && Build.VERSION.SDK_INT >= 28) best.address.orEmpty() else ""
        var b = if (wired) -1 else (bat[addr] ?: -1)
        if (!wired && addr.isNotEmpty()) {
            try {   // hidden API: works on many builds, silently ignored on the rest
                val bm = c.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                val dev = bm.adapter.getRemoteDevice(addr)
                val v = BluetoothDevice::class.java.getMethod("getBatteryLevel").invoke(dev) as Int
                if (v in 0..100) b = v
            } catch (e: Throwable) {}
        }
        return Hp(true, name, addr, b, Brand.detect(name), wired)
    }

    fun toJson(h: Hp): JSONObject = JSONObject()
        .put("c", h.connected).put("n", h.name).put("b", h.battery)
        .put("k", h.brand.key).put("bl", h.brand.label).put("app", h.brand.app).put("w", h.wired)

    /** Every output the system offers, best first (used by the Sound tab). */
    fun outputs(c: Context): JSONArray {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val list = ArrayList<Triple<String, String, Int>>()
        for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            val n = d.productName?.toString().orEmpty()
            val t = when {
                d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Triple("Tablet speakers", "Built-in", 0)
                d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> Triple(n, "Bluetooth", 3)
                Build.VERSION.SDK_INT >= 31 && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET -> Triple(n, "Bluetooth LE", 3)
                d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET -> Triple("Wired headphones", "3.5 mm", 2)
                d.type == AudioDeviceInfo.TYPE_USB_HEADSET || d.type == AudioDeviceInfo.TYPE_USB_DEVICE || d.type == AudioDeviceInfo.TYPE_USB_ACCESSORY -> Triple(n, "USB", 2)
                d.type == AudioDeviceInfo.TYPE_HDMI -> Triple("HDMI display", "HDMI", 1)
                else -> null
            } ?: continue
            if (list.none { it.first == t.first }) list.add(t)
        }
        list.sortByDescending { it.third }
        val a = JSONArray()
        list.forEachIndexed { i, t -> a.put(JSONObject().put("n", t.first).put("k", t.second).put("a", i == 0)) }
        return a
    }
}

/**
 * Notices headphones coming and going. Three signals feed one debounced check, so a missed broadcast on
 * one OEM build never loses an event: AudioDeviceCallback (routing), Bluetooth ACL / battery broadcasts, and
 * an occasional poke from the service heartbeat. Everything is event driven; nothing polls at 1 Hz.
 * [onEvent] fires only when the connected device, or its battery level, really changed; [onOuts] when the
 * list of outputs changed. Results are cached in [hp] and [outs] so the UI never recomputes them.
 */
class HeadphoneMonitor(
    private val c: Context,
    private val h: Handler,
    private val onEvent: (prev: Hp, now: Hp) -> Unit,
    private val onOuts: () -> Unit
) {
    private val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    var hp: Hp = Headphones.current(c); private set
    var outs: JSONArray = Headphones.outputs(c); private set
    private var outsSig = outs.toString()
    private var started = false
    private val check = Runnable { evaluate() }

    private val cb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = poke()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = poke()
    }

    private val rx = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(ctx: Context, i: Intent) {
            try {
                val dev = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                when (i.action) {
                    BATTERY_ACTION -> {
                        val lvl = i.getIntExtra(BATTERY_EXTRA, -1)
                        if (dev != null && lvl >= 0) Headphones.bat[dev.address] = lvl
                    }
                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> if (dev != null) Headphones.bat.remove(dev.address)
                }
            } catch (e: Throwable) {}
            poke()
        }
    }

    /** Coalesce bursts (A2DP + HFP + ACL all fire within a second) into a single evaluation. */
    fun poke() {
        h.removeCallbacks(check)
        h.postDelayed(check, 350)
    }

    private fun evaluate() {
        val o = Headphones.outputs(c)
        val sig = o.toString()
        if (sig != outsSig) { outs = o; outsSig = sig; onOuts() }
        val now = Headphones.current(c)
        val prev = hp
        if (now.key != prev.key || now.battery != prev.battery) {
            hp = now
            onEvent(prev, now)
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun start() {
        if (started) return
        started = true
        try { am.registerAudioDeviceCallback(cb, h) } catch (e: Throwable) {}
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            addAction(BATTERY_ACTION)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(rx, f, Context.RECEIVER_EXPORTED) else c.registerReceiver(rx, f)
        } catch (e: Throwable) {}
    }

    fun stop() {
        if (!started) return
        started = false
        h.removeCallbacks(check)
        try { am.unregisterAudioDeviceCallback(cb) } catch (e: Throwable) {}
        try { c.unregisterReceiver(rx) } catch (e: Throwable) {}
    }

    companion object {
        // @SystemApi constants, sent by the Bluetooth stack when a headset reports its battery
        private const val BATTERY_ACTION = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        private const val BATTERY_EXTRA = "android.bluetooth.device.extra.BATTERY_LEVEL"
    }
}
