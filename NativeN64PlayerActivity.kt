package com.lynxosretro.app

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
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
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Native Nintendo 64 player (milestone M1 of the native-player project).
 *
 * Runs the prebuilt Parallel N64 libretro core (v2.1.11: the only
 * N64 core — Mupen64Plus-Next was removed entirely, the bundle and
 * every fallback alike) as real ARM code through a
 * custom JNI bridge (lynxos_n64_jni.c) with EGL: the core renders
 * straight into this Activity's SurfaceView. libretro-kmp cannot run
 * N64 cores — it has no hardware-render support — so this player does
 * not use it. The WebView UI stays in charge of the library and cloud
 * sync; this Activity only plays one N64 game file, then returns to
 * the library.
 *
 * Controls: the remote is held sideways. The D-pad is the control
 * stick (and mirrors the D-pad buttons); channel-up is A, channel-down
 * is B, OK is Start, Back tap is Z; while Back is held the D-pad
 * becomes the C buttons and channel-up/channel-down become L/R; holding
 * Back alone for half a second leaves the game. A standard gamepad
 * (Switch controller) works with its own buttons, no rotation: left
 * stick is the stick, right stick is the C buttons, L2 is Z. On a
 * touchscreen device (the tablet) there is also an on-screen touch
 * controller: D-pad bottom-left (stick + D-pad), A and B bottom-right,
 * C buttons above them, Start bottom-centre, L, Z and R across the
 * top. It is hidden on the TV, which has no touchscreen.
 *
 * In-game saves are stored as <title>.srm next to the PS1 saves.
 * The game pauses when the screen goes
 * away (Home, rotation) and resumes when it comes back.
 */
class NativeN64PlayerActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_GAME_PATH = "gamePath"
        const val EXTRA_GAME_TITLE = "gameTitle"
        const val EXTRA_CORE = "core" // v2.1.11: Parallel is the only N64 core; MainActivity still sends "parallel", and the player ignores the value
        private const val TAG = "LynxosN64"
        private const val CORE_PARALLEL_NAME = "parallel_n64_libretro_android.so"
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
        /** v2.1.18: the Parallel asset matching this process:
         * "native" holds the arm64 build (phone/tablet),
         * "native-v7a" the 32-bit ARM build (the TV, whose Android
         * runs 32-bit processes only and cannot load the 64-bit
         * core at all). */
        private fun coreParallelAsset(): String =
            (if (coreAbiSuffix() == "v7a") "native-v7a" else "native") + "/" + CORE_PARALLEL_NAME
        // v1.5.0: bumped so a stale v1.4.12-era core file already in
        // native-cores is re-copied from assets on the next launch
        // of that core.
        // v2.1.12: bumped again so the restored November Parallel
        // core (pinned in the repo, see the workflow) replaces any
        // December nightly core a device copied under "2".
        // v2.1.18: bumped again — the extraction folder is per-ABI
        // now (see ensureCoreFile) and the TV's v7a Parallel core
        // is new, so every device re-copies on first launch.
        private const val CORE_VERSION = "4"
        private const val BACK_HOLD_EXIT_MS = 500L
        private const val START_WATCHDOG_MS = 30_000L
        private const val VIDEO_CHECK_MS = 5_000L
        // Audio queue cap (v1.4.11, deepened in v2.1.10): the
        // speaker should never fall behind the core (the core is
        // the slow side); if it ever fills, the oldest batch is
        // dropped instead of growing latency without bound. 8
        // batches (~130 ms) proved too shallow for the N64 cores'
        // bursty delivery — batches arrive in per-frame bursts
        // from the sleep-paced loop and the effective DAC rate
        // drifts from the nominal rate, so the queue repeatedly
        // ran dry and the track crackled (static). 24 batches is
        // ~400 ms of cushion, matched to the track buffer below.
        private const val AUDIO_QUEUE_MAX_BATCHES = 24
        // TV audio output rate (v2.1.21): on a TV the track is
        // built at this standard rate and the core's batches are
        // resampled up to it (see startAudio / resampleBatch).
        private const val TV_OUTPUT_SAMPLE_RATE = 48000
        // In-game menu core commands (v2.1.23): set by the menu
        // on the UI thread, consumed by the core thread at the
        // top of its frame loop — serialize / unserialize /
        // reset are core calls and may only run there.
        private const val CMD_NONE = 0
        private const val CMD_SAVE = 1
        private const val CMD_LOAD = 2
        private const val CMD_RESET = 3
        // Save slots per game (v2.1.27): four, in the menu's
        // slot list. Slot 1 keeps the pre-slots file name, so a
        // save made before slots existed IS slot 1 — nothing to
        // migrate, nothing lost.
        private const val SAVE_SLOTS = 4
        // Gamepad right stick past this deflection presses the
        // matching C button; the left trigger axis past this
        // presses Z (v2.1.23).
        private const val PAD_AXIS_THRESHOLD = 0.5f
        // Keycodes only a gamepad sends (the TV remote never
        // emits them). An event carrying one is treated as a
        // gamepad event even if its source flags are odd, so a
        // pad whose events arrive with a plain keyboard source
        // still maps.
        private val GAMEPAD_BUTTON_CODES = setOf(
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B,
            KeyEvent.KEYCODE_BUTTON_C, KeyEvent.KEYCODE_BUTTON_X,
            KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_Z,
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1,
            KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2,
            KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR,
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_SELECT,
            KeyEvent.KEYCODE_BUTTON_MODE)
        private const val Z_TAP_MS = 100L
        // A TalkBack double-tap (click) cannot hold a button, so it
        // does a short timed tap instead of a hold.
        private const val TOUCH_TAP_MS = 150L
        private const val STICK_MAX = 32767
        private const val STICK_DEAD_ZONE = 0.15f

        // RetroPad button ids (same numbering as libretro-kmp's
        // JoypadButton, and the ids the N64 cores expect).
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

        init {
            System.loadLibrary("lynxos_n64_jni")
        }
    }

    private lateinit var surfaceView: SurfaceView
    private lateinit var rootLayout: FrameLayout

    // The game's picture shape (width / height), from the core's AV
    // geometry once the game is loaded. Starts at 4:3 — the shape of
    // nearly every N64 game — so the first fit (before the core
    // loads) is already right in practice. Written on the core
    // thread, read on the UI thread.
    @Volatile
    private var gameAspect = 4f / 3f
    // Screen measurement (v2.1.14): the fitted SurfaceView size in
    // pixels, recorded at creation and on every fitGameSurface()
    // pass. Read once when the player closes to compose the
    // "Nintendo 64 screen report" line for the library screen
    // (view vs window vs core geometry vs viewport — the numbers
    // that settle where the small-picture fault lives).
    @Volatile
    private var fittedViewW = 0
    @Volatile
    private var fittedViewH = 0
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
    // v2.1.21: set in onCreate by the same UiModeManager check
    // MainActivity and the main player run. On a TV the audio
    // track runs at the standard 48000 Hz and the core's batches
    // are resampled to it (see startAudio); handheld runs the
    // track at the core's own rate, exactly as before.
    private var isTvDevice = false
    // The core's rate (in) and the track's rate (out) for the
    // current track. Written on the UI thread (startAudio), read
    // on the core thread (resampleBatch's conversion decision).
    // Equal on handheld; on a TV out is TV_OUTPUT_SAMPLE_RATE.
    @Volatile
    private var audioInRate = 0
    @Volatile
    private var audioOutRate = 0
    // Resampler state (v2.1.21): touched ONLY on the core thread
    // (resampleBatch), like the diag window counters below.
    // rsPhase is the fractional input position of the next output
    // frame, carried across batches so the conversion is one
    // continuous stream (no per-batch click, no drift); rsPrev
    // is the previous batch's last frame, the interpolation
    // neighbour for positions just before a batch's first frame.
    // rsInRate/rsOutRate record the rates this state belongs to;
    // a change (track reopen, rate renegotiation) resets the
    // phase on the next batch.
    private var rsInRate = 0
    private var rsOutRate = 0
    private var rsPhase = 0.0
    private var rsPrevL = 0
    private var rsPrevR = 0
    // Audio diagnostics (v1.4.11): counted on the core/audio
    // threads, sampled once a second for the page's audio line.
    private val audioBatchesReceived = AtomicLong(0)
    private val audioFramesReceived = AtomicLong(0)
    // Sound report peak (v2.1.20): the loudest absolute sample
    // the core handed over in the current 1-second window —
    // the same measurement the main player's diag carries.
    // Batches flowing with peak 0 mean the core itself is
    // producing digital silence (the Sega fault's signature);
    // a real peak with nothing heard puts the fault downstream
    // — queue, drain or track. Folded in onAudioBatch, sampled
    // and reset by the diag window in the frame loop.
    private val diagPeakAbs = AtomicInteger(0)
    // Window-start snapshots of the batch/frame counters, so
    // the sound report states batches per second and frames
    // per batch for the window itself, not since load.
    private var diagBatchesAtWindowStart = 0L
    private var diagFramesAtWindowStart = 0L
    private var audioUnderrunsTotal = 0L
    private var audioLastUnderrunCount = 0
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
    // Remote D-pad keyCodes currently held. The D-pad drives the stick
    // (and, while Back is held, the C buttons) through refreshDpad().
    private val remoteDpadHeld = mutableSetOf<Int>()
    // Touch D-pad directions currently held, as the same
    // KEYCODE_DPAD_* tokens refreshDpad reads. The tablet is held
    // upright, so the top touch button feeds the token for game Up
    // (KEYCODE_DPAD_RIGHT in the sideways remote map). The union
    // with remoteDpadHeld means holding the same direction on both
    // inputs keeps it held until both let go.
    private val touchDpadHeld = mutableSetOf<Int>()
    // C buttons currently held by touch, and the ones the core
    // already has pressed, so refreshTouchC releases exactly those.
    private val touchCHeld = mutableSetOf<Int>()
    private val touchCActive = mutableSetOf<Int>()
    // RetroPad buttons currently pressed by the D-pad, so refreshDpad
    // can release exactly those without touching gamepad buttons.
    private val dpadButtons = mutableSetOf<Int>()

    // Gamepad D-pad state arriving as hat-axis motion (v2.1.23):
    // the RetroPad ids the hat currently holds, so a motion event
    // can release exactly those when the hat centres or moves.
    private val hatPadActive = mutableSetOf<Int>()
    // Gamepad C buttons currently held by the right stick
    // (v2.1.23), tracked like the touch C buttons so each input
    // releases exactly its own presses.
    private val padCActive = mutableSetOf<Int>()
    // Gamepad left trigger axis currently past the Z threshold.
    private var padZDown = false
    // Hat position last seen while the menu is open, so menu
    // navigation steps once per push, not per motion event.
    private var menuHatY = 0
    // Gamepad Start / Select held state (v2.1.24): tracked so
    // the Start+Select chord can serve as a third menu
    // trigger, and so a Select press is remembered across the
    // two events of the chord. padDeviceIds collects the
    // device ids that have sent a real gamepad button or stick
    // event this session — the TV remote never does, which is
    // part of what keeps its Back out of the gamepad menu
    // triggers in dispatchKeyEvent (see isGamepadSourced).
    private var padStartHeld = false
    private var padSelectHeld = false
    private val padDeviceIds = mutableSetOf<Int>()

    // ----- In-game menu (v2.1.23) -----
    // The full game path, kept as a field (onCreate only had it
    // as a local) because the save-state file is keyed by it.
    private var gameFilePath = ""
    // True while the menu panel is open. The core thread parks
    // on pauseLock instead of calling retro_run, so the game is
    // genuinely paused; volatile because the UI thread writes it
    // and the core thread reads it every loop pass.
    @Volatile
    private var menuOpen = false
    private val pauseLock = Object()
    // The pending menu core command (CMD_*), set on the UI
    // thread, consumed on the core thread.
    private val pendingCoreCommand = AtomicInteger(CMD_NONE)
    // The save slot a queued Save/Load command applies to
    // (v2.1.27), set with the command on the UI thread.
    @Volatile
    private var pendingSlot = 1
    private var menuPanel: LinearLayout? = null
    private var menuBox: LinearLayout? = null
    private var menuStatusView: TextView? = null
    private val menuButtons = mutableListOf<Button>()
    // What each visible menu button does, parallel to
    // menuButtons; rebuilt with it whenever the menu switches
    // between its main list and the save-slot list (v2.1.27).
    private val menuActions = mutableListOf<() -> Unit>()
    private var menuFocusIndex = 0
    // The latest menu outcome ("Saved ...", "No saved game
    // yet ..."), kept so it can be shown again in the menu and
    // read on the library screen afterwards (reportMenuOutcome).
    @Volatile
    private var lastMenuOutcome = ""

    private var backHeld = false
    private var backDownTime = 0L
    private var backChordUsed = false
    private var gameTitle = "game"

    /* v2.1.20: this player makes no speech of its own — its
     * TextToSpeech engine and every speak() call were removed
     * at Justin's order (the last speech left in the app).
     * Outcomes reach the library screen as text through
     * reportOutcome, and warnings show as Toasts, exactly as
     * the main player has done since v2.1.0. */

    // Which load stage the core thread is in right now. The start
    // watchdog names it, so the next test pinpoints the hang stage
    // without logcat (init / screen / core copy / core load /
    // options / game load). Volatile: written on the core thread,
    // read on the main thread by the watchdog.
    @Volatile
    private var loadStage = "starting the player"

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
    }

    /* F3 (v1.4.7): delay the finish so the "Could not start ..."
     * / "The game stopped" Toast is on screen long enough to be
     * read before the Activity goes away. (Until v2.1.20 the
     * delay also let a spoken copy of the message play; the
     * speech is gone, the Toast remains.) Posted on mainHandler
     * and cancelled in finishPlayer(), so it cannot leak the
     * Activity past its end. */
    private val finishPlayerRunnable = Runnable { finishPlayer("delayed finish") }

    private fun finishPlayerDelayed() {
        mainHandler.postDelayed(finishPlayerRunnable, 2500)
    }
    private var videoCheckDone = false

    private val exitRunnable = Runnable {
        if (backHeld && !backChordUsed) finishPlayer("remote Back hold")
    }

    // Start watchdog: if the frame loop has not started 30 s after
    // the core thread starts, the core thread is hung inside a
    // blocking JNI call (nativeInit / nativeLoadCore / nativeLoadGame
    // — a hang is not an exception, so the try/catch never fires).
    // The UI thread is not blocked by that hang, so this still fires.
    // The finish is delayed 5 s after the warning and guarded on
    // running still being false, so the warning Toast gets its
    // screen time and a game that starts in those 5 s is not
    // killed. The warning names the load stage the thread is
    // stuck in, and the delayed finish reports it back to the page
    // as text on the library screen.
    private val startWatchdog = Runnable {
        if (!running.get()) {
            showToast("The Nintendo 64 game is taking too long to start. Still waiting: $loadStage.")
            mainHandler.postDelayed({
                if (!running.get()) {
                    reportOutcome("hang", "Still waiting: $loadStage.", hard = true)
                    finishPlayer("watchdog")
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
                showToast("The Nintendo 64 game is running but no picture has been drawn yet. $reason")
                reportOutcome("novideo", reason, hard = false)
                Log.w(TAG, "video check: callbacks=$callbacks presented=$presented")
            } else {
                Log.i(TAG, "video check: callbacks=$callbacks presented=$presented")
            }
        }
    }

    /** Show a warning as a Toast. Until v2.1.20 this also spoke
     * the text through the player's own TextToSpeech; the speech
     * is removed at Justin's order, and the Toast (which TalkBack
     * reads) plus the outcome line on the library screen carry
     * the same words as text. */
    private fun showToast(text: String) {
        runOnUiThread {
            try { Toast.makeText(this, text, Toast.LENGTH_LONG).show() } catch (e: Exception) { }
        }
    }

    /** Report this player's outcome back to MainActivity so the page
     * can show it as text on the library screen when the player
     * closes. Soft outcomes (the video warning) only stick when
     * nothing is set yet; hard ones (failures, stops, hangs)
     * overwrite. MainActivity owns the rule; this just forwards. */
    private fun reportOutcome(kind: String, reason: String, hard: Boolean) {
        try { MainActivity.reportPlayerOutcome("n64", kind, reason, hard) } catch (e: Exception) {
            Log.w(TAG, "report outcome failed", e)
        }
    }

    // ----- JNI bridge (lynxos_n64_jni.c) -----

    private external fun nativeInit(activity: NativeN64PlayerActivity): Boolean
    private external fun nativeSetSurface(surface: android.view.Surface?)
    private external fun nativeLoadCore(corePath: String, systemDir: String, saveDir: String): Boolean
    private external fun nativeSetOption(key: String, value: String)
    private external fun nativeLoadGame(gamePath: String, title: String): Boolean
    private external fun nativeRunFrame(): Boolean
    private external fun nativeGetFps(): Double
    private external fun nativeGetSampleRate(): Double
    private external fun nativeGetAspectRatio(): Float
    private external fun nativeGetScreenReport(): String
    private external fun nativeSetButton(id: Int, pressed: Boolean)
    private external fun nativeSetAnalog(index: Int, x: Int, y: Int)
    // In-game menu core calls (v2.1.23): invoked ONLY from the
    // core thread, via the menu command queue (see the frame
    // loop). nativeSerialize returns null when the core cannot
    // produce a state.
    private external fun nativeReset()
    private external fun nativeSerialize(): ByteArray?
    private external fun nativeUnserialize(data: ByteArray): Boolean
    private external fun nativeGetLastError(): String
    private external fun nativeGetVideoCallbacks(): Long
    private external fun nativeGetFramesPresented(): Long
    private external fun nativeClose()

    /** Called from the native bridge on the core thread with one audio batch.
     * Offers the batch into the queue and returns immediately — the
     * core thread must never block on the speaker (v1.4.11). */
    fun onAudioBatch(samples: ShortArray, frames: Int) {
        audioBatchesReceived.incrementAndGet()
        audioFramesReceived.addAndGet(frames.toLong())
        // v2.1.20: fold this batch's loudest sample into the
        // sound report's peak (see diagPeakAbs) — the same scan
        // the main player runs on its batches. ~1,500 shorts a
        // batch; a plain scan is cheap next to the queue offer.
        var peak = 0
        val n = minOf(frames * 2, samples.size)
        for (i in 0 until n) {
            val v = samples[i].toInt()
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
        }
        if (peak > 0) diagPeakAbs.accumulateAndGet(peak) { a, b -> maxOf(a, b) }
        // v2.1.21: on a TV the batch is converted to the track's
        // 48000 Hz before it queues (the peak above stays an
        // input-side measurement). Handheld: resampleBatch
        // returns the batch untouched.
        val outBatch = resampleBatch(samples, frames)
        synchronized(audioLock) {
            while (audioQueue.size >= AUDIO_QUEUE_MAX_BATCHES) audioQueue.removeFirst()
            audioQueue.addLast(outBatch)
            audioLock.notifyAll()
        }
    }

    /** TV sample-rate conversion (v2.1.21): linear-interpolation
     * resample of one core batch from the core's rate to the
     * track's rate. Called on the core thread from onAudioBatch.
     * Returns the input array untouched whenever no conversion
     * applies (handheld, or the rates already match), so the
     * handheld path is byte-identical to before.
     *
     * The stream is continuous across batches: rsPhase is the
     * fractional input position of the next output frame,
     * measured against a virtual stream whose frame -1 is the
     * previous batch's last frame (rsPrev). An output frame is
     * emitted only while both interpolation neighbours exist in
     * that stream, so a position near a batch's end waits for the
     * next batch's first frame instead of guessing — no
     * per-batch click, and the carried phase means no drift.
     * (rsPhase provably stays in [-1, step) across batches, so
     * frame -1 is the only history ever needed.) */
    private fun resampleBatch(samples: ShortArray, frames: Int): ShortArray {
        val inRate = audioInRate
        val outRate = audioOutRate
        if (inRate <= 0 || outRate <= 0 || inRate == outRate || frames <= 0) return samples
        if (rsInRate != inRate || rsOutRate != outRate) {
            rsInRate = inRate
            rsOutRate = outRate
            rsPhase = 0.0
            rsPrevL = 0
            rsPrevR = 0
        }
        val step = inRate.toDouble() / outRate.toDouble()
        // Output frames this batch can complete: positions from
        // rsPhase while pos < frames - 1. Slightly over-allocate
        // and trim to the exact count at the end.
        val capacity = ((frames - rsPhase) / step).toInt() + 2
        val out = ShortArray(maxOf(capacity, 1) * 2)
        var outFrames = 0
        var pos = rsPhase
        while (pos < frames - 1) {
            val i = Math.floor(pos).toInt()
            val frac = (pos - i).toFloat()
            val aL: Int
            val aR: Int
            val bL: Int
            val bR: Int
            if (i < 0) {
                aL = rsPrevL; aR = rsPrevR
                bL = samples[0].toInt(); bR = samples[1].toInt()
            } else {
                aL = samples[i * 2].toInt(); aR = samples[i * 2 + 1].toInt()
                bL = samples[i * 2 + 2].toInt(); bR = samples[i * 2 + 3].toInt()
            }
            out[outFrames * 2] = (aL + ((bL - aL) * frac).toInt()).toShort()
            out[outFrames * 2 + 1] = (aR + ((bR - aR) * frac).toInt()).toShort()
            outFrames++
            pos += step
        }
        rsPhase = pos - frames
        rsPrevL = samples[(frames - 1) * 2].toInt()
        rsPrevR = samples[(frames - 1) * 2 + 1].toInt()
        return if (outFrames * 2 == out.size) out else out.copyOf(outFrames * 2)
    }

    /** The audio drain thread (v1.4.11): takes batches off the queue
     * and writes them to the speaker. This is the only place a
     * blocking AudioTrack write happens, on a thread raised to audio
     * priority — never on the core thread. */
    private fun startAudioDrain() {
        // Capture the track: a later rate reopen builds a new one,
        // and this thread must keep writing only to the track it
        // started with (a write on a released track just errors).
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
        }, "lynxos-n64-audio")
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

    /** Forwards one sound-report line to the page (same
     * prefs-backed pattern as the Last-game line); MainActivity owns
     * the storage, this just forwards. */
    private fun reportAudioDiag(text: String) {
        try {
            MainActivity.reportN64AudioDiag(text)
        } catch (e: Exception) {
            Log.w(TAG, "report audio diag failed", e)
        }
    }

    /** Screen measurement (v2.1.14): compose this launch's screen
     * report — fitted view size (here), window size, core-reported
     * geometry and the viewport that was set (from the bridge) —
     * and persist it for the library screen, same prefs-backed
     * pattern as the audio diag line. Called once from
     * finishPlayer(), when every value is final; a launch that
     * dies in native code leaves the crash report instead. */
    private fun reportScreenReport() {
        try {
            val nativePart = try { nativeGetScreenReport() } catch (e: Exception) { "" }
            if (nativePart.isEmpty()) return
            val aspect = try { nativeGetAspectRatio() } catch (e: Exception) { 0f }
            val aspectText = if (aspect > 0) String.format(Locale.US, "%.2f", aspect) else "?"
            val text = "Nintendo 64 screen report: view ${fittedViewW}x$fittedViewH, " +
                "$nativePart, aspect $aspectText."
            MainActivity.reportN64ScreenReport(text)
        } catch (e: Exception) {
            Log.w(TAG, "report screen report failed", e)
        }
    }

    // ----- Surface lifecycle -----

    override fun surfaceCreated(holder: SurfaceHolder) {
        nativeSetSurface(holder.surface)
        surfaceReady.countDown()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // The screen size changed (rotation / resize): re-fit the
        // game surface to the screen. The EGL window surface tracks
        // the SurfaceView's size, so no context recreation is needed.
        fitGameSurface()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        nativeSetSurface(null)
    }

    /** The fitted game-surface size for a screen of sw x sh: the
     * picture shape (aspect) fitted inside the screen. Shared by
     * the creation-time size in onCreate and fitGameSurface() so
     * the two can never disagree. */
    private fun fittedSize(sw: Int, sh: Int, aspect: Float): Pair<Int, Int> {
        // TV (v2.1.22): the game surface takes the whole screen, so
        // the core's picture stretches to fill the TV — no 4:3 fit,
        // no black bars down the sides (Justin's ask after v2.1.21:
        // the fitted 1440x1080 view left bars on the 1920x1080 TV).
        // This changes only the VIEW size, at the same two moments
        // the fitted size was always set (creation and re-fit): the
        // C bridge reads the window size for its GL viewport, so
        // the viewport becomes the full screen too. The window
        // BUFFERS are untouched — they are still set to the core's
        // own geometry (640x480) at the deferred context_reset by
        // apply_core_buffer_geometry (the v2.1.15 mechanism), and
        // the compositor scales those buffers up to this view, the
        // same scaling that made the v2.1.15 phone fix work. No
        // size ever changes mid-stream (the v2.1.10 lesson).
        // Handheld keeps the fitted rect below, byte-identical.
        if (isTvDevice) return sw to sh
        // Fit inside the screen: width-limited when the screen is
        // narrower than the picture shape, height-limited otherwise.
        return if (sw.toFloat() / sh.toFloat() > aspect) {
            (sh * aspect).toInt() to sh
        } else {
            sw to (sw / aspect).toInt()
        }
    }

    /** Size the game SurfaceView to the game's picture shape, fitted
     * inside the screen and centered (v1.4.10). The core draws its
     * own 4:3 frame bottom-anchored into whatever window it is
     * given, so a full-screen portrait window left the picture at
     * the bottom with black above it. A window already shaped to
     * the picture fills completely, and centering it puts the black
     * bars evenly around it instead of all on one side. The
     * SurfaceView is sized to the fit at creation (v1.4.14), so
     * the EGL surface is already the right size when the core's GL
     * init runs during load — no resize lands inside
     * retro_load_game or the deferred context_reset. This re-fits
     * it when the game loads (real aspect from AV geometry) and
     * on every surface size change. The touch overlay is positioned
     * against the full screen and is untouched by this — only the
     * SurfaceView moves. */
    private fun fitGameSurface() {
        if (!::rootLayout.isInitialized || !::surfaceView.isInitialized) return
        val sw = rootLayout.width
        val sh = rootLayout.height
        if (sw <= 0 || sh <= 0) return
        val aspect = if (gameAspect > 0) gameAspect else 4f / 3f
        val (w, h) = fittedSize(sw, sh, aspect)
        fittedViewW = w
        fittedViewH = h
        val lp = surfaceView.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && lp.width == w && lp.height == h) return
        surfaceView.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        Log.i(TAG, "fit game surface ${w}x$h in ${sw}x$sh (aspect $aspect)")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gameTitle = intent.getStringExtra(EXTRA_GAME_TITLE) ?: "game"
        val gamePath = intent.getStringExtra(EXTRA_GAME_PATH)
        // v2.1.11: Parallel is the only N64 core — the rotation is
        // gone completely. There is no in-process fallback and no
        // next-launch fallback (the v1.5.0 core-attempt record went
        // with it): Mupen64Plus-Next is no longer bundled, so there
        // is nothing to fall back to, and a Parallel failure is a
        // recorded failure, not a switch. The "core" extra
        // MainActivity sends is ignored; the core is always
        // Parallel. (Why: the Mupen GLES3 core crashed on Justin's
        // phone at "core graphics started" again and again, while
        // Parallel ran — and the fallback machinery kept sending
        // him back to the crashing core.)
        if (gamePath.isNullOrEmpty()) {
            Toast.makeText(this, "No game file to play.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        // v2.1.18: a 32-bit ARM process is welcome now — it gets
        // the v7a Parallel core (see coreParallelAsset), which is
        // what lets the TV play Nintendo 64 at all. What is still
        // refused is a process with no bundled core (non-ARM),
        // which os.arch names directly; the old gate refused every
        // non-64-bit device outright.
        val processArch = System.getProperty("os.arch") ?: ""
        if (!processArch.startsWith("arm") && !processArch.contains("aarch64")) {
            Toast.makeText(this, "This device can't run Nintendo 64 games.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        gameFilePath = gamePath
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // TV detection (v2.1.21): the same UiModeManager check
        // MainActivity and the main player run in their onCreate.
        try {
            val um = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            isTvDevice = um != null &&
                um.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        } catch (e: Exception) {
            isTvDevice = false
        }
        val root = FrameLayout(this)
        rootLayout = root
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
        // Size the SurfaceView to the fitted 4:3 rect at creation
        // (v1.4.14): the core's GL init runs during load, inside
        // nativeLoadGame (retro_load_game + the deferred
        // context_reset), so the surface must already be the right
        // size when load starts. The old root.post fit call
        // resized it from full-screen just after creation, destroying
        // and recreating the surface — on the TV's slower timing
        // that destroy could land inside load and kill GL init.
        // Display metrics are the screen size here (fullscreen TV);
        // surfaceChanged re-fits against the measured root if they
        // ever differ, as before. gameAspect is still the 4:3
        // default at this point (the core reports the real one
        // only after load).
        val dm = resources.displayMetrics
        val startAspect = if (gameAspect > 0) gameAspect else 4f / 3f
        val (fitW, fitH) = fittedSize(dm.widthPixels, dm.heightPixels, startAspect)
        fittedViewW = fitW
        fittedViewH = fitH
        root.addView(surfaceView, FrameLayout.LayoutParams(fitW, fitH, Gravity.CENTER))
        setContentView(root)
        addTouchOverlay(root)
        buildGameMenu(root)

        // The core thread does everything: load, run the frame loop,
        // and close the bridge when it ends. The EGL context lives on
        // this thread, so cleanup must happen here too. Each step
        // updates loadStage (logged here, named by the watchdog)
        // so a hang is diagnosable by stage, not just by silence.
        coreThread = Thread {
            try {
                setLoadStage("starting the player")
                if (!nativeInit(this)) {
                    throw IllegalStateException(lastErrorOr("The Nintendo 64 player could not start."))
                }
                setLoadStage("waiting for the game screen")
                if (!surfaceReady.await(5, TimeUnit.SECONDS)) {
                    throw IllegalStateException("The game screen was not ready.")
                }
                // v2.1.11: Parallel only — a single load attempt.
                // A clean failure is this launch's recorded failure
                // (the exception is caught by the thread's handler
                // and reported like the other load failures above);
                // there is no second core to fall back to.
                if (!tryLoadCore(gamePath)) {
                    throw IllegalStateException(lastErrorOr("The game could not be loaded."))
                }
                // The game's real picture shape is known now (AV
                // geometry); re-fit the screen to it. Most games are
                // 4:3, the default used for the first fit, so this
                // usually changes nothing.
                try {
                    val aspect = nativeGetAspectRatio()
                    if (aspect > 0) gameAspect = aspect
                } catch (e: Exception) {
                    Log.w(TAG, "aspect read failed", e)
                }
                runOnUiThread { fitGameSurface() }
                val fps = nativeGetFps().let { if (it > 0) it else 60.0 }
                val sampleRate = nativeGetSampleRate().let { if (it > 0) it.toInt() else 44100 }
                runOnUiThread { startAudio(sampleRate) }
                // v2.1.20: the spoken "Now playing ... " plus
                // control-directions summary that played here is
                // removed at Justin's order — no speech at all.
                // The launch is already on the library screen as
                // text (the page's Loading / Last-game lines).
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
                val frameNanos = (1_000_000_000.0 / fps).toLong()
                // Per-phase timing (v1.4.13): total ns spent inside
                // nativeRunFrame() vs in app-side work around it,
                // per 1 s window. eglSwapBuffers lives inside
                // nativeRunFrame() in this bridge, so "rest" here is
                // app-side work only (diag, rate check, pacing
                // math) — the pacing sleep is excluded.
                var runFrameNanosTotal = 0L
                var restNanosTotal = 0L
                while (running.get()) {
                    // In-game menu (v2.1.23): a queued menu
                    // command runs HERE, on the core thread —
                    // serialize / unserialize / reset are core
                    // calls and may only run on the thread that
                    // calls retro_run, between frames. Then,
                    // while the menu is open, the loop parks on
                    // pauseLock instead of running frames: the
                    // game is genuinely paused, not just covered.
                    // The wait re-checks every 50 ms so a queued
                    // command or the player closing is picked up
                    // promptly even without the notify.
                    val menuCmd = pendingCoreCommand.getAndSet(CMD_NONE)
                    if (menuCmd != CMD_NONE) executeCoreCommand(menuCmd)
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
                    // Diagnostics once a second (v1.4.11;
                    // reshaped as the sound report in v2.1.20):
                    // actual frame rate, audio batches a second,
                    // frames per batch, sample rate, the window's
                    // peak sample and the underrun total — the
                    // numbers that pin a silent or static fault to
                    // the core or to the path downstream of it.
                    // The line goes to the page's Reports screen
                    // (and logcat), never spoken.
                    diagFramesRun++
                    val nowNanos = System.nanoTime()
                    if (nowNanos - diagWindowStartNanos >= 1_000_000_000L) {
                        val elapsedSec = (nowNanos - diagWindowStartNanos) / 1_000_000_000.0
                        val actualFps = (diagFramesRun / elapsedSec).toInt()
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
                        val batchesNow = audioBatchesReceived.get()
                        val framesNow = audioFramesReceived.get()
                        val windowBatches = batchesNow - diagBatchesAtWindowStart
                        val windowFrames = framesNow - diagFramesAtWindowStart
                        diagBatchesAtWindowStart = batchesNow
                        diagFramesAtWindowStart = framesNow
                        val batchesPerSec = (windowBatches / elapsedSec).toInt()
                        val avgBatch = if (windowBatches > 0) (windowFrames / windowBatches).toInt() else 0
                        val peakAbs = diagPeakAbs.getAndSet(0)
                        val avgRunMs = if (diagFramesRun > 0) runFrameNanosTotal.toDouble() / diagFramesRun / 1_000_000.0 else 0.0
                        val avgRestMs = if (diagFramesRun > 0) restNanosTotal.toDouble() / diagFramesRun / 1_000_000.0 else 0.0
                        // v2.1.21: on a TV the line also states
                        // the output rate, so the reading itself
                        // proves the 48000 Hz conversion is
                        // active. Handheld wording is unchanged.
                        val rateText = if (isTvDevice && audioOutRate > 0 && audioOutRate != currentAudioRate)
                            "$currentAudioRate Hz in, $audioOutRate Hz out" else "$currentAudioRate Hz"
                        val diag = "Nintendo 64 sound report: $gameTitle, $actualFps frames a second, $batchesPerSec audio batches a second, $avgBatch frames per batch, $rateText, peak=$peakAbs, $audioUnderrunsTotal underruns."
                        Log.i(TAG, "audio diag: $diag run ${String.format(Locale.US, "%.1f", avgRunMs)} ms, rest ${String.format(Locale.US, "%.1f", avgRestMs)} ms")
                        reportAudioDiag(diag)
                        diagFramesRun = 0
                        runFrameNanosTotal = 0
                        restNanosTotal = 0
                        diagWindowStartNanos = nowNanos
                        // Rate renegotiation (v1.4.11): the rate is
                        // read once at load, before the game has
                        // programmed its DAC rate. Re-read for the
                        // first 5 seconds and reopen the track ONLY
                        // when the change is real (>1%): Mario 64's
                        // 32040 -> 32000 is noise, not a new rate,
                        // but a game programming 44100 or 22050
                        // would otherwise play at the wrong pitch
                        // with chronic underrun.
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
                    val spent = System.nanoTime() - t0
                    val sleepNanos = frameNanos - spent
                    if (sleepNanos > 0) {
                        try {
                            Thread.sleep(sleepNanos / 1_000_000, (sleepNanos % 1_000_000).toInt())
                        } catch (e: InterruptedException) {
                            break
                        }
                    }
                    // Rest = app-side work after nativeRunFrame()
                    // returned, excluding the pacing sleep (any
                    // sleep overshoot lands here too).
                    restNanosTotal += System.nanoTime() - runEndNanos - maxOf(sleepNanos, 0L)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Could not start $gameTitle", e)
                val reason = lastErrorOr(e.message ?: "Could not start $gameTitle.")
                // The reason also goes back to the page as text
                // on the library screen, and the Toast carries
                // the full text here.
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
        }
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

    /** Load the game on the Parallel core (v2.1.11: the only N64
     * core): copy the .so, load it, set its options, load the game.
     * Returns false on any clean failure (the reason is in
     * nativeGetLastError); a native crash kills the process instead
     * of returning. Any Throwable from the copy or the option calls
     * is a clean failure too. The caller reports the failure as this
     * launch's outcome — there is no second core to fall back to. */
    private fun tryLoadCore(gamePath: String): Boolean {
        return try {
            setLoadStage("copying the Parallel game core")
            val coreFile = ensureCoreFile()
            val systemDir = File(filesDir, "native-system").apply { mkdirs() }.absolutePath
            val saveDir = File(filesDir, "native-saves").apply { mkdirs() }.absolutePath
            setLoadStage("loading the Parallel game core")
            if (!nativeLoadCore(coreFile.absolutePath, systemDir, saveDir)) {
                Log.w(TAG, "Parallel core failed to load: " + lastErrorOr(""))
                return false
            }
            setLoadStage("setting Parallel game options")
            applyCoreOptions()
            setLoadStage("loading the game")
            if (!nativeLoadGame(gamePath, gameTitle)) {
                Log.w(TAG, "Parallel game load failed: " + lastErrorOr(""))
                return false
            }
            true
        } catch (e: Throwable) {
            Log.w(TAG, "Parallel load attempt failed", e)
            false
        }
    }

    /** Copies the bundled Parallel core .so from assets to internal storage (dlopen needs a real file).
     * v2.1.18: the asset is the one matching the running process
     * (coreParallelAsset) and the copy lands in a per-ABI folder
     * ("native-cores-arm64" / "native-cores-v7a"), so a stale copy
     * from the other ABI can never be served. */
    private fun ensureCoreFile(): File {
        val dir = File(filesDir, "native-cores-" + coreAbiSuffix())
        dir.mkdirs()
        val out = File(dir, CORE_PARALLEL_NAME)
        val ver = File(dir, "version.txt")
        val current = try { ver.readText() } catch (e: Exception) { "" }
        if (!out.exists() || current != CORE_VERSION) {
            assets.open(coreParallelAsset()).use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output) }
            }
            ver.writeText(CORE_VERSION)
        }
        return out
    }

    /** Core options, set before loadGame (the core only reads them
     * then). Every key and value below was verified against the
     * Parallel core's own libretro_core_options.h and the
     * shipped .so. */
    private fun applyCoreOptions() {
        nativeSetOption("parallel-n64-gfxplugin", "glide64")
        nativeSetOption("parallel-n64-gfxplugin-accuracy", "low")
        nativeSetOption("parallel-n64-rspplugin", "hle")
        nativeSetOption("parallel-n64-cpucore", "dynamic_recompiler")
        // 320x240 (v1.4.13): the unset default is 640x480, 4x the
        // GL fragment work on this weak GPU — quartering it is the
        // best shot at closing the ~8% speed gap (Mario 64 at ~55
        // of ~60 fps).
        nativeSetOption("parallel-n64-43screensize", "320x240")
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
            // v2.1.21: the track's rate. Handheld: the core's own
            // rate, as always. TV: the standard 48000 Hz, with
            // resampleBatch converting every batch from the core's
            // rate to this one — the TV's HDMI audio chain stays
            // silent at the N64 cores' native 32040 Hz even though
            // the samples themselves are loud (v2.1.20's sound
            // report on the TV: peak 24398, 0 underruns, nothing
            // heard), while the phone plays the same rate fine.
            // Every rate-dependent size below — the minimum
            // buffer, the 400 ms floor, the 200 ms silence
            // prefill — is computed from the OUTPUT rate, the
            // rate the track actually runs at.
            val outRate = if (isTvDevice) TV_OUTPUT_SAMPLE_RATE else sampleRate
            audioInRate = sampleRate
            audioOutRate = outRate
            val minBuf = AudioTrack.getMinBufferSize(
                outRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(outRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build())
                // A bigger buffer absorbs short dips when the core
                // runs behind real time: the pitch still drops on a
                // sustained slowdown (only a faster core fixes that),
                // but brief stutters stop starving the track. The
                // floor was 200 ms until v2.1.10; the N64 cores feed
                // the track in bursts (one JNI batch per frame from
                // a sleep-paced loop, at a DAC rate that drifts
                // from nominal), and 200 ms ran dry often enough to
                // crackle as static. 400 ms floor now, matched by
                // the deeper queue above.
                .setBufferSizeInBytes(Math.max(minBuf * 8, outRate * 8 / 5))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            currentAudioRate = sampleRate
            // Pre-fill ~200 ms of silence before play() (100 ms
            // until v2.1.10): the first real batches arrive while
            // the track spins up, and without this the track
            // underruns on the very first sound. The write returns
            // at once (the buffer is empty), so this does not
            // stall the UI thread.
            val silence = ShortArray(outRate / 5 * 2)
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

    /** True when a key event belongs to the gamepad rather
     * than the TV remote (v2.1.24): the event's own source
     * flags carry gamepad/joystick, OR its device declares a
     * gamepad/joystick source, OR its device has already sent
     * a gamepad button or stick event this session. The TV
     * remote satisfies none of the three — its events and its
     * device are keyboard/D-pad sourced, and it never sends a
     * gamepad button — so a KEYCODE_BACK that passes this
     * check is the pad's Select/View button reporting itself
     * as Back, never the remote's Back key. */
    private fun isGamepadSourced(event: KeyEvent): Boolean {
        if (isGamepad(event)) return true
        val dev = try { event.device } catch (e: Exception) { null }
        if (dev != null) {
            val s = dev.sources
            if ((s and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (s and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
                return true
            }
            if (padDeviceIds.contains(dev.id)) return true
        }
        return false
    }

    /** Controller key check, player layer (v2.1.24): records
     * the last key this player's dispatch received — code,
     * name, where it came from, and what the player did with
     * it — through MainActivity.reportN64LastKey, so the
     * library's Reports screen can show it next to the key
     * guard's own line. One Select press then localises a
     * miss to a layer: the guard saw it or not, the player
     * saw it or not, and if the player saw it, what it did.
     * Only fresh presses are recorded (no auto-repeats, no
     * releases), so the line always names the last deliberate
     * press. */
    private fun notePlayerKey(event: KeyEvent, code: Int, outcome: String) {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return
        val name = try { KeyEvent.keyCodeToString(code) } catch (e: Exception) { "key" }
        val devName = try { event.device?.name } catch (e: Exception) { null }
        val from = when {
            isGamepad(event) && devName != null -> "gamepad ($devName)"
            isGamepad(event) -> "gamepad"
            devName != null -> devName
            else -> "source " + event.source
        }
        try {
            MainActivity.reportN64LastKey(
                "N64 player: last key $code ($name) from $from — $outcome")
        } catch (e: Exception) { }
    }

    /** Remote key -> RetroPad button, applying the sideways rotation.
     * N64 A is JOYPAD B, N64 B is JOYPAD Y; N64 L is JOYPAD SELECT and
     * N64 R is JOYPAD R2. Back+OK is unmapped: nothing is left that
     * the D-pad chords do not already cover. */
    private fun mapRemoteKey(code: Int): Int? = when (code) {
        KeyEvent.KEYCODE_CHANNEL_UP -> if (backHeld) JP_SELECT else JP_B
        KeyEvent.KEYCODE_CHANNEL_DOWN -> if (backHeld) JP_R2 else JP_Y
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
            if (backHeld) null else JP_START
        else -> null
    }

    /** Standard gamepad key -> RetroPad button, no rotation
     * (v2.1.23 mapping, Justin's Oilsky in XInput mode): the face
     * buttons keep their physical layout — A (bottom) is N64 A,
     * B (right) is N64 B, X (left) is C-Left, Y (top) is C-Up;
     * the right stick covers the other two C buttons (see
     * onGenericMotionEvent). SELECT is not here: it opens the
     * in-game menu (handled in dispatchKeyEvent), and N64 L
     * lives on L1 alone. The Switch controller's A/B read
     * swapped against their labels on Android; a remap can fix
     * that if it feels wrong. */
    private fun mapGamepadKey(code: Int): Int? = when (code) {
        KeyEvent.KEYCODE_BUTTON_A -> JP_B // N64 A
        KeyEvent.KEYCODE_BUTTON_B -> JP_Y // N64 B
        KeyEvent.KEYCODE_BUTTON_X -> JP_L // C-Left
        KeyEvent.KEYCODE_BUTTON_Y -> JP_X // C-Up
        KeyEvent.KEYCODE_BUTTON_START -> JP_START
        KeyEvent.KEYCODE_BUTTON_L1 -> JP_SELECT // N64 L
        KeyEvent.KEYCODE_BUTTON_R1 -> JP_R2 // N64 R
        KeyEvent.KEYCODE_BUTTON_L2 -> JP_L2 // N64 Z
        KeyEvent.KEYCODE_BUTTON_R2 -> null
        KeyEvent.KEYCODE_DPAD_UP -> JP_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> JP_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> JP_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> JP_RIGHT
        else -> null
    }

    /**
     * Recomputes everything the remote D-pad drives, from the keys
     * currently held and whether Back is held. The rotation is the
     * same either way: the direction that means "up" in the game is
     * the C-Up button when Back is held, and the stick's up when it
     * is not. Releases exactly the buttons the D-pad pressed before,
     * so gamepad buttons are never touched.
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
                    KeyEvent.KEYCODE_DPAD_UP -> { dpadButtons.add(JP_L); cx = -STICK_MAX }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { dpadButtons.add(JP_R); cx = STICK_MAX }
                    KeyEvent.KEYCODE_DPAD_LEFT -> { dpadButtons.add(JP_A); cy = STICK_MAX }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { dpadButtons.add(JP_X); cy = -STICK_MAX }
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

    /** Recomputes the touch C buttons and the right stick (analog
     * 1) from touchCHeld, mirroring refreshDpad's Back-held branch:
     * C-Up is JP_X, C-Down JP_A, C-Left JP_L, C-Right JP_R. The
     * right stick is shared with the remote's Back-held D-pad, so
     * the last writer wins there, as with the gamepad sticks. */
    private fun refreshTouchC() {
        for (id in touchCActive) nativeSetButton(id, false)
        touchCActive.clear()
        var cx = 0
        var cy = 0
        for (id in touchCHeld) {
            touchCActive.add(id)
            when (id) {
                JP_X -> cy = -STICK_MAX
                JP_A -> cy = STICK_MAX
                JP_L -> cx = -STICK_MAX
                JP_R -> cx = STICK_MAX
            }
        }
        for (id in touchCActive) nativeSetButton(id, true)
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
        if (!isStick || event.action != MotionEvent.ACTION_MOVE) {
            return super.onGenericMotionEvent(event)
        }
        // A device that moves a stick is a gamepad (v2.1.24):
        // remember it, so its later keys — a Back-form Select
        // above all — are recognised as the pad's even if an
        // individual key event's source flags are plain.
        padDeviceIds.add(event.deviceId)
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        if (menuOpen) {
            // Menu navigation by hat (v2.1.23): one step per
            // push — act only on the push that leaves centre.
            val hy = when {
                hatY < -PAD_AXIS_THRESHOLD -> -1
                hatY > PAD_AXIS_THRESHOLD -> 1
                else -> 0
            }
            if (hy != 0 && menuHatY == 0) {
                focusMenuItem(menuFocusIndex + hy)
            }
            menuHatY = hy
            return true
        }
        // Left stick: the N64 analog stick, with the existing
        // dead zone.
        val lx = axisToStick(event.getAxisValue(MotionEvent.AXIS_X))
        val ly = axisToStick(event.getAxisValue(MotionEvent.AXIS_Y))
        nativeSetAnalog(0, lx, ly)
        // D-pad as hat axes (v2.1.23): Xbox-style pads report
        // the D-pad here, not as key events — until now nothing
        // read the hat, so a gamepad's D-pad did nothing in
        // this player. Tracked as its own set, like the touch
        // C buttons, so the hat releases exactly its own
        // presses.
        val newHat = mutableSetOf<Int>()
        if (hatX < -PAD_AXIS_THRESHOLD) newHat.add(JP_LEFT)
        if (hatX > PAD_AXIS_THRESHOLD) newHat.add(JP_RIGHT)
        if (hatY < -PAD_AXIS_THRESHOLD) newHat.add(JP_UP)
        if (hatY > PAD_AXIS_THRESHOLD) newHat.add(JP_DOWN)
        for (id in hatPadActive) if (id !in newHat) nativeSetButton(id, false)
        for (id in newHat) if (id !in hatPadActive) nativeSetButton(id, true)
        hatPadActive.clear()
        hatPadActive.addAll(newHat)
        // Right stick: the C buttons (v2.1.23). Past the
        // threshold a direction holds its C button digitally,
        // completing the face buttons' X = C-Left / Y = C-Up.
        // (The analog right stick, index 1, is no longer
        // written from the gamepad; it stays with the remote's
        // Back-held D-pad and the touch C cross, as before.)
        val rx = event.getAxisValue(MotionEvent.AXIS_Z)
        val ry = event.getAxisValue(MotionEvent.AXIS_RZ)
        val newC = mutableSetOf<Int>()
        if (rx < -PAD_AXIS_THRESHOLD) newC.add(JP_L) // C-Left
        if (rx > PAD_AXIS_THRESHOLD) newC.add(JP_R) // C-Right
        if (ry < -PAD_AXIS_THRESHOLD) newC.add(JP_X) // C-Up
        if (ry > PAD_AXIS_THRESHOLD) newC.add(JP_A) // C-Down
        for (id in padCActive) if (id !in newC) nativeSetButton(id, false)
        for (id in newC) if (id !in padCActive) nativeSetButton(id, true)
        padCActive.clear()
        padCActive.addAll(newC)
        // Left trigger axis: Z (v2.1.23), for pads that report
        // the triggers as axes instead of the L2 key event.
        val lt = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE))
        val zNow = lt > PAD_AXIS_THRESHOLD
        if (zNow != padZDown) {
            padZDown = zNow
            nativeSetButton(JP_L2, zNow)
        }
        return true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        // In-game menu (v2.1.23): while it is open, keys drive
        // the menu, never the game. This branch comes before
        // the Back handling, so Back closes the menu instead of
        // tapping Z or starting the hold-to-exit timer.
        if (menuOpen) {
            notePlayerKey(event, code, "the menu is open; the key drove the menu.")
            return handleMenuKey(event, code)
        }
        // Menu trigger, the pad's Back form (v2.1.24): some
        // pads report their Select/View button as KEYCODE_BACK
        // instead of KEYCODE_BUTTON_SELECT. In v2.1.23 every
        // Back landed in the remote branch below whatever sent
        // it, so such a pad's Select could only ever tap Z —
        // the menu could not open. When the press is the
        // gamepad's (isGamepadSourced — the TV remote can never
        // satisfy it), Back opens the menu like Select does. A
        // remote Back falls through to the branch below, whose
        // handling is unchanged: tap is Z, hold exits.
        if (code == KeyEvent.KEYCODE_BACK && isGamepadSourced(event)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                padSelectHeld = true
                notePlayerKey(event, code,
                    if (padStartHeld) "opened the menu (Start and Select together)."
                    else "opened the menu (the pad's Select reports as Back).")
                openMenu()
            } else if (event.action == KeyEvent.ACTION_UP) {
                padSelectHeld = false
            }
            return true
        }
        if (code == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                notePlayerKey(event, code,
                    "the remote's Back: a tap is Z, a hold exits the game.")
                backHeld = true
                backChordUsed = false
                // D-pad keys already held switch to C buttons the
                // moment Back goes down: that is a chord, not a tap.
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
                    // Tap Back = Z: hold it for one or two frames.
                    nativeSetButton(JP_L2, true)
                    mainHandler.postDelayed({ nativeSetButton(JP_L2, false) }, Z_TAP_MS)
                }
                backChordUsed = false
            }
            return true
        }
        if (isGamepad(event) || GAMEPAD_BUTTON_CODES.contains(code)) {
            // A device that sends gamepad buttons is the pad
            // (v2.1.24): remember it for isGamepadSourced.
            padDeviceIds.add(event.deviceId)
            // SELECT opens the in-game menu (v2.1.23): the one
            // gamepad button that is not a game button.
            if (code == KeyEvent.KEYCODE_BUTTON_SELECT) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    padSelectHeld = true
                    notePlayerKey(event, code,
                        if (padStartHeld) "opened the menu (Start and Select together)."
                        else "opened the menu.")
                    openMenu()
                } else if (event.action == KeyEvent.ACTION_UP) {
                    padSelectHeld = false
                }
                return true
            }
            // Start+Select chord (v2.1.24): Start pressed while
            // Select is already held opens the menu instead of
            // pressing Start in the game — a third trigger, for
            // a pad whose lone Select press is hard to land.
            // (The single-press triggers normally open the menu
            // first; this is the belt to their braces.)
            if (code == KeyEvent.KEYCODE_BUTTON_START &&
                event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                padSelectHeld) {
                notePlayerKey(event, code,
                    "opened the menu (Start and Select together).")
                openMenu()
                return true
            }
            val button = mapGamepadKey(code)
            if (button != null) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    if (code == KeyEvent.KEYCODE_BUTTON_START) padStartHeld = true
                    notePlayerKey(event, code, "a game button.")
                    if (backHeld) backChordUsed = true
                    downMap[code] = button
                    nativeSetButton(button, true)
                } else if (event.action == KeyEvent.ACTION_UP) {
                    if (code == KeyEvent.KEYCODE_BUTTON_START) padStartHeld = false
                    val held = downMap.remove(code)
                    if (held != null) nativeSetButton(held, false)
                }
                return true
            }
            notePlayerKey(event, code, "not a game button; passed on.")
            return super.dispatchKeyEvent(event)
        }
        if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN ||
            code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                notePlayerKey(event, code,
                    "a direction: the stick, or the C buttons while Back is held.")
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
                notePlayerKey(event, code, "a remote game button.")
                if (backHeld) backChordUsed = true
                downMap[code] = button
                nativeSetButton(button, true)
            } else if (event.action == KeyEvent.ACTION_UP) {
                val held = downMap.remove(code)
                if (held != null) nativeSetButton(held, false)
            }
            return true
        }
        notePlayerKey(event, code, "not handled by the player.")
        return super.dispatchKeyEvent(event)
    }

    // ---------- In-game menu (v2.1.23) ----------

    /** Key handling while the in-game menu is open. The
     * gamepad drives it directly: D-pad steps, A chooses, B,
     * SELECT, or the pad's Back-form Select (v2.1.24) resumes.
     * The TV remote drives it in the same
     * sideways hold as the game: the key that means game Up
     * (DPAD_RIGHT) steps up the list, game Down (DPAD_LEFT)
     * steps down, OK chooses, Back resumes. Volume keys pass
     * through untouched; everything else is swallowed, so no
     * press can leak into the paused game. */
    private fun handleMenuKey(event: KeyEvent, code: Int): Boolean {
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_MUTE) {
            return super.dispatchKeyEvent(event)
        }
        // Chord-flag hygiene (v2.1.27): while the menu is open,
        // EVERY key lands here — including the RELEASE of the
        // very Select or Start press that opened the menu.
        // Before this, those releases were swallowed and the
        // held flags they should have cleared stayed set
        // forever: the next lone Start press then found
        // padSelectHeld still true and "completed the chord",
        // opening the menu instead of pressing Start in the
        // game (and the key-check line called it a chord).
        // Releases are tracked here too, so a flag means a
        // button is physically down right now, nothing more.
        if (event.action == KeyEvent.ACTION_UP) {
            when (code) {
                KeyEvent.KEYCODE_BUTTON_START -> padStartHeld = false
                KeyEvent.KEYCODE_BUTTON_SELECT -> padSelectHeld = false
                KeyEvent.KEYCODE_BACK ->
                    if (isGamepadSourced(event)) padSelectHeld = false
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val pad = isGamepad(event) || GAMEPAD_BUTTON_CODES.contains(code)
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
     * direction stays pressed behind it. Each source releases
     * exactly its own presses, the rule the refresh functions
     * already follow; a Back hold in progress is cancelled
     * too, so its exit timer cannot fire behind the menu. */
    private fun releaseAllGameInput() {
        for ((_, id) in downMap) nativeSetButton(id, false)
        downMap.clear()
        remoteDpadHeld.clear()
        touchDpadHeld.clear()
        refreshDpad()
        touchCHeld.clear()
        refreshTouchC()
        for (id in hatPadActive) nativeSetButton(id, false)
        hatPadActive.clear()
        for (id in padCActive) nativeSetButton(id, false)
        padCActive.clear()
        if (padZDown) {
            padZDown = false
            nativeSetButton(JP_L2, false)
        }
        nativeSetAnalog(0, 0, 0)
        nativeSetAnalog(1, 0, 0)
        backHeld = false
        backChordUsed = false
        mainHandler.removeCallbacks(exitRunnable)
    }

    /** Builds the menu panel (hidden) over the game: real
     * Android views — a title, a status line and five large
     * buttons in the app's charcoal and gold — so TalkBack can
     * focus and read every item. No canvas drawing, no speech.
     * Built once in onCreate; only shown and hidden after. */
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

        // The buttons live in their own box so the menu can
        // swap its list — main items, or the save-slot list
        // (v2.1.27) — without rebuilding the panel.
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

    /** The menu's main list — the five actions as they were,
     * with Save and Load now leading to the slot list first. */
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

    /** The save-slot list (v2.1.27): four slots, each labelled
     * with its save's date and time or "Empty", plus a way
     * back. Saving to a slot overwrites it; loading an empty
     * slot just says so. */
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
     * audio track pauses, and the core thread parks at the
     * top of its loop until closeMenu. Only from a running
     * game — SELECT during load does nothing. */
    private fun openMenu() {
        if (menuOpen || closed.get() || !running.get()) return
        releaseAllGameInput()
        // The presses that opened the menu are spent (v2.1.27):
        // the Start/Select held flags clear here, so a release
        // the menu is about to swallow can never leave one set
        // — the stuck flag that later let Start ALONE reopen
        // the menu as a phantom "chord" (see handleMenuKey).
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
        // Same spent-press rule as openMenu (v2.1.27).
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
     * is recorded first, so the library screen says the game
     * was exited on purpose whatever happens next, then
     * finishPlayer finishes the activity at once — the
     * finish no longer waits on any teardown, so there is
     * nothing left for a posted task or a safety net to
     * rescue. (On device, an exit chosen in the menu once
     * left the player sitting on a black screen — core
     * stopped, activity in front — until a remote Back
     * closed it; the v2.1.27 hardening did not cure it,
     * which is why the finish itself changed shape.) */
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

    /** One save-state file for the current game: in the
     * app's files dir, named from the game's title plus a
     * hash of its full path, so two games with the same title
     * in different folders never share a state. Slot 1
     * (v2.1.27) keeps the original unsuffixed name — the save
     * made before slots existed is slot 1, untouched — and
     * slots 2 to 4 carry a "_slot<n>" suffix. */
    private fun stateFileForSlot(slot: Int): File {
        val dir = File(filesDir, "n64-states").apply { mkdirs() }
        val safe = gameTitle.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_')
            .ifEmpty { "game" }
        val key = Integer.toHexString(gameFilePath.hashCode())
        val suffix = if (slot <= 1) "" else "_slot$slot"
        return File(dir, safe + "_" + key + suffix + ".state")
    }

    /** Runs one menu command. CORE THREAD ONLY — called from
     * the frame loop's menu gate, between frames. The result
     * is text: into the menu's status line while it is open,
     * and onto the library screen afterwards through
     * reportMenuOutcome. A failure is a sentence, never a
     * crash of the loop. */
    private fun executeCoreCommand(cmd: Int) {
        try {
            when (cmd) {
                CMD_SAVE -> {
                    val slot = pendingSlot
                    val bytes = try { nativeSerialize() } catch (e: Throwable) { null }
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
                            try { nativeUnserialize(bytes) } catch (e: Throwable) { false }
                        if (ok) "Loaded the saved game for $gameTitle from slot $slot."
                        else "Could not load the saved game for $gameTitle."
                    }
                    menuCommandDone(text)
                }
                CMD_RESET -> {
                    try { nativeReset() } catch (e: Throwable) { }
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
                // Back to the main list after a slot action
                // (v2.1.27), with the outcome as the status.
                showMainMenuItems()
                setMenuStatus(text)
            }
        }
    }

    /** Persist a menu outcome for the library screen, via
     * MainActivity — the same prefs-backed pattern as the
     * screen report and the audio diag line. */
    private fun reportMenuOutcome(text: String) {
        try { MainActivity.reportN64MenuOutcome(text) } catch (e: Exception) {
            Log.w(TAG, "report menu outcome failed", e)
        }
    }

    // ---------- On-screen touch controls (tablet) ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun touchButtonBackground(pressed: Boolean): GradientDrawable {
        val d = GradientDrawable()
        d.cornerRadius = dp(9).toFloat()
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
        textSizeSp: Float = 16f,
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
     * layout can be learned by feel. No speech per press.
     * v2.1.10: every button and cluster shrunk by about a quarter
     * and the margins tightened (the v2.1.7 sizes still covered
     * too much of the picture); labels, colours, the pressed flash
     * and every binding are unchanged. */
    private fun addTouchOverlay(root: FrameLayout) {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)) return

        // D-pad, bottom-left: drives the stick AND the D-pad
        // buttons through refreshDpad, exactly like the remote.
        // The tablet is held upright, so the top button feeds the
        // token for game Up (KEYCODE_DPAD_RIGHT in the sideways
        // remote map); the other three follow the same rotation.
        val dpad = RelativeLayout(this)
        dpad.layoutParams = FrameLayout.LayoutParams(dp(176), dp(176),
            Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dp(12)
            bottomMargin = dp(12)
        }
        val dpadUp = touchButton("▲", "D-pad up") { down ->
            if (down) touchDpadHeld.add(KeyEvent.KEYCODE_DPAD_RIGHT)
            else touchDpadHeld.remove(KeyEvent.KEYCODE_DPAD_RIGHT)
            refreshDpad()
        }
        dpadUp.layoutParams = RelativeLayout.LayoutParams(dp(54), dp(54)).apply {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_TOP)
        }
        val dpadDown = touchButton("▼", "D-pad down") { down ->
            if (down) touchDpadHeld.add(KeyEvent.KEYCODE_DPAD_LEFT)
            else touchDpadHeld.remove(KeyEvent.KEYCODE_DPAD_LEFT)
            refreshDpad()
        }
        dpadDown.layoutParams = RelativeLayout.LayoutParams(dp(54), dp(54)).apply {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
        }
        val dpadLeft = touchButton("◀", "D-pad left") { down ->
            if (down) touchDpadHeld.add(KeyEvent.KEYCODE_DPAD_UP)
            else touchDpadHeld.remove(KeyEvent.KEYCODE_DPAD_UP)
            refreshDpad()
        }
        dpadLeft.layoutParams = RelativeLayout.LayoutParams(dp(54), dp(54)).apply {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_START)
        }
        val dpadRight = touchButton("▶", "D-pad right") { down ->
            if (down) touchDpadHeld.add(KeyEvent.KEYCODE_DPAD_DOWN)
            else touchDpadHeld.remove(KeyEvent.KEYCODE_DPAD_DOWN)
            refreshDpad()
        }
        dpadRight.layoutParams = RelativeLayout.LayoutParams(dp(54), dp(54)).apply {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_END)
        }
        dpad.addView(dpadUp)
        dpad.addView(dpadDown)
        dpad.addView(dpadLeft)
        dpad.addView(dpadRight)
        root.addView(dpad)

        // C buttons, bottom-right above the A/B row: a small
        // cross. Each feeds its C button id and the right stick
        // (analog 1) through refreshTouchC, like the remote's
        // Back-held D-pad.
        val cpad = RelativeLayout(this)
        cpad.layoutParams = FrameLayout.LayoutParams(dp(132), dp(132),
            Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(12)
            bottomMargin = dp(78)
        }
        val cUp = touchButton("▲", "C up", 13f) { down ->
            if (down) touchCHeld.add(JP_X) else touchCHeld.remove(JP_X)
            refreshTouchC()
        }
        cUp.layoutParams = RelativeLayout.LayoutParams(dp(36), dp(36)).apply {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_TOP)
        }
        val cDown = touchButton("▼", "C down", 13f) { down ->
            if (down) touchCHeld.add(JP_A) else touchCHeld.remove(JP_A)
            refreshTouchC()
        }
        cDown.layoutParams = RelativeLayout.LayoutParams(dp(36), dp(36)).apply {
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
        }
        val cLeft = touchButton("◀", "C left", 13f) { down ->
            if (down) touchCHeld.add(JP_L) else touchCHeld.remove(JP_L)
            refreshTouchC()
        }
        cLeft.layoutParams = RelativeLayout.LayoutParams(dp(36), dp(36)).apply {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_START)
        }
        val cRight = touchButton("▶", "C right", 13f) { down ->
            if (down) touchCHeld.add(JP_R) else touchCHeld.remove(JP_R)
            refreshTouchC()
        }
        cRight.layoutParams = RelativeLayout.LayoutParams(dp(36), dp(36)).apply {
            addRule(RelativeLayout.CENTER_VERTICAL)
            addRule(RelativeLayout.ALIGN_PARENT_END)
        }
        cpad.addView(cUp)
        cpad.addView(cDown)
        cpad.addView(cLeft)
        cpad.addView(cRight)
        root.addView(cpad)

        // A / B, bottom-right: B left, A right (A is the big one).
        val abRow = LinearLayout(this)
        abRow.orientation = LinearLayout.HORIZONTAL
        abRow.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(12)
            bottomMargin = dp(12)
        }
        val bBtn = touchButton("B", "B button") { down -> nativeSetButton(JP_Y, down) }
        bBtn.layoutParams = LinearLayout.LayoutParams(dp(54), dp(54)).apply {
            rightMargin = dp(8)
        }
        val aBtn = touchButton("A", "A button") { down -> nativeSetButton(JP_B, down) }
        aBtn.layoutParams = LinearLayout.LayoutParams(dp(66), dp(54))
        abRow.addView(bBtn)
        abRow.addView(aBtn)
        root.addView(abRow)

        // Start, bottom-centre.
        val startBtn = touchButton("Start", "Start button", 13f) { down ->
            nativeSetButton(JP_START, down)
        }
        startBtn.layoutParams = FrameLayout.LayoutParams(dp(54), dp(36),
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(12)
        }
        root.addView(startBtn)

        // Shoulders across the top: L left, Z centre, R right.
        val lBtn = touchButton("L", "L button", 13f) { down ->
            nativeSetButton(JP_SELECT, down)
        }
        lBtn.layoutParams = FrameLayout.LayoutParams(dp(72), dp(36),
            Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(12)
            topMargin = dp(12)
        }
        root.addView(lBtn)
        val zBtn = touchButton("Z", "Z button", 13f) { down ->
            nativeSetButton(JP_L2, down)
        }
        zBtn.layoutParams = FrameLayout.LayoutParams(dp(72), dp(36),
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(12)
        }
        root.addView(zBtn)
        val rBtn = touchButton("R", "R button", 13f) { down ->
            nativeSetButton(JP_R2, down)
        }
        rBtn.layoutParams = FrameLayout.LayoutParams(dp(72), dp(36),
            Gravity.TOP or Gravity.END).apply {
            rightMargin = dp(12)
            topMargin = dp(12)
        }
        root.addView(rBtn)
    }

    /* The route that first asked for the finish (v2.1.28) —
     * "menu Exit", "remote Back hold", "watchdog", "delayed
     * finish", or "system" when onDestroy is the first
     * caller — kept for the exit trace line onDestroy
     * writes. */
    @Volatile private var exitRoute = "system"

    /** Finish the player (v2.1.28, restructured). Up to
     * v2.1.27 this method did its teardown FIRST, on the
     * calling (main) thread — joining the core thread and
     * stopping the audio drain — and called finish() only
     * as its last act, so every wait in teardown was a wait
     * to leave; and the v2.1.27 safety net, posted to the
     * same main handler, could never run while the main
     * thread sat inside this method. The order is now
     * reversed: the cheap bookkeeping below runs, finish()
     * is called at once, and the teardown moves to
     * teardownPlayer() on a background thread. The main
     * thread never joins the core thread again, so the exit
     * cannot stall behind it; the process outlives the
     * activity, and the core thread the teardown joins is
     * stopped by the closed/running flags set here, so
     * nothing can resurrect the activity. */
    private fun finishPlayer(route: String = "player") {
        if (closed.getAndSet(true)) { finish(); return }
        exitRoute = route
        try { MainActivity.reportExitTrace("Nintendo 64 player ($gameTitle): finish started, route $route.") } catch (e: Exception) { }
        // In-game menu (v2.1.23): unpark the core thread first,
        // so the teardown thread's join is prompt even if the
        // menu is open.
        menuOpen = false
        synchronized(pauseLock) { pauseLock.notifyAll() }
        // Screen measurement (v2.1.14): persist this launch's
        // screen report before anything is torn down — but only
        // if the game actually ran, so a failed launch cannot
        // overwrite a good report with zeros.
        if (running.get()) reportScreenReport()
        mainHandler.removeCallbacks(finishPlayerRunnable)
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
        td.name = "lynxos-n64-teardown"
        td.start()
        finish()
    }

    /** The teardown half of the exit (v2.1.28): the bounded
     * core-thread join and the audio stop/release
     * finishPlayer used to do on the calling thread, in the
     * same order and with the same bounds, now on a
     * background thread where the wait holds nothing up.
     * The core thread is stopped by the closed/running
     * flags finishPlayer set before starting this thread,
     * so the join always ends; if the process dies first,
     * nothing here is owed. */
    private fun teardownPlayer() {
        val ct = coreThread
        if (ct != null && Thread.currentThread() !== ct) {
            try {
                ct.join(1000)
            } catch (e: Exception) {
            }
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
        try { MainActivity.reportExitTrace("Nintendo 64 player ($gameTitle): teardown finished.") } catch (e: Exception) { }
    }

    override fun onDestroy() {
        finishPlayer()
        try { MainActivity.reportExitTrace("Nintendo 64 player ($gameTitle): onDestroy ran, route $exitRoute.") } catch (e: Exception) { }
        super.onDestroy()
    }

    // Back is a game button (Z) here, handled in dispatchKeyEvent.
    // Never let the system finish this Activity on a Back tap.
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
    }
}
