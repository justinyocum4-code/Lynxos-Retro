package com.lynxosretro.app

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import android.widget.Toast
import dev.kotlinds.libretrokmp.Device
import dev.kotlinds.libretrokmp.JoypadButton
import dev.kotlinds.libretrokmp.LibretroCore
import dev.kotlinds.libretrokmp.LibretroFrontend
import dev.kotlinds.libretrokmp.LogLevel
import dev.kotlinds.libretrokmp.MemoryType
import dev.kotlinds.libretrokmp.VideoFrame
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Native player (v1.6.0: PlayStation plus the 2D systems — NES,
 * SNES, Game Boy, Game Boy Color, Game Boy Advance, Genesis,
 * Master System, Game Gear, Atari 2600).
 *
 * Runs a prebuilt libretro core as real ARM code through
 * libretro-kmp (bundled JNI bridge, no NDK build on our side). The WebView
 * UI stays in charge of the library and cloud sync; this Activity only
 * plays one game file, then returns to the library. Nintendo DS stays
 * on the web player (melonDS is too heavy for this player yet).
 *
 * Controls mirror the WebView player exactly: the remote is held sideways,
 * channel-up is A, channel-down is B, OK is Start, Back tap is
 * X, Back-held chords give Y / L / R, mute is Select, and holding Back alone
 * for half a second leaves the game. A standard gamepad (Switch controller)
 * works with its own buttons, no rotation. On a touchscreen device (the
 * tablet) there is also an on-screen touch controller shaped like the
 * pad of the system being played (v2.1.0): D-pad bottom-left, that
 * console's own buttons bottom-right and bottom-centre, and shoulders
 * in the top corners where the real pad has them. It is hidden on the
 * TV, which has no touchscreen.
 */
class NativePlayerActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_GAME_PATH = "gamePath"
        const val EXTRA_GAME_TITLE = "gameTitle"
        const val EXTRA_GAME_SYSTEM = "system"
        private const val TAG = "NativePlayer"
        // v2.1.10: the crash recorder for this player lives in the
        // N64 bridge library (the sigaction handler in
        // lynxos_n64_jni.c); loading it here only registers the
        // native methods below — the recorder itself is armed per
        // launch by armMainCrashRecorder once the core exists.
        init {
            System.loadLibrary("lynxos_n64_jni")
        }
        // v1.6.0: one core per system. The 2D cores are the Nov 27
        // 2026 nightly arm64-v8a builds from the libretro buildbot
        // (all verified 64-bit ELF before shipping); PS1 keeps its
        // core here for the (currently menu-hidden) psx path.
        // v2.1.14: every core is now the pinned November build
        // checked into the repo under cores/ (the December "latest"
        // nightlies drifted — the December Genesis Plus GX build
        // outputs digital silence). Bumped 3 -> 4 so devices
        // re-copy the pinned cores on first launch after update;
        // the per-core "<name>.version" files plus the asset-size
        // check in ensureCoreFile do the rest.
        // v2.1.18: every core now exists per process kind — the
        // arm64 builds stay in assets/native (phone/tablet), and
        // 32-bit ARM builds live in assets/native-v7a for the TV,
        // whose Android runs 32-bit processes only and cannot load
        // a 64-bit core at all (no game ever started there). Bumped
        // 4 -> 5; the extraction folder is per-ABI too (see
        // ensureCoreFile), so the two kinds can never serve each
        // other's copies.
        private const val CORE_VERSION = "5"
        /** v2.1.18: "v7a" in a 32-bit ARM process, "arm64" in a
         * 64-bit one. os.arch is the RUNNING PROCESS's architecture
         * ("aarch64" in a 64-bit process, "armv7l" in a 32-bit
         * one); Build.SUPPORTED_ABIS describes the DEVICE and
         * names arm64 first even for a 32-bit process on 64-bit
         * hardware, so it cannot make this choice. */
        private fun coreAbiSuffix(): String {
            val arch = System.getProperty("os.arch") ?: ""
            return if (arch.startsWith("arm") && !arch.contains("aarch64")) "v7a" else "arm64"
        }
        /** v2.1.18: the asset folder holding this process's cores. */
        private fun coreAssetFolder(): String =
            if (coreAbiSuffix() == "v7a") "native-v7a" else "native"
        private fun coreForSystem(system: String): String? = when (system) {
            "nes" -> "fceumm_libretro_android.so"
            "snes" -> "snes9x_libretro_android.so"
            "gb", "gbc" -> "gambatte_libretro_android.so"
            "gba" -> "mgba_libretro_android.so"
            "segaMD", "segaMS", "segaGG" -> "genesis_plus_gx_libretro_android.so"
            "atari2600" -> "stella2014_libretro_android.so"
            "psx" -> "pcsx_rearmed_libretro_android.so"
            else -> null
        }
        private const val BACK_HOLD_EXIT_MS = 500L
        private const val WATCHDOG_CHECK_MS = 30_000L
        private const val WATCHDOG_MAX_IDLE_CHECKS = 4
        private const val VIDEO_CHECK_MS = 5_000L
        private const val TRIANGLE_TAP_MS = 100L
        // Audio queue cap (v1.4.12): batches wait here only briefly
        // — the drain thread runs just behind the core (the core is
        // the slow side), so 8 batches is far more than enough; if
        // it ever fills, the oldest batch is dropped instead of
        // growing latency without bound.
        private const val AUDIO_QUEUE_MAX_BATCHES = 8
        // A TalkBack double-tap (click) cannot hold a button, so it
        // does a short timed tap instead of a hold.
        private const val TOUCH_TAP_MS = 150L
        // v2.1.25: libretro ids the kmp JoypadButton table is not
        // relied on for (only its members up to R2 were ever used
        // by shipped code, so L3/R3 are spelled as raw ids), plus
        // the two extra query shapes inputState answers. Values
        // are libretro.h's own: L3 = 14, R3 = 15, the all-buttons
        // mask query id = 256, and the analog device = 5 (index
        // 0 = left stick, 1 = right stick; id 0 = X axis, 1 = Y
        // axis; values -32767..32767).
        private const val RP_L3 = 14
        private const val RP_R3 = 15
        private const val RP_JOYPAD_MASK = 256
        private const val DEVICE_ANALOG = 5
        // In-game menu core commands (v2.1.27): set by the menu
        // on the UI thread, consumed by the emulation thread at
        // the top of its frame loop — saveState / loadState /
        // reset are core calls and may only run there. Same
        // numbering as the N64 player's menu commands.
        private const val CMD_NONE = 0
        private const val CMD_SAVE = 1
        private const val CMD_LOAD = 2
        private const val CMD_RESET = 3
        // Save slots per game (v2.1.27): four, in the menu's
        // slot list, same as the N64 player.
        private const val SAVE_SLOTS = 4
    }

    private lateinit var surfaceView: SurfaceView
    private var core: LibretroCore? = null
    // v1.6.1: one lock for the core field. Every assignment and
    // every close goes through it, so the load thread and
    // finishPlayer() can never open/close the same core
    // concurrently — the JNI handle is process-global and a core
    // left open makes every later native launch fail at open().
    private val coreLock = Any()
    // v1.6.1: the load thread, tracked so finishPlayer() can wait
    // for it (bounded) before closing the core.
    private var loadThread: Thread? = null
    private var audioTrack: AudioTrack? = null
    // Audio queue (v1.4.12): the emulation thread OFFERS batches
    // here and never blocks on the speaker; a dedicated audio
    // thread drains them. The old code wrote with WRITE_BLOCKING
    // on the emulation thread (inside libretro-kmp's run()), so a
    // full speaker buffer stalled the next frame and turned a
    // small speed deficit into constant static — the same shape
    // v1.4.11 fixed on N64. libretro-kmp may reuse the ShortArray
    // it hands to onAudio, so each batch is COPIED into a fresh
    // array before queueing; the queue only ever holds arrays
    // this player owns.
    private val audioLock = Object()
    private val audioQueue = ArrayDeque<ShortArray>()
    private var audioThread: Thread? = null
    private val audioRunning = AtomicBoolean(false)
    // The sample rate the current track was built at. Written on
    // the UI thread (startAudio).
    @Volatile
    private var currentAudioRate = 0
    // Audio diagnostics (v1.4.12): counted on the emulation/audio
    // threads, sampled once a second for the page's audio line.
    private val audioBatchesReceived = AtomicLong(0)
    private val audioFramesReceived = AtomicLong(0)
    private var audioUnderrunsTotal = 0L
    private var audioLastUnderrunCount = 0
    private var diagFramesRun = 0L
    private var diagWindowStartNanos = 0L
    private var loopThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    // Buttons currently held, by RetroPad id. Guarded by itself.
    private val pressed = Collections.synchronizedSet(mutableSetOf<Int>())
    // Android keyCode -> RetroPad button id, for keys currently down.
    private val downMap = mutableMapOf<Int, Int>()
    // v2.1.25: how many input sources currently hold each
    // RetroPad button (gamepad keys, the D-pad hat, the left
    // stick's D-pad translation, the trigger axes, the touch
    // pads, the remote). A button reaches the core while ANY
    // source holds it and lifts only when the last one lets go,
    // so one source's release can never cancel another source's
    // press — a pad's D-pad, for instance, reports through the
    // hat AND as key events at the same time. Every press and
    // release below goes through these two in matched pairs.
    private val holdCounts = mutableMapOf<Int, Int>()
    private fun holdButton(id: Int) {
        synchronized(pressed) {
            val n = (holdCounts[id] ?: 0) + 1
            holdCounts[id] = n
            if (n == 1) pressed.add(id)
        }
    }
    private fun releaseButton(id: Int) {
        synchronized(pressed) {
            val n = (holdCounts[id] ?: 0) - 1
            if (n <= 0) {
                holdCounts.remove(id)
                pressed.remove(id)
            } else {
                holdCounts[id] = n
            }
        }
    }
    // The buttons each motion source currently holds, so a
    // motion event releases exactly its own (see applyAxisSet).
    private val hatHeld = mutableSetOf<Int>()
    private val stickHeld = mutableSetOf<Int>()
    private val trigHeld = mutableSetOf<Int>()
    // Analog stick positions for the core's analog queries
    // (PlayStation), -32767..32767. Written on the UI thread by
    // onGenericMotionEvent, read on the emulation thread by
    // inputState.
    @Volatile private var analogLX = 0
    @Volatile private var analogLY = 0
    @Volatile private var analogRX = 0
    @Volatile private var analogRY = 0

    private var backHeld = false
    private var backDownTime = 0L
    private var backChordUsed = false
    private var gameTitle = "game"
    // v1.6.0: which system this launch is for — picks the core, the
    // core options, the spoken labels and the save file. Set in
    // onCreate from the intent's "system" extra (the bridge always
    // sends it); "psx" is the fallback for an old launch with no
    // extra, which is also the old player's only behaviour.
    private var gameSystem = "psx"
    // v2.1.20: set in onCreate by the same UiModeManager check
    // MainActivity runs. On a TV, drawFrame stretches the game
    // picture to fill the whole screen; handheld keeps the
    // game's own proportions.
    private var isTvDevice = false

    // ----- In-game menu (v2.1.27) -----
    // The full game path, kept as a field (onCreate only had it
    // as a local) because the save-state file is keyed by it.
    private var gameFilePath = ""
    // True while the menu panel is open. The emulation thread
    // parks on pauseLock instead of calling run(), so the game
    // is genuinely paused; volatile because the UI thread
    // writes it and the emulation thread reads it every pass.
    @Volatile
    private var menuOpen = false
    private val pauseLock = Object()
    // The pending menu core command (CMD_*), set on the UI
    // thread, consumed on the emulation thread.
    private val pendingCoreCommand = AtomicInteger(CMD_NONE)
    // The save slot a queued Save/Load command applies to,
    // set with the command on the UI thread.
    @Volatile
    private var pendingSlot = 1
    private var menuPanel: LinearLayout? = null
    private var menuBox: LinearLayout? = null
    private var menuStatusView: TextView? = null
    private val menuButtons = mutableListOf<Button>()
    // What each visible menu button does, parallel to
    // menuButtons; rebuilt with it whenever the menu switches
    // between its main list and the save-slot list.
    private val menuActions = mutableListOf<() -> Unit>()
    private var menuFocusIndex = 0
    // Hat position last seen while the menu is open, so menu
    // navigation steps once per push, not per motion event.
    private var menuHatY = 0
    // The latest menu outcome ("Saved ...", "Slot 2 is empty
    // ..."), kept so it can be shown again in the menu and
    // read on the library screen afterwards (reportMenuOutcome).
    @Volatile
    private var lastMenuOutcome = ""
    // Gamepad Start / Select held state: tracked so the
    // Start+Select chord can open the menu. A flag means the
    // button is physically down right now — openMenu,
    // closeMenu and the menu's own key handling all keep them
    // honest (the N64 player's stuck-flag lesson, v2.1.27).
    private var padStartHeld = false
    private var padSelectHeld = false

    /** Plain-language system name for spoken lines. */
    private fun systemLabel(): String = when (gameSystem) {
        "nes" -> "Nintendo"
        "snes" -> "Super Nintendo"
        "gb" -> "Game Boy"
        "gbc" -> "Game Boy Color"
        "gba" -> "Game Boy Advance"
        "segaMD" -> "Genesis"
        "segaMS" -> "Master System"
        "segaGG" -> "Game Gear"
        "atari2600" -> "Atari 2600"
        "psx" -> "PlayStation"
        else -> gameSystem
    }
    // Read on the main thread by the watchdog, written on the load
    // thread by setLoadStage: volatile so a stage advance is visible
    // to the watchdog without delay.
    @Volatile
    private var loadStage = "starting the player"

    // Load-stage breadcrumb that survives a process death: the
    // in-memory stage dies with the process, so each stage is also
    // written to SharedPreferences. If the player dies silently,
    // MainActivity reads it back and the "closed" announcement can
    // name the stage it died in.
    private fun setLoadStage(stage: String) {
        loadStage = stage
        Log.i(TAG, "load stage: $stage")
        try {
            getSharedPreferences("lynxos-retro", MODE_PRIVATE).edit()
                .putString("playerLoadStage", stage).apply()
        } catch (e: Exception) {
        }
        // v2.1.10: keep the crash record's step line current too,
        // so a native death names the stage it died in. A no-op
        // until the recorder is armed; never allowed to fail a
        // stage change.
        try {
            nativeSetMainCrashStep(stage)
        } catch (e: Throwable) {
        }
    }

    // Main-player crash recorder (v2.1.10): the sigaction recorder
    // in lynxos_n64_jni.c, armed for this player. A native death
    // in a core (the PS1 silent deaths left no trace at all) now
    // writes filesDir/main-crash.txt in the same format the N64
    // recorder writes, and MainActivity shows it on the library
    // screen. Arming must never fail a launch — every call is
    // wrapped, and a failed arm just leaves the recorder off.
    private external fun nativeArmMainCrashRecorder(
        path: String, coreId: String, coreSo: String, title: String, step: String
    ): Boolean

    private external fun nativeSetMainCrashStep(step: String)

    private external fun nativeDisarmMainCrashRecorder()

    /** Arm the recorder for this launch. Called on the load thread
     * after the core object exists (its .so is mapped, so the
     * recorder's bases capture can name it) and before loadGame.
     * Also resets this launch's frame milestones, so the values a
     * later silent-death report reads always belong to this run. */
    private fun armMainCrashRecorder(coreName: String) {
        try {
            getSharedPreferences("lynxos-retro", MODE_PRIVATE).edit()
                .putLong("playerFramesRun", 0L)
                .putBoolean("playerFramePresented", false)
                .commit()
        } catch (e: Exception) {
        }
        try {
            nativeArmMainCrashRecorder(
                File(filesDir, "main-crash.txt").absolutePath,
                coreName.removeSuffix("_libretro_android.so"),
                coreName, gameTitle, loadStage)
        } catch (e: Throwable) {
            Log.w(TAG, "main crash recorder arm failed", e)
        }
    }

    private val paint = Paint().apply { isFilterBitmap = false }

    // Video thread (v1.4.13): the canvas draw (lockCanvas /
    // drawColor / drawBitmap / unlockCanvasAndPost on a full-screen
    // SurfaceView, ~1920x1200) used to ride on the emulation thread
    // inside onVideoFrame, plausibly 5-15 ms of the 25 ms frame.
    // It now runs on a dedicated HandlerThread, "lynxos-native-video",
    // chosen over the UI thread so a slow draw can never stall UI
    // input/Toast, and the thread's lifecycle is owned here
    // (start in startLoop, stop in finishPlayer) instead of
    // depending on the main looper. The emulation thread only does
    // the cheap setPixels (~0.1-0.3 ms for 320x240) and posts the
    // draw; if the draw lags a frame, video drops a frame while
    // audio stays clean, which frameskip already accepts.
    // Ping-pong bitmaps: the emulation thread writes ONLY the back
    // bitmap, the video thread draws ONLY the front one, and the
    // swap happens under videoLock only when no draw is pending or
    // in flight — so the emulation thread can never overwrite a
    // bitmap mid-draw. A frame that arrives while a draw is busy
    // is dropped (its pixels stay in the back bitmap and are
    // presented by the next swap, so the newest frame still wins).
    private val videoLock = Object()
    private var videoBackBitmap: Bitmap? = null
    private var videoFrontBitmap: Bitmap? = null
    private var videoFrontReady = false
    private var videoDrawPending = false
    private var videoDrawing = false
    private var videoBackDirty = false
    private var videoThread: HandlerThread? = null
    private var videoHandler: Handler? = null
    private val videoRunning = AtomicBoolean(false)
    // Per-phase timing (v1.4.13): accumulated per 1 s diag window
    // and reset by the loop thread when it reports. runNanos is
    // the whole c.run() call (it includes the onVideoFrame
    // callback, which runs synchronously inside run()); the
    // callback nanos are tracked separately so the core-only
    // average is run minus callback, and the video average is
    // callback plus the draw-thread time.
    private val diagRunNanos = AtomicLong(0)
    private val diagVideoCallbackNanos = AtomicLong(0)
    private val diagDrawNanos = AtomicLong(0)
    private val diagPresentedWindow = AtomicInteger(0)
    // v2.1.13: loudest sample (absolute value) seen in the current
    // diagnostics window. Splits a silent game into three provable
    // cases on the next device test: no batches at all (the core
    // never delivered), batches flowing with peak 0 (the core is
    // producing digital silence), or a real peak with nothing at
    // the speaker (the fault is downstream — queue, drain, track).
    private val diagPeakAbs = AtomicInteger(0)
    // v2.1.22: the delivered frame size and the draw canvas size,
    // folded into the diagnostics line below (recorded in
    // onVideoFrame and drawFrame). This is the main player's
    // equivalent of the N64 player's screen report: the two
    // numbers that decide whether a system's picture fills the
    // screen — the bitmap the core delivered, and the canvas
    // drawFrame drew it onto (on TV the draw stretches the bitmap
    // to the whole canvas). Added when Genesis was reported not
    // filling the TV while PlayStation did, even though both run
    // through this same frame path: the next device test reads
    // the answer off the library screen instead of guessing.
    private val diagFrameW = AtomicInteger(0)
    private val diagFrameH = AtomicInteger(0)
    private val diagScreenW = AtomicInteger(0)
    private val diagScreenH = AtomicInteger(0)
    // v2.1.15: Genesis Plus GX variable log (Sega systems only;
    // see logGxVariable). The era-diff against the November
    // player (v1.6.2) proved the player layer did NOT change
    // between the era when Sega games had sound and the restore:
    // same libretro-kmp 0.1.2 in both eras' workflows, same
    // frontend variable()/onAudio code, same load sequence, same
    // scaffold versions. So this build measures instead of
    // guessing: every core variable GX asks for during a launch,
    // with the exact value this frontend answered, folded into
    // the audio diagnostics line. GX's own source (read during
    // the investigation) parses several sound settings with
    // atoi() — psg_preamp (default 150), fm_preamp (100),
    // cdda_volume, pcm_volume — where a non-null non-numeric
    // answer would silently zero a sound chip's volume, while a
    // true "unset" (null) takes the default. The log shows what
    // this layer actually answered for each of those keys.
    private val gxVarLock = Object()
    private val gxVarSeen = LinkedHashSet<String>()
    private val gxVarLog = StringBuilder()

    // Video-state diagnostics: frames the core delivered vs frames
    // actually posted to the surface. If the game runs (sound) but
    // nothing is drawn, these two counts name the layer without
    // logcat — the 5 s check below reports the difference.
    private val framesPresented = AtomicInteger(0)
    private val framesDrawn = AtomicInteger(0)
    private val surfaceReady = AtomicBoolean(false)
    private var videoCheckDone = false

    private val exitRunnable = Runnable {
        if (backHeld && !backChordUsed) finishPlayer("remote Back hold")
    }

    // Start watchdog (v1.4.14), same shape as the N64 player but
    // progress-aware: the TV is much slower than the tablet, so a
    // load that is still working must NOT be killed at 30 s.
    // Instead of one fixed wall-clock kill, this checks every
    // 30 s whether the load has visibly progressed — the load
    // thread advances loadStage ("starting the player" ->
    // "copying the game core" -> "loading the game" -> "running")
    // as it works, and any advance restarts the idle clock. A
    // check with no advance announces "still loading" (a Toast)
    // and counts one idle check; four idle checks in a row —
    // 120 s with no observable progress at all — still means a
    // genuinely stuck load, so the old warning + 5 s delayed
    // finish fires. The finish is delayed 5 s after the warning
    // and guarded on running still being false, so the warning
    // Toast gets its time on screen before the player closes.
    private var watchdogIdleChecks = 0
    private var watchdogLastStage = "starting the player"

    private val startWatchdog = object : Runnable {
        override fun run() {
        if (running.get() || closed.get()) return
        if (loadStage != watchdogLastStage) {
            // The load advanced a stage since the last check: it is
            // still working, so the idle clock restarts.
            watchdogLastStage = loadStage
            watchdogIdleChecks = 0
            Log.i(TAG, "watchdog: load progressing, stage=$loadStage")
        } else {
            watchdogIdleChecks++
            if (watchdogIdleChecks >= WATCHDOG_MAX_IDLE_CHECKS) {
                showToast("The ${systemLabel()} game is taking too long to start.")
                mainHandler.postDelayed({
                    if (!running.get() && !closed.get()) {
                        reportOutcome("hang", "The game did not start after two and a half minutes.", hard = true)
                        finishPlayer("watchdog")
                    }
                }, 5000L)
                return
            }
            showToast("Still loading $gameTitle. Please wait.")
        }
        mainHandler.postDelayed(this, WATCHDOG_CHECK_MS)
        }
    }

    // Video check, 5 s after the frame loop starts: the game is
    // running (sound proves the core is alive), so a zero drawn
    // count here means sound-with-no-picture. The two counts name
    // the layer: no frames delivered at all means the core is not
    // producing video; frames delivered but none drawn means the
    // screen is not ready. Fires once; a game that starts drawing
    // late is left alone.
    private val videoCheck = Runnable {
        if (!videoCheckDone) {
            videoCheckDone = true
            val presented = framesPresented.get()
            val drawn = framesDrawn.get()
            if (drawn == 0) {
                val reason = if (presented == 0)
                    "No video frames from the game."
                else
                    "The game screen is not ready."
                showToast("The game is running but no picture has been drawn yet. $reason")
                reportOutcome("novideo", reason, hard = false)
                Log.w(TAG, "video check: presented=$presented drawn=$drawn surfaceReady=${surfaceReady.get()}")
            } else {
                Log.i(TAG, "video check: presented=$presented drawn=$drawn surfaceReady=${surfaceReady.get()}")
            }
        }
    }

    /** Show a Toast: the player's text channel (v2.1.0 — the
     * player makes no speech of its own anymore; TalkBack reads
     * Toasts, so the words still reach a listener, without the
     * app's TTS contending with the game's audio). */
    private fun showToast(text: String) {
        runOnUiThread {
            try { Toast.makeText(this, text, Toast.LENGTH_LONG).show() } catch (e: Exception) { }
        }
    }

    // Set the first time any outcome is reported (v2.1.8):
    // finishPlayer reads it to leave a line for a game closed
    // while it was still loading, without ever reporting twice.
    private val outcomeReported = AtomicBoolean(false)

    /** Report this player's outcome back to MainActivity so the page
     * can show it as text when the player closes. Soft outcomes
     * (the video warning) only stick when nothing is set yet; hard
     * ones (failures, stops, hangs) overwrite. MainActivity owns
     * the rule; this just forwards. */
    private fun reportOutcome(kind: String, reason: String, hard: Boolean) {
        outcomeReported.set(true)
        try { MainActivity.reportPlayerOutcome(gameSystem, kind, reason, hard) } catch (e: Exception) {
            Log.w(TAG, "report outcome failed", e)
        }
    }

    // ----- Surface lifecycle -----

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady.set(true)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady.set(false)
    }

    private val frontend = object : LibretroFrontend {
        override val systemDirectory: String
            get() = File(filesDir, "native-system").apply { mkdirs() }.absolutePath
        override val saveDirectory: String
            get() = File(filesDir, "native-saves").apply { mkdirs() }.absolutePath

        // Core options, per system. The 2D cores run at full speed
        // on their defaults — nothing to tune, so they get no
        // options at all, except one: Genesis Plus GX picks the
        // emulated hardware from the game file's extension, and the
        // export cache renames single files to ".bin", which GX
        // would read as a Mega Drive game. Forcing system_hw here
        // makes the extension irrelevant (key and values verified
        // against the shipped .so: "master system", "game gear",
        // "mega drive / genesis" all present).
        // PS1 speed options, same values already tuned in the browser
        // player (verified in the bundled core): frameskip on auto with
        // a 60% threshold, and the instruction-cache emulation off.
        // v1.4.13: dithering off, SPU interpolation off, the dynamic
        // recompiler explicitly on, and both NEON enhancement options
        // explicitly off — small cumulative savings on top of the
        // video-thread move. Everything else keeps the core's default.
        override fun variable(key: String): String? {
            if (key == "genesis_plus_gx_system_hw") {
                val hw = when (gameSystem) {
                    "segaMS" -> "master system"
                    "segaGG" -> "game gear"
                    "segaMD" -> "mega drive / genesis"
                    else -> null
                }
                logGxVariable(key, hw)
                return hw
            }
            if (gameSystem == "segaMD" || gameSystem == "segaMS" || gameSystem == "segaGG") {
                // v2.1.16: GX's sound settings, answered
                // explicitly with the engine's own factory
                // defaults (libretro_core_options.h
                // default_value, cross-checked against the
                // config init and the parse fallbacks in GX's
                // libretro.c). Why explicit: GX's
                // check_variables() declares ONE
                // struct retro_variable, zeroed once, and
                // reuses it for every key, resetting .value
                // only before two unrelated keys. The one GX
                // key this frontend answers, system_hw (asked
                // before all the sound keys), leaves .value
                // pointing at "mega drive / genesis"; every
                // later "unset" answer leaves that stale
                // pointer in place — libretro-kmp correctly
                // returns false and writes nothing — and GX,
                // ignoring the return value, atoi()s the stale
                // string: all four volume settings became 0
                // and both sound chips ran volume-zeroed
                // (full-rate digital silence, peak=0, on both
                // core builds). Answering here overwrites
                // .value with a clean numeric string at the
                // exact asks GX atoi()s. sound_output and
                // ym2612 ride along: the same stale pointer
                // made ym2612 fall through to the enhanced
                // chip instead of the discrete factory
                // default. The v2.1.15 log now shows these
                // explicit values on device.
                val gxDefault = when (key) {
                    "genesis_plus_gx_psg_preamp" -> "150"
                    "genesis_plus_gx_fm_preamp" -> "100"
                    "genesis_plus_gx_cdda_volume" -> "100"
                    "genesis_plus_gx_pcm_volume" -> "100"
                    "genesis_plus_gx_sound_output" -> "stereo"
                    "genesis_plus_gx_ym2612" -> "mame (ym2612)"
                    else -> null
                }
                if (gxDefault != null) {
                    logGxVariable(key, gxDefault)
                    return gxDefault
                }
            }
            if (gameSystem != "psx") {
                // v2.1.15: for Sega systems every other GX key
                // lands here — record the (unset) answer for the
                // variable log before returning it.
                logGxVariable(key, null)
                return null
            }
            if (key == "pcsx_rearmed_bios") {
                // v2.1.10: the BIOS file picked with the library's
                // PlayStation BIOS button. MainActivity copied it
                // into this same system directory under its display
                // name and stored that name in prefs; the core
                // resolves the name against the system directory.
                // No name stored (or an empty one) means no BIOS
                // installed: return null and the core keeps its
                // default, the HLE substitute — exactly the
                // behaviour before the button existed.
                val biosName = try {
                    getSharedPreferences("lynxos-retro", MODE_PRIVATE)
                        .getString("psBiosFileName", null)
                } catch (e: Exception) {
                    null
                }
                return biosName?.takeIf { it.isNotEmpty() }
            }
            return when (key) {
                "pcsx_rearmed_frameskip" -> "auto_threshold"
                "pcsx_rearmed_frameskip_threshold" -> "60"
                "pcsx_rearmed_frameskip_interval" -> "3"
                "pcsx_rearmed_icache_emulation" -> "disabled"
                "pcsx_rearmed_dithering" -> "disabled"
                "pcsx_rearmed_spu_interpolation" -> "off"
                // v2.1.11: the dynamic recompiler (speed booster)
                // stays OFF. With the real SCPH-1001 BIOS installed,
                // Crash Bandicoot still died in v2.1.10 with signal
                // 11 at fault 0x120, the faulting frames in the
                // dynarec's own generated code, while the sound ran
                // at 58 fps and no picture frame was ever presented.
                // Interpreting is slower but has no generated code
                // to crash in.
                "pcsx_rearmed_drc" -> "disabled"
                // v2.1.25: a DualShock in port 1, so games that
                // use the two sticks and the L3/R3 stick clicks
                // can read them — the frontend now answers the
                // analog queries and the gamepad map covers the
                // clicks. The core default ("standard") leaves
                // the sticks unreadable no matter what the pad
                // sends. A small number of very early
                // digital-only titles are documented to prefer
                // a standard pad; the DualShock is the only way
                // analog games work at all, so it wins.
                "pcsx_rearmed_pad1type" -> "dualshock"
                "pcsx_rearmed_neon_enhancement_enable" -> "disabled"
                "pcsx_rearmed_neon_enhancement_texture" -> "disabled"
                else -> null
            }
        }

        override fun onVideoFrame(frame: VideoFrame) {
            // v1.4.13: only the cheap setPixels stays on the
            // emulation thread; the canvas draw is posted to the
            // video thread (see videoDrawRunnable). Never block
            // here waiting for a draw.
            val cbStart = System.nanoTime()
            val presentedNow = framesPresented.incrementAndGet()
            diagPresentedWindow.incrementAndGet()
            // v2.1.10 frame milestone: the first frame ever
            // presented this launch, persisted so a later
            // silent-death report can say whether the picture had
            // started. Written once (when the count reaches 1),
            // with commit() so it survives the death it describes.
            if (presentedNow == 1) {
                try {
                    getSharedPreferences("lynxos-retro", MODE_PRIVATE).edit()
                        .putBoolean("playerFramePresented", true).commit()
                } catch (e: Exception) {
                }
            }
            var back = videoBackBitmap
            if (back == null || back.width != frame.width || back.height != frame.height) {
                back = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
                videoBackBitmap = back
                // v2.1.22: record the delivered frame size for
                // the diagnostics line (see diagFrameW). Only on
                // a size change — the same moments the bitmap is
                // recreated — so this costs nothing per frame.
                diagFrameW.set(frame.width)
                diagFrameH.set(frame.height)
            }
            back.setPixels(frame.pixels, 0, frame.width, 0, 0, frame.width, frame.height)
            val postDraw = synchronized(videoLock) {
                videoBackDirty = true
                // Swap only when no draw is pending or in flight:
                // the video thread owns the front bitmap until its
                // draw finishes, and the emulation thread must never
                // overwrite it. A frame arriving mid-draw is dropped
                // as a presented frame, but its pixels stay in the
                // back bitmap and the draw runnable re-posts after
                // finishing, so the newest frame still gets shown.
                if (!videoDrawPending && !videoDrawing) {
                    val oldFront = videoFrontBitmap
                    videoFrontBitmap = back
                    videoBackBitmap = oldFront
                    videoFrontReady = true
                    videoDrawPending = true
                    videoBackDirty = false
                    true
                } else {
                    false
                }
            }
            if (postDraw) videoHandler?.post(videoDrawRunnable)
            diagVideoCallbackNanos.addAndGet(System.nanoTime() - cbStart)
        }

        override fun onAudio(samples: ShortArray, frames: Int) {
            // Offer a copy into the queue and return at once — the
            // emulation thread must never block on the speaker
            // (v1.4.12). The copy is defensive: libretro-kmp may
            // reuse the array it passes, and the queue only holds
            // arrays this player owns. Copy exactly frames*2
            // elements, the length the old write used.
            try {
                audioBatchesReceived.incrementAndGet()
                audioFramesReceived.addAndGet(frames.toLong())
                // v2.1.13: fold this batch's loudest sample into
                // the diagnostics window's peak (see diagPeakAbs).
                // ~1,500 shorts a batch — a plain scan is cheap
                // next to the defensive copy below.
                var peak = 0
                val n = minOf(frames * 2, samples.size)
                for (i in 0 until n) {
                    val v = samples[i].toInt()
                    val a = if (v < 0) -v else v
                    if (a > peak) peak = a
                }
                if (peak > 0) diagPeakAbs.accumulateAndGet(peak) { a, b -> maxOf(a, b) }
                val copy = samples.copyOf(frames * 2)
                synchronized(audioLock) {
                    while (audioQueue.size >= AUDIO_QUEUE_MAX_BATCHES) audioQueue.removeFirst()
                    audioQueue.addLast(copy)
                    audioLock.notifyAll()
                }
            } catch (e: Exception) {
                Log.w(TAG, "audio offer failed", e)
            }
        }

        override fun inputState(port: Int, device: Int, index: Int, id: Int): Short {
            if (port != 0) return 0
            if (device == DEVICE_ANALOG) {
                // v2.1.25: the analog sticks — PlayStation's
                // DualShock games read these. Compared as a raw
                // libretro id on purpose: whether the kmp bridge
                // forwards analog queries to this frontend at
                // all is the bridge's own business; if it does,
                // the values are here (index 0 = left stick,
                // 1 = right; id 0 = X axis, 1 = Y axis).
                val v = when (index) {
                    0 -> if (id == 0) analogLX else if (id == 1) analogLY else 0
                    1 -> if (id == 0) analogRX else if (id == 1) analogRY else 0
                    else -> 0
                }
                return v.toShort()
            }
            if (device != Device.JOYPAD) return 0
            if (id == RP_JOYPAD_MASK) {
                // v2.1.25: the all-buttons-at-once query a core
                // makes when the frontend offers input bitmasks
                // (Genesis Plus GX takes this path when it can):
                // bit n is RetroPad button n. Before this, the
                // query fell through to the single-button check
                // and answered 0 — no buttons at all.
                var mask = 0
                synchronized(pressed) {
                    for (b in pressed) if (b in 0..15) mask = mask or (1 shl b)
                }
                return mask.toShort()
            }
            return if (pressed.contains(id)) 1 else 0
        }

        override fun onLog(level: LogLevel, message: String) {
            Log.i(TAG, "core [$level] $message")
        }
    }

    /** The audio drain thread (v1.4.12): takes batches off the queue
     * and writes them to the speaker. This is the only place a
     * blocking AudioTrack write happens, on a thread raised to audio
     * priority — never on the emulation thread. */
    private fun startAudioDrain() {
        // Capture the track: a later restart builds a new one, and
        // this thread must keep writing only to the track it started
        // with (a write on a released track just errors).
        val track = audioTrack
        audioRunning.set(true)
        val t = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            while (audioRunning.get()) {
                val batch: ShortArray? = synchronized(audioLock) {
                    while (audioQueue.isEmpty() && audioRunning.get()) {
                        try {
                            audioLock.wait(100)
                        } catch (e: InterruptedException) {
                        }
                    }
                    if (audioQueue.isNotEmpty()) audioQueue.removeFirst() else null
                }
                if (batch != null) {
                    try {
                        track?.write(batch, 0, batch.size, AudioTrack.WRITE_BLOCKING)
                    } catch (e: Exception) {
                        Log.w(TAG, "audio write failed", e)
                    }
                }
            }
        }, "lynxos-native-audio")
        audioThread = t
        t.start()
    }

    private fun stopAudioDrain() {
        audioRunning.set(false)
        val t = audioThread
        audioThread = null
        if (t != null) {
            t.interrupt()
            synchronized(audioLock) { audioLock.notifyAll() }
            try {
                t.join(500)
            } catch (e: Exception) {
            }
        }
        synchronized(audioLock) { audioQueue.clear() }
    }

    /** The video draw runnable (v1.4.13): runs ONLY on the video
     * thread, drawing the front (ping-pong) bitmap. Never called
     * from the emulation thread. If a newer frame landed in the
     * back bitmap while this draw was running, it re-posts itself
     * so the newest frame still gets shown. */
    private val videoDrawRunnable: Runnable = object : Runnable {
        override fun run() {
        if (!videoRunning.get()) return
        val bmp: Bitmap? = synchronized(videoLock) {
            if (!videoFrontReady) {
                videoDrawPending = false
                null
            } else {
                videoDrawing = true
                videoFrontBitmap
            }
        }
        if (bmp != null) {
            val drawStart = System.nanoTime()
            drawFrame(bmp)
            diagDrawNanos.addAndGet(System.nanoTime() - drawStart)
            val repost = synchronized(videoLock) {
                videoDrawing = false
                videoDrawPending = false
                // A frame arrived mid-draw: its pixels are in the
                // back bitmap, so swap it in and draw again rather
                // than leaving a stale frame on screen.
                if (videoBackDirty) {
                    val back = videoBackBitmap
                    if (back != null) {
                        val oldFront = videoFrontBitmap
                        videoFrontBitmap = back
                        videoBackBitmap = oldFront
                        videoFrontReady = true
                        videoDrawPending = true
                        videoBackDirty = false
                        true
                    } else false
                } else false
            }
            if (repost) videoHandler?.post(this)
        }
        }
    }

    /** Starts the dedicated video thread (v1.4.13). Called from
     * startLoop, before the emulation thread starts producing
     * frames; a no-op if it is already running. */
    private fun startVideoThread() {
        if (videoRunning.get()) return
        videoRunning.set(true)
        val t = HandlerThread("lynxos-native-video")
        t.start()
        videoThread = t
        videoHandler = Handler(t.looper)
    }

    /** Stops the video thread cleanly (v1.4.13): clears any pending
     * draw first so nothing draws after the surface is destroyed,
     * then quits and joins. Called from finishPlayer after the
     * emulation thread has been joined, before the core is closed
     * — the same stop-the-drain-first care as stopAudioDrain. */
    private fun stopVideoThread() {
        videoRunning.set(false)
        synchronized(videoLock) {
            videoFrontReady = false
            videoDrawPending = false
            videoBackDirty = false
        }
        val handler = videoHandler
        videoHandler = null
        handler?.removeCallbacks(videoDrawRunnable)
        val t = videoThread
        videoThread = null
        if (t != null) {
            try {
                t.quitSafely()
            } catch (e: Exception) {
            }
            try {
                t.join(500)
            } catch (e: Exception) {
            }
        }
    }

    /** Forwards one audio-diagnostics line to the page (same
     * prefs-backed pattern as the Last-game line); MainActivity owns
     * the storage, this just forwards. The "PS1" in the bridge names
     * is historical (v1.4.12): the line is produced for EVERY system
     * this player runs — v2.1.13 leans on that for the Sega silence
     * investigation, where the peak= field (see diagPeakAbs) is the
     * number that separates a core producing no sound from this
     * player losing sound it was given. */
    private fun reportAudioDiag(text: String) {
        try {
            MainActivity.reportPS1AudioDiag(text)
        } catch (e: Exception) {
            Log.w(TAG, "report audio diag failed", e)
        }
    }

    /** v2.1.15: record one Genesis Plus GX core-variable answer
     * for the audio diagnostics line (see the gxVarLog fields).
     * Sega systems only, first answer per key only — GX asks for
     * its full option set during load, and the load-time answers
     * are the ones that configure its sound. Called from the
     * frontend's variable(), which runs on the load/emulation
     * threads; the read side (gxVariableLogText) runs on the loop
     * thread, so both go through gxVarLock. */
    private fun logGxVariable(key: String, value: String?) {
        if (gameSystem != "segaMD" && gameSystem != "segaMS" && gameSystem != "segaGG") return
        synchronized(gxVarLock) {
            if (!gxVarSeen.add(key)) return
            if (gxVarLog.isNotEmpty()) gxVarLog.append("; ")
            gxVarLog.append(key).append('=').append(value ?: "(unset)")
        }
    }

    /** The composed GX variable log for the diagnostics line, or
     * an empty string when nothing was recorded (non-Sega game). */
    private fun gxVariableLogText(): String {
        synchronized(gxVarLock) { return gxVarLog.toString() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gameTitle = intent.getStringExtra(EXTRA_GAME_TITLE) ?: "game"
        gameSystem = intent.getStringExtra(EXTRA_GAME_SYSTEM) ?: "psx"
        val gamePath = intent.getStringExtra(EXTRA_GAME_PATH)
        if (gamePath.isNullOrEmpty()) {
            Toast.makeText(this, "No game file to play.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        gameFilePath = gamePath
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // TV detection (v2.1.20): the same UiModeManager check
        // MainActivity runs in its onCreate.
        try {
            val um = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            isTvDevice = um != null &&
                um.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        } catch (e: Exception) {
            isTvDevice = false
        }
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        surfaceView = SurfaceView(this)
        // NO background on the SurfaceView itself. An opaque
        // background clears SKIP_DRAW, so the view no longer punches
        // its hole in the window (SurfaceView.gatherTransparentRegion
        // removes the rect from the transparent region instead of
        // adding it) and the video surface below stays hidden behind
        // opaque black: sound, no picture. The root's black is fine
        // — only the SurfaceView's own background kills the hole.
        surfaceView.holder.addCallback(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        addTouchOverlay(root)
        buildGameMenu(root)

        loadThread = Thread {
            try {
                setLoadStage("starting the player")
                setLoadStage("copying the game core")
                val coreName = coreForSystem(gameSystem)
                    ?: throw IllegalStateException("No native core for $gameSystem.")
                val coreFile = ensureCoreFile(coreName)
                val c = LibretroCore(coreFile.absolutePath, frontend)
                // v1.6.1: the player may already have finished
                // (watchdog kill, or Back held during a slow load)
                // while this thread was still opening the core.
                // The assign-or-close decision is made under
                // coreLock: a core opened after the finish is
                // closed at once instead of being assigned to a
                // finished Activity and left open forever.
                var coreAbandoned = false
                synchronized(coreLock) {
                    if (closed.get()) {
                        try { c.close() } catch (e: Exception) { Log.w(TAG, "core close after abandoned open failed", e) }
                        coreAbandoned = true
                    } else {
                        core = c
                    }
                }
                if (coreAbandoned) {
                    Log.i(TAG, "load thread: player closed during core open, core closed at once")
                } else {
                    // v2.1.10: arm the crash recorder now — the
                    // core's .so is mapped (the core object exists)
                    // and loadGame has not run yet, so the death
                    // window the PS1 games die in is covered.
                    armMainCrashRecorder(coreName)
                    setLoadStage("loading the game")
                    c.loadGame(gamePath)
                    if (closed.get()) {
                        // Same check after the load: the player may
                        // have been told to close while loadGame
                        // was still running. Close at once, and
                        // only if this core is still the field's
                        // core — finishPlayer may already have
                        // taken and closed it after its bounded
                        // join timed out, and it must be closed
                        // exactly once.
                        synchronized(coreLock) {
                            if (core === c) {
                                try { c.close() } catch (e: Exception) { Log.w(TAG, "core close after abandoned load failed", e) }
                                core = null
                            }
                        }
                        Log.i(TAG, "load thread: player closed during game load, core closed at once")
                    } else {
                        c.setControllerPortDevice(0, Device.JOYPAD)
                        // In-game saves: restore this game's battery save
                        // (if it has one) before the first frame, the same
                        // <title>.srm pattern the N64 bridge uses.
                        loadSaveRam(c)
                        val fps = c.avInfo.timing.fps
                        val sampleRate = c.avInfo.timing.sampleRate.toInt()
                        runOnUiThread { startAudio(sampleRate) }
                        startLoop(fps)
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Could not start $gameTitle", e)
                // Show the reason: a bare "Could not start" leaves
                // Justin guessing. libretro-kmp throws with the load
                // failure as its message. The reason also goes back
                // to the page (reportOutcome), and the Toast carries
                // the full text, not a short version.
                val baseReason = e.message?.takeIf { it.isNotBlank() } ?: "The game could not be started."
                // v1.6.1: name the stage it failed at — the
                // libretro-kmp message itself stays verbatim after
                // the prefix, so the Toast still carries the exact
                // failure ("Can't open the core ..." vs "The core
                // failed to load ..."). The prefixed reason goes
                // into both the Toast and reportOutcome.
                val reason = "While $loadStage: $baseReason"
                reportOutcome("failed", reason, hard = true)
                runOnUiThread {
                    Toast.makeText(this, "Could not start $gameTitle. $reason", Toast.LENGTH_LONG).show()
                    finishPlayerDelayed()
                }
            }
        }
        loadThread?.start()
        mainHandler.postDelayed(startWatchdog, WATCHDOG_CHECK_MS)
    }

    /** Copies the bundled core .so from assets to internal storage (dlopen needs a real file).
     * v1.6.0: one version file per core ("<name>.version") — the old
     * shared version.txt was written by both native players with
     * different versions, so each switch re-copied the core.
     * v2.1.18: the asset is read from the folder matching the
     * running process (coreAssetFolder) and the copy lands in a
     * per-ABI folder ("native-cores-arm64" / "native-cores-v7a"),
     * so a stale copy from the other ABI can never be served; the
     * size check below compares against the SELECTED asset, which
     * double-guards the choice (the two ABIs' cores all differ in
     * size). */
    private fun ensureCoreFile(coreName: String): File {
        val coreAsset = coreAssetFolder() + "/" + coreName
        val dir = File(filesDir, "native-cores-" + coreAbiSuffix())
        dir.mkdirs()
        val out = File(dir, coreName)
        val ver = File(dir, "$coreName.version")
        val current = try { ver.readText() } catch (e: Exception) { "" }
        // v1.6.2: verify the saved copy against the asset size.
        // v1.6.1 trusted the version file alone, so a bad copy on
        // the TV was reused and dlopen failed ("Can't open the
        // core"). If the asset size is unavailable (e.g. a
        // compressed asset makes openFd throw), fall back to the
        // old behaviour: trust the version file, plain copy, no
        // size check — never crash the launch over a size check.
        val expectedSize = try { assets.openFd(coreAsset).use { it.length } } catch (e: Exception) { -1L }
        if (out.exists() && current == CORE_VERSION &&
            (expectedSize < 0 || out.length() == expectedSize)) {
            return out
        }
        val tmp = File(dir, "$coreName.tmp")
        try {
            assets.open(coreAsset).use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            if (expectedSize >= 0 && tmp.length() != expectedSize) {
                throw IllegalStateException("Core copy size mismatch for $coreName: got ${tmp.length()}, expected $expectedSize")
            }
            if (!tmp.renameTo(out)) {
                throw IllegalStateException("Could not install core $coreName")
            }
            ver.writeText(CORE_VERSION)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        return out
    }

    /** In-game (battery) saves, the N64 bridge's <title>.srm
     * pattern: the file is named after the sanitised game title and
     * lives in filesDir/native-saves next to the PS1 saves. Loaded
     * right after loadGame (before the first frame), saved when the
     * player closes. A core with no SAVE_RAM region (Atari 2600 has
     * no battery saves) simply has nothing to load or store. */
    private fun saveRamFile(): File {
        val safe = gameTitle.map {
            if (it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-') it else '_'
        }.joinToString("").ifEmpty { "game" }
        return File(File(filesDir, "native-saves").apply { mkdirs() }, "$safe.srm")
    }

    private fun loadSaveRam(c: LibretroCore) {
        try {
            if (c.memorySize(MemoryType.SAVE_RAM) <= 0) return
            val f = saveRamFile()
            if (!f.exists()) return
            val bytes = f.readBytes()
            if (bytes.isNotEmpty() && c.writeMemory(MemoryType.SAVE_RAM, bytes)) {
                Log.i(TAG, "loaded ${bytes.size} save bytes from ${f.name}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "load save failed", e)
        }
    }

    private fun saveSaveRam(c: LibretroCore) {
        try {
            if (c.memorySize(MemoryType.SAVE_RAM) <= 0) return
            val bytes = c.readMemory(MemoryType.SAVE_RAM) ?: return
            if (bytes.isEmpty()) return
            val f = saveRamFile()
            f.writeBytes(bytes)
            Log.i(TAG, "saved ${bytes.size} save bytes to ${f.name}")
        } catch (e: Exception) {
            Log.w(TAG, "save save failed", e)
        }
    }

    private fun startAudio(sampleRate: Int) {
        // The start is posted to the UI thread; if the player
        // already finished (load failed, early exit), there is no
        // track to build — a late start must not resurrect one.
        if (closed.get()) return
        try {
            // A restart shuts the old drain down and releases the
            // old track first: old-rate samples must never play at
            // the new rate.
            stopAudioDrain()
            try {
                audioTrack?.stop()
            } catch (e: Exception) {
            }
            try {
                audioTrack?.release()
            } catch (e: Exception) {
            }
            audioTrack = null
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build())
                // A bigger buffer absorbs short dips when the core
                // runs behind real time: the pitch still drops on a
                // sustained slowdown (only a faster core fixes that),
                // but brief stutters stop starving the track. The
                // 200 ms floor covers low sample rates.
                .setBufferSizeInBytes(Math.max(minBuf * 8, sampleRate * 4 / 5))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            currentAudioRate = sampleRate
            // Pre-fill ~100 ms of silence before play(): the first
            // real batches arrive while the track spins up, and
            // without this the track underruns on the very first
            // sound. The write returns at once (the buffer is
            // empty), so this does not stall the UI thread.
            val silence = ShortArray(sampleRate / 10 * 2)
            audioTrack?.write(silence, 0, silence.size, AudioTrack.WRITE_BLOCKING)
            audioTrack?.play()
            startAudioDrain()
        } catch (e: Exception) {
            Log.w(TAG, "Could not start audio", e)
        }
    }

    private fun startLoop(fps: Double) {
        running.set(true)
        setLoadStage("running")
        mainHandler.removeCallbacks(startWatchdog)
        mainHandler.postDelayed(videoCheck, VIDEO_CHECK_MS)
        // Video thread first (v1.4.13): it must exist before the
        // emulation thread starts producing frames to post.
        startVideoThread()
        // Audio diagnostics window (v1.4.12): the frame count in
        // each 1-second window is the real emulation speed.
        diagWindowStartNanos = System.nanoTime()
        val frameNanos = (1_000_000_000.0 / fps).toLong()
        loopThread = Thread {
            val c = core ?: return@Thread
            // v2.1.10 frame milestones: how far this launch got,
            // persisted with commit() at 1 / 10 / 60 / 600 frames
            // run, so if the process dies natively the silent-
            // death report can say how many frames ran first.
            // commit() (not apply()) because the death these
            // numbers describe can take the process at any moment.
            var framesRunTotal = 0L
            while (running.get()) {
                // In-game menu (v2.1.27): a queued menu command
                // runs HERE, on the emulation thread — saveState
                // / loadState / reset are core calls and may only
                // run between frames, on the thread that calls
                // run(). Then, while the menu is open, the loop
                // parks on pauseLock instead of running frames:
                // the game is genuinely paused, not just covered.
                // The wait re-checks every 50 ms so a queued
                // command or the player closing is picked up
                // promptly even without the notify.
                val menuCmd = pendingCoreCommand.getAndSet(CMD_NONE)
                if (menuCmd != CMD_NONE) executeCoreCommand(c, menuCmd)
                if (menuOpen) {
                    synchronized(pauseLock) {
                        while (menuOpen && running.get() &&
                            pendingCoreCommand.get() == CMD_NONE) {
                            try {
                                pauseLock.wait(50)
                            } catch (e: InterruptedException) {
                                break
                            }
                        }
                    }
                    continue
                }
                val t0 = System.nanoTime()
                try {
                    c.run()
                } catch (e: Throwable) {
                    Log.e(TAG, "core run failed", e)
                    val reason = e.message?.takeIf { it.isNotBlank() } ?: "The game stopped."
                    reportOutcome("stopped", reason, hard = true)
                    runOnUiThread {
                        Toast.makeText(this, "The game stopped. $reason", Toast.LENGTH_LONG).show()
                        finishPlayerDelayed()
                    }
                    return@Thread
                }
                // Diagnostics once a second (v1.4.12): actual frame
                // rate, underrun count, average batch size — the
                // numbers that prove whether the static is the core
                // running slow. The line goes to the page (and
                // logcat), never spoken. The sample rate is fixed
                // per core (read from avInfo at load), so unlike
                // N64 there is no rate renegotiation to do here.
                diagFramesRun++
                framesRunTotal++
                if (framesRunTotal == 1L || framesRunTotal == 10L ||
                    framesRunTotal == 60L || framesRunTotal == 600L) {
                    try {
                        getSharedPreferences("lynxos-retro", MODE_PRIVATE).edit()
                            .putLong("playerFramesRun", framesRunTotal).commit()
                    } catch (e: Exception) {
                    }
                }
                val nowNanos = System.nanoTime()
                if (nowNanos - diagWindowStartNanos >= 1_000_000_000L) {
                    val elapsedSec = (nowNanos - diagWindowStartNanos) / 1_000_000_000.0
                    val actualFps = (diagFramesRun / elapsedSec).toInt()
                    // Underruns are cumulative since the track was
                    // built; keep a running total so a restart (new
                    // track, counter reset) cannot make the number
                    // drop.
                    try {
                        val cur = audioTrack?.underrunCount ?: 0
                        if (cur > audioLastUnderrunCount) audioUnderrunsTotal += (cur - audioLastUnderrunCount).toLong()
                        audioLastUnderrunCount = cur
                    } catch (e: Exception) {
                    }
                    val batches = audioBatchesReceived.get()
                    val frames = audioFramesReceived.get()
                    val avgBatch = if (batches > 0) (frames / batches).toInt() else 0
                    // Per-phase timing (v1.4.13): core-only average
                    // is the whole run() call minus the video
                    // callback that runs synchronously inside it;
                    // the video average is the callback plus the
                    // draw-thread time, per presented frame. The
                    // presented fps is the rate frames actually
                    // reached the video thread, vs actualFps which
                    // counts completed c.run() calls.
                    val runNanos = diagRunNanos.getAndSet(0)
                    val cbNanos = diagVideoCallbackNanos.getAndSet(0)
                    val drawNanos = diagDrawNanos.getAndSet(0)
                    val presentedWindow = diagPresentedWindow.getAndSet(0)
                    val peakAbs = diagPeakAbs.getAndSet(0)
                    val coreMs = if (diagFramesRun > 0)
                        (runNanos - cbNanos).toDouble() / diagFramesRun / 1_000_000.0 else 0.0
                    val videoMs = if (presentedWindow > 0)
                        (cbNanos + drawNanos).toDouble() / presentedWindow / 1_000_000.0 else 0.0
                    val presentedFps = (presentedWindow / elapsedSec).toInt()
                    val coreMsStr = String.format(Locale.US, "%.1f", coreMs)
                    val videoMsStr = String.format(Locale.US, "%.1f", videoMs)
                    val diagBase = "$gameTitle audio: $actualFps frames a second, $audioUnderrunsTotal underruns, $avgBatch frames per batch, $currentAudioRate Hz, presentedFps=$presentedFps, coreMs=$coreMsStr, videoMs=$videoMsStr, peak=$peakAbs"
                    // v2.1.15: a Sega launch appends the GX
                    // variable log (see logGxVariable) — the keys
                    // the core asked for and the exact answers it
                    // got, on the same library-screen line.
                    val gxVars = gxVariableLogText()
                    // v2.1.22: the screen measurement (see
                    // diagFrameW) rides the same line: the frame
                    // size the core delivered and the canvas size
                    // it was drawn onto.
                    val frameText = " | frame ${diagFrameW.get()}x${diagFrameH.get()}, screen ${diagScreenW.get()}x${diagScreenH.get()}"
                    val diag = if (gxVars.isNotEmpty()) "$diagBase$frameText | GX vars: $gxVars" else "$diagBase$frameText"
                    Log.i(TAG, "audio diag: $diag")
                    reportAudioDiag(diag)
                    diagFramesRun = 0
                    diagWindowStartNanos = nowNanos
                }
                val spent = System.nanoTime() - t0
                diagRunNanos.addAndGet(spent)
                val sleepNanos = frameNanos - spent
                if (sleepNanos > 0) {
                    try {
                        Thread.sleep(sleepNanos / 1_000_000, (sleepNanos % 1_000_000).toInt())
                    } catch (e: InterruptedException) {
                        return@Thread
                    }
                }
            }
        }
        loopThread?.start()
    }

    private fun drawFrame(bmp: Bitmap) {
        // v1.4.13: runs ONLY on the video thread now. Never draw
        // after the surface is gone (surfaceDestroyed clears the
        // flag; stopVideoThread also clears any pending draw).
        if (!surfaceReady.get()) return
        val surface = surfaceView.holder.surface
        if (!surface.isValid) return
        val canvas: Canvas = try {
            surfaceView.holder.lockCanvas()
        } catch (e: Exception) {
            return
        } ?: return
        try {
            canvas.drawColor(Color.BLACK)
            val sw = canvas.width.toFloat()
            val sh = canvas.height.toFloat()
            // v2.1.22: record the canvas size for the diagnostics
            // line (see diagFrameW) — the screen half of the
            // frame/screen pair.
            diagScreenW.set(canvas.width)
            diagScreenH.set(canvas.height)
            if (isTvDevice) {
                // v2.1.20 (TV only): fill the whole screen. The
                // aspect fit below leaves a 4:3 game as a box in
                // the middle of the 16:9 TV with black bars —
                // Justin asked for the picture stretched to the
                // TV's full rectangle instead. Handheld keeps the
                // fit, unchanged.
                canvas.drawBitmap(bmp, null,
                    Rect(0, 0, sw.toInt(), sh.toInt()), paint)
            } else {
                val scale = minOf(sw / bmp.width, sh / bmp.height)
                val dw = bmp.width * scale
                val dh = bmp.height * scale
                val dx = (sw - dw) / 2f
                val dy = (sh - dh) / 2f
                canvas.drawBitmap(bmp, null,
                    Rect(dx.toInt(), dy.toInt(), (dx + dw).toInt(), (dy + dh).toInt()), paint)
            }
        } finally {
            // The surface can die mid-draw (activity finishing);
            // a failing unlock must not kill the video thread.
            try {
                surfaceView.holder.unlockCanvasAndPost(canvas)
            } catch (e: Exception) {
            }
        }
        // Only reached when the frame was actually posted: a null
        // canvas or an invalid surface returns before this line.
        framesDrawn.incrementAndGet()
    }

    // ---------- Input: remote (sideways) and standard gamepad ----------

    private fun isGamepad(event: KeyEvent): Boolean {
        val src = event.source
        return (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
    }

    /** Remote key -> RetroPad button, applying the sideways rotation.
     * Mute is Select — the same convention the WebView player uses,
     * so the 2-button systems (Game Boy, Atari) still get a Select. */
    private fun mapRemoteKey(code: Int): Int? = when (code) {
        KeyEvent.KEYCODE_DPAD_UP -> JoypadButton.LEFT
        KeyEvent.KEYCODE_DPAD_DOWN -> JoypadButton.RIGHT
        KeyEvent.KEYCODE_DPAD_LEFT -> JoypadButton.DOWN
        KeyEvent.KEYCODE_DPAD_RIGHT -> JoypadButton.UP
        KeyEvent.KEYCODE_CHANNEL_UP -> if (backHeld) JoypadButton.L else JoypadButton.A
        KeyEvent.KEYCODE_CHANNEL_DOWN -> if (backHeld) JoypadButton.R else JoypadButton.B
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
            if (backHeld) JoypadButton.Y else JoypadButton.START
        KeyEvent.KEYCODE_MUTE -> JoypadButton.SELECT
        else -> null
    }

    /** Standard gamepad key -> RetroPad button, no rotation.
     * The pad's guide/power button (BUTTON_MODE) is deliberately
     * absent: it is no system's game button on any system this
     * player runs, and on Justin's TV it acts as the system Home
     * key besides, so nothing here could keep it anyway. Select
     * is always Select — these systems' games use it themselves,
     * so it is never borrowed for an app function. */
    private fun mapGamepadKey(code: Int): Int? = when (code) {
        KeyEvent.KEYCODE_BUTTON_A -> JoypadButton.A
        KeyEvent.KEYCODE_BUTTON_B -> JoypadButton.B
        KeyEvent.KEYCODE_BUTTON_X -> JoypadButton.X
        KeyEvent.KEYCODE_BUTTON_Y -> JoypadButton.Y
        KeyEvent.KEYCODE_BUTTON_START -> JoypadButton.START
        KeyEvent.KEYCODE_BUTTON_SELECT -> JoypadButton.SELECT
        KeyEvent.KEYCODE_BUTTON_L1 -> JoypadButton.L
        KeyEvent.KEYCODE_BUTTON_R1 -> JoypadButton.R
        KeyEvent.KEYCODE_BUTTON_L2 -> JoypadButton.L2
        KeyEvent.KEYCODE_BUTTON_R2 -> JoypadButton.R2
        // v2.1.25: the stick clicks (PlayStation L3/R3) were
        // unmapped — the last dead buttons on the pad.
        KeyEvent.KEYCODE_BUTTON_THUMBL -> RP_L3
        KeyEvent.KEYCODE_BUTTON_THUMBR -> RP_R3
        KeyEvent.KEYCODE_DPAD_UP -> JoypadButton.UP
        KeyEvent.KEYCODE_DPAD_DOWN -> JoypadButton.DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> JoypadButton.LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> JoypadButton.RIGHT
        else -> null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        // In-game menu (v2.1.27): while it is open, keys drive
        // the menu, never the game. This branch comes before
        // the Back handling, so a remote Back closes the menu
        // instead of tapping Triangle or starting the
        // hold-to-exit timer.
        if (menuOpen) return handleMenuKey(event, code)
        if (code == KeyEvent.KEYCODE_BACK) {
            if (isGamepad(event)) {
                // v2.1.25: a gamepad's Back is its Select button
                // on pads that send it this way (the rest send
                // BUTTON_SELECT, mapped in mapGamepadKey). Every
                // system this player runs has games that use
                // Select themselves, so the press belongs to the
                // game as Select — never to the remote's Back
                // machinery below (tap = Triangle, hold = exit),
                // which is for the TV remote's own Back key and
                // is unchanged for it.
                // v2.1.27: the press is also tracked as the
                // pad's Select for the Start+Select menu chord —
                // if Start is already held, the chord completes
                // here and the menu opens instead of the press
                // reaching the game. A solo press still reaches
                // the game as Select, exactly as before.
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    padSelectHeld = true
                    if (padStartHeld) {
                        openMenuFromChord()
                        return true
                    }
                    downMap[code] = JoypadButton.SELECT
                    holdButton(JoypadButton.SELECT)
                } else if (event.action == KeyEvent.ACTION_UP) {
                    padSelectHeld = false
                    val held = downMap.remove(code)
                    if (held != null) releaseButton(held)
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                backHeld = true
                backChordUsed = false
                backDownTime = System.currentTimeMillis()
                mainHandler.postDelayed(exitRunnable, BACK_HOLD_EXIT_MS)
            } else if (event.action == KeyEvent.ACTION_UP) {
                mainHandler.removeCallbacks(exitRunnable)
                val heldMs = System.currentTimeMillis() - backDownTime
                backHeld = false
                if (!backChordUsed && heldMs < BACK_HOLD_EXIT_MS) {
                    // Tap Back = Triangle: hold it for one or two frames.
                    holdButton(JoypadButton.X)
                    mainHandler.postDelayed({ releaseButton(JoypadButton.X) }, TRIANGLE_TAP_MS)
                }
                backChordUsed = false
            }
            return true
        }
        val button = if (isGamepad(event)) mapGamepadKey(code) else mapRemoteKey(code)
        if (button != null) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                // Start+Select chord (v2.1.27): the gamepad's
                // Start and Select pressed together open the
                // in-game menu. Each press alone still reaches
                // the game untouched — these systems' games use
                // both buttons themselves, so neither is ever
                // borrowed on its own; only the two together,
                // which no game asks for, are the menu's. The
                // remote never takes this branch (its Start is
                // the OK key, mapped above by mapRemoteKey, and
                // its behaviour is unchanged).
                if (isGamepad(event)) {
                    if (code == KeyEvent.KEYCODE_BUTTON_START) padStartHeld = true
                    if (code == KeyEvent.KEYCODE_BUTTON_SELECT) padSelectHeld = true
                    if (padStartHeld && padSelectHeld) {
                        openMenuFromChord()
                        return true
                    }
                }
                if (backHeld) backChordUsed = true
                downMap[code] = button
                holdButton(button)
            } else if (event.action == KeyEvent.ACTION_UP) {
                if (isGamepad(event)) {
                    if (code == KeyEvent.KEYCODE_BUTTON_START) padStartHeld = false
                    if (code == KeyEvent.KEYCODE_BUTTON_SELECT) padSelectHeld = false
                }
                val held = downMap.remove(code)
                if (held != null) releaseButton(held)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** The Start+Select chord completed (v2.1.27): whichever
     * of the two presses reached the game first is released
     * again — the pair was a menu request, not game input —
     * the held flags clear, and the menu opens. */
    private fun openMenuFromChord() {
        for (c in listOf(KeyEvent.KEYCODE_BUTTON_START,
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BACK)) {
            val held = downMap.remove(c)
            if (held != null) releaseButton(held)
        }
        padStartHeld = false
        padSelectHeld = false
        openMenu()
    }

    // ---------- In-game menu (v2.1.27) ----------

    /** Key handling while the in-game menu is open. The
     * gamepad drives it directly: D-pad steps, A chooses, B,
     * SELECT, or the pad's Back-form Select resumes. The TV
     * remote drives it in the same sideways hold as the game:
     * the key that means game Up (DPAD_RIGHT) steps up the
     * list, game Down (DPAD_LEFT) steps down, OK chooses,
     * Back resumes. Volume keys pass through untouched;
     * everything else is swallowed, so no press can leak into
     * the paused game. Releases of Start, Select and the pad's
     * Back are tracked even here, so the chord flags always
     * mean "physically down right now" — the stuck-flag fix
     * the N64 player got in this same build. */
    private fun handleMenuKey(event: KeyEvent, code: Int): Boolean {
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_MUTE) {
            return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_UP) {
            when (code) {
                KeyEvent.KEYCODE_BUTTON_START -> padStartHeld = false
                KeyEvent.KEYCODE_BUTTON_SELECT -> padSelectHeld = false
                KeyEvent.KEYCODE_BACK -> if (isGamepad(event)) padSelectHeld = false
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val pad = isGamepad(event)
            when {
                pad && code == KeyEvent.KEYCODE_DPAD_UP -> focusMenuItem(menuFocusIndex - 1)
                pad && code == KeyEvent.KEYCODE_DPAD_DOWN -> focusMenuItem(menuFocusIndex + 1)
                pad && code == KeyEvent.KEYCODE_BUTTON_A -> clickMenuItem()
                pad && (code == KeyEvent.KEYCODE_BUTTON_B ||
                    code == KeyEvent.KEYCODE_BUTTON_SELECT ||
                    code == KeyEvent.KEYCODE_BACK) -> closeMenu()
                !pad && code == KeyEvent.KEYCODE_DPAD_RIGHT -> focusMenuItem(menuFocusIndex - 1)
                !pad && code == KeyEvent.KEYCODE_DPAD_LEFT -> focusMenuItem(menuFocusIndex + 1)
                !pad && (code == KeyEvent.KEYCODE_DPAD_CENTER ||
                    code == KeyEvent.KEYCODE_ENTER) -> clickMenuItem()
                !pad && code == KeyEvent.KEYCODE_BACK -> closeMenu()
            }
        }
        return true
    }

    /** Releases every input this player may currently hold:
     * used when the menu opens, so no button or stick
     * direction stays pressed behind it. The counted holds are
     * zeroed as one — every source's count goes with them —
     * and the per-source sets are emptied to match, so each
     * source's next event re-syncs from the real hardware. A
     * touch button still physically held keeps its visual
     * until its own release, whose releaseButton then finds
     * no count and harmlessly does nothing. A remote Back hold
     * in progress is cancelled too, so its exit timer cannot
     * fire behind the menu. */
    private fun releaseAllGameInput() {
        synchronized(pressed) {
            pressed.clear()
            holdCounts.clear()
        }
        downMap.clear()
        hatHeld.clear()
        stickHeld.clear()
        trigHeld.clear()
        analogLX = 0
        analogLY = 0
        analogRX = 0
        analogRY = 0
        backHeld = false
        backChordUsed = false
        mainHandler.removeCallbacks(exitRunnable)
    }

    /** Builds the menu panel (hidden) over the game: real
     * Android views — a title, a status line and large
     * buttons in the app's charcoal and gold — so TalkBack can
     * focus and read every item. No canvas drawing, no speech.
     * Built once in onCreate; only shown and hidden after.
     * The buttons live in their own box so the menu can swap
     * its list — main items, or the save-slot list — without
     * rebuilding the panel. Mirrors the N64 player's menu. */
    private fun buildGameMenu(root: FrameLayout) {
        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        val bg = GradientDrawable()
        bg.cornerRadius = dp(16).toFloat()
        bg.setColor(Color.parseColor("#F226262B"))
        bg.setStroke(dp(2), Color.parseColor("#FFD700"))
        panel.background = bg
        panel.setPadding(dp(28), dp(22), dp(28), dp(22))
        panel.layoutParams = FrameLayout.LayoutParams(
            dp(400), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        panel.visibility = View.GONE

        val title = TextView(this)
        title.text = "Game menu"
        title.setTextColor(Color.parseColor("#FFD700"))
        title.textSize = 24f
        title.setPadding(0, 0, 0, dp(6))
        panel.addView(title)

        val status = TextView(this)
        status.setTextColor(Color.parseColor("#F2F2F2"))
        status.textSize = 17f
        status.setPadding(0, 0, 0, dp(12))
        panel.addView(status)
        menuStatusView = status

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT)
        panel.addView(box)
        menuBox = box
        showMainMenuItems()
        menuPanel = panel
        root.addView(panel)
    }

    /** One menu button, wired the same way whichever list it
     * belongs to: focus paints it gold and moves the menu's
     * focus index to it; a click runs the action registered
     * for its position in the CURRENT list. */
    private fun makeMenuButton(label: String): Button {
        val b = Button(this)
        b.text = label
        b.contentDescription = label
        b.textSize = 21f
        b.isFocusable = true
        b.isClickable = true
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(60))
        lp.topMargin = dp(6)
        b.layoutParams = lp
        setMenuButtonVisual(b, false)
        b.setOnFocusChangeListener { v, hasFocus ->
            if (hasFocus) {
                val i = menuButtons.indexOfFirst { it === v }
                if (i >= 0) {
                    menuFocusIndex = i
                    for (other in menuButtons) {
                        setMenuButtonVisual(other, other === v)
                    }
                }
            }
        }
        b.setOnClickListener { v ->
            val i = menuButtons.indexOfFirst { it === v }
            if (i >= 0) menuActions.getOrNull(i)?.invoke()
        }
        return b
    }

    private fun setMenuButtonVisual(b: Button, focused: Boolean) {
        val d = GradientDrawable()
        d.cornerRadius = dp(10).toFloat()
        if (focused) {
            d.setColor(Color.parseColor("#FFD700"))
            d.setStroke(dp(2), Color.BLACK)
            b.setTextColor(Color.BLACK)
        } else {
            d.setColor(Color.argb(160, 24, 24, 24))
            d.setStroke(dp(2), Color.parseColor("#FFD700"))
            b.setTextColor(Color.parseColor("#F2F2F2"))
        }
        b.background = d
    }

    /** Rebuilds the menu's button list from labels + actions
     * and lands focus on the first item. */
    private fun setMenuItems(items: List<Pair<String, () -> Unit>>) {
        val box = menuBox ?: return
        box.removeAllViews()
        menuButtons.clear()
        menuActions.clear()
        for ((label, action) in items) {
            val b = makeMenuButton(label)
            menuButtons.add(b)
            menuActions.add(action)
            box.addView(b)
        }
        focusMenuItem(0)
    }

    /** The menu's main list, same five actions as the N64
     * player's menu, with Save and Load leading to the slot
     * list first. */
    private fun showMainMenuItems() {
        setMenuItems(listOf(
            "Resume game" to { closeMenu() },
            "Save game" to { showSlotMenuItems(forSave = true) },
            "Load game" to { showSlotMenuItems(forSave = false) },
            "Restart game" to {
                setMenuStatus("Restarting...")
                queueCoreCommand(CMD_RESET, 1)
            },
            "Exit game" to { exitFromMenu() }
        ))
    }

    /** The save-slot list: four slots, each labelled with its
     * save's date and time or "Empty", plus a way back.
     * Saving to a slot overwrites it; loading an empty slot
     * just says so. */
    private fun showSlotMenuItems(forSave: Boolean) {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        for (slot in 1..SAVE_SLOTS) {
            val s = slot
            items.add(slotLabel(s) to {
                if (forSave) {
                    setMenuStatus("Saving...")
                    queueCoreCommand(CMD_SAVE, s)
                } else if (!stateFileForSlot(s).exists()) {
                    val text = "Slot $s is empty for $gameTitle."
                    lastMenuOutcome = text
                    reportMenuOutcome(text)
                    setMenuStatus(text)
                } else {
                    setMenuStatus("Loading the saved game...")
                    queueCoreCommand(CMD_LOAD, s)
                }
            })
        }
        items.add("Back to menu" to { showMainMenuItems() })
        setMenuItems(items)
        setMenuStatus(
            if (forSave) "Save to which slot?" else "Load from which slot?")
    }

    /** One slot's menu label: its number and, when it holds a
     * save, when that save was made. */
    private fun slotLabel(slot: Int): String {
        val f = stateFileForSlot(slot)
        if (!f.exists()) return "Slot $slot — Empty"
        val whenText = try {
            SimpleDateFormat("MMM d, h:mm a", Locale.US).format(Date(f.lastModified()))
        } catch (e: Exception) {
            ""
        }
        return if (whenText.isNotEmpty()) "Slot $slot — $whenText" else "Slot $slot"
    }

    private fun focusMenuItem(index: Int) {
        val n = menuButtons.size
        if (n == 0) return
        menuFocusIndex = ((index % n) + n) % n
        val target = menuButtons[menuFocusIndex]
        for (b in menuButtons) setMenuButtonVisual(b, b === target)
        target.requestFocus()
    }

    private fun clickMenuItem() {
        menuButtons.getOrNull(menuFocusIndex)?.performClick()
    }

    private fun setMenuStatus(text: String) {
        menuStatusView?.text = text
    }

    /** Opens the in-game menu and pauses the game: held input
     * is released, the panel shows with focus on Resume, the
     * audio track pauses, and the emulation thread parks at
     * the top of its loop until closeMenu. Only from a running
     * game — the chord during load does nothing. */
    private fun openMenu() {
        if (menuOpen || closed.get() || !running.get()) return
        releaseAllGameInput()
        // The presses that opened the menu are spent: the
        // Start/Select held flags clear here, so a release the
        // menu is about to swallow can never leave one set.
        padStartHeld = false
        padSelectHeld = false
        menuOpen = true
        synchronized(pauseLock) { pauseLock.notifyAll() }
        try { audioTrack?.pause() } catch (e: Exception) { }
        menuHatY = 0
        showMainMenuItems()
        setMenuStatus(lastMenuOutcome)
        menuPanel?.visibility = View.VISIBLE
        focusMenuItem(0)
    }

    /** Closes the menu and resumes the game. */
    private fun closeMenu() {
        if (!menuOpen) return
        menuOpen = false
        // Same spent-press rule as openMenu.
        padStartHeld = false
        padSelectHeld = false
        synchronized(pauseLock) { pauseLock.notifyAll() }
        menuPanel?.visibility = View.GONE
        menuHatY = 0
        if (!closed.get()) {
            try { audioTrack?.play() } catch (e: Exception) { }
        }
    }

    /** Exit game, chosen in the menu (v2.1.28): the outcome
     * is recorded first, then finishPlayer finishes the
     * activity at once — the finish no longer waits on any
     * teardown, so there is nothing left for a posted task
     * or a safety net to rescue. */
    private fun exitFromMenu() {
        val text = "Exited $gameTitle."
        lastMenuOutcome = text
        reportMenuOutcome(text)
        closeMenu()
        finishPlayer("menu Exit")
    }

    private fun queueCoreCommand(cmd: Int, slot: Int) {
        pendingSlot = slot
        pendingCoreCommand.set(cmd)
        synchronized(pauseLock) { pauseLock.notifyAll() }
    }

    /** One save-state file for the current game, in the
     * app's files dir under main-states, named from the game's
     * title plus a hash of its full path, so two games with
     * the same title in different folders never share a state.
     * Slots 2 to 4 carry a "_slot<n>" suffix. (This player
     * never had save states before v2.1.27, so there is no
     * older single save to migrate — slot 1 is simply the
     * unsuffixed name, the same convention as the N64
     * player's states.) */
    private fun stateFileForSlot(slot: Int): File {
        val dir = File(filesDir, "main-states").apply { mkdirs() }
        val safe = gameTitle.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_')
            .ifEmpty { "game" }
        val key = Integer.toHexString(gameFilePath.hashCode())
        val suffix = if (slot <= 1) "" else "_slot$slot"
        return File(dir, safe + "_" + key + suffix + ".state")
    }

    /** Runs one menu command. EMULATION THREAD ONLY — called
     * from the frame loop's menu gate, between frames. Save
     * and load go through libretro-kmp's saveState() /
     * loadState() (the library's own serialize / unserialize:
     * present in the shipped 0.1.2 build, verified from its
     * class table), and restart through its reset(). A core
     * that cannot serialize answers with null, empty bytes or
     * a throw, and the result is a sentence in the menu and on
     * the library screen — never a crash of the loop. */
    private fun executeCoreCommand(c: LibretroCore, cmd: Int) {
        try {
            when (cmd) {
                CMD_SAVE -> {
                    val slot = pendingSlot
                    val bytes: ByteArray? = try { c.saveState() } catch (e: Throwable) { null }
                    val text = if (bytes != null && bytes.isNotEmpty()) {
                        try {
                            stateFileForSlot(slot).writeBytes(bytes)
                            "Saved $gameTitle in slot $slot."
                        } catch (e: Exception) {
                            "Could not save $gameTitle."
                        }
                    } else {
                        "Could not save $gameTitle."
                    }
                    menuCommandDone(text)
                }
                CMD_LOAD -> {
                    val slot = pendingSlot
                    val f = stateFileForSlot(slot)
                    val text = if (!f.exists()) {
                        "Slot $slot is empty for $gameTitle."
                    } else {
                        val bytes = try { f.readBytes() } catch (e: Exception) { null }
                        val ok = bytes != null && bytes.isNotEmpty() &&
                            try { c.loadState(bytes) } catch (e: Throwable) { false }
                        if (ok) "Loaded the saved game for $gameTitle from slot $slot."
                        else "Could not load the saved game for $gameTitle."
                    }
                    menuCommandDone(text)
                }
                CMD_RESET -> {
                    try { c.reset() } catch (e: Throwable) { }
                    menuCommandDone("Restarted $gameTitle.")
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "menu command failed", e)
        }
    }

    private fun menuCommandDone(text: String) {
        lastMenuOutcome = text
        reportMenuOutcome(text)
        runOnUiThread {
            if (menuOpen) {
                // Back to the main list after a slot action,
                // with the outcome as the status.
                showMainMenuItems()
                setMenuStatus(text)
            }
        }
    }

    /** Persist a menu outcome for the library screen, via
     * MainActivity — the same prefs-backed pattern as the
     * N64 player's menu outcomes. */
    private fun reportMenuOutcome(text: String) {
        try { MainActivity.reportMainMenuOutcome(text) } catch (e: Exception) {
            Log.w(TAG, "report menu outcome failed", e)
        }
    }

    // ---------- Gamepad motion: hat, sticks, trigger axes ----------

    /** Brings one motion source's held set to `want`, holding and
     * releasing through the shared counts, so the source only
     * ever releases its own presses. */
    private fun applyAxisSet(held: MutableSet<Int>, want: Set<Int>) {
        for (id in want) if (held.add(id)) holdButton(id)
        val it = held.iterator()
        while (it.hasNext()) {
            val id = it.next()
            if (id !in want) {
                it.remove()
                releaseButton(id)
            }
        }
    }

    /** One stick axis as a libretro analog value: dead inside
     * 0.15 so a resting stick reads exactly 0, scaled to
     * -32767..32767 outside it. */
    private fun analogValue(v: Float): Int {
        val mag = if (v < 0f) -v else v
        if (mag < 0.15f) return 0
        return (v * 32767f).toInt().coerceIn(-32767, 32767)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val src = event.source
        if ((src and InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD &&
            (src and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) {
            return super.onGenericMotionEvent(event)
        }
        // In-game menu (v2.1.27): while it is open, motion
        // drives the menu, never the game — the hat steps the
        // list, once per push, and nothing leaks into the
        // paused game's sticks or D-pad.
        if (menuOpen) {
            val menuHatYNow = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            val hy = when {
                menuHatYNow < -0.5f -> -1
                menuHatYNow > 0.5f -> 1
                else -> 0
            }
            if (hy != 0 && menuHatY == 0) {
                focusMenuItem(menuFocusIndex + hy)
            }
            menuHatY = hy
            return true
        }
        // v2.1.25: until now the pad's motion half never reached
        // the game at all — this player had no motion handler, so
        // the hat, both sticks and the analog trigger axes were
        // dead (the same gap the N64 player closed in v2.1.23).
        // The key guard service plays no part here either way:
        // it filters key events only, and motion events go
        // straight to the activity.
        val hatWant = mutableSetOf<Int>()
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        if (hatX < -0.5f) hatWant.add(JoypadButton.LEFT)
        if (hatX > 0.5f) hatWant.add(JoypadButton.RIGHT)
        if (hatY < -0.5f) hatWant.add(JoypadButton.UP)
        if (hatY > 0.5f) hatWant.add(JoypadButton.DOWN)
        applyAxisSet(hatHeld, hatWant)

        val lx = event.getAxisValue(MotionEvent.AXIS_X)
        val ly = event.getAxisValue(MotionEvent.AXIS_Y)
        analogLX = analogValue(lx)
        analogLY = analogValue(ly)
        analogRX = analogValue(event.getAxisValue(MotionEvent.AXIS_Z))
        analogRY = analogValue(event.getAxisValue(MotionEvent.AXIS_RZ))
        if (gameSystem != "psx") {
            // The 2D systems have no analog stick: the left
            // stick doubles as the D-pad, the way frontends
            // offer it. PlayStation is left out on purpose —
            // with a DualShock in port 1 the stick is a real
            // stick there, and doubling it onto the D-pad would
            // fight games that read both.
            val stickWant = mutableSetOf<Int>()
            if (lx < -0.5f) stickWant.add(JoypadButton.LEFT)
            if (lx > 0.5f) stickWant.add(JoypadButton.RIGHT)
            if (ly < -0.5f) stickWant.add(JoypadButton.UP)
            if (ly > 0.5f) stickWant.add(JoypadButton.DOWN)
            applyAxisSet(stickHeld, stickWant)
        }

        // The triggers: some pads send them only as axes, never
        // as L2/R2 key events, so the axis half is mapped too
        // (both axis names Android uses for the same triggers).
        val lt = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE))
        val rt = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS))
        val trigWant = mutableSetOf<Int>()
        if (lt > 0.5f) trigWant.add(JoypadButton.L2)
        if (rt > 0.5f) trigWant.add(JoypadButton.R2)
        applyAxisSet(trigHeld, trigWant)
        return true
    }

    // ---------- On-screen touch controls (tablet) ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    // v2.1.3 pad colours: gold stays the app's trim colour;
    // the action labels take the colours the real controllers
    // use, so the pads read as controllers, not yellow slabs.
    private val PAD_GOLD = Color.parseColor("#FFD700")
    private val PAD_RED = Color.parseColor("#E5484D")
    private val PAD_GREEN = Color.parseColor("#3BB273")
    private val PAD_BLUE = Color.parseColor("#4C7DD9")
    private val PAD_PINK = Color.parseColor("#E58BB1")

    /** A pad button's background: translucent black with a
     * gold rim at rest (the game shows through), solid gold
     * while pressed, so a press is unmistakable. [oval] makes
     * a round button; otherwise the corners are rounded by
     * [cornerRadiusDp] — half the button's height reads as a
     * pill. Restyle only: nothing here changes what a button
     * sends. */
    private fun touchButtonBackground(pressed: Boolean, oval: Boolean, cornerRadiusDp: Int): GradientDrawable {
        val d = GradientDrawable()
        if (oval) {
            d.shape = GradientDrawable.OVAL
        } else {
            d.cornerRadius = dp(cornerRadiusDp).toFloat()
        }
        if (pressed) {
            d.setColor(PAD_GOLD)
            d.setStroke(dp(2), Color.BLACK)
        } else {
            d.setColor(Color.argb(140, 24, 24, 24))
            d.setStroke(dp(2), PAD_GOLD)
        }
        return d
    }

    private fun setTouchButtonVisual(b: Button, pressed: Boolean, oval: Boolean, cornerRadiusDp: Int, labelColor: Int) {
        b.background = touchButtonBackground(pressed, oval, cornerRadiusDp)
        b.setTextColor(if (pressed) Color.BLACK else labelColor)
    }

    /** A game button for the touch overlay. Direct touch holds the
     * button down (ACTION_DOWN presses, ACTION_UP / ACTION_CANCEL
     * releases, so holding works); a TalkBack double-tap is a
     * click, which cannot hold, so it does a short timed tap
     * instead. The touch listener consumes the gesture, so a
     * direct tap never also fires the click listener. */
    private fun touchButton(
        text: String,
        description: String,
        textSizeSp: Float = 20f,
        labelColor: Int = PAD_GOLD,
        oval: Boolean = false,
        cornerRadiusDp: Int = 12,
        onPress: (Boolean) -> Unit
    ): Button {
        val b = Button(this)
        b.text = text
        b.textSize = textSizeSp
        b.typeface = Typeface.DEFAULT_BOLD
        b.contentDescription = description
        b.isFocusable = true
        b.isClickable = true
        // The stock Button style brings its own minimum size
        // and padding; zero both so the button is exactly the
        // size its layout params ask for (a 52dp round button
        // must really be 52dp round).
        b.minWidth = 0
        b.minHeight = 0
        b.setPadding(0, 0, 0, 0)
        setTouchButtonVisual(b, false, oval, cornerRadiusDp, labelColor)
        b.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    onPress(true)
                    setTouchButtonVisual(b, true, oval, cornerRadiusDp, labelColor)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    onPress(false)
                    setTouchButtonVisual(b, false, oval, cornerRadiusDp, labelColor)
                    true
                }
                else -> true
            }
        }
        b.setOnClickListener {
            onPress(true)
            setTouchButtonVisual(b, true, oval, cornerRadiusDp, labelColor)
            mainHandler.postDelayed({
                if (!closed.get()) onPress(false)
                setTouchButtonVisual(b, false, oval, cornerRadiusDp, labelColor)
            }, TOUCH_TAP_MS)
        }
        return b
    }

    /** Adds the overlay to the root, but only on a device with a
     * touchscreen — the Onn TV has none, so it stays clean there.
     * Buttons sit at the screen edges and never cover the middle
     * of the picture. Fixed positions, same every time, so the
     * layout can be learned by feel. No speech per press.
     *
     * v2.1.0: the pad is the pad of the system being played, not
     * one generic slab. The D-pad (bottom-left) is the same
     * everywhere; the action cluster (bottom-right), the centre
     * row and the shoulders follow the real controller:
     *   NES / GB / GBC — A and B only, Start + Select, no shoulders.
     *   SNES — X/Y/A/B diamond, Start + Select, L + R.
     *   GBA — A and B, Start + Select, L + R.
     *   Genesis — A/B/C in a row, Start (the 3-button pad).
     *   Master System — 1 and 2 in a row, Pause.
     *   Game Gear — 1 and 2 in a row, Start.
     *   Atari 2600 — one Fire button, Game Select + Game Reset.
     *   PlayStation — shape diamond, Start + Select, L1/R1 + L2/R2.
     * Every button holds the same RetroPad id the remote and
     * gamepad maps already send; only the set of buttons, their
     * labels and their places change. The Sega wirings follow
     * the Genesis Plus GX core's own binds (Genesis A is
     * RetroPad Y, B is B, C is A; Master System / Game Gear 1
     * is RetroPad B and 2 is RetroPad A; SMS Pause and GG Start
     * are both RetroPad Start), so each button does what its
     * label says in the core.
     *
     * v2.1.3 restyles the pads only: smaller clusters tucked
     * into the bottom corners, round translucent action
     * buttons with coloured labels, a cross-shaped D-pad,
     * pill shoulders and centre buttons. The wiring above is
     * unchanged.
     *
     * v2.1.7 slims them again toward a real pad: 52dp action
     * buttons in a tighter diamond, the D-pad as one cross
     * piece with a centre pivot, 38dp shoulders and 32dp
     * centre pills. Still visual only — same ids, same places
     * in the corners, same pressed flash. */
    private fun addTouchOverlay(root: FrameLayout) {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)) return
        addDpad(root)
        addActionCluster(root)
        addCenterRow(root)
        addShoulders(root)
    }

    /** One button of a RelativeLayout cluster (the D-pad, the
     * action diamond): [place] positions it, [button] is the
     * RetroPad id it holds while touched. */
    private fun clusterButton(
        parent: RelativeLayout,
        text: String,
        description: String,
        button: Int,
        sizeDp: Int,
        labelColor: Int = PAD_GOLD,
        oval: Boolean = false,
        cornerRadiusDp: Int = 12,
        place: RelativeLayout.LayoutParams.() -> Unit
    ) {
        val b = touchButton(text, description, 20f, labelColor, oval, cornerRadiusDp) { down ->
            if (down) holdButton(button) else releaseButton(button)
        }
        b.layoutParams = RelativeLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply(place)
        parent.addView(b)
    }

    /** D-pad, bottom-left — identical on every system's pad.
     * The tablet is held upright, so the top button is game Up —
     * unlike the remote, which is held sideways and rotates its
     * keys. The buttons feed the same RetroPad direction ids the
     * remote's rotated map produces.
     *
     * v2.1.7: the cross is ONE piece, like a real pad's: a
     * centre plate under the middle, the four 56dp arm targets
     * laid edge to edge around it (56 across three pieces =
     * 168dp across in all), and a small pivot circle in the
     * centre, where a real cross has its dimple. Each arm still
     * lights solid gold on its own press. Visual only — the
     * four direction ids are the ones they have always been. */
    private fun addDpad(root: FrameLayout) {
        val dpad = RelativeLayout(this)
        dpad.layoutParams = FrameLayout.LayoutParams(dp(168), dp(168),
            Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dp(12)
            bottomMargin = dp(12)
        }
        // The plate fills the centre cell the arms surround, so
        // the five pieces share edges and read as a single plus.
        val plate = View(this)
        plate.background = touchButtonBackground(false, false, 8)
        plate.layoutParams = RelativeLayout.LayoutParams(dp(56), dp(56)).apply {
            addRule(RelativeLayout.CENTER_IN_PARENT)
        }
        dpad.addView(plate)
        clusterButton(dpad, "▲", "D-pad up", JoypadButton.UP, 56, PAD_GOLD, false, 8) {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_TOP)
        }
        clusterButton(dpad, "▼", "D-pad down", JoypadButton.DOWN, 56, PAD_GOLD, false, 8) {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
        }
        clusterButton(dpad, "◀", "D-pad left", JoypadButton.LEFT, 56, PAD_GOLD, false, 8) {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_START)
        }
        clusterButton(dpad, "▶", "D-pad right", JoypadButton.RIGHT, 56, PAD_GOLD, false, 8) {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_END)
        }
        // The pivot: a small dark circle with a gold rim in the
        // centre. Not a button — it never takes a touch.
        val pivot = View(this)
        val pd = GradientDrawable()
        pd.shape = GradientDrawable.OVAL
        pd.setColor(Color.argb(200, 10, 10, 10))
        pd.setStroke(dp(2), PAD_GOLD)
        pivot.background = pd
        pivot.layoutParams = RelativeLayout.LayoutParams(dp(26), dp(26)).apply {
            addRule(RelativeLayout.CENTER_IN_PARENT)
        }
        dpad.addView(pivot)
        root.addView(dpad)
    }

    /** The action cluster for the system being played. */
    private fun addActionCluster(root: FrameLayout) {
        when (gameSystem) {
            "psx" -> addDiamond(root,
                Triple("△", "Triangle button", PAD_GREEN), Triple("✕", "Cross button", PAD_BLUE),
                Triple("□", "Square button", PAD_PINK), Triple("○", "Circle button", PAD_RED))
            "snes" -> addDiamond(root,
                Triple("X", "X button", PAD_BLUE), Triple("A", "A button", PAD_RED),
                Triple("Y", "Y button", PAD_GREEN), Triple("B", "B button", PAD_GOLD))
            "nes", "gb", "gbc", "gba" -> addDiamond(root,
                null, Triple("A", "A button", PAD_RED), null, Triple("B", "B button", PAD_GOLD))
            "segaMD" -> addButtonRow(root, listOf(
                RowButton("A", "A button", JoypadButton.Y, PAD_GOLD),
                RowButton("B", "B button", JoypadButton.B, PAD_GOLD),
                RowButton("C", "C button", JoypadButton.A, PAD_GOLD)))
            "segaMS", "segaGG" -> addButtonRow(root, listOf(
                RowButton("1", "Button 1", JoypadButton.B, PAD_GOLD),
                RowButton("2", "Button 2", JoypadButton.A, PAD_RED)))
            "atari2600" -> addFireButton(root)
            else -> addDiamond(root,
                Triple("X", "X button", PAD_BLUE), Triple("A", "A button", PAD_RED),
                Triple("Y", "Y button", PAD_GREEN), Triple("B", "B button", PAD_GOLD))
        }
    }

    /** The action diamond, bottom-right. Each corner is a
     * (label, spoken name, label colour) triple, or null to
     * leave the corner empty — the two-button pads show only
     * the buttons the real pad has. A corner's RetroPad id is
     * fixed by its position: X top, A bottom, Y left, B right. */
    private fun addDiamond(
        root: FrameLayout,
        top: Triple<String, String, Int>?,
        bottom: Triple<String, String, Int>?,
        left: Triple<String, String, Int>?,
        right: Triple<String, String, Int>?
    ) {
        // v2.1.7: 52dp buttons in a 152dp box — a tighter
        // diamond, closer to the spacing of a real pad.
        val actions = RelativeLayout(this)
        actions.layoutParams = FrameLayout.LayoutParams(dp(152), dp(152),
            Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(12)
            bottomMargin = dp(12)
        }
        if (top != null) clusterButton(actions, top.first, top.second, JoypadButton.X, 52, top.third, true) {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_TOP)
        }
        if (bottom != null) clusterButton(actions, bottom.first, bottom.second, JoypadButton.A, 52, bottom.third, true) {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
        }
        if (left != null) clusterButton(actions, left.first, left.second, JoypadButton.Y, 52, left.third, true) {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_START)
        }
        if (right != null) clusterButton(actions, right.first, right.second, JoypadButton.B, 52, right.third, true) {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_END)
        }
        root.addView(actions)
    }

    /** One entry of a button row: label, spoken name, the
     * RetroPad id it holds, and its label colour. */
    private data class RowButton(val text: String, val description: String, val button: Int, val color: Int)

    /** A horizontal row of action buttons, bottom-right — the
     * Sega pads put their buttons in a row, not a diamond. */
    private fun addButtonRow(root: FrameLayout, buttons: List<RowButton>) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(12)
            bottomMargin = dp(24)
        }
        buttons.forEachIndexed { i, t ->
            val b = touchButton(t.text, t.description, 20f, t.color, true) { down ->
                if (down) holdButton(t.button) else releaseButton(t.button)
            }
            b.layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply {
                if (i > 0) leftMargin = dp(8)
            }
            row.addView(b)
        }
        root.addView(row)
    }

    /** Atari 2600: the joystick's single Fire button,
     * bottom-right. In the Stella core the fire button is
     * RetroPad B — the same id the remote's B sends. */
    private fun addFireButton(root: FrameLayout) {
        val b = touchButton("Fire", "Fire button", 20f, PAD_RED, true) { down ->
            if (down) holdButton(JoypadButton.B) else releaseButton(JoypadButton.B)
        }
        b.layoutParams = FrameLayout.LayoutParams(dp(52), dp(52),
            Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(16)
            bottomMargin = dp(48)
        }
        root.addView(b)
    }

    /** The centre row, bottom-centre: Start/Select on most
     * pads; the Sega and Atari rows carry what those consoles
     * actually have (SMS Pause is the console's button — the
     * core takes it from RetroPad Start; the Atari switches
     * are RetroPad Select and Start in the Stella core). */
    private fun addCenterRow(root: FrameLayout) {
        val buttons: List<Triple<String, String, Int>>
        val widthDp: Int
        val textSp: Float
        when (gameSystem) {
            "segaMD", "segaGG" -> {
                buttons = listOf(Triple("Start", "Start button", JoypadButton.START))
                widthDp = 84; textSp = 16f
            }
            "segaMS" -> {
                buttons = listOf(Triple("Pause", "Pause button", JoypadButton.START))
                widthDp = 84; textSp = 16f
            }
            "atari2600" -> {
                buttons = listOf(
                    Triple("Game Select", "Game Select switch", JoypadButton.SELECT),
                    Triple("Game Reset", "Game Reset switch", JoypadButton.START))
                widthDp = 118; textSp = 14f
            }
            else -> {
                buttons = listOf(
                    Triple("Start", "Start button", JoypadButton.START),
                    Triple("Select", "Select button", JoypadButton.SELECT))
                widthDp = 84; textSp = 16f
            }
        }
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(12)
        }
        buttons.forEachIndexed { i, t ->
            val b = touchButton(t.first, t.second, textSp, PAD_GOLD, false, 16) { down ->
                if (down) holdButton(t.third) else releaseButton(t.third)
            }
            b.layoutParams = LinearLayout.LayoutParams(dp(widthDp), dp(32)).apply {
                if (i > 0) leftMargin = dp(12)
            }
            row.addView(b)
        }
        root.addView(row)
    }

    /** Shoulder buttons, top corners — only for the systems
     * whose pads have them. PlayStation gets both rows: L1/R1
     * above L2/R2, feeding the same RetroPad ids the gamepad
     * map already sends for L2/R2. */
    private fun addShoulders(root: FrameLayout) {
        when (gameSystem) {
            "snes", "gba" -> {
                addShoulder(root, "L", "L button", JoypadButton.L, Gravity.START, 12)
                addShoulder(root, "R", "R button", JoypadButton.R, Gravity.END, 12)
            }
            "psx" -> {
                addShoulder(root, "L1", "L1 button", JoypadButton.L, Gravity.START, 12)
                addShoulder(root, "L2", "L2 button", JoypadButton.L2, Gravity.START, 62)
                addShoulder(root, "R1", "R1 button", JoypadButton.R, Gravity.END, 12)
                addShoulder(root, "R2", "R2 button", JoypadButton.R2, Gravity.END, 62)
            }
        }
    }

    private fun addShoulder(
        root: FrameLayout,
        text: String,
        description: String,
        button: Int,
        side: Int,
        topMarginDp: Int
    ) {
        val b = touchButton(text, description, 16f, PAD_GOLD, false, 19) { down ->
            if (down) holdButton(button) else releaseButton(button)
        }
        b.layoutParams = FrameLayout.LayoutParams(dp(96), dp(38),
            Gravity.TOP or side).apply {
            if (side == Gravity.START) leftMargin = dp(12) else rightMargin = dp(12)
            topMargin = dp(topMarginDp)
        }
        root.addView(b)
    }

    /* F3 (v1.4.7): delay the finish so the "Could not start ..." /
     * "The game stopped" Toast gets its full time on screen before
     * the player closes. Posted on mainHandler and cancelled in
     * finishPlayer(), so it cannot leak the Activity past its end. */
    private val finishPlayerRunnable = Runnable { finishPlayer("delayed finish") }

    private fun finishPlayerDelayed() {
        mainHandler.postDelayed(finishPlayerRunnable, 2500)
    }

    /* The route that first asked for the finish (v2.1.28) —
     * "menu Exit", "remote Back hold", "watchdog", "delayed
     * finish", or "system" when onDestroy is the first
     * caller — kept for the exit trace line onDestroy
     * writes. */
    @Volatile private var exitRoute = "system"

    /** Finish the player (v2.1.28, restructured). Up to
     * v2.1.27 this method did all its teardown FIRST, on the
     * calling (main) thread — joining the load and loop
     * threads and waiting on coreLock, which the load thread
     * can hold for a whole slow disc load — and called
     * finish() only as its last act, so every wait in
     * teardown was a wait to leave; and the v2.1.27 safety
     * net, posted to the same main handler, could never run
     * while the main thread sat inside this method. The
     * order is now reversed: the cheap bookkeeping below
     * runs, finish() is called at once, and the teardown
     * moves to teardownPlayer() on a background thread. The
     * main thread never joins or waits on the emulation
     * threads again, so the exit cannot stall behind them;
     * the process outlives the activity, and the threads the
     * teardown joins are stopped by the closed/running flags
     * set here, so nothing can resurrect the activity. */
    private fun finishPlayer(route: String = "player") {
        if (closed.getAndSet(true)) { finish(); return }
        exitRoute = route
        try { MainActivity.reportExitTrace("Main player ($gameTitle): finish started, route $route.") } catch (e: Exception) { }
        // In-game menu: unpark the emulation thread first,
        // so the teardown thread's joins are prompt even if
        // the menu is open.
        menuOpen = false
        synchronized(pauseLock) { pauseLock.notifyAll() }
        mainHandler.removeCallbacks(finishPlayerRunnable)
        // v2.1.8: a deliberate exit while the game is still
        // loading used to leave no trace at all — the marker
        // below was cleared and nothing was ever reported, so
        // the library came back in silence. If no outcome has
        // gone out yet and the load never reached "running",
        // report the close first, naming the stage it stopped
        // in, through the usual outcome path. A game that was
        // running exits silently, exactly as before, and an
        // outcome already reported (failure, hang, stop) is
        // never doubled.
        if (!outcomeReported.get() && !running.get() && loadStage != "running") {
            reportOutcome("closedloading", "The game was closed while it was still $loadStage.", hard = true)
        }
        // A deliberate exit (or a reported failure, whose outcome is
        // already recorded): clear the launch marker so MainActivity
        // does not announce this return as a silent crash.
        try { MainActivity.clearPlayerLaunchMarker() } catch (e: Exception) { }
        running.set(false)
        mainHandler.removeCallbacks(exitRunnable)
        mainHandler.removeCallbacks(startWatchdog)
        mainHandler.removeCallbacks(videoCheck)
        // v2.1.28: the teardown below used to run here, on
        // this thread, before finish() — it now runs on its
        // own thread, and finish() follows at once.
        val td = Thread { teardownPlayer() }
        td.isDaemon = true
        td.name = "lynxos-main-teardown"
        td.start()
        finish()
    }

    /** The teardown half of the exit (v2.1.28): everything
     * finishPlayer used to do on the calling thread after
     * its bookkeeping — the crash-recorder disarm, the
     * bounded thread joins, the drain stops, the save-RAM
     * write and core close under coreLock, the audio
     * release — in the same order and with the same bounds,
     * now on a background thread where its waits hold
     * nothing up. The threads it joins are stopped by the
     * closed/running flags finishPlayer set before starting
     * it, so it always ends; if the process dies first,
     * nothing here is owed — the core is in-memory state,
     * and the save RAM is also written during play. */
    private fun teardownPlayer() {
        // v2.1.10: a clean exit disarms the crash recorder, so a
        // later unrelated native crash is not written up as this
        // player's. The crash file itself is left alone.
        try { nativeDisarmMainCrashRecorder() } catch (e: Throwable) { }
        // v1.6.1: wait briefly for the load thread before closing
        // the core — if it is still in the LibretroCore
        // constructor / loadGame, the core field is still null and
        // closing now would miss it, leaving the core open. Bounded
        // at 2 s so a stuck load can never hang the finish, and
        // never join the current thread. The load thread itself
        // checks closed after opening and after loading and closes
        // at once if set, so a load that outlives this join still
        // cannot leak.
        val lt = loadThread
        if (lt != null && Thread.currentThread() !== lt) {
            try { lt.join(2000) } catch (e: Exception) { }
        }
        val ot = loopThread
        if (ot != null && Thread.currentThread() !== ot) {
            try { ot.join(1000) } catch (e: Exception) { }
        }
        // Stop the video drain before closing the core (v1.4.13):
        // the emulation thread is joined, so no new frames arrive,
        // and stopping here guarantees no draw runs after the
        // surface is destroyed or the core is closed.
        stopVideoThread()
        // In-game saves first (v1.6.0): the core's battery RAM is
        // read while the core is still alive — close() unloads it.
        // v1.6.1: save, close and null all happen under coreLock,
        // so the load thread can never assign or close the same
        // core concurrently — exactly one side closes it.
        synchronized(coreLock) {
            val c = core
            if (c != null) {
                try { saveSaveRam(c) } catch (e: Exception) { Log.w(TAG, "save on close failed", e) }
                try { c.close() } catch (e: Exception) { Log.w(TAG, "core close failed", e) }
            }
            core = null
        }
        // Stop the audio drain first (v1.4.12): it is the only other
        // thread touching the track, and it must be gone before the
        // track is released.
        stopAudioDrain()
        try { audioTrack?.stop() } catch (e: Exception) { }
        try { audioTrack?.release() } catch (e: Exception) { }
        audioTrack = null
        try { MainActivity.reportExitTrace("Main player ($gameTitle): teardown finished.") } catch (e: Exception) { }
    }

    override fun onDestroy() {
        finishPlayer()
        try { MainActivity.reportExitTrace("Main player ($gameTitle): onDestroy ran, route $exitRoute.") } catch (e: Exception) { }
        super.onDestroy()
    }

    // Back is a game button (Triangle) here, handled in dispatchKeyEvent.
    // Never let the system finish this Activity on a Back tap.
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
    }
}
