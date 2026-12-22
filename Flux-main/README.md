# Flux (Murmur)

A Dynamic-Island-style floating player for Android tablets. It shows **Spotify only**, docks to any screen edge, and adapts to your headphones.

## Using it

| Gesture | What it does |
|---|---|
| Tap capsule | capsule → peek → expanded |
| Double-tap capsule | play / pause |
| Swipe ← / → | next / previous track |
| Swipe away from the docked edge | expand |
| Swipe toward the docked edge | collapse one level |
| Swipe toward the docked edge, starting in the island's edge band | **tuck it away** into a small edge tab |
| Swipe the edge tab inward (or tap it, or the notification's *Show*) | **bring it back** |
| Hold, then drag | move to another edge |
| Drag any edge or corner | **resize width and height independently** (per mode, per orientation; the capsule is width-only) |
| Long-press *Capsule / Peek / Full* in the expanded view | **make that mode the default** (★) |

The default mode is where the island starts, and where it returns after an outside tap, Esc, or the peek idle timeout.

## Headphones

Connection is detected in real time (audio-routing callbacks + Bluetooth broadcasts, with a 1 s safety poll). Sony (WH-/WF-/LinkBuds, e.g. WH-CH720N) and Soundcore (Life / Liberty / Space …) are recognised by name; anything else is treated as generic headphones.

* Connect / disconnect / switch messages in the capsule (it pops out of its tab briefly if tucked away).
* Disconnect pauses Spotify; reconnecting within 10 minutes resumes it, only if the disconnect was what paused it. Toggle: *Auto-pause* in the Sound tab or the setup screen.
* Battery in the capsule ring, the chip and the Sound tab, plus a one-time low-battery (≤15 %) notice.
* *Noise control* opens the matching companion app (Sony | Sound Connect, Soundcore).

## Layout of the code

```
src/main/assets/island.html          the whole UI (HTML/CSS/JS), also opens in a desktop browser as a preview
src/main/java/com/murmur/island/
  MainActivity.kt   setup screen, notification listener, boot receiver
  OverlayService.kt overlay window, native move / resize / tuck-away, media + headphone wiring
  MediaHelper.kt    Spotify-only media session access, commands, art, lyrics
  Headphones.kt     brand profiles, connection monitor, battery
  Prefs.kt          preference keys
```

Build: `gradle assembleDebug` (see `.github/workflows/build.yml`). Opening `island.html` in a browser gives a preview with a simulated Spotify player and headphone buttons.
