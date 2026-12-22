package com.murmur.island

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.FrameLayout
import org.json.JSONObject
import kotlin.math.abs

/**
 * The floating island: a transparent overlay window hosting the WebView UI (assets/island.html).
 * This class owns the window geometry (dock edge, position, size, tucked-away state); the page owns the look.
 */
class OverlayService : Service() {
    companion object {
        const val ACTION_SHOW = "com.murmur.island.SHOW"
        const val ACTION_HIDE = "com.murmur.island.HIDE"
        const val ACTION_RESET = "com.murmur.island.RESET"
        private const val CHANNEL = "murmur"
        private const val NOTIF_ID = 1
        private const val TAB_LONG_DP = 120      // the tucked-away edge tab (window size, also the touch target)
        private const val TAB_THICK_DP = 28
    }

    private val h = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: Dock? = null
    private var web: WebView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var edge = "t"
    private var off = .5f
    private var drag = false                      // a native move / resize / snap is in charge of the window
    @Volatile private var hidden = false
    private lateinit var sp: SharedPreferences
    private var monitor: HeadphoneMonitor? = null
    private var watched: MediaController? = null
    private var sessionsRegistered = false
    private val dm: DisplayMetrics get() = resources.displayMetrics

    // ───────────── pushing state to the page ─────────────
    private val pushR = Runnable { push() }
    private fun push() {
        web?.evaluateJavascript("window.onNative&&window.onNative(" + MediaHelper.json(this) + ")", null)
    }
    /** Coalesced, near-instant update used by media callbacks and headphone events. */
    private fun pushSoon() { h.removeCallbacks(pushR); h.postDelayed(pushR, 40) }
    private fun evalJs(code: String) { web?.evaluateJavascript(code, null) }
    private fun js(code: String) = h.post { evalJs(code) }

    private val tick = object : Runnable {
        override fun run() {
            place()
            ensureSessionsListener()
            rewatch()
            monitor?.poke()
            push()
            h.postDelayed(this, 1000)
        }
    }

    // ───────────── react to Spotify immediately instead of waiting for the next tick ─────────────
    private val mediaCb = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = pushSoon()
        override fun onMetadataChanged(metadata: MediaMetadata?) = pushSoon()
        override fun onQueueChanged(queue: MutableList<MediaSession.QueueItem>?) = pushSoon()
        override fun onSessionDestroyed() = pushSoon()
    }
    private val sessionsCb = MediaSessionManager.OnActiveSessionsChangedListener { rewatch() }

    private fun ensureSessionsListener() {
        if (sessionsRegistered) return
        try {
            val mm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            mm.addOnActiveSessionsChangedListener(sessionsCb, ComponentName(this, MediaListener::class.java), h)
            sessionsRegistered = true
        } catch (e: SecurityException) { /* notification access not granted yet; retried on the next tick */ }
    }

    private fun rewatch() {
        val k = MediaHelper.ctl(this)
        if (k?.sessionToken == watched?.sessionToken) return
        try { watched?.unregisterCallback(mediaCb) } catch (e: Throwable) {}
        watched = k
        try { k?.registerCallback(mediaCb, h) } catch (e: Throwable) {}
        pushSoon()
    }

    // ───────────── headphones ─────────────
    private fun onHeadphones(prev: Hp, now: Hp) {
        val auto = sp.getBoolean(Prefs.AUTO, true)
        var paused = false
        var resumed = false
        val type = when {
            !prev.connected && now.connected -> "connect"
            prev.connected && !now.connected -> "disconnect"
            prev.connected && now.connected && prev.key != now.key -> "switch"
            else -> "battery"
        }
        if (auto) {
            if (type == "disconnect") paused = MediaHelper.pauseOnRouteLoss(this)
            if (type == "connect") resumed = MediaHelper.resumeOnRouteGain(this)
        }
        Headphones.record(type, paused, resumed)
        pushSoon()
    }

    // ───────────── lifecycle ─────────────
    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        sp = Prefs.of(this)
        edge = sp.getString(Prefs.EDGE, "t") ?: "t"
        off = sp.getFloat(Prefs.OFFSET, .5f)
        hidden = sp.getBoolean(Prefs.HIDDEN, false)
        monitor = HeadphoneMonitor(this, h) { prev, now -> onHeadphones(prev, now) }.also { it.start() }
        try { NotificationListenerService.requestRebind(ComponentName(this, MediaListener::class.java)) } catch (e: Throwable) {}
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Murmur", NotificationManager.IMPORTANCE_MIN))
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIF_ID, notification())
        } catch (e: Exception) {   // started from the background where the system forbids it
            stopSelf(); return START_NOT_STICKY
        }
        if (root == null && Settings.canDrawOverlays(this)) show()
        when (i?.action) {
            ACTION_SHOW -> js("window.reveal&&reveal()")
            ACTION_HIDE -> js("window.dismiss&&dismiss()")
            ACTION_RESET -> resetLayout()
        }
        return START_STICKY
    }

    @Suppress("DEPRECATION")
    private fun notification(): Notification {
        val act = if (hidden) ACTION_SHOW else ACTION_HIDE
        val pi = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (hidden) "Murmur is tucked away" else "Murmur island is active")
            .setContentText(if (hidden) "Swipe the edge tab inward, or tap Show" else "Swipe it toward the screen edge to tuck it away")
            .addAction(android.R.drawable.ic_media_play, if (hidden) "Show" else "Hide", pi)
            .build()
    }

    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
    }

    private fun resetLayout() {
        sp.edit().remove(Prefs.SIZES).remove(Prefs.DEFAULT_MODE).putString(Prefs.EDGE, "t").putFloat(Prefs.OFFSET, .5f).apply()
        edge = "t"; off = .5f
        evalJs("window.moved&&moved('t');window.resetLayout&&resetLayout()")
    }

    // ───────────── geometry ─────────────
    private fun screen(): Pair<Int, Int> {
        val w = wm ?: return Pair(dm.widthPixels, dm.heightPixels)
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = w.maximumWindowMetrics.bounds; Pair(b.width(), b.height())
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") w.defaultDisplay.getRealMetrics(m)
            Pair(m.widthPixels, m.heightPixels)
        }
    }

    private fun tabPx(): Pair<Int, Int> {
        val long = (TAB_LONG_DP * dm.density).toInt(); val thick = (TAB_THICK_DP * dm.density).toInt()
        return if (edge == "t" || edge == "b") Pair(long, thick) else Pair(thick, long)
    }

    private fun target(): Pair<Int, Int> {
        val p = lp ?: return Pair(0, 0)
        val (sw, sh) = screen()
        val fx = (sw - p.width).coerceAtLeast(0)
        val fy = (sh - p.height).coerceAtLeast(0)
        return when (edge) {
            "t" -> Pair((off * fx).toInt(), 0)
            "b" -> Pair((off * fx).toInt(), fy)
            "l" -> Pair(0, (off * fy).toInt())
            else -> Pair(fx, (off * fy).toInt())
        }
    }

    private fun place() {
        if (drag) return
        val p = lp ?: return
        val (x, y) = target()
        if (p.x != x || p.y != y) {
            p.x = x; p.y = y
            root?.let { try { wm?.updateViewLayout(it, p) } catch (e: Throwable) {} }
        }
    }

    private fun saveDock() { sp.edit().putString(Prefs.EDGE, edge).putFloat(Prefs.OFFSET, off).apply() }

    private fun offsetOf(p: WindowManager.LayoutParams): Float {
        val (sw, sh) = screen()
        val fx = (sw - p.width).coerceAtLeast(1)
        val fy = (sh - p.height).coerceAtLeast(1)
        return (if (edge == "t" || edge == "b") p.x.toFloat() / fx else p.y.toFloat() / fy).coerceIn(0f, 1f)
    }

    /** After dragging the island somewhere: pick the nearest edge and glide into place. */
    private fun snap() {
        val p = lp ?: return
        val (sw, sh) = screen()
        val cx = p.x + p.width / 2f
        val cy = p.y + p.height / 2f
        val ds = mapOf("l" to cx, "r" to sw - cx, "t" to cy, "b" to sh - cy)
        edge = ds.minByOrNull { it.value }!!.key
        off = offsetOf(p)
        saveDock()
        val (tx, ty) = target()
        val x0 = p.x; val y0 = p.y
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val k = it.animatedValue as Float
                p.x = (x0 + (tx - x0) * k).toInt(); p.y = (y0 + (ty - y0) * k).toInt()
                try { wm?.updateViewLayout(root, p) } catch (e: Throwable) {}
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) {
                    drag = false
                    evalJs("window.moved&&moved('$edge')")
                }
            })
        }.start()
    }

    /** After resizing: the docked edge stays, only the position along it is remembered. */
    private fun settleAfterResize(changed: Boolean) {
        val p = lp
        if (p == null) { drag = false; return }
        if (changed) {
            off = offsetOf(p)
            sp.edit().putFloat(Prefs.OFFSET, off).apply()
            val (tx, ty) = target()
            p.x = tx; p.y = ty
            try { wm?.updateViewLayout(root, p) } catch (e: Throwable) {}
        }
        drag = false
        evalJs("window.sized&&sized(${p.width / dm.density},${p.height / dm.density},true)")
    }

    // ───────────── the touch layer: native move + resize, so the finger is tracked in screen coordinates ─────────────
    inner class Dock(c: Context) : FrameLayout(c) {
        private var mode = 0            // 0 idle, 1 moving, 2 resizing
        private var started = false
        private var moved = false
        private var sx = 0f; private var sy = 0f
        private var wx = 0; private var wy = 0; private var ww = 0; private var wh = 0
        private var kind = ""
        private var loW = 0; private var loH = 0; private var hiW = 0; private var hiH = 0
        // If the finger lifted before the page's request reached us, nothing would ever end the gesture.
        private val watchdog = Runnable { if (mode != 0 && !started) abort() }

        val active: Boolean get() = mode != 0

        fun beginMove() = arm(1)

        fun beginResize(k: String, minW: Int, minH: Int, maxW: Int, maxH: Int) {
            kind = k; loW = minW; loH = minH; hiW = maxW; hiH = maxH
            arm(2)
        }

        private fun arm(m: Int) {
            mode = m; started = false; moved = false; drag = true
            h.removeCallbacks(watchdog); h.postDelayed(watchdog, 2500)
        }

        private fun abort() {
            mode = 0; started = false; moved = false; drag = false
            evalJs("window.aborted&&aborted()")
        }

        private fun finish() {
            h.removeCallbacks(watchdog)
            val m = mode; val was = moved
            mode = 0; started = false; moved = false
            when {
                m == 1 && was -> snap()
                m == 1 -> { drag = false; evalJs("window.holdOpen&&holdOpen()") }   // held without moving: open it
                m == 2 -> settleAfterResize(was)
            }
        }

        fun updateExclusion() {
            // keep the edge tab grabbable on gesture-navigation devices instead of triggering "back"
            if (Build.VERSION.SDK_INT >= 29) {
                systemGestureExclusionRects = if (hidden) listOf(Rect(0, 0, width, height)) else emptyList()
            }
        }

        override fun onSizeChanged(w: Int, hh: Int, ow: Int, oh: Int) {
            super.onSizeChanged(w, hh, ow, oh)
            updateExclusion()
        }

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            if (mode == 0) return false
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) finish()
            return true
        }

        private fun clampDim(v: Int, lo: Int, hi: Int, room: Int): Int {
            val top = minOf(hi, room)
            return v.coerceIn(minOf(lo, top), top)
        }

        private fun applyResize(p: WindowManager.LayoutParams, dx: Float, dy: Float) {
            val (sw, sh) = screen()
            var nw = ww; var nh = wh
            if ('r' in kind) nw = clampDim((ww + dx).toInt(), loW, hiW, sw - wx)
            if ('l' in kind) nw = clampDim((ww - dx).toInt(), loW, hiW, wx + ww)
            if ('b' in kind) nh = clampDim((wh + dy).toInt(), loH, hiH, sh - wy)
            if ('t' in kind) nh = clampDim((wh - dy).toInt(), loH, hiH, wy + wh)
            if (nw == p.width && nh == p.height) return
            p.x = if ('l' in kind) wx + ww - nw else wx      // the edge opposite the grip stays put under the finger
            p.y = if ('t' in kind) wy + wh - nh else wy
            p.width = nw; p.height = nh
            try { wm?.updateViewLayout(this, p) } catch (x: Throwable) {}
            evalJs("window.sized&&sized(${nw / dm.density},${nh / dm.density},false)")
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                evalJs("window.collapse&&collapse()")
                return true
            }
            if (mode == 0) return true
            val p = lp ?: return true
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (!started) { started = true; sx = e.rawX; sy = e.rawY; wx = p.x; wy = p.y; ww = p.width; wh = p.height }
                    val dx = e.rawX - sx; val dy = e.rawY - sy
                    if (mode == 1) {
                        if (abs(dx) + abs(dy) > 14 * dm.density) moved = true
                        if (moved) {
                            val (sw, sh) = screen()
                            p.x = (wx + dx).toInt().coerceIn(0, (sw - p.width).coerceAtLeast(0))
                            p.y = (wy + dy).toInt().coerceIn(0, (sh - p.height).coerceAtLeast(0))
                            try { wm?.updateViewLayout(this, p) } catch (x: Throwable) {}
                        }
                    } else {
                        if (!moved && abs(dx) + abs(dy) > 3 * dm.density) moved = true
                        if (moved) applyResize(p, dx, dy)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finish()
            }
            return true
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun show() {
        val d = dm
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val r = Dock(this)
        val w = WebView(this)
        w.setBackgroundColor(Color.TRANSPARENT)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.isHapticFeedbackEnabled = false
        w.setOnLongClickListener { true }          // the page implements its own long-press; no text-selection menu
        w.addJavascriptInterface(Bridge(), "Native")
        val html = assets.open("island.html").bufferedReader().use { it.readText() }
        w.loadDataWithBaseURL("https://murmur.app/", html, "text/html", "utf-8", null)
        r.addView(w, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val (iw, ih) = if (hidden) tabPx()
            else Pair((24.5f * 15 * d.density).toInt().coerceAtMost(d.widthPixels), (4.7f * 15 * d.density).toInt())
        val p = WindowManager.LayoutParams(
            iw, ih,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.LEFT
        root = r; web = w; lp = p
        val (x, y) = target(); p.x = x; p.y = y
        wm?.addView(r, p)
        h.post(tick)
    }

    override fun onDestroy() {
        h.removeCallbacks(tick)
        h.removeCallbacks(pushR)
        monitor?.stop()
        try { watched?.unregisterCallback(mediaCb) } catch (e: Throwable) {}
        if (sessionsRegistered) {
            try { (getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager).removeOnActiveSessionsChangedListener(sessionsCb) } catch (e: Throwable) {}
        }
        root?.let { try { wm?.removeView(it) } catch (e: Throwable) {} }
        web?.destroy()
        root = null; web = null
        super.onDestroy()
    }

    // ───────────── what the page can call (window.Native) ─────────────
    inner class Bridge {
        @JavascriptInterface fun overlay(): Boolean = true
        @JavascriptInterface fun portrait(): Boolean = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        @JavascriptInterface fun edge(): String = this@OverlayService.edge
        @JavascriptInterface fun moveMode() { h.post { root?.beginMove() } }
        @JavascriptInterface fun haptic() { h.post { root?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) } }
        @JavascriptInterface fun cmd(a: String) { h.post { MediaHelper.cmd(this@OverlayService, a) } }

        /** Start a native edge drag. [kind] holds l / r / t / b for each edge being dragged; limits are in dp. */
        @JavascriptInterface
        fun resize(kind: String, minW: Double, minH: Double, maxW: Double, maxH: Double) {
            h.post {
                val k = kind.filter { it in "lrtb" }
                if (k.isEmpty()) return@post
                val d = dm.density
                root?.beginResize(k, (minW * d).toInt(), (minH * d).toInt(), (maxW * d).toInt(), (maxH * d).toInt())
            }
        }

        /** Window size in dp. Ignored while a native drag owns the window. */
        @JavascriptInterface
        fun size(w: Double, hh: Double) {
            h.post {
                val p = lp ?: return@post
                if (root?.active == true) return@post
                val (sw, sh) = screen()
                p.width = (w * dm.density).toInt().coerceIn(1, sw)
                p.height = (hh * dm.density).toInt().coerceIn(1, sh)
                val (x, y) = target(); p.x = x; p.y = y
                root?.let { try { wm?.updateViewLayout(it, p) } catch (e: Throwable) {} }
            }
        }

        @JavascriptInterface
        fun setHidden(v: Boolean) {
            h.post {
                this@OverlayService.hidden = v
                sp.edit().putBoolean(Prefs.HIDDEN, v).apply()
                root?.updateExclusion()
                refreshNotification()
            }
        }

        @JavascriptInterface
        fun prefs(): String {
            val o = JSONObject()
            o.put("def", sp.getInt(Prefs.DEFAULT_MODE, 0))
            o.put("hid", sp.getBoolean(Prefs.HIDDEN, false))
            o.put("auto", sp.getBoolean(Prefs.AUTO, true))
            o.put("sz", try { JSONObject(sp.getString(Prefs.SIZES, "{}") ?: "{}") } catch (e: Exception) { JSONObject() })
            return o.toString()
        }

        @JavascriptInterface
        fun pref(k: String, v: String) {
            when (k) {
                Prefs.DEFAULT_MODE -> v.toIntOrNull()?.let { if (it in 0..2) sp.edit().putInt(Prefs.DEFAULT_MODE, it).apply() }
                Prefs.AUTO -> sp.edit().putBoolean(Prefs.AUTO, v == "1").apply()
                Prefs.SIZES -> try { JSONObject(v); sp.edit().putString(Prefs.SIZES, v).apply() } catch (e: Exception) {}
            }
        }

        @JavascriptInterface
        fun art(key: String) {
            Thread { js("window.onArt&&onArt(" + JSONObject.quote(key) + "," + JSONObject.quote(MediaHelper.art(this@OverlayService)) + ")") }.start()
        }

        @JavascriptInterface
        fun lyrics(key: String, title: String, artist: String, album: String, dur: Int) {
            Thread {
                val (syn, pl) = MediaHelper.lyrics(title, artist, album, dur)
                js("window.onLyrics&&onLyrics(" + JSONObject.quote(key) + "," + JSONObject.quote(syn) + "," + JSONObject.quote(pl) + ")")
            }.start()
        }
    }
}
