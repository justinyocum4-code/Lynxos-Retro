package com.lynxosretro.app

import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Native PlayStation 2 player (v2.0.0 — Lynxos Retro is a PS2-only
 * app from this version on).
 *
 * Runs the prebuilt Play! libretro core (play_libretro_android.so)
 * as real ARM code through a custom JNI bridge (lynxos_ps2_jni.c)
 * with EGL: the core renders into the bridge's own framebuffer,
 * which the bridge scales onto this Activity's full-screen,
 * landscape SurfaceView (v2.0.6). Play! renders ONLY through
 * libretro hardware
 * rendering (RETRO_ENVIRONMENT_SET_HW_RENDER, OpenGL ES 3), which
 * libretro-kmp cannot service — the same wall that produced the
 * custom N64 player — so this player mirrors that player's
 * architecture: one core thread owns the core and all GL, audio
 * drains on its own high-priority thread, and every failure is
 * reported back to the library screen with the stage that failed
 * and the real reason. The WebView UI stays in charge of the
 * library and cloud sync; this Activity only plays one PS2 game
 * file, then returns to the library.
 *
 * The core ships for BOTH ABIs: arm64-v8a (current buildbot build)
 * for the tablet/phone, and armeabi-v7a for the TV, whose Android
 * runs in 32-bit mode — unlike the N64 player, this player must
 * NOT refuse 32-bit devices; it picks the asset matching the
 * device's first supported ABI. (Known and accepted: the
 * buildbot's armeabi-v7a Play! core is a stale 2020 build.)
 *
 * Play! needs no BIOS. It streams the game from its path
 * (need_fullpath), so nothing is read into memory here either —
 * but it decides whether a file is a bootable disc image by the
 * file's EXTENSION, and the library's single-file export renames
 * games to <title>.bin, which Play! would silently not boot. So
 * before loading, the game file is given a sibling path with the
 * real extension sniffed from its content (hard link when
 * possible) — see resolvePlayPath().
 *
 * Controls (DualShock 2): the remote is held sideways. The D-pad
 * is the left stick (and mirrors the D-pad buttons); channel-up
 * is Cross, channel-down is Circle, OK is Start, mute is Select,
 * Back tap is Triangle; while Back is held, OK becomes Square,
 * channel-up/channel-down become L1/R1 and the D-pad becomes the
 * right stick; holding Back alone for half a second leaves the
 * game. A standard gamepad works with its own buttons, no
 * rotation: A=Cross, B=Circle, X=Square, Y=Triangle, shoulders
 * L1/R1/L2/R2, stick clicks L3/R3. On a touchscreen device (the
 * tablet) there is also an on-screen touch controller: D-pad
 * bottom-left (stick + D-pad), the four face buttons in a diamond
 * bottom-right, L1/L2 and R1/R2 across the top, Start and Select
 * bottom-centre. It is hidden on the TV, which has no touchscreen.
 *
 * The game pauses when the screen goes away (Home, rotation) and
 * resumes when it comes back. Play! keeps its memory cards and
 * config as files under its own data home — "<files dir>/Play
 * Data Files", where the files dir comes from the EXTERNAL_STORAGE
 * environment variable, NOT from the libretro system/save
 * directories (the core never asks for those). Since v2.0.1 the
 * bridge points EXTERNAL_STORAGE at the system dir handed over
 * here (app-private storage) before the core starts; before that
 * fix the core tried to create its home on the shared storage
 * root, had no access, and the process aborted (SIGABRT) while
 * loading the core.
 *
 * v2.0.7 steadies the frame delivery: the core thread runs at
 * display priority, pacing sleeps against an absolute deadline
 * (no per-frame drift), and a small dynamic-rate-control nudge
 * (±0.5% at most) keeps the video pace married to the rate the
 * speaker actually consumes audio. The Play! core exposes
 * exactly three options (resolution multiplier, presentation
 * mode, bilinear filtering) and all three already sit at their
 * fastest values — 1x, Fit Screen, off — so there was nothing
 * left to gain there; the choppiness that remains is the
 * engine's real speed on the GPU, not the plumbing.
 *
 * v2.0.8 (deep dive): the JIT question is settled — the shipped
 * core's EE/VU executors ARE the CodeGen JIT (there is no
 * interpreter mode in this core; it refuses to run without
 * JIT), so the remaining fight is delivery, and for a listener
 * the sound IS the delivery. The audio bank is much deeper
 * (32 batches queued, a ~600 ms track buffer), the drain thread
 * bridges short starvation gaps by replaying a faded copy of
 * the last batch instead of dropping to silence, the surface
 * asks the display for a 60 Hz-compatible rate (the core is
 * hard-coded 60 fps; a 90 Hz panel otherwise judders 3:2), and
 * a clean exit leaves a performance summary in the Last game
 * report store so real numbers come back with the next report.
 * Also removed at Justin's request: every spoken announcement
 * this player used to make (its own TTS is gone entirely —
 * speech contended with the game's audio and hitched the main
 * thread) and the spoken control summary. Failures are still
 * reported as text to the library screen, exactly as before.
 *
 * v2.0.11 (the last two tweaks): the v2.0.10 numbers proved
 * the engine itself is the bottleneck — Brunswick averaged
 * 21.6 of 60 fps reading from the app's own fast copy, with
 * nothing dropped on the delivery side — so these two target
 * the floor, not the ceiling: the worst stretches, where
 * clock droop and thread placement live. While a game runs,
 * the window asks the system for sustained performance mode
 * (steadier clocks across a long session instead of the
 * slow-down that creeps in as the phone warms up — the "fine
 * at first, worse the longer it plays" pattern), and the core
 * thread pins itself to the phone's fast processor cores
 * (nativePinCurrentThreadToFastCores) before raising its own
 * priority. The performance summary now names whether both
 * were active, so the re-measurement can be compared against
 * the v2.0.10 baseline honestly. Neither tweak claims to
 * raise the engine's top speed in heavy scenes.
 */
class NativePs2PlayerActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_GAME_PATH = "gamePath"
        const val EXTRA_GAME_TITLE = "gameTitle"
        const val EXTRA_SESSION_ID = "sessionId"
        private const val TAG = "LynxosPS2"
        // The Play! core ships per-ABI: the same file name lives in
        // two asset folders because a flat assets/native dir cannot
        // hold two files with one name.
        private const val CORE_NAME = "play_libretro_android.so"
        private const val CORE_ASSET_ARM64 = "native/ps2/arm64-v8a/play_libretro_android.so"
        private const val CORE_ASSET_ARM32 = "native/ps2/armeabi-v7a/play_libretro_android.so"
        // Fresh constant for the new core: "1" has never been used
        // for this file name, so every device copies the bundled
        // core fresh on its first PS2 launch, and the size check in
        // ensureCoreFile keeps it honest after that.
        private const val CORE_VERSION = "1"
        private const val BACK_HOLD_EXIT_MS = 500L
        private const val START_WATCHDOG_MS = 30_000L
        // Core thread stack (v2.0.3): the whole post-init path runs
        // on this thread — GS handler creation with its shader
        // compiles, the first retro_run's VM reset + disc boot, and
        // every frame's queued GS command execution. A default-size
        // Java thread stack (~1 MB) is far smaller than the stack
        // RetroArch gives this same core; a stack overflow there is
        // a SIGSEGV inside the core with no Java trace — the
        // v2.0.2 failure shape. 8 MB matches a normal Android main
        // thread.
        private const val CORE_THREAD_STACK_BYTES = 8L * 1024 * 1024
        private const val VIDEO_CHECK_MS = 5_000L
        // Audio queue cap (v1.4.11, raised v2.0.8): the bank
        // between the core and the speaker. At 8 batches (~133 ms)
        // a core whose speed fluctuates around real time — fast
        // menus, slow scenes — drained the bank in every slow
        // patch and the track starved in bursts: silence gaps at
        // the batch cadence, heard as choppiness/static. 32
        // batches (~533 ms at full speed) banks the fast patches
        // against the slow ones, the same download-and-bank shape
        // that fixed Lynxos Music's streaming. If it ever fills,
        // the oldest batch is dropped instead of growing latency
        // without bound. Latency is the cheap currency here: the
        // listener cannot see a progress bar, but he hears every
        // gap.
        private const val AUDIO_QUEUE_MAX_BATCHES = 32
        // Starvation bridge (v2.0.8): when the queue is empty and
        // the track is about to run dry, the drain thread replays
        // a faded copy of the last batch instead of letting the
        // track fall silent. Capped at this many consecutive
        // replays (~100 ms); beyond that the slowdown is real and
        // sustained, and a loop would be worse than the gap.
        private const val AUDIO_HOLD_MAX_BATCHES = 6
        private const val BACK_TAP_MS = 100L
        // A TalkBack double-tap (click) cannot hold a button, so it
        // does a short timed tap instead of a hold.
        private const val TOUCH_TAP_MS = 150L
        private const val STICK_MAX = 32767
        private const val STICK_DEAD_ZONE = 0.15f

        // RetroPad button ids (same numbering as libretro-kmp's
        // JoypadButton). For PlayStation 2 the libretro mapping is:
        // B=Cross, A=Circle, Y=Square, X=Triangle, L/R = L1/R1,
        // L2/R2 as named, L3/R3 the stick clicks.
        private const val JP_B = 0
        private const val JP_Y = 1
        private const val JP_SELECT = 2
        private const val JP_START = 3
        private const val JP_UP = 4
        private const val JP_DOWN = 5
        private const val JP_LEFT = 6
        private const val JP_RIGHT = 7
        private const val JP_A = 8
        private const val JP_X = 9
        private const val JP_L = 10
        private const val JP_R = 11
        private const val JP_L2 = 12
        private const val JP_R2 = 13
        private const val JP_L3 = 14
        private const val JP_R3 = 15

        init {
            System.loadLibrary("lynxos_ps2_jni")
        }
    }

    private lateinit var surfaceView: SurfaceView

    private var audioTrack: AudioTrack? = null
    // Audio queue (v1.4.11): the core thread OFFERS batches here and
    // never blocks on the speaker; a dedicated audio thread drains
    // them. The old code wrote with WRITE_BLOCKING on the core
    // thread, so a full speaker buffer stalled the next frame and
    // turned a small speed deficit into constant static. The JNI
    // bridge allocates a fresh ShortArray per batch, so holding the
    // reference in the queue is safe — no array is ever reused.
    private val audioLock = Object()
    private val audioQueue = ArrayDeque<ShortArray>()
    private var audioThread: Thread? = null
    private val audioRunning = AtomicBoolean(false)
    // The sample rate the current track was built at. Written on the
    // UI thread (startAudio), read on the core thread (rate check).
    @Volatile
    private var currentAudioRate = 0
    // Audio diagnostics (v1.4.11): counted on the core/audio
    // threads, sampled once a second for the page's audio line.
    private val audioBatchesReceived = AtomicLong(0)
    private val audioFramesReceived = AtomicLong(0)
    // Dynamic rate control inputs (v2.0.7): batches the queue had
    // to drop because it was full (the core outproduced the
    // speaker), and the frames of sound currently sitting in the
    // queue. Maintained on the core/audio threads, read once a
    // second by the core thread's pacing tick.
    private val audioBatchesDropped = AtomicLong(0)
    private val audioFramesQueued = AtomicLong(0)
    private var audioUnderrunsTotal = 0L
    private var audioLastUnderrunCount = 0
    // Starvation bridge state (v2.0.8): owned by the drain
    // thread. lastAudioBatch is the most recent real batch (the
    // bridge allocates a fresh array per batch, so keeping the
    // reference is safe); its faded copy is what gets replayed
    // when the track is about to starve. audioFramesWritten
    // counts every frame handed to the track (real + held), so
    // written-minus-played is the true starvation margin.
    private var lastAudioBatch: ShortArray? = null
    private var lastAudioFaded: ShortArray? = null
    private var audioFramesWritten = 0L
    private val audioHoldTotal = AtomicLong(0)
    // Session performance totals (v2.0.8): folded up by the core
    // thread's per-second tick and read at a clean exit to write
    // the performance summary into the Last game report store.
    @Volatile
    private var sessionStartNanos = 0L
    @Volatile
    private var sessionFramesTotal = 0L
    // Set by reportOutcome on ANY outcome (soft or hard).
    @Volatile
    private var outcomeReported = false
    // v2.0.9: the summary's real guards, split by kind. The
    // v2.0.8 rule — ANY reported outcome blocks the summary —
    // was too broad: a deliberate exit can race the frame loop's
    // own "stopped" outcome (the surface is torn down under it,
    // nativeRunFrame returns false, the stop is reported), and
    // the soft no-picture warning says nothing about how the
    // session ran. Only a genuine failure (failed/hang) or a
    // core that stopped BEFORE the user chose to leave may
    // block the summary; those outcomes are also stored
    // natively by MainActivity, so the summary must not
    // overwrite them.
    @Volatile
    private var hardFailureReported = false
    @Volatile
    private var stoppedOnItsOwn = false
    // Set by the deliberate-exit path (Back held) the moment the
    // user chooses to leave, before finishPlayer runs — a
    // "stopped" outcome that arrives after this is the exit's
    // own teardown racing, not the core quitting.
    @Volatile
    private var userExitRequested = false
    // Worst 10-second average frame rate of the session,
    // maintained by the per-second diagnostics tick (v2.0.9).
    // -1 until ten one-second windows exist.
    @Volatile
    private var sessionWorstTenFps = -1.0
    // The file this session is playing, for the summary's
    // route label fallback (v2.0.9).
    @Volatile
    private var sessionGamePath: String? = null
    // This play session's id (v2.0.10): minted by MainActivity
    // at launch (the launch marker's own timestamp), passed in
    // as an intent extra and mirrored in the "playerSessionId"
    // pref. Every store write this session makes — the
    // incremental performance summary below — is stamped with
    // it, and the lifecycle-end marker (see onPause) carries
    // it, so MainActivity's silent-death check can tell a
    // session that was left or accounted for from one that
    // vanished without a trace.
    @Volatile
    private var sessionId = 0L
    // The v2.0.11 tweaks, recorded for the performance
    // summary's attribution line. fastCorePinCount is written
    // by the core thread (its first action) and read wherever
    // the summary is stored: -1 until attempted, 0 when the
    // pin did not take (scheduling left as the system chose
    // it), otherwise the number of fast cores the thread is
    // pinned to. sustainedPerfOn is set on the UI thread in
    // onCreate and cleared again in finishPlayer.
    @Volatile
    private var fastCorePinCount = -1
    @Volatile
    private var sustainedPerfOn = false
    private var diagFramesRun = 0L
    private var diagWindowStartNanos = 0L
    private var audioRateCheckUntilNanos = 0L
    private var coreThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val surfaceReady = CountDownLatch(1)

    // Android keyCode -> RetroPad button id, for keys currently down
    // (gamepad buttons and remote non-D-pad buttons).
    private val downMap = mutableMapOf<Int, Int>()
    // Remote D-pad keyCodes currently held. The D-pad drives the
    // left stick and D-pad buttons (and, while Back is held, the
    // right stick) through refreshDpad().
    private val remoteDpadHeld = mutableSetOf<Int>()
    // Touch D-pad directions currently held, as the same
    // KEYCODE_DPAD_* tokens refreshDpad reads. The tablet is held
    // upright, so the top touch button feeds the token for game Up
    // (KEYCODE_DPAD_RIGHT in the sideways remote map). The union
    // with remoteDpadHeld means holding the same direction on both
    // inputs keeps it held until both let go.
    private val touchDpadHeld = mutableSetOf<Int>()
    // RetroPad buttons currently pressed by the D-pad, so refreshDpad
    // can release exactly those without touching gamepad buttons.
    private val dpadButtons = mutableSetOf<Int>()

    private var backHeld = false
    private var backDownTime = 0L
    private var backChordUsed = false
    private var gameTitle = "game"

    // Which load stage the core thread is in right now. The start
    // watchdog names it, so the next test pinpoints the hang stage
    // without logcat (init / screen / core copy / core load /
    // options / game load). Volatile: written on the core thread,
    // read on the main thread by the watchdog.
    @Volatile
    private var loadStage = "starting the player"

    // The Kotlin-side load steps (core copy, game-file sniff) fail
    // by exception, not through the bridge's error string; the
    // message is kept here so the failure announcement can use it.
    @Volatile
    private var kotlinLoadError: String? = null

    // Load-stage breadcrumb that survives a process death: the
    // in-memory loadStage dies with the process, so each stage is
    // also written to SharedPreferences. If the player dies
    // silently, MainActivity reads it back and the "closed"
    // announcement can name the stage it died in.
    private fun setLoadStage(stage: String) {
        loadStage = stage
        Log.i(TAG, "load stage: $stage")
        try {
            getSharedPreferences("lynxos-retro", MODE_PRIVATE).edit()
                .putString("playerLoadStage", stage).apply()
        } catch (e: Exception) {
        }
    }

    /* Bridge-step breadcrumb (v1.4.7): the native side reports the
     * last graphics-setup step during retro_load_game; it is written
     * with commit() so a native crash milliseconds later still
     * leaves a durable trace naming the step it died in. Called from
     * native code via JNI, not from JavaScript — no annotation. */
    fun onBridgeStep(step: String) {
        try {
            getSharedPreferences("lynxos-retro", MODE_PRIVATE).edit()
                .putString("playerBridgeStep", step).commit()
        } catch (e: Exception) {}
        /* v2.0.6: a game that reaches "game running" (the bridge
         * records the step when the first frame is presented, once
         * per load) has outrun whatever failure the stored report
         * describes — clear the durable lastGameReport store, so a
         * stale failure stops resurfacing on the library screen
         * after a successful play. The manual Dismiss on the report
         * screen is unchanged; this only fires on a proven run. */
        if (step == "game running") {
            try {
                getSharedPreferences("lynxos-retro", MODE_PRIVATE).edit()
                    .remove("lastGameReport")
                    .remove("lastGameReportVersion")
                    .remove("lastGameReportSession").apply()
            } catch (e: Exception) {}
        }
    }

    /* F3 (v1.4.7, re-purposed v2.0.8): the finish after a failure
     * is delayed briefly so the failure Toast registers on screen
     * before the library replaces the player (the Toast is the
     * text channel; the player's speech is gone as of v2.0.8).
     * Posted on mainHandler and cancelled in finishPlayer(), so
     * it cannot leak the Activity past its end. */
    private val finishPlayerRunnable = Runnable { finishPlayer() }

    private fun finishPlayerDelayed() {
        mainHandler.postDelayed(finishPlayerRunnable, 2500)
    }
    private var videoCheckDone = false

    private val exitRunnable = Runnable {
        if (backHeld && !backChordUsed) {
            /* v2.0.9: mark the exit as the user's own BEFORE
             * finishPlayer tears anything down, so a "stopped"
             * outcome racing in from the frame loop's teardown
             * is not mistaken for the core quitting on its own
             * (see the summary guards). */
            userExitRequested = true
            finishPlayer()
        }
    }

    // Start watchdog: if the frame loop has not started 30 s after
    // the core thread starts, the core thread is hung inside a
    // blocking JNI call (nativeInit / nativeLoadCore / nativeLoadGame
    // — a hang is not an exception, so the try/catch never fires).
    // The UI thread is not blocked by that hang, so this still fires.
    // The finish is delayed 5 s after the warning Toast and guarded
    // on running still being false: a game that starts in those 5 s
    // must not be killed. The warning names the load stage the thread
    // is stuck in, and the delayed finish reports it back to the page
    // as text on the library screen.
    private val startWatchdog = Runnable {
        if (!running.get()) {
            showToast("The PlayStation 2 game is taking too long to start. Still waiting: $loadStage.")
            mainHandler.postDelayed({
                if (!running.get()) {
                    reportOutcome("hang", "Still waiting: $loadStage.", hard = true)
                    finishPlayer()
                }
            }, 5000L)
        }
    }

    // Video check, 5 s after the frame loop starts: a zero presented
    // count here means the game runs but nothing reaches the screen.
    // The two native counters name the layer: no video callbacks at
    // all means the core is not producing frames; callbacks without
    // a presented frame means the screen is not ready. Fires once.
    private val videoCheck = Runnable {
        if (!videoCheckDone) {
            videoCheckDone = true
            val callbacks = try { nativeGetVideoCallbacks() } catch (e: Throwable) { -1L }
            val presented = try { nativeGetFramesPresented() } catch (e: Throwable) { -1L }
            if (presented == 0L) {
                val reason = if (callbacks == 0L)
                    "No video frames from the game."
                else
                    "The game screen is not ready."
                showToast("The PlayStation 2 game is running but no picture has been drawn yet. $reason")
                reportOutcome("novideo", reason, hard = false)
                Log.w(TAG, "video check: callbacks=$callbacks presented=$presented")
            } else {
                Log.i(TAG, "video check: callbacks=$callbacks presented=$presented")
            }
        }
    }

    /** Show a Toast: the player's text channel (v2.0.8 — the
     * player makes no speech of its own anymore; TalkBack reads
     * Toasts, so the words still reach a listener, without the
     * app's TTS contending with the game's audio). */
    private fun showToast(text: String) {
        runOnUiThread {
            try { Toast.makeText(this, text, Toast.LENGTH_LONG).show() } catch (e: Exception) { }
        }
    }

    /** Report this player's outcome back to MainActivity so it
     * lands as text on the library screen when the player closes.
     * Soft outcomes (the video warning) only stick when nothing
     * is set yet; hard ones (failures, stops, hangs) overwrite.
     * MainActivity owns the rule; this just forwards. The call
     * also feeds the performance summary's guards (v2.0.9): a
     * genuine failure or a core that stopped on its own blocks
     * the summary, so it is never written over a real outcome. */
    private fun reportOutcome(kind: String, reason: String, hard: Boolean) {
        outcomeReported = true
        /* v2.0.9: feed the performance summary's guards (see the
         * field notes). A "stopped" recorded before the user
         * asked to leave is the core quitting on its own; one
         * recorded after is the exit's own teardown. */
        if (kind == "failed" || kind == "hang") hardFailureReported = true
        if (kind == "stopped" && !userExitRequested) stoppedOnItsOwn = true
        try { MainActivity.reportPlayerOutcome("ps2", kind, reason, hard) } catch (e: Exception) {
            Log.w(TAG, "report outcome failed", e)
        }
    }

    // ----- JNI bridge (lynxos_ps2_jni.c) -----

    private external fun nativeInit(activity: NativePs2PlayerActivity): Boolean
    private external fun nativeSetSurface(surface: android.view.Surface?)
    private external fun nativeLoadCore(corePath: String, systemDir: String, saveDir: String): Boolean
    private external fun nativeSetOption(key: String, value: String)
    private external fun nativeLoadGame(gamePath: String, title: String): Boolean
    private external fun nativeRunFrame(): Boolean
    private external fun nativeGetFps(): Double
    private external fun nativeGetSampleRate(): Double
    private external fun nativeSetButton(id: Int, pressed: Boolean)
    private external fun nativeSetAnalog(index: Int, x: Int, y: Int)
    private external fun nativeGetLastError(): String
    private external fun nativeGetVideoCallbacks(): Long
    private external fun nativeGetFramesPresented(): Long
    private external fun nativePinCurrentThreadToFastCores(): Int
    private external fun nativeClose()

    /** Called from the native bridge on the core thread with one audio batch.
     * Offers the batch into the queue and returns immediately — the
     * core thread must never block on the speaker (v1.4.11). */
    fun onAudioBatch(samples: ShortArray, frames: Int) {
        audioBatchesReceived.incrementAndGet()
        audioFramesReceived.addAndGet(frames.toLong())
        synchronized(audioLock) {
            while (audioQueue.size >= AUDIO_QUEUE_MAX_BATCHES) {
                val dropped = audioQueue.removeFirst()
                audioFramesQueued.addAndGet(-(dropped.size / 2).toLong())
                audioBatchesDropped.incrementAndGet()
            }
            audioQueue.addLast(samples)
            audioFramesQueued.addAndGet(frames.toLong())
            audioLock.notifyAll()
        }
    }

    /** The audio drain thread (v1.4.11): takes batches off the queue
     * and writes them to the speaker. This is the only place a
     * blocking AudioTrack write happens, on a thread raised to audio
     * priority — never on the core thread.
     *
     * v2.0.8 adds the starvation bridge. The old loop waited
     * indefinitely on an empty queue, so whenever the core ran
     * behind real time the track buffer drained and then every
     * late batch played as an island: batch, silence gap, batch —
     * the stutter Justin hears as choppiness even when the core
     * is only a few percent slow. Now the loop waits in short
     * slices and, when the queue is empty AND the track's unwritten
     * margin (frames written minus frames the speaker has actually
     * played) is under one batch, it writes a faded copy of the
     * last real batch — the sound dips and stretches for a few
     * milliseconds instead of dropping out. Capped at
     * AUDIO_HOLD_MAX_BATCHES in a row; a longer starvation is a
     * real slowdown, where a loop would sound worse than the gap. */
    private fun startAudioDrain() {
        // Capture the track: a later rate reopen builds a new one,
        // and this thread must keep writing only to the track it
        // started with (a write on a released track just errors).
        val track = audioTrack
        audioRunning.set(true)
        lastAudioBatch = null
        lastAudioFaded = null
        audioFramesWritten = 0L
        val t = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            var consecutiveHolds = 0
            while (audioRunning.get()) {
                val batch: ShortArray? = synchronized(audioLock) {
                    if (audioQueue.isEmpty() && audioRunning.get()) {
                        try {
                            audioLock.wait(10)
                        } catch (e: InterruptedException) {
                        }
                    }
                    if (audioQueue.isNotEmpty()) audioQueue.removeFirst() else null
                }
                if (batch != null) {
                    consecutiveHolds = 0
                    try {
                        track?.write(batch, 0, batch.size, AudioTrack.WRITE_BLOCKING)
                    } catch (e: Exception) {
                        Log.w(TAG, "audio write failed", e)
                    }
                    audioFramesWritten += (batch.size / 2).toLong()
                    // The batch has left the queue either way
                    // (written, or lost with the failed write).
                    audioFramesQueued.addAndGet(-(batch.size / 2).toLong())
                    // Keep this batch (and its faded copy) as the
                    // bridge material for the next starvation.
                    lastAudioBatch = batch
                    lastAudioFaded = null
                } else if (audioRunning.get() && track != null &&
                    consecutiveHolds < AUDIO_HOLD_MAX_BATCHES) {
                    // Queue empty: is the track about to run dry?
                    val last = lastAudioBatch
                    if (last != null) {
                        val margin = try {
                            audioFramesWritten - (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL)
                        } catch (e: Exception) {
                            Long.MAX_VALUE
                        }
                        if (margin >= 0 && margin < (last.size / 2).toLong()) {
                            var faded = lastAudioFaded
                            if (faded == null) {
                                faded = ShortArray(last.size)
                                val n = last.size
                                for (i in 0 until n) {
                                    // Ramp 1.0 -> 0.25 across the
                                    // batch: the repeat is heard as
                                    // a dip, not a click or a buzz.
                                    val gain = 1.0 - 0.75 * (i.toDouble() / n)
                                    faded[i] = (last[i] * gain).toInt().toShort()
                                }
                                lastAudioFaded = faded
                            }
                            try {
                                track.write(faded, 0, faded.size, AudioTrack.WRITE_BLOCKING)
                                audioFramesWritten += (faded.size / 2).toLong()
                                audioHoldTotal.incrementAndGet()
                                consecutiveHolds++
                            } catch (e: Exception) {
                                Log.w(TAG, "audio hold write failed", e)
                            }
                        }
                    }
                }
            }
        }, "lynxos-ps2-audio")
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
        audioFramesQueued.set(0)
    }

    /** Forwards one audio-diagnostics line to the page (same
     * prefs-backed pattern as the Last-game line); MainActivity owns
     * the storage, this just forwards. */
    private fun reportAudioDiag(text: String) {
        try {
            MainActivity.reportPs2AudioDiag(text)
        } catch (e: Exception) {
            Log.w(TAG, "report audio diag failed", e)
        }
    }

    // ----- Surface lifecycle -----

    override fun surfaceCreated(holder: SurfaceHolder) {
        // Display-rate hint (v2.0.8): the core's timing is
        // hard-coded to 60 fps, but the phone's panel runs at
        // 90 Hz, so presenting a 60 fps stream on it repeats
        // frames in a 3:2 pattern — judder that survives even a
        // full-speed core. Ask the display for a 60 Hz-compatible
        // rate while a game runs (FIXED_SOURCE: this surface is
        // the frame source, so an exact-rate request is the
        // honest one). API 30+; the TV is 60 Hz native, where the
        // request is a no-op. Best-effort: any failure just leaves
        // the panel at its default rate.
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                holder.surface.setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            } catch (e: Exception) {
                Log.w(TAG, "frame rate hint failed", e)
            }
        }
        nativeSetSurface(holder.surface)
        surfaceReady.countDown()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // The screen size changed (rotation / resize). Nothing to
        // do here (v2.0.6): the SurfaceView is full-screen and the
        // native bridge reads the window's actual size on every
        // frame and fits its presentation blit to it, so a resize
        // lands on the next frame by itself. The EGL window surface
        // tracks the SurfaceView's size, so no context recreation
        // is needed either.
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // Release the 60 Hz request with the surface (v2.0.8), so
        // the library is not left at the game's rate.
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                holder.surface.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            } catch (e: Exception) {
            }
        }
        nativeSetSurface(null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gameTitle = intent.getStringExtra(EXTRA_GAME_TITLE) ?: "game"
        val gamePath = intent.getStringExtra(EXTRA_GAME_PATH)
        sessionGamePath = gamePath
        /* v2.0.10: this session's id (see the field note). The
         * intent extra is authoritative; the pref mirror is the
         * fallback for a recreation that lost the extra. */
        sessionId = intent.getLongExtra(EXTRA_SESSION_ID, 0L)
        if (sessionId <= 0L) {
            sessionId = try {
                getSharedPreferences("lynxos-retro", MODE_PRIVATE).getLong("playerSessionId", 0L)
            } catch (e: Exception) { 0L }
        }
        if (gamePath.isNullOrEmpty()) {
            Toast.makeText(this, "No game file to play.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        // The Play! core ships for both ABIs — pick the one this
        // device can run. arm64 first (the tablet/phone, current
        // core build), then armeabi-v7a (the TV runs Android in
        // 32-bit mode; its core build is the stale 2020 one, known
        // and accepted). Unlike the N64 player there is no arm64
        // refusal here: refusing 32-bit would refuse the TV, which
        // is the whole point of this player.
        val coreAsset = when {
            Build.SUPPORTED_ABIS.contains("arm64-v8a") -> CORE_ASSET_ARM64
            Build.SUPPORTED_ABIS.contains("armeabi-v7a") -> CORE_ASSET_ARM32
            else -> null
        }
        if (coreAsset == null) {
            Toast.makeText(this, "This device can't run PlayStation 2 games.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Sustained performance (v2.0.11): while a game runs,
        // ask the system to hold the processor clocks at a
        // level it can sustain for the whole session instead
        // of letting them droop as the phone warms up — the
        // "fine at first, worse the longer it plays" pattern
        // in Justin's reports. It is a window hint (API 24+);
        // finishPlayer turns it back off, so the rest of the
        // app is unaffected by it.
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                window.setSustainedPerformanceMode(true)
                sustainedPerfOn = true
            } catch (e: Exception) {
                Log.w(TAG, "sustained performance mode failed", e)
            }
        }
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        surfaceView = SurfaceView(this)
        // NO background on the SurfaceView itself: an opaque
        // background clears SKIP_DRAW, so the view no longer punches
        // its hole in the window and the EGL window surface below
        // stays hidden behind opaque black (same defect as the
        // PlayStation player's sound-with-no-picture). The root's
        // black is fine — only the SurfaceView's own background
        // kills the hole.
        surfaceView.holder.addCallback(this)
        // The SurfaceView is FULL-SCREEN (v2.0.6). The v1.4.10-era
        // design sized the view itself to the fitted picture rect,
        // because the core drew its frame 1:1 into whatever window
        // it was given — workable for the N64 cores, which scale to
        // their window, but Play! presents at its own frame size
        // regardless (the libretro contract has the FRONTEND scale
        // a frame-sized framebuffer to the window). The bridge now
        // owns that scaling: the core renders into a frame-sized
        // FBO and the bridge blits it into this window fit-centre,
        // reading the window's actual size every frame. A fixed
        // full-screen view also means no resize can land inside
        // retro_load_game or the deferred context_reset (the
        // v1.4.14 hazard), and the activity is landscape (manifest),
        // so the window shape is stable from creation.
        root.addView(surfaceView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        addTouchOverlay(root)

        // The core thread does everything: load, run the frame loop,
        // and close the bridge when it ends. The EGL context lives on
        // this thread, so cleanup must happen here too. Each step
        // updates loadStage (logged here, named by the watchdog)
        // so a hang is diagnosable by stage, not just by silence.
        coreThread = Thread(null, Runnable {
            // v2.0.11: pin this thread to the phone's fast cores
            // FIRST, before anything else it does. The pin
            // decides WHERE the thread runs; the priority raise
            // below decides how it competes once it is there —
            // so placement first, then priority. The pin fails
            // soft (uniform cluster, unreadable sysfs, a refused
            // call): the count comes back 0 and scheduling stays
            // exactly as the system chose it. The result is kept
            // for the performance summary's attribution line.
            fastCorePinCount = try {
                nativePinCurrentThreadToFastCores()
            } catch (e: Throwable) {
                Log.w(TAG, "fast-core pin failed", e)
                0
            }
            // v2.0.7: this thread does all emulation and GL work.
            // At the default priority it queues behind ordinary
            // app work, which shows up as uneven frame times even
            // when the core has speed to spare. Display priority
            // keeps it ahead of the UI thread without ever
            // outranking the audio drain thread (which runs at
            // THREAD_PRIORITY_AUDIO). The 8 MB stack is unchanged.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
            try {
                setLoadStage("starting the player")
                if (!nativeInit(this)) {
                    throw IllegalStateException(lastErrorOr("The PlayStation 2 player could not start."))
                }
                setLoadStage("waiting for the game screen")
                if (!surfaceReady.await(5, TimeUnit.SECONDS)) {
                    throw IllegalStateException("The game screen was not ready.")
                }
                // One core only (Play!) — no in-process fallback
                // like the N64 player's Mupen/Parallel pair. A clean
                // failure throws with the real reason: the bridge's
                // own error for the native steps, or the Kotlin
                // step's message (core copy, game-file sniff) kept
                // in kotlinLoadError.
                if (!tryLoadCore(coreAsset, gamePath)) {
                    throw IllegalStateException(kotlinLoadError ?: lastErrorOr("The game could not be loaded."))
                }
                // No screen re-fit after load (v2.0.6): the bridge
                // reads the core's aspect from the AV geometry
                // itself and fits its presentation blit every frame.
                val fps = nativeGetFps().let { if (it > 0) it else 60.0 }
                val sampleRate = nativeGetSampleRate().let { if (it > 0) it.toInt() else 44100 }
                runOnUiThread { startAudio(sampleRate) }
                // No "now playing" announcement and no spoken
                // control summary (v2.0.8, Justin's call): the
                // player's speech is gone — it contended with the
                // game's own audio and hitched the main thread.
                sessionStartNanos = System.nanoTime()
                running.set(true)
                setLoadStage("running")
                mainHandler.removeCallbacks(startWatchdog)
                mainHandler.postDelayed(videoCheck, VIDEO_CHECK_MS)
                // Audio diagnostics window (v1.4.11): the frame
                // count in each 1-second window is the real
                // emulation speed; the rate check runs for the
                // first 5 seconds only.
                diagWindowStartNanos = System.nanoTime()
                audioRateCheckUntilNanos = diagWindowStartNanos + 5_000_000_000L
                // Pacing state (v2.0.7): the frame period comes
                // from the core's reported timing (nativeGetFps —
                // Play! reports a nominal 60 fps) and is re-read
                // once a second in the diagnostics tick, in case
                // the core re-reports it. nextDeadlineNanos is the
                // absolute deadline the loop sleeps against; it
                // advances by one (rate-adjusted) period per frame.
                var pacingFps = fps
                var framePeriodNanos = (1_000_000_000.0 / pacingFps).toLong()
                var nextDeadlineNanos = System.nanoTime()
                // Dynamic rate control: the diagnostics tick nudges
                // this factor by a tenth of a percent at a time,
                // never beyond ±0.5% — see the tick for the rules.
                var drcFactor = 0.0
                var prevBatchesDropped = 0L
                var prevUnderrunsTotal = 0L
                // Worst-10-seconds tracking (v2.0.9): the tick
                // below produces one frame-rate sample per
                // one-second window; keep the last ten and their
                // running sum, so each tick can score the worst
                // full 10-second stretch in O(1). The average
                // alone hides exactly what Justin reports —
                // menus fine, gameplay bad — because the good
                // seconds dilute the bad ones.
                val recentWindowFps = java.util.ArrayDeque<Double>()
                var recentWindowFpsSum = 0.0
                // Incremental performance summary (v2.0.10): the
                // tick below counts its own one-second windows;
                // every tenth one refreshes the summary already
                // sitting in the report store (see
                // storePerformanceSummary), so the session's
                // numbers survive however the session ends.
                var summaryTickCount = 0
                // The audio queue should hover near half full;
                // at the core's rate that is this many frames of
                // sound waiting between the core and the speaker.
                val audioTargetQueuedFrames = (sampleRate / pacingFps * (AUDIO_QUEUE_MAX_BATCHES / 2)).toLong()
                // Per-phase timing (v1.4.13): total ns spent inside
                // nativeRunFrame() vs in app-side work around it,
                // per 1 s window. eglSwapBuffers lives inside
                // nativeRunFrame() in this bridge, so "rest" here is
                // app-side work only (diag, rate check, pacing
                // math) — the pacing sleep is excluded.
                var runFrameNanosTotal = 0L
                var restNanosTotal = 0L
                var sleepNanosTotal = 0L
                while (running.get()) {
                    val t0 = System.nanoTime()
                    if (!nativeRunFrame()) {
                        val reason = nativeGetLastError()
                        reportOutcome("stopped", reason.ifEmpty { "The game stopped." }, hard = true)
                        runOnUiThread {
                            if (reason.isNotEmpty()) {
                                Toast.makeText(this, "The game stopped. $reason", Toast.LENGTH_LONG).show()
                            }
                            finishPlayerDelayed()
                        }
                        break
                    }
                    val runEndNanos = System.nanoTime()
                    runFrameNanosTotal += runEndNanos - t0
                    // Diagnostics once a second (v1.4.11): actual
                    // frame rate, underrun count, average batch
                    // size — the numbers that prove whether the
                    // static is the core running slow. The line
                    // goes to the page (and logcat), never spoken.
                    diagFramesRun++
                    val nowNanos = System.nanoTime()
                    if (nowNanos - diagWindowStartNanos >= 1_000_000_000L) {
                        val elapsedSec = (nowNanos - diagWindowStartNanos) / 1_000_000_000.0
                        val actualFps = (diagFramesRun / elapsedSec).toInt()
                        // Worst-10-seconds bookkeeping (v2.0.9):
                        // this window's true rate joins the last
                        // ten; once ten exist, every tick scores
                        // their average as a candidate for the
                        // session's worst stretch.
                        val windowFps = diagFramesRun / elapsedSec
                        recentWindowFps.addLast(windowFps)
                        recentWindowFpsSum += windowFps
                        if (recentWindowFps.size > 10) {
                            recentWindowFpsSum -= recentWindowFps.removeFirst()
                        }
                        if (recentWindowFps.size == 10) {
                            val candidate = recentWindowFpsSum / 10.0
                            if (sessionWorstTenFps < 0 || candidate < sessionWorstTenFps) {
                                sessionWorstTenFps = candidate
                            }
                        }
                        // Underruns are cumulative since the track
                        // was built; keep a running total so a rate
                        // reopen (new track, counter reset) cannot
                        // make the number drop.
                        try {
                            val cur = audioTrack?.underrunCount ?: 0
                            if (cur > audioLastUnderrunCount) audioUnderrunsTotal += (cur - audioLastUnderrunCount).toLong()
                            audioLastUnderrunCount = cur
                        } catch (e: Exception) {
                        }
                        val batches = audioBatchesReceived.get()
                        val frames = audioFramesReceived.get()
                        val avgBatch = if (batches > 0) (frames / batches).toInt() else 0
                        val avgRunMs = if (diagFramesRun > 0) runFrameNanosTotal.toDouble() / diagFramesRun / 1_000_000.0 else 0.0
                        val avgRestMs = if (diagFramesRun > 0) restNanosTotal.toDouble() / diagFramesRun / 1_000_000.0 else 0.0
                        // Dynamic rate control (v2.0.7): the core
                        // reports a nominal 60 fps / 44100 Hz, but
                        // the phone's real sound clock is never
                        // exactly that, so paced on the nominal
                        // numbers alone the audio queue slowly
                        // fills until batches drop, or drains until
                        // the track underruns — judder and static
                        // even when the core has speed to spare.
                        // Once a second, read the queue's behaviour
                        // and nudge the frame period: a dropped
                        // batch means the core produced sound
                        // faster than the speaker consumed it, so
                        // run a tenth of a percent slower; new
                        // underruns while the pacing sleep was
                        // actually active mean the opposite. (New
                        // underruns with no sleep are the engine's
                        // real speed — no pacing change can fix
                        // those, so they don't move the dial.) A
                        // queue sitting far above its half-full
                        // target also eases the pace down; when
                        // nothing is wrong the factor relaxes back
                        // toward zero. The dial never goes beyond
                        // ±0.5%, the bound RetroArch uses.
                        val dropsNow = audioBatchesDropped.get()
                        val dropsDelta = dropsNow - prevBatchesDropped
                        prevBatchesDropped = dropsNow
                        val underrunDelta = audioUnderrunsTotal - prevUnderrunsTotal
                        prevUnderrunsTotal = audioUnderrunsTotal
                        val avgSleepMs = if (diagFramesRun > 0) sleepNanosTotal.toDouble() / diagFramesRun / 1_000_000.0 else 0.0
                        val queuedFrames = Math.max(0L, audioFramesQueued.get())
                        when {
                            dropsDelta > 0 -> drcFactor += 0.001
                            underrunDelta > 0 && avgSleepMs > 0.5 -> drcFactor -= 0.001
                            queuedFrames > audioTargetQueuedFrames * 3 / 2 -> drcFactor += 0.0005
                            else -> drcFactor -= Math.signum(drcFactor) * Math.min(0.0005, Math.abs(drcFactor))
                        }
                        drcFactor = drcFactor.coerceIn(-0.005, 0.005)
                        // The core can re-report its timing (the
                        // bridge keeps the latest av_info): adopt a
                        // real change instead of pacing forever to
                        // the value read before the loop.
                        try {
                            val newFps = nativeGetFps()
                            if (newFps > 0 && Math.abs(newFps - pacingFps) > pacingFps * 0.001) {
                                Log.i(TAG, "core timing changed $pacingFps -> $newFps fps, re-pacing")
                                pacingFps = newFps
                                framePeriodNanos = (1_000_000_000.0 / newFps).toLong()
                            }
                        } catch (e: Exception) {
                        }
                        val diag = "$gameTitle audio: $actualFps frames a second, $audioUnderrunsTotal underruns, $avgBatch frames per batch, $currentAudioRate Hz, run ${String.format(Locale.US, "%.1f", avgRunMs)} ms, rest ${String.format(Locale.US, "%.1f", avgRestMs)} ms, pace ${String.format(Locale.US, "%+.2f", drcFactor * 100)}%"
                        Log.i(TAG, "audio diag: $diag")
                        reportAudioDiag(diag)
                        // Session totals for the clean-exit
                        // performance summary (v2.0.8).
                        sessionFramesTotal += diagFramesRun
                        // v2.0.10: refresh the stored summary
                        // every ~10 seconds of play, not only at
                        // a graceful exit — see
                        // storePerformanceSummary.
                        summaryTickCount++
                        if (summaryTickCount % 10 == 0) storePerformanceSummary()
                        diagFramesRun = 0
                        runFrameNanosTotal = 0
                        restNanosTotal = 0
                        sleepNanosTotal = 0
                        diagWindowStartNanos = nowNanos
                        // Rate renegotiation (v1.4.11): the rate is
                        // read once at load, before the game has
                        // programmed its DAC rate. Re-read for the
                        // first 5 seconds and reopen the track ONLY
                        // when the change is real (>1%): a wobble
                        // like 32040 -> 32000 is noise, not a new
                        // rate, but a game programming 44100 or
                        // 22050 would otherwise play at the wrong
                        // pitch with chronic underrun.
                        if (nowNanos < audioRateCheckUntilNanos) {
                            try {
                                val rate = nativeGetSampleRate().toInt()
                                if (rate in 8000..192000 && currentAudioRate > 0 &&
                                    Math.abs(rate - currentAudioRate) > currentAudioRate / 100
                                ) {
                                    Log.i(TAG, "audio rate changed $currentAudioRate -> $rate, reopening track")
                                    runOnUiThread { startAudio(rate) }
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "audio rate re-read failed", e)
                            }
                        }
                    }
                    // Pacing (v2.0.7): sleep against the ABSOLUTE
                    // deadline, which advances by one adjusted
                    // frame period per frame. The old code slept
                    // "period minus the time this frame took",
                    // measured from the frame's own start, so
                    // every Thread.sleep overshoot (a few ms is
                    // normal on Android) permanently shifted the
                    // schedule — a core with headroom still
                    // delivered its frames late and unevenly. With
                    // a deadline, one frame's overshoot just
                    // shortens the next sleep. If the core falls
                    // more than a whole period behind it is simply
                    // running slow: the debt is dropped (no
                    // fast-forward spiral) and the sleep stays 0.
                    val effectivePeriodNanos = (framePeriodNanos * (1.0 + drcFactor)).toLong()
                    nextDeadlineNanos += effectivePeriodNanos
                    val pacingNowNanos = System.nanoTime()
                    var sleepNanos = nextDeadlineNanos - pacingNowNanos
                    if (sleepNanos < -effectivePeriodNanos) {
                        nextDeadlineNanos = pacingNowNanos
                        sleepNanos = 0L
                    }
                    var sleptNanos = 0L
                    if (sleepNanos > 0) {
                        val sleepStartNanos = System.nanoTime()
                        try {
                            Thread.sleep(sleepNanos / 1_000_000, (sleepNanos % 1_000_000).toInt())
                        } catch (e: InterruptedException) {
                            break
                        }
                        sleptNanos = System.nanoTime() - sleepStartNanos
                        sleepNanosTotal += sleptNanos
                    }
                    // Rest = app-side work after nativeRunFrame()
                    // returned, excluding the time actually slept.
                    restNanosTotal += System.nanoTime() - runEndNanos - sleptNanos
                }
                // Clean exit (the user left, or the loop was
                // stopped): fold the partial last second into the
                // session totals the performance summary reads.
                sessionFramesTotal += diagFramesRun
                diagFramesRun = 0
            } catch (e: Throwable) {
                Log.e(TAG, "Could not start $gameTitle", e)
                var reason = lastErrorOr(e.message ?: "Could not start $gameTitle.")
                /* v2.0.4: a failure while preparing or loading the
                   game, when the file being read is the app's OWN
                   saved copy (the extract-once cache), is a failure
                   of our copy, not of Justin's game — his original
                   is proven good. MainActivity removes that copy
                   when a "failed" outcome lands (its F3 rule), so
                   say what happens next: the next try makes a fresh
                   copy. Folder and keeper-copy plays hand the core
                   other paths and never get this sentence. */
                val cacheRoot = File(filesDir, "extracted-games").absolutePath + "/"
                if (gamePath.startsWith(cacheRoot) &&
                    (loadStage == "preparing the game file" || loadStage == "loading the game")) {
                    reason += " The copy our app saved has been removed, so the next try will make a fresh copy of your game."
                }
                // The reason also goes back to the page as text
                // on the library screen, and the Toast carries the
                // full text here for the same reason.
                reportOutcome("failed", reason, hard = true)
                runOnUiThread {
                    Toast.makeText(this, "Could not start $gameTitle. $reason", Toast.LENGTH_LONG).show()
                    finishPlayerDelayed()
                }
            } finally {
                try {
                    nativeClose()
                } catch (e: Exception) {
                    Log.w(TAG, "native close failed", e)
                }
            }
        }, "lynxos-ps2-core", CORE_THREAD_STACK_BYTES)
        coreThread?.start()
        mainHandler.postDelayed(startWatchdog, START_WATCHDOG_MS)
    }

    private fun lastErrorOr(fallback: String): String {
        return try {
            val reason = nativeGetLastError()
            if (reason.isNotEmpty()) reason else fallback
        } catch (e: Exception) {
            fallback
        }
    }

    /** The load: copy the core .so, load it, set its options,
     * prepare the game path, load the game. Returns false on any
     * clean failure (the reason is in nativeGetLastError, or in the
     * exception for the Kotlin-side steps); a native crash kills
     * the process instead of returning. Unlike the N64 player there
     * is only one core, so there is nothing to fall back to — the
     * failure goes back to the library screen with its stage. */
    private fun tryLoadCore(coreAsset: String, gamePath: String): Boolean {
        return try {
            setLoadStage("copying the PlayStation 2 game core")
            val coreFile = ensureCoreFile(coreAsset)
            val systemDir = File(filesDir, "native-system").apply { mkdirs() }.absolutePath
            val saveDir = File(filesDir, "native-saves").apply { mkdirs() }.absolutePath
            setLoadStage("loading the PlayStation 2 game core")
            if (!nativeLoadCore(coreFile.absolutePath, systemDir, saveDir)) {
                Log.w(TAG, "core failed to load: " + lastErrorOr(""))
                return false
            }
            setLoadStage("setting PlayStation 2 game options")
            applyCoreOptions()
            setLoadStage("preparing the game file")
            val playPath = resolvePlayPath(gamePath)
            setLoadStage("loading the game")
            if (!nativeLoadGame(playPath, gameTitle)) {
                Log.w(TAG, "game load failed: " + lastErrorOr(""))
                return false
            }
            true
        } catch (e: Throwable) {
            Log.w(TAG, "load failed", e)
            kotlinLoadError = e.message
            false
        }
    }

    /** Copies the bundled core .so from assets to internal storage
     * (dlopen needs a real file), with the v1.6.2 verify-and-recopy
     * discipline from the PS1/2D player: the saved copy is checked
     * against the asset size on every launch and re-copied through
     * a temp file when it does not match — v1.6.1 trusted the
     * version file alone, so a bad copy on the TV was reused and
     * dlopen failed with "Can't open the core". One version file
     * per core ("<name>.version"). If the asset size is unavailable
     * (a compressed asset makes openFd throw), fall back to
     * trusting the version file — never crash the launch over a
     * size check. */
    private fun ensureCoreFile(coreAsset: String): File {
        val dir = File(filesDir, "native-cores")
        dir.mkdirs()
        val out = File(dir, CORE_NAME)
        val ver = File(dir, "$CORE_NAME.version")
        val current = try { ver.readText() } catch (e: Exception) { "" }
        val expectedSize = try { assets.openFd(coreAsset).use { it.length } } catch (e: Exception) { -1L }
        if (out.exists() && current == CORE_VERSION &&
            (expectedSize < 0 || out.length() == expectedSize)) {
            return out
        }
        val tmp = File(dir, "$CORE_NAME.tmp")
        try {
            assets.open(coreAsset).use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            if (expectedSize >= 0 && tmp.length() != expectedSize) {
                throw IllegalStateException("Core copy size mismatch for $CORE_NAME: got ${tmp.length()}, expected $expectedSize")
            }
            if (!tmp.renameTo(out)) {
                throw IllegalStateException("Could not install core $CORE_NAME")
            }
            ver.writeText(CORE_VERSION)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        return out
    }

    /** Play! decides whether a file is bootable by its EXTENSION
     * (BootableUtils in the core source: .elf, or a disc image
     * .iso/.cso/.isz/.cue/.chd) — and the library's single-file
     * export renames every game to <title>.bin, which the core
     * would accept and then silently never boot. So: a game file
     * that already carries a real extension is used as-is (the
     * archive flow keeps real names); otherwise the real format is
     * sniffed from the content and a sibling path with that
     * extension is created — a hard link when possible (same
     * folder, no extra storage), a copy as fallback. A file whose
     * format cannot be identified fails here with a plain reason
     * instead of a black screen. */
    private fun resolvePlayPath(gamePath: String): String {
        val f = File(gamePath)
        val ext = f.name.substringAfterLast('.', "").lowercase()
        if (ext == "iso" || ext == "chd" || ext == "cso" || ext == "isz" || ext == "cue" || ext == "elf") {
            return gamePath
        }
        val sniffed = sniffPlayExtension(f)
            ?: throw IllegalStateException("This game file is not a PlayStation 2 disc image the player can read.")
        val base = f.name.substringBeforeLast('.', f.name)
        val target = File(f.parentFile, "$base.$sniffed")
        if (target.exists() && target.length() == f.length()) {
            return target.absolutePath
        }
        try {
            if (target.exists()) target.delete()
            android.system.Os.link(gamePath, target.absolutePath)
            Log.i(TAG, "play path linked: ${target.name}")
            return target.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "hard link for play path failed, copying instead", e)
        }
        try {
            f.copyTo(target, overwrite = true)
            return target.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "play path copy failed", e)
            throw IllegalStateException("Could not prepare the game file.")
        }
    }

    /** Identify a PS2 game file by its content: ELF magic, the
     * CHD/CSO/ISZ container magics, or an ISO 9660 "CD001" marker
     * at the start of the primary volume descriptor (byte 0x8001).
     * Returns the extension Play! wants, or null when nothing
     * matches (e.g. a raw .bin with no .cue — the core cannot use
     * those either). */
    private fun sniffPlayExtension(f: File): String? {
        return try {
            f.inputStream().use { input ->
                val head = ByteArray(0x8010)
                var read = 0
                while (read < head.size) {
                    val n = input.read(head, read, head.size - read)
                    if (n < 0) break
                    read += n
                }
                fun magicAt(off: Int, s: String): Boolean {
                    if (read < off + s.length) return false
                    for (i in s.indices) {
                        if (head[off + i] != s[i].code.toByte()) return false
                    }
                    return true
                }
                when {
                    read >= 4 && head[0] == 0x7F.toByte() && head[1] == 'E'.code.toByte() &&
                        head[2] == 'L'.code.toByte() && head[3] == 'F'.code.toByte() -> "elf"
                    magicAt(0, "MComprHD") -> "chd"
                    magicAt(0, "CISO") -> "cso"
                    magicAt(0, "IsZ!") -> "isz"
                    magicAt(0x8001, "CD001") -> "iso"
                    else -> null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "game file sniff failed", e)
            null
        }
    }

    /** Core options, set before loadGame (the core reads them
     * through GET_VARIABLE when it runs). Keys and value spellings
     * verified against the Play! core's own variable definitions
     * (main_libretro.cpp: "play_res_multi; 1x|2x|4x|8x",
     * "play_presentation_mode; Fit Screen|Fill Screen|Original
     * Size", "play_bilinear_filtering; false|true"). 1x native
     * resolution is deliberate: the TV's Mali-G31 must not be asked
     * to upscale PS2 rendering. */
    private fun applyCoreOptions() {
        nativeSetOption("play_res_multi", "1x")
        nativeSetOption("play_presentation_mode", "Fit Screen")
        nativeSetOption("play_bilinear_filtering", "false")
    }

    private fun startAudio(sampleRate: Int) {
        // The start is posted to the UI thread; if the player
        // already finished (load failed, early exit), there is no
        // track to build — a late start must not resurrect one.
        if (closed.get()) return
        try {
            // A restart (rate renegotiation) shuts the old drain
            // down and releases the old track first: old-rate
            // samples must never play at the new rate.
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
                // floor was 200 ms up to v2.0.7; v2.0.8 raises it to
                // ~600 ms (sampleRate * 12 / 5 bytes = 0.6 s of
                // stereo 16-bit sound) — together with the deeper
                // queue this is the bank the drain draws on between
                // the core's fast and slow patches.
                .setBufferSizeInBytes(Math.max(minBuf * 8, sampleRate * 12 / 5))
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

    // ---------- Input: remote (sideways) and standard gamepad ----------

    private fun isGamepad(event: KeyEvent): Boolean {
        val src = event.source
        return (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
    }

    /** Remote key -> RetroPad button, applying the sideways
     * rotation and the PS1 player's established layout: channel-up
     * is Cross (JOYPAD B), channel-down is Circle (JOYPAD A), Back
     * tap is Triangle (in dispatchKeyEvent). While Back is held,
     * channel-up/channel-down become L1/R1 and OK becomes Square.
     * Mute is Select, matching the web player's house mapping. */
    private fun mapRemoteKey(code: Int): Int? = when (code) {
        KeyEvent.KEYCODE_CHANNEL_UP -> if (backHeld) JP_L else JP_B
        KeyEvent.KEYCODE_CHANNEL_DOWN -> if (backHeld) JP_R else JP_A
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
            if (backHeld) JP_Y else JP_START
        KeyEvent.KEYCODE_MUTE -> JP_SELECT
        else -> null
    }

    /** Standard gamepad key -> RetroPad button, no rotation, the
     * DualShock 2 layout: the bottom button is Cross, right is
     * Circle, left is Square, top is Triangle; shoulders and
     * triggers map to L1/R1/L2/R2, stick clicks to L3/R3. The
     * Switch Joy-Cons' A/B read swapped against their labels on
     * Android; a remap can fix that if it feels wrong. */
    private fun mapGamepadKey(code: Int): Int? = when (code) {
        KeyEvent.KEYCODE_BUTTON_A -> JP_B // Cross
        KeyEvent.KEYCODE_BUTTON_B -> JP_A // Circle
        KeyEvent.KEYCODE_BUTTON_X -> JP_Y // Square
        KeyEvent.KEYCODE_BUTTON_Y -> JP_X // Triangle
        KeyEvent.KEYCODE_BUTTON_START -> JP_START
        KeyEvent.KEYCODE_BUTTON_SELECT -> JP_SELECT
        KeyEvent.KEYCODE_BUTTON_L1 -> JP_L
        KeyEvent.KEYCODE_BUTTON_R1 -> JP_R
        KeyEvent.KEYCODE_BUTTON_L2 -> JP_L2
        KeyEvent.KEYCODE_BUTTON_R2 -> JP_R2
        KeyEvent.KEYCODE_BUTTON_THUMBL -> JP_L3
        KeyEvent.KEYCODE_BUTTON_THUMBR -> JP_R3
        KeyEvent.KEYCODE_DPAD_UP -> JP_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> JP_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> JP_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> JP_RIGHT
        else -> null
    }

    /**
     * Recomputes everything the remote D-pad drives, from the keys
     * currently held and whether Back is held. Without Back, the
     * rotated D-pad is the left stick AND the D-pad buttons (PS2
     * games use both; driving both matches the N64 player's stick
     * mirroring). With Back held, the same directions become the
     * right stick. Releases exactly the buttons the D-pad pressed
     * before, so gamepad buttons are never touched.
     */
    private fun refreshDpad() {
        for (id in dpadButtons) nativeSetButton(id, false)
        dpadButtons.clear()
        var sx = 0
        var sy = 0
        var cx = 0
        var cy = 0
        for (code in remoteDpadHeld + touchDpadHeld) {
            if (backHeld) {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> cx = -STICK_MAX
                    KeyEvent.KEYCODE_DPAD_DOWN -> cx = STICK_MAX
                    KeyEvent.KEYCODE_DPAD_LEFT -> cy = STICK_MAX
                    KeyEvent.KEYCODE_DPAD_RIGHT -> cy = -STICK_MAX
                }
            } else {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> { dpadButtons.add(JP_LEFT); sx = -STICK_MAX }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { dpadButtons.add(JP_RIGHT); sx = STICK_MAX }
                    KeyEvent.KEYCODE_DPAD_LEFT -> { dpadButtons.add(JP_DOWN); sy = STICK_MAX }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { dpadButtons.add(JP_UP); sy = -STICK_MAX }
                }
            }
        }
        for (id in dpadButtons) nativeSetButton(id, true)
        nativeSetAnalog(0, sx, sy)
        nativeSetAnalog(1, cx, cy)
    }

    private fun axisToStick(v: Float): Int {
        if (v > -STICK_DEAD_ZONE && v < STICK_DEAD_ZONE) return 0
        return (v * STICK_MAX).toInt().coerceIn(-STICK_MAX, STICK_MAX)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val src = event.source
        val isStick = (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        if (isStick && event.action == MotionEvent.ACTION_MOVE) {
            val lx = axisToStick(event.getAxisValue(MotionEvent.AXIS_X))
            val ly = axisToStick(event.getAxisValue(MotionEvent.AXIS_Y))
            val rx = axisToStick(event.getAxisValue(MotionEvent.AXIS_Z))
            val ry = axisToStick(event.getAxisValue(MotionEvent.AXIS_RZ))
            nativeSetAnalog(0, lx, ly)
            nativeSetAnalog(1, rx, ry)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                backHeld = true
                backChordUsed = false
                // D-pad keys already held switch to the right stick
                // the moment Back goes down: that is a chord, not a tap.
                if (remoteDpadHeld.isNotEmpty()) backChordUsed = true
                backDownTime = System.currentTimeMillis()
                refreshDpad()
                mainHandler.postDelayed(exitRunnable, BACK_HOLD_EXIT_MS)
            } else if (event.action == KeyEvent.ACTION_UP) {
                mainHandler.removeCallbacks(exitRunnable)
                val heldMs = System.currentTimeMillis() - backDownTime
                backHeld = false
                refreshDpad()
                if (!backChordUsed && heldMs < BACK_HOLD_EXIT_MS) {
                    // Tap Back = Triangle: hold it for one or two frames.
                    nativeSetButton(JP_X, true)
                    mainHandler.postDelayed({ nativeSetButton(JP_X, false) }, BACK_TAP_MS)
                }
                backChordUsed = false
            }
            return true
        }
        if (isGamepad(event)) {
            val button = mapGamepadKey(code)
            if (button != null) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    if (backHeld) backChordUsed = true
                    downMap[code] = button
                    nativeSetButton(button, true)
                } else if (event.action == KeyEvent.ACTION_UP) {
                    val held = downMap.remove(code)
                    if (held != null) nativeSetButton(held, false)
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN ||
            code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (backHeld) backChordUsed = true
                remoteDpadHeld.add(code)
                refreshDpad()
            } else if (event.action == KeyEvent.ACTION_UP) {
                remoteDpadHeld.remove(code)
                refreshDpad()
            }
            return true
        }
        val button = mapRemoteKey(code)
        if (button != null) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (backHeld) backChordUsed = true
                downMap[code] = button
                nativeSetButton(button, true)
            } else if (event.action == KeyEvent.ACTION_UP) {
                val held = downMap.remove(code)
                if (held != null) nativeSetButton(held, false)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------- On-screen touch controls (tablet) ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun touchButtonBackground(pressed: Boolean): GradientDrawable {
        val d = GradientDrawable()
        d.cornerRadius = dp(12).toFloat()
        if (pressed) {
            d.setColor(Color.parseColor("#FFD700"))
            d.setStroke(dp(2), Color.BLACK)
        } else {
            d.setColor(Color.argb(140, 24, 24, 24))
            d.setStroke(dp(2), Color.parseColor("#FFD700"))
        }
        return d
    }

    private fun setTouchButtonVisual(b: Button, pressed: Boolean) {
        b.background = touchButtonBackground(pressed)
        b.setTextColor(if (pressed) Color.BLACK else Color.parseColor("#FFD700"))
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
        onPress: (Boolean) -> Unit
    ): Button {
        val b = Button(this)
        b.text = text
        b.textSize = textSizeSp
        b.contentDescription = description
        b.isFocusable = true
        b.isClickable = true
        setTouchButtonVisual(b, false)
        b.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    onPress(true)
                    setTouchButtonVisual(b, true)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    onPress(false)
                    setTouchButtonVisual(b, false)
                    true
                }
                else -> true
            }
        }
        b.setOnClickListener {
            onPress(true)
            setTouchButtonVisual(b, true)
            mainHandler.postDelayed({
                if (!closed.get()) onPress(false)
                setTouchButtonVisual(b, false)
            }, TOUCH_TAP_MS)
        }
        return b
    }

    /** Adds the overlay to the root, but only on a device with a
     * touchscreen — the Onn TV has none, so it stays clean there.
     * Buttons sit at the screen edges and never cover the middle
     * of the picture. Fixed positions, same every time, so the
     * layout can be learned by feel. No speech per press. */
    private fun addTouchOverlay(root: FrameLayout) {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)) return

        // D-pad, bottom-left: drives the stick AND the D-pad
        // buttons through refreshDpad, exactly like the remote.
        // The buttons borrow the remote's key tokens, so the top
        // button feeds the token that means game Up in the sideways
        // remote map (KEYCODE_DPAD_RIGHT); the other three follow
        // the same rotation. The pad is drawn upright and the
        // player runs in landscape, so what you see is what you
        // get: top is game up, bottom is game down, left and right
        // are game left and right.
        val dpad = RelativeLayout(this)
        dpad.layoutParams = FrameLayout.LayoutParams(dp(232), dp(232),
            Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dp(16)
            bottomMargin = dp(16)
        }
        val dpadUp = touchButton("▲", "D-pad up") { down ->
            if (down) touchDpadHeld.add(KeyEvent.KEYCODE_DPAD_RIGHT)
            else touchDpadHeld.remove(KeyEvent.KEYCODE_DPAD_RIGHT)
            refreshDpad()
        }
        dpadUp.layoutParams = RelativeLayout.LayoutParams(dp(72), dp(72)).apply {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_TOP)
        }
        val dpadDown = touchButton("▼", "D-pad down") { down ->
            if (down) touchDpadHeld.add(KeyEvent.KEYCODE_DPAD_LEFT)
            else touchDpadHeld.remove(KeyEvent.KEYCODE_DPAD_LEFT)
            refreshDpad()
        }
        dpadDown.layoutParams = RelativeLayout.LayoutParams(dp(72), dp(72)).apply {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
        }
        val dpadLeft = touchButton("◀", "D-pad left") { down ->
            if (down) touchDpadHeld.add(KeyEvent.KEYCODE_DPAD_UP)
            else touchDpadHeld.remove(KeyEvent.KEYCODE_DPAD_UP)
            refreshDpad()
        }
        dpadLeft.layoutParams = RelativeLayout.LayoutParams(dp(72), dp(72)).apply {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_START)
        }
        val dpadRight = touchButton("▶", "D-pad right") { down ->
            if (down) touchDpadHeld.add(KeyEvent.KEYCODE_DPAD_DOWN)
            else touchDpadHeld.remove(KeyEvent.KEYCODE_DPAD_DOWN)
            refreshDpad()
        }
        dpadRight.layoutParams = RelativeLayout.LayoutParams(dp(72), dp(72)).apply {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_END)
        }
        dpad.addView(dpadUp)
        dpad.addView(dpadDown)
        dpad.addView(dpadLeft)
        dpad.addView(dpadRight)
        root.addView(dpad)

        // Face buttons, bottom-right: the DualShock 2 diamond —
        // Triangle top, Circle right, Cross bottom, Square left,
        // each feeding its RetroPad id directly.
        val facepad = RelativeLayout(this)
        facepad.layoutParams = FrameLayout.LayoutParams(dp(216), dp(216),
            Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(16)
            bottomMargin = dp(16)
        }
        val triBtn = touchButton("△", "Triangle button") { down -> nativeSetButton(JP_X, down) }
        triBtn.layoutParams = RelativeLayout.LayoutParams(dp(68), dp(68)).apply {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_TOP)
        }
        val crossBtn = touchButton("✕", "Cross button") { down -> nativeSetButton(JP_B, down) }
        crossBtn.layoutParams = RelativeLayout.LayoutParams(dp(68), dp(68)).apply {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
        }
        val squareBtn = touchButton("□", "Square button") { down -> nativeSetButton(JP_Y, down) }
        squareBtn.layoutParams = RelativeLayout.LayoutParams(dp(68), dp(68)).apply {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_START)
        }
        val circleBtn = touchButton("○", "Circle button") { down -> nativeSetButton(JP_A, down) }
        circleBtn.layoutParams = RelativeLayout.LayoutParams(dp(68), dp(68)).apply {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_END)
        }
        facepad.addView(triBtn)
        facepad.addView(crossBtn)
        facepad.addView(squareBtn)
        facepad.addView(circleBtn)
        root.addView(facepad)

        // Select and Start, bottom-centre.
        val midRow = LinearLayout(this)
        midRow.orientation = LinearLayout.HORIZONTAL
        midRow.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(16)
        }
        val selectBtn = touchButton("Select", "Select button", 14f) { down ->
            nativeSetButton(JP_SELECT, down)
        }
        // Wider than the old 72 dp with tight side padding (v2.0.6):
        // "Select" wrapped onto two lines at the old size. The
        // label must stay whole — it is how the button is found.
        selectBtn.setPadding(dp(4), 0, dp(4), 0)
        selectBtn.layoutParams = LinearLayout.LayoutParams(dp(84), dp(48)).apply {
            rightMargin = dp(12)
        }
        val startBtn = touchButton("Start", "Start button", 14f) { down ->
            nativeSetButton(JP_START, down)
        }
        startBtn.setPadding(dp(4), 0, dp(4), 0)
        startBtn.layoutParams = LinearLayout.LayoutParams(dp(84), dp(48))
        midRow.addView(selectBtn)
        midRow.addView(startBtn)
        root.addView(midRow)

        // Shoulders across the top: L2 and L1 on the left, R1 and
        // R2 on the right (outer button is the 2, like a real pad
        // held in the hands).
        val l2Btn = touchButton("L2", "L2 button", 16f) { down ->
            nativeSetButton(JP_L2, down)
        }
        l2Btn.layoutParams = FrameLayout.LayoutParams(dp(80), dp(48),
            Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(16)
            topMargin = dp(16)
        }
        root.addView(l2Btn)
        val l1Btn = touchButton("L1", "L1 button", 16f) { down ->
            nativeSetButton(JP_L, down)
        }
        l1Btn.layoutParams = FrameLayout.LayoutParams(dp(80), dp(48),
            Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(108)
            topMargin = dp(16)
        }
        root.addView(l1Btn)
        val r1Btn = touchButton("R1", "R1 button", 16f) { down ->
            nativeSetButton(JP_R, down)
        }
        r1Btn.layoutParams = FrameLayout.LayoutParams(dp(80), dp(48),
            Gravity.TOP or Gravity.END).apply {
            rightMargin = dp(108)
            topMargin = dp(16)
        }
        root.addView(r1Btn)
        val r2Btn = touchButton("R2", "R2 button", 16f) { down ->
            nativeSetButton(JP_R2, down)
        }
        r2Btn.layoutParams = FrameLayout.LayoutParams(dp(80), dp(48),
            Gravity.TOP or Gravity.END).apply {
            rightMargin = dp(16)
            topMargin = dp(16)
        }
        root.addView(r2Btn)
    }

    private fun finishPlayer() {
        if (closed.getAndSet(true)) return
        mainHandler.removeCallbacks(finishPlayerRunnable)
        // A deliberate exit (or a reported failure, whose outcome is
        // already recorded): clear the launch marker so MainActivity
        // does not announce this return as a silent crash.
        try { MainActivity.clearPlayerLaunchMarker() } catch (e: Exception) { }
        running.set(false)
        mainHandler.removeCallbacks(exitRunnable)
        mainHandler.removeCallbacks(startWatchdog)
        mainHandler.removeCallbacks(videoCheck)
        try {
            coreThread?.join(1000)
        } catch (e: Exception) {
        }
        // Stop the audio drain first (v1.4.11): it is the only other
        // thread touching the track, and it must be gone before the
        // track is released.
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
        writePerformanceSummaryOnExit()
        // v2.0.11: hand the window's sustained-performance hint
        // back — it was only ever for this game session. Done
        // AFTER the final summary write above, which reads
        // sustainedPerfOn for its attribution line.
        if (sustainedPerfOn && Build.VERSION.SDK_INT >= 24) {
            try { window.setSustainedPerformanceMode(false) } catch (e: Exception) { }
            sustainedPerfOn = false
        }
        finish()
    }

    /* Performance summary (v2.0.8, guards reworked v2.0.9,
     * incremental v2.0.10): when a game that RAN plays, keep
     * the session's real numbers in the Last game report store,
     * clearly labeled as a performance summary and not an
     * error, so they can be copied back to us like any other
     * report. The v2.0.8 guards (any outcome at all blocks it;
     * ten-second floor) meant a normal session could easily
     * leave no summary — and in v2.0.8 the summary also never
     * survived the next resume anyway (MainActivity's crash
     * check re-stored an ancient record over it; that is fixed
     * on that side now). The rule since v2.0.9: write on ANY
     * exit from a game that produced frames, unless a genuine
     * failure was reported — a failed or hung launch, or the
     * core stopping before the user chose to leave. Those
     * outcomes are stored natively by MainActivity the moment
     * they are reported, and this write must never overwrite
     * them. A "stopped" that only raced the user's own exit,
     * and the soft no-picture warning, do not block. The write
     * is stamped with this build's version code, like every
     * other store write (v2.0.9), so a future build's first-run
     * migration can tell it apart from a leftover.
     *
     * v2.0.10: the write no longer waits for an exit. The
     * frame loop's diagnostics tick refreshes the SAME store
     * entry every ~10 seconds of play (and finishPlayer still
     * writes the final one), so the summary is already in the
     * store however the session ends — clean exit, the app
     * swiped away, the process reaped while backgrounded. The
     * v2.0.9 design wrote only from finishPlayer, which a
     * backgrounded-then-reaped session never reaches; worse,
     * MainActivity then mistook the unaccounted session for a
     * silent death and replaced the (missing) summary with a
     * false "closed unexpectedly" report. Each write is also
     * stamped with this session's id (lastGameReportSession),
     * so the death check can see the session was accounted
     * for. The guards are checked on every write: the moment
     * a hard failure or an on-its-own stop is reported, the
     * incremental writer stops and the failure's own stored
     * report stands. */
    private fun writePerformanceSummaryOnExit() {
        storePerformanceSummary()
    }

    private fun storePerformanceSummary() {
        try {
            if (hardFailureReported || stoppedOnItsOwn) return
            val start = sessionStartNanos
            if (start == 0L) return
            if (sessionFramesTotal <= 0L) return
            val elapsedSec = (System.nanoTime() - start) / 1_000_000_000.0
            if (elapsedSec <= 0) return
            val avgFps = sessionFramesTotal / elapsedSec
            val minutes = (elapsedSec / 60).toInt()
            val seconds = (elapsedSec % 60).toInt()
            val worst = if (sessionWorstTenFps >= 0)
                ", and the worst 10 seconds averaged " +
                    String.format(Locale.US, "%.1f", sessionWorstTenFps)
            else ""
            val route = sessionRouteLabel()
            val routeText = if (route.isNotEmpty()) " It was opened $route." else ""
            // v2.0.11 attribution: were the two tweaks active
            // for this session? Without this line the numbers
            // cannot be compared against the v2.0.10 baseline —
            // any change (or no change) would be unattributable.
            // Both values are known before the frame loop starts
            // (the pin is the core thread's first action, the
            // window hint is set in onCreate), so even the
            // incremental writes carry the true line.
            val sustainedText = if (sustainedPerfOn) "Sustained performance on" else "Sustained performance off"
            val pinText = when {
                fastCorePinCount > 0 -> "fast cores pinned ($fastCorePinCount)"
                fastCorePinCount == 0 -> "fast-core pinning did not take"
                else -> "fast-core pinning not attempted"
            }
            val tweaksText = " $sustainedText, $pinText."
            val text = "Performance summary for $gameTitle (this is not an error — just numbers): " +
                "played $minutes minutes $seconds seconds, averaged " +
                String.format(Locale.US, "%.1f", avgFps) +
                " of 60 frames a second$worst, $audioUnderrunsTotal sound underruns, " +
                "${audioBatchesDropped.get()} dropped sound batches, " +
                "${audioHoldTotal.get()} held sound batches.$routeText$tweaksText"
            getSharedPreferences("lynxos-retro", MODE_PRIVATE).edit()
                .putString("lastGameReport", text)
                .putInt("lastGameReportVersion", appVersionCode())
                .putLong("lastGameReportSession", sessionId).apply()
            Log.i(TAG, "perf summary: $text")
        } catch (e: Exception) {
            Log.w(TAG, "perf summary failed", e)
        }
    }

    /* The opening route for the summary (v2.0.9): prefer the
     * label MainActivity snapshotted at launch (the same words
     * failure reports use); when the launch did not set one
     * (the page-driven flows), name the channel from the file
     * path itself — the four channels are distinct places on
     * disk, so the path cannot lie about which one carried
     * the game. */
    private fun sessionRouteLabel(): String {
        val launched = try { MainActivity.getLastLaunchRoute() } catch (e: Exception) { null }
        if (!launched.isNullOrEmpty()) return launched
        val p = sessionGamePath ?: return ""
        val files = filesDir.absolutePath
        return when {
            p.startsWith("$files/direct-links/") ->
                "through a link our app holds open to the file in your ROMs folder"
            p.startsWith("$files/local-games/") ->
                "from the copy our app saved when you added the game"
            p.startsWith("$files/extracted-games/") ->
                "from the copy our app saved"
            else -> "directly from your ROMs folder"
        }
    }

    /* This build's version code (v2.0.9), for stamping the
     * report store like MainActivity does. -1 when unreadable. */
    private fun appVersionCode(): Int {
        return try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt()
            else @Suppress("DEPRECATION") pi.versionCode
        } catch (e: Exception) { -1 }
    }

    /* Session-end accounting (v2.0.10): MainActivity's
     * silent-death check cannot tell "the user left" from
     * "the player died" — both leave the launch marker behind
     * with no outcome. The player therefore stamps a
     * lifecycle-end marker (this session's id, commit() so it
     * is durable before the process can be reaped) whenever
     * it leaves the foreground peacefully:
     *   - onPause fires on EVERY peaceful exit path: Home,
     *     switching apps to send a message, opening Recents.
     *     Android only reaps a process whose top activity is
     *     stopped, and every path to stopped passes through
     *     onPause first, so this stamp always lands before a
     *     background reap can happen. onStop would add
     *     nothing — it is strictly later on the same paths.
     *   - onDestroy stamps again for the finish paths (task
     *     swipe after backgrounding, system destroying a
     *     backgrounded activity), where it may be the last
     *     callback this process gets.
     * A native crash gets NEITHER callback — the process dies
     * mid-play — which is exactly the asymmetry the death
     * check needs. onResume clears the stamp: a session that
     * came back to the foreground is live again, and a later
     * death must not be masked by an earlier pause (a crash
     * after returning still writes its own crash record, and
     * the death check defers to that path anyway). */
    override fun onResume() {
        super.onResume()
        try {
            getSharedPreferences("lynxos-retro", MODE_PRIVATE).edit()
                .remove("playerLifecycleEnd").apply()
        } catch (e: Exception) {}
    }

    override fun onPause() {
        stampLifecycleEnd()
        super.onPause()
    }

    private fun stampLifecycleEnd() {
        if (sessionId <= 0L) return
        try {
            getSharedPreferences("lynxos-retro", MODE_PRIVATE).edit()
                .putLong("playerLifecycleEnd", sessionId).commit()
        } catch (e: Exception) {}
    }

    override fun onDestroy() {
        stampLifecycleEnd()
        finishPlayer()
        super.onDestroy()
    }

    // Back is a game button (Triangle) here, handled in dispatchKeyEvent.
    // Never let the system finish this Activity on a Back tap.
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
    }
}
