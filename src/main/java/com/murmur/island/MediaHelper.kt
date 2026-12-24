package com.murmur.island

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.BatteryManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Everything that talks to the media session: Murmur only ever looks at Spotify.
 * Sessions from any other app are filtered out before they reach the UI.
 */
object MediaHelper {
    private val SPOTIFY = setOf("com.spotify.music", "com.spotify.lite")

    // headphone-driven pause / resume bookkeeping
    @Volatile private var lastPlayingAt = 0L
    @Volatile private var pausedByUs = false
    @Volatile private var pausedAt = 0L

    fun isSpotify(pkg: String?): Boolean = pkg != null && pkg in SPOTIFY

    fun ctl(c: Context): MediaController? = try {
        val mm = c.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val l = mm.getActiveSessions(ComponentName(c, MediaListener::class.java)).filter { isSpotify(it.packageName) }
        l.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: l.firstOrNull()
    } catch (e: Exception) { null }   // SecurityException until notification access is granted

    private fun media(k: MediaController?): JSONObject? {
        if (k == null) return null
        val m = k.metadata ?: return null
        val s = k.playbackState
        val now = SystemClock.elapsedRealtime()
        val dur = m.getLong(MediaMetadata.METADATA_KEY_DURATION)
        val playing = s?.state == PlaybackState.STATE_PLAYING
        val buffering = s?.state == PlaybackState.STATE_BUFFERING || s?.state == PlaybackState.STATE_CONNECTING
        var pos = (s?.position ?: 0L).coerceAtLeast(0L)
        if (s != null && playing) pos += ((now - s.lastPositionUpdateTime) * s.playbackSpeed).toLong()
        if (dur > 0) pos = pos.coerceAtMost(dur)
        if (playing) noteState(s)
        val q = JSONArray()
        k.queue?.take(40)?.forEach {
            q.put(JSONObject().put("id", it.queueId.toString())
                .put("t", it.description.title?.toString() ?: "")
                .put("a", it.description.subtitle?.toString() ?: ""))
        }
        return JSONObject().apply {
            put("pkg", k.packageName)
            put("app", "Spotify")
            put("title", m.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "")
            put("artist", m.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: m.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: "")
            put("album", m.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "")
            put("dur", dur)
            put("pos", pos)
            put("playing", playing)
            put("buf", buffering)
            put("q", q)
            put("qid", (s?.activeQueueItemId ?: -1L).toString())
        }
    }

    /** Called from the controller callback, also while the island is not on screen. */
    fun noteState(s: PlaybackState?) {
        if (s?.state == PlaybackState.STATE_PLAYING) {
            val now = SystemClock.elapsedRealtime()
            lastPlayingAt = now
            if (now - pausedAt > 3000) pausedByUs = false   // the user resumed on their own
        }
    }

    /** "Playing" for the purpose of showing the island. Buffering counts only right after playing (track changes). */
    fun isActive(k: MediaController?): Boolean {
        val s = k?.playbackState?.state ?: return false
        if (s == PlaybackState.STATE_PLAYING) return true
        return (s == PlaybackState.STATE_BUFFERING || s == PlaybackState.STATE_CONNECTING) &&
            SystemClock.elapsedRealtime() - lastPlayingAt < 15_000
    }

    fun json(c: Context, k: MediaController?, hp: Hp, outs: JSONArray): String {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val bi = c.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val sc = (bi?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100).coerceAtLeast(1)
        val plugged = (bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        return JSONObject()
            .put("media", media(k) ?: JSONObject.NULL)
            .put("p", c.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT)
            .put("hp", Headphones.toJson(hp))
            .put("hpe", Headphones.eventJson())
            .put("outs", outs)
            .put("auto", Prefs.of(c).getBoolean(Prefs.AUTO, true))
            .put("vol", am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / mx)
            .put("tb", JSONObject().put("l", lvl * 100 / sc).put("c", plugged))
            .toString()
    }

    fun art(c: Context): String {
        return try {
            val m = ctl(c)?.metadata ?: return ""
            var b: Bitmap? = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: m.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            if (b == null) {
                val u = listOf(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, MediaMetadata.METADATA_KEY_ART_URI,
                    MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI).mapNotNull { m.getString(it) }.firstOrNull()
                if (u != null) {
                    val ins = if (u.startsWith("http")) {
                        val cn = URL(u).openConnection() as HttpURLConnection
                        cn.connectTimeout = 6000; cn.readTimeout = 6000   // never hang the worker thread
                        cn.inputStream
                    } else c.contentResolver.openInputStream(Uri.parse(u))
                    b = ins?.use { BitmapFactory.decodeStream(it) }
                }
            }
            if (b == null) "" else {
                val sc = 360f / maxOf(b.width, b.height)
                val sb = if (sc < 1) Bitmap.createScaledBitmap(b, (b.width * sc).toInt(), (b.height * sc).toInt(), true) else b
                val o = ByteArrayOutputStream()
                sb.compress(Bitmap.CompressFormat.JPEG, 82, o)
                "data:image/jpeg;base64," + Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP)
            }
        } catch (e: Throwable) { "" }
    }

    private fun get(u: String): String {
        val c = URL(u).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", "Murmur/2.1")
        c.connectTimeout = 8000; c.readTimeout = 8000
        return if (c.responseCode == 200) c.inputStream.bufferedReader().readText() else ""
    }

    fun lyrics(title: String, artist: String, album: String, dur: Int): Pair<String, String> {
        try {
            fun e(s: String) = URLEncoder.encode(s, "UTF-8")
            var q = "track_name=" + e(title) + "&artist_name=" + e(artist)
            if (album.isNotEmpty()) q += "&album_name=" + e(album)
            if (dur > 0) q += "&duration=$dur"
            val t = get("https://lrclib.net/api/get?$q")
            var o: JSONObject? = if (t.isNotEmpty()) JSONObject(t) else null
            if (o == null) {
                val s = get("https://lrclib.net/api/search?track_name=" + e(title) + "&artist_name=" + e(artist))
                if (s.isNotEmpty()) { val a = JSONArray(s); if (a.length() > 0) o = a.getJSONObject(0) }
            }
            if (o != null) {
                val syn = if (o.isNull("syncedLyrics")) "" else o.getString("syncedLyrics")
                val pl = if (o.isNull("plainLyrics")) "" else o.getString("plainLyrics")
                return Pair(syn, pl)
            }
        } catch (e: Throwable) {}
        return Pair("", "")
    }

    /** Headphones disconnected: pause Spotify so it does not blast out of the speakers. Returns true if we paused (or it had just paused itself). */
    fun pauseOnRouteLoss(c: Context): Boolean {
        val k = ctl(c) ?: return false
        val now = SystemClock.elapsedRealtime()
        val playing = k.playbackState?.state == PlaybackState.STATE_PLAYING
        val justPlayed = now - lastPlayingAt < 4000    // the player may already have paused itself on "becoming noisy"
        if (!playing && !justPlayed) { pausedByUs = false; return false }
        if (playing) k.transportControls.pause()
        pausedByUs = true; pausedAt = now
        return true
    }

    /** Headphones are back: resume only if the disconnect is what paused playback, and not too long ago. */
    fun resumeOnRouteGain(c: Context): Boolean {
        val was = pausedByUs && SystemClock.elapsedRealtime() - pausedAt < 10 * 60_000L
        pausedByUs = false
        if (!was) return false
        val k = ctl(c) ?: return false
        if (k.playbackState?.state == PlaybackState.STATE_PLAYING) return false
        k.transportControls.play()
        return true
    }

    /** Open the headphones' companion app (Sony | Sound Connect, Soundcore) for noise control. */
    private fun openCompanion(c: Context) {
        val hp = Headphones.current(c)
        val order = (listOfNotNull(hp.brand.pkg) + Brand.values().mapNotNull { it.pkg }).distinct()
        for (p in order) {
            val i = c.packageManager.getLaunchIntentForPackage(p)
            if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); c.startActivity(i); return }
        }
        val want = hp.brand.app.ifEmpty { "Sony | Sound Connect or Soundcore" }
        Toast.makeText(c, "Install $want to change noise control", Toast.LENGTH_LONG).show()
    }

    fun cmd(c: Context, a: String) {
        if (a.startsWith("vol:")) {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val mx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val v = a.substring(4).toIntOrNull() ?: return
            am.setStreamVolume(AudioManager.STREAM_MUSIC, v.coerceIn(0, 100) * mx / 100, 0)
            return
        }
        if (a == "anc") { openCompanion(c); return }
        if (a == "out") {
            try {
                c.startActivity(Intent("android.settings.panel.action.VOLUME").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Throwable) {
                c.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return
        }
        val k = ctl(c) ?: return
        val t = k.transportControls
        when {
            a == "pp" -> if (k.playbackState?.state == PlaybackState.STATE_PLAYING) t.pause() else t.play()
            a == "nx" -> t.skipToNext()
            a == "pv" -> t.skipToPrevious()
            a.startsWith("seek:") -> a.substring(5).toLongOrNull()?.let { t.seekTo(it) }
            a.startsWith("q:") -> a.substring(2).toLongOrNull()?.let { t.skipToQueueItem(it) }
        }
    }
}
