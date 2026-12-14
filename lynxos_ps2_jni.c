/*
 * Lynxos Retro — native PlayStation 2 player bridge (v2.0.0).
 *
 * A minimal libretro frontend in plain C11: it dlopens the prebuilt
 * Play! libretro core (play_libretro_android.so), drives it on ONE
 * thread, and presents its OpenGL output to the Activity's
 * SurfaceView through EGL. No pixels ever cross JNI on the video
 * path. Up to v2.0.5 the core rendered straight into the window
 * surface's default framebuffer and the bridge only swapped
 * buffers; v2.0.6 gives the core a frontend-owned framebuffer at
 * its own frame size (the libretro contract's model) and blits
 * that to the window, scaled to fit — see the v2.0.6 note below.
 * This is the N64 bridge's architecture (lynxos_n64_jni.c) carried
 * over for Play!, which — like the N64 GL cores — renders ONLY
 * through RETRO_ENVIRONMENT_SET_HW_RENDER and has no software
 * fallback, so the libretro-kmp player cannot run it.
 *
 * Play! core facts (verified against the core's own source,
 * jpd002/Play- Source/ui_libretro/main_libretro.cpp, 2026-12-13):
 * need_fullpath = true (it streams the disc image from the path
 * itself — nativeLoadGame must NOT read a multi-GB ISO into
 * memory); it asks for RETRO_HW_CONTEXT_OPENGLES3 version 3.2 with
 * depth = true and bottom_left_origin = true; bootability is
 * decided by the game file's EXTENSION (.elf executable, or a disc
 * image .iso/.cso/.isz/.cue/.chd), which is why the Activity hands
 * over a path with a real extension; audio uses the batch callback
 * only; core options are the legacy retro_variable set
 * (play_res_multi, play_presentation_mode, play_bilinear_filtering)
 * read through GET_VARIABLE.
 *
 * The libretro API subset below is copied from libretro.h (RetroArch
 * master, checked 2026-11-27). Two values are easy to get wrong, so
 * they are spelled out: RETRO_ENVIRONMENT_SET_MEMORY_MAPS and
 * RETRO_ENVIRONMENT_GET_AUDIO_VIDEO_ENABLE carry the EXPERIMENTAL bit
 * (36 | 0x10000 and 47 | 0x10000), and in struct
 * retro_hw_render_callback the context_reset callback comes SECOND
 * (before get_current_framebuffer), with context_destroy after
 * cache_context.
 *
 * Threading: exactly one thread (the Kotlin core thread) ever calls
 * retro_run or any GL function. Surface changes arrive on the main
 * thread and are only ever flags; the core thread does the actual
 * EGL teardown/recreation. When the surface is gone the game pauses
 * (no retro_run, no audio) instead of running blind.
 *
 * If any hardware-render step fails, the load fails with a plain
 * reason in nativeGetLastError() and the Activity speaks it — never
 * a silent black screen. Play! has no software renderer to fall
 * back to at all, so a failed GL handshake is a failed load, full
 * stop.
 *
 * v2.0.1 — the core-load SIGABRT fix. The v2.0.0 first test died
 * with signal 6 during the "loading the PlayStation 2 game core"
 * stage, i.e. inside nativeLoadCore, before the game file was ever
 * touched (the same .iso runs fine in another emulator). Reading
 * the core's own source showed why: the Play! libretro core NEVER
 * calls GET_SYSTEM_DIRECTORY / GET_SAVE_DIRECTORY — the two dirs
 * this bridge hands it go unused. Everything the core reads and
 * writes (config.xml, memory cards, save states, logs) lives under
 * its AppConfig base path, "<files dir>/Play Data Files", and on
 * Android retro_init sets that files dir from the process
 * environment: SetFilesDirPath(getenv("EXTERNAL_STORAGE")) — the
 * SHARED storage root, /storage/emulated/0. The CPS2VM constructor
 * (called from retro_init) then creates its whole vfs tree
 * (vfs/rom0, vfs/host, vfs/mc0, vfs/mc1, vfs/hdd, arcaderoms,
 * states/) under that base path. This app holds no shared-storage
 * write access (targetSdk 34, scoped storage), so those creates
 * fail; the core's filesystem layer throws, nothing in retro_init
 * catches it, and the C++ runtime aborts the process — SIGABRT,
 * exactly as reported. (RetroArch never hits this because it holds
 * all-files access; the standalone Play! app never hits it because
 * it points the files dir at its own app-private path from Java.)
 * The fix is in nativeLoadCore, before retro_init: setenv
 * EXTERNAL_STORAGE to the app-private system dir the Activity
 * passes in, and pre-create the core's directory tree there, so
 * every create the core attempts already exists or succeeds.
 *
 * v2.0.2 — the second landmine behind the first. The v2.0.1 retest
 * still died inside retro_init ("Last graphics step: core
 * starting"), with the env redirect verifiably in place. This time
 * the shipped core binary itself was disassembled (buildbot
 * arm64-v8a play_libretro_android.so, BuildID 800513da...). Two
 * facts fall out of it:
 *  (1) getenv("EXTERNAL_STORAGE") has exactly ONE call site in
 *      the whole binary — the first line of retro_init — so the
 *      v2.0.1 setenv, which runs before retro_init, IS seen. The
 *      env theory was right but not sufficient.
 *  (2) CPS2VM::Initialize() (called from retro_init) spawns the
 *      VM thread, and that thread (CPS2VM::EmuThread) calls
 *      Framework::CJavaVM::AttachCurrentThread unconditionally.
 *      AttachCurrentThread dereferences CJavaVM::m_vm with no
 *      null check. Nothing in the core ever sets m_vm: the
 *      exported CJavaVM::SetJavaVM has ZERO call sites in the
 *      binary and the core exports no JNI_OnLoad. The standalone
 *      Play! app sets the VM from its own JNI layer at startup;
 *      a libretro host that doesn't do the same leaves m_vm null,
 *      and the VM thread dies dereferencing it while the calling
 *      thread is still inside retro_init — same banner, same
 *      stage. The fix below mirrors the standalone app: after
 *      dlopen, hand the core our JavaVM through its own exported
 *      SetJavaVM entry point, before retro_init runs.
 *
 * v2.0.3 — the post-init SIGSEGV. The v2.0.2 retest got past core
 * load (both init landmines cleared) and died with signal 11
 * inside the core, on the game-load / graphics-startup path. The
 * whole post-init path was audited against the SHIPPED binary
 * (disassembly) and the core's source, with these results:
 *  (a) Deferred context_reset is contract-clean: retro_load_game
 *      in the binary touches no GL and never calls
 *      get_current_framebuffer after SET_HW_RENDER (its remaining
 *      calls are SET_HW_SHARED_CONTEXT and SET_VARIABLES), and
 *      retro_context_reset does exactly CreateGSHandler-or-Reset.
 *      Our order — context created inside SET_HW_RENDER,
 *      context_reset right after retro_load_game returns — is
 *      RetroArch's order.
 *  (b) get_proc_address completeness is moot for this core: it
 *      links libGLESv3 DIRECTLY (DT_NEEDED) and imports all 70 of
 *      its GL functions through the PLT; the only HW-render
 *      callback it ever invokes is get_current_framebuffer (in
 *      GS InitializeImpl and FlipImpl, both null-checked). The
 *      pre-warm lists were still completed to the core's full
 *      import set, so any future driver gap fails cleanly.
 *  (c) The HW-render struct the binary fills in matches what we
 *      honour: OPENGLES3, version 3.2, depth=true, stencil=false,
 *      bottom_left_origin=true, cache_context=false; our ES 3
 *      context (Mali serves 3.2 for a version-3 request), depth-24
 *      config and written-back callbacks are all as asked.
 *  (d) The disc path is a stable app-private file (extract-once
 *      cache copy), verified non-empty before the path-only
 *      fullpath load; nothing deletes it during play.
 *  (e) The core's sound handler (CSH_LibreAudio) is a trivially
 *      safe buffered callback, driven from retro_run.
 * What IS different from RetroArch, and remains as the prime
 * suspect: the thread all of this runs on. Our core thread was a
 * default-stack Java thread (~1 MB); RetroArch runs this core on
 * a large-stack thread. GS creation compiles the core's shaders
 * and the first retro_run performs the VM reset + disc boot plus
 * a full frame of queued GS command execution, all on that one
 * thread — a stack overflow there is a SIGSEGV inside the core
 * with the faulting library reading exactly as reported. The
 * Activity now creates the core thread with an 8 MB stack.
 * Diagnostics hardened in the same build so a repeat can be
 * named, not guessed at: the crash recorder writes the faulting
 * PC resolved to library+offset (new "pc" line), breadcrumbs
 * cover the run phase ("game starting" / "game running"), and
 * MainActivity speaks ONE combined report — signal, load stage,
 * last step, crash location — instead of the bare signal line.
 *
 * v2.0.6 — the picture sat small in the bottom-left corner. The
 * v2.0.5 end-to-end test proved the engine, memory cards and input
 * all work (Brunswick Pro Bowling booted to its own save prompt),
 * but the frame came out UNSCALED at the core's internal size,
 * anchored at the GL origin of a much bigger window. The cause is
 * the presentation model, and it is ours, not the core's: the
 * libretro contract has the core render into a FRONTEND-OWNED
 * framebuffer sized to the core's frame (get_current_framebuffer),
 * and the frontend stretches that to the window. Play! presents
 * its display quad for exactly the frame size it reports through
 * video_cb — given framebuffer 0 (our whole window) it still drew
 * a frame-sized picture at (0,0), because a libretro core is never
 * told the window size. The N64 bridge's identical shortcut worked
 * only because the Mupen/GlideN64 cores scale their output to the
 * window viewport themselves; Play! does not, and per the contract
 * it should not have to. The fix follows the contract: the bridge
 * owns an FBO (colour texture + the depth/stencil the core asked
 * for in SET_HW_RENDER), hands its id out from
 * get_current_framebuffer, and after each retro_run blits the
 * frame the core reported into the window with glBlitFramebuffer,
 * fit-centre letterboxed from the CURRENT window size and the
 * core's reported aspect, recomputed every frame. The FBO id is
 * stable for the life of a GL context (the core reads it in GS
 * InitializeImpl and may cache it); only its storage grows, once,
 * if a frame ever exceeds the allocation. The Activity is
 * landscape now and its SurfaceView is full-screen — the letterbox
 * lives in the blit, not in view sizing. If the FBO cannot be
 * created (or the context is ES2), the bridge falls back to the
 * old direct-to-window path: small picture, but a picture.
 */

#define _POSIX_C_SOURCE 200809L
/* v2.0.11: sched_setaffinity / CPU_SET for the fast-core pin
   below live behind _GNU_SOURCE in bionic's <sched.h>. */
#define _GNU_SOURCE
/* v2.0.4: 64-bit file offsets even on 32-bit Android (the TV) —
   a PS2 DVD image is commonly over 2 GiB, and a 32-bit ftell()
   overflows negative on one, which the load probe below would
   report as "The game file could not be read." for a file that
   is perfectly readable. Our probe, our bug. */
#define _FILE_OFFSET_BITS 64

#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>
#include <unwind.h>

#define LOG_TAG "LynxosPS2"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* ---------- libretro API subset (from libretro.h) ---------- */

typedef void (*retro_proc_address_t)(void);
typedef retro_proc_address_t (*retro_hw_get_proc_address_t)(const char *sym);
typedef uintptr_t (*retro_hw_get_current_framebuffer_t)(void);
typedef void (*retro_hw_context_reset_t)(void);
typedef bool (*retro_environment_t)(unsigned cmd, void *data);
typedef void (*retro_video_refresh_t)(const void *data, unsigned width,
                                      unsigned height, size_t pitch);
typedef void (*retro_audio_sample_t)(int16_t left, int16_t right);
typedef size_t (*retro_audio_sample_batch_t)(const int16_t *data, size_t frames);
typedef void (*retro_input_poll_t)(void);
typedef int16_t (*retro_input_state_t)(unsigned port, unsigned device,
                                       unsigned index, unsigned id);
typedef void (*retro_log_printf_t)(int level, const char *fmt, ...);

enum retro_hw_context_type {
    RETRO_HW_CONTEXT_NONE = 0,
    RETRO_HW_CONTEXT_OPENGL = 1,
    RETRO_HW_CONTEXT_OPENGLES2 = 2,
    RETRO_HW_CONTEXT_OPENGL_CORE = 3,
    RETRO_HW_CONTEXT_OPENGLES3 = 4,
    RETRO_HW_CONTEXT_OPENGLES_VERSION = 5,
    RETRO_HW_CONTEXT_VULKAN = 6,
    RETRO_HW_CONTEXT_DIRECT3D = 7
};

struct retro_hw_render_callback {
    enum retro_hw_context_type context_type;
    retro_hw_context_reset_t context_reset;
    retro_hw_get_current_framebuffer_t get_current_framebuffer;
    retro_hw_get_proc_address_t get_proc_address;
    bool depth;
    bool stencil;
    bool bottom_left_origin;
    unsigned version_major;
    unsigned version_minor;
    bool cache_context;
    retro_hw_context_reset_t context_destroy;
    bool debug_context;
};

struct retro_variable {
    const char *key;
    const char *value;
};

struct retro_log_callback {
    retro_log_printf_t log;
};

struct retro_message {
    const char *msg;
    unsigned frames;
};

struct retro_game_geometry {
    unsigned base_width;
    unsigned base_height;
    unsigned max_width;
    unsigned max_height;
    float aspect_ratio;
};

struct retro_system_timing {
    double fps;
    double sample_rate;
};

struct retro_system_av_info {
    struct retro_game_geometry geometry;
    struct retro_system_timing timing;
};

struct retro_game_info {
    const char *path;
    const void *data;
    size_t size;
    const char *meta;
};

struct retro_system_info {
    const char *library_name;
    const char *library_version;
    const char *valid_extensions;
    bool need_fullpath;
    bool block_extract;
};

#define RETRO_ENVIRONMENT_EXPERIMENTAL 0x10000u
#define LR_ENV_GET_CAN_DUPE 3
#define LR_ENV_SET_MESSAGE 6
#define LR_ENV_SHUTDOWN 7
#define LR_ENV_SET_PERFORMANCE_LEVEL 8
#define LR_ENV_GET_SYSTEM_DIRECTORY 9
#define LR_ENV_SET_PIXEL_FORMAT 10
#define LR_ENV_SET_INPUT_DESCRIPTORS 11
#define LR_ENV_SET_HW_RENDER 14
#define LR_ENV_GET_VARIABLE 15
#define LR_ENV_SET_VARIABLES 16
#define LR_ENV_GET_VARIABLE_UPDATE 17
#define LR_ENV_SET_SUPPORT_NO_GAME 18
#define LR_ENV_GET_LOG_INTERFACE 27
#define LR_ENV_GET_SAVE_DIRECTORY 31
#define LR_ENV_SET_SYSTEM_AV_INFO 32
#define LR_ENV_SET_CONTROLLER_INFO 35
#define LR_ENV_SET_MEMORY_MAPS (36 | RETRO_ENVIRONMENT_EXPERIMENTAL)
#define LR_ENV_SET_GEOMETRY 37
#define LR_ENV_GET_LANGUAGE 39
#define LR_ENV_SET_SERIALIZATION_QUIRKS 44
#define LR_ENV_GET_AUDIO_VIDEO_ENABLE (47 | RETRO_ENVIRONMENT_EXPERIMENTAL)
#define LR_ENV_GET_CORE_OPTIONS_VERSION 52
#define LR_ENV_SET_CORE_OPTIONS_DISPLAY 55
#define LR_ENV_GET_PREFERRED_HW_RENDER 56
#define LR_ENV_GET_JIT_CAPABLE 74

#define LR_DEVICE_JOYPAD 1
#define LR_DEVICE_ANALOG 5
#define LR_ANALOG_LEFT 0
#define LR_ANALOG_RIGHT 1
#define LR_ANALOG_X 0
#define LR_ANALOG_Y 1
#define LR_MEMORY_SAVE_RAM 0
#define LR_HW_FRAME_BUFFER_VALID ((void *)-1)

/* RetroPad button ids (same numbering as libretro-kmp's JoypadButton). */
#define JP_B 0
#define JP_Y 1
#define JP_SELECT 2
#define JP_START 3
#define JP_UP 4
#define JP_DOWN 5
#define JP_LEFT 6
#define JP_RIGHT 7
#define JP_A 8
#define JP_X 9
#define JP_L 10
#define JP_R 11
#define JP_L2 12
#define JP_R2 13

/* ---------- state ---------- */

static char g_last_error[512] = "";
static char g_system_dir[PATH_MAX] = "";
static char g_save_dir[PATH_MAX] = "";
static char g_game_path[PATH_MAX] = "";
static void *g_game_data = NULL;   /* ROM bytes: kept until nativeClose (libretro contract) */
static size_t g_game_size = 0;
static char g_title[256] = "";
/* Last bridge step, kept in C as well as SharedPreferences (v1.4.9):
 * the crash handler can only read plain memory, never call into Java. */
static char g_last_bridge_step[128] = "";

static void set_error(const char *msg) {
    snprintf(g_last_error, sizeof g_last_error, "%s", msg ? msg : "Unknown error.");
    LOGE("%s", g_last_error);
}

/* v2.0.5: plain words for an open failure, from errno. Until now
 * the load probe collapsed every failure — permission refused
 * (EACCES: a raw shared-storage path this app may not open under
 * scoped storage), file not there (ENOENT), a dead link (ELOOP) —
 * into the one string "The game file could not be read.", which
 * reads like an indictment of the game. The games are proven good;
 * what fails is OUR presentation of the file, and the report the
 * user hears and copies must say which way it failed. The numeric
 * errno rides along in parentheses for diagnosis. */
static const char *open_errno_words(int e) {
    switch (e) {
        case EACCES:
        case EPERM:
            return "the app was not allowed to open the file where it tried";
        case ENOENT:
        case ENOTDIR:
            return "the file was not at the place the app expected";
        case ELOOP:
            return "the link to the file could not be followed";
        case EIO:
            return "the device reported an error while reading the file";
        case ENOMEM:
            return "the device ran out of memory";
        case EMFILE:
        case ENFILE:
            return "the app ran out of room to open files";
        default:
            return "the system would not open it";
    }
}

static void set_open_error(const char *path, int open_errno) {
    char errbuf[320];
    LOGE("game open failed: %s (errno %d: %s)", path, open_errno, strerror(open_errno));
    snprintf(errbuf, sizeof errbuf, "The game file could not be read: %s (system error %d).",
             open_errno_words(open_errno), open_errno);
    set_error(errbuf);
}

/* Core entry points (dlsym'd in nativeLoadCore). */
static unsigned (*g_retro_api_version)(void);
static void (*g_retro_set_environment)(retro_environment_t);
static void (*g_retro_set_video_refresh)(retro_video_refresh_t);
static void (*g_retro_set_audio_sample)(retro_audio_sample_t);
static void (*g_retro_set_audio_sample_batch)(retro_audio_sample_batch_t);
static void (*g_retro_set_input_poll)(retro_input_poll_t);
static void (*g_retro_set_input_state)(retro_input_state_t);
static void (*g_retro_init)(void);
static void (*g_retro_deinit)(void);
static void (*g_retro_get_system_info)(struct retro_system_info *info);
static void (*g_retro_get_system_av_info)(struct retro_system_av_info *info);
static void (*g_retro_set_controller_port_device)(unsigned port, unsigned device);
static void (*g_retro_reset)(void);
static void (*g_retro_run)(void);
static bool (*g_retro_load_game)(const struct retro_game_info *game);
static void (*g_retro_unload_game)(void);
static void *(*g_retro_get_memory_data)(unsigned id);
static size_t (*g_retro_get_memory_size)(unsigned id);

static void *g_core_handle;
static bool g_core_loaded;
/* From retro_get_system_info at core load: Play! declares
 * need_fullpath=true, so nativeLoadGame passes the path only and
 * never reads the (possibly 4+ GB) disc image into memory. */
static bool g_need_fullpath;
static bool g_game_loaded;
static bool g_closed;
static bool g_shutdown;
static struct retro_system_av_info g_av;

/* Core options set from Kotlin before loadGame (load-time only). */
#define MAX_OPTIONS 32
static struct {
    char *key;
    char *value;
} g_options[MAX_OPTIONS];
static int g_option_count;

static const char *find_option(const char *key) {
    for (int i = 0; i < g_option_count; i++) {
        if (strcmp(g_options[i].key, key) == 0) return g_options[i].value;
    }
    return NULL;
}

/* Input state, written from Kotlin on key events, read on the core
 * thread inside retro_run. Aligned 16-bit reads/writes are atomic on
 * ARM64, so no lock is needed for these. */
static volatile int16_t g_pad[16];
static volatile int16_t g_analog_lx, g_analog_ly, g_analog_rx, g_analog_ry;
static int g_input_log_count;

/* EGL state. Only the core thread touches EGL objects; the mutex
 * serialises the surface flags the main thread sets. */
static ANativeWindow *g_window;
static ANativeWindow *g_pending_window;
static volatile int g_surface_lost;
static volatile int g_surface_new;
static EGLDisplay g_display = EGL_NO_DISPLAY;
static EGLSurface g_surface = EGL_NO_SURFACE;
static EGLContext g_context = EGL_NO_CONTEXT;
static pthread_mutex_t g_gl_mutex = PTHREAD_MUTEX_INITIALIZER;
static struct retro_hw_render_callback g_hw;
static bool g_hw_active;
/* The context version create_gl_context_locked really created (2 or
 * 3). Declared here (v1.5.0) so the crash handler below can name it
 * — it used to live with prewarm_gl, after the handler. The ES3 set
 * is only checked on a real ES3 context: on an ES2 context those
 * names legitimately resolve to NULL. */
static int g_gl_actual_version = 2;
static int g_hw_gl_version = 2;
/* Deferred context_reset (v1.4.9): context_reset must run AFTER
 * retro_load_game returns, once the core's first_context_reset is
 * set — calling it inside handle_set_hw_render (mid-load, before
 * the ROM is loaded) runs the video plugin's GL init on
 * uninitialized core state and crashes (v1.4.8). handle_set_hw_render
 * only arms this flag; nativeLoadGame fires the reset. */
static bool g_context_reset_pending;

static volatile int g_frame_ready;
static int g_video_cb_count;
static long g_fps_frames;
static long g_fps_second;
/* Video diagnostics for the Kotlin 5 s check: total video callbacks
 * from the core vs frames actually presented with eglSwapBuffers.
 * A running game with callbacks but no presented frames means the
 * screen is not ready; no callbacks at all means the core is not
 * producing video. */
static volatile long g_video_cb_total;
static volatile long g_frames_presented;
/* v2.0.3: set once the first frame of a run is actually presented,
 * so the crash breadcrumb can distinguish "died before/at the
 * first frame" (last step "game starting") from "died while
 * running" (last step "game running"). Reset at every core load. */
static int g_run_step_recorded;

/* Frontend presentation FBO (v2.0.6 — see the header note). The
 * core renders into this framebuffer, never the window; after
 * each retro_run the bridge blits the reported frame into the
 * window, fit-centre. The FBO id is created once per GL context
 * and never changes while that context lives (the core reads it
 * in GS InitializeImpl and may cache it); g_present_w/h are the
 * allocated storage size, g_frame_w/h the size of the latest
 * hardware frame the core reported through video_cb. A frame
 * bigger than the allocation sets g_present_grow; the storage is
 * re-specified (same ids) before the next retro_run. All zero /
 * unset means "no FBO" and the bridge presents directly to the
 * window, as it did up to v2.0.5. */
static GLuint g_present_fbo;
static GLuint g_present_tex;
static GLuint g_present_depth;
static int g_present_w;
static int g_present_h;
static unsigned g_frame_w;
static unsigned g_frame_h;
static int g_present_grow;

/* Audio upcall back into Kotlin. The core thread is a Java thread, so
 * GetEnv normally succeeds; the attach path covers a core-spawned
 * thread, and the TLS destructor detaches only threads we attached. */
static JavaVM *g_vm;
static jobject g_activity_global;
static jmethodID g_on_audio_batch;
static jmethodID g_on_bridge_step;
static pthread_key_t g_jni_key;
static int g_jni_key_created;

static void jni_detach(void *v) {
    (void)v;
    if (g_vm) (*g_vm)->DetachCurrentThread(g_vm);
}

static JNIEnv *get_jni_env(void) {
    JNIEnv *env = NULL;
    if (!g_vm) return NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) return env;
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return NULL;
    if (g_jni_key_created) pthread_setspecific(g_jni_key, (void *)1);
    return env;
}

static void log_egl(const char *where) {
    EGLint err = eglGetError();
    if (err != EGL_SUCCESS) LOGE("EGL %s: error 0x%x", where, err);
}

/* ---------- libretro callbacks ---------- */

static void core_log(int level, const char *fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    int prio = ANDROID_LOG_INFO;
    if (level == 0) prio = ANDROID_LOG_DEBUG;
    else if (level == 2) prio = ANDROID_LOG_WARN;
    else if (level >= 3) prio = ANDROID_LOG_ERROR;
    __android_log_print(prio, LOG_TAG, "core: %s", buf);
}

static void video_cb(const void *data, unsigned width, unsigned height, size_t pitch) {
    (void)pitch;
    if (g_video_cb_count < 5) {
        g_video_cb_count++;
        LOGI("video_cb #%d: data=%p %ux%u", g_video_cb_count, data, width, height);
    }
    g_video_cb_total++;
    if (data == LR_HW_FRAME_BUFFER_VALID) {
        /* v2.0.6: remember the frame's size — it is the blit's
         * source rectangle in the presentation FBO, and a frame
         * bigger than the FBO's storage flags a grow before the
         * next retro_run (storage is re-specified, ids kept). */
        if (width > 0 && height > 0) {
            g_frame_w = width;
            g_frame_h = height;
            if (g_present_fbo &&
                (width > (unsigned)g_present_w || height > (unsigned)g_present_h))
                g_present_grow = 1;
        }
        g_frame_ready = 1;
    } else if (data == NULL) {
        /* Duplicated frame: skip the present. */
    } else {
        /* A real software frame (Angrylion only — not used in M1).
         * Never dereference it here; the HW path never copies pixels. */
    }
}

static void audio_sample_cb(int16_t left, int16_t right) {
    (void)left;
    (void)right;
    /* The Play! core uses the batch callback only (its sound
     * handler never calls the single-sample callback); single
     * samples are ignored. */
}

static size_t audio_batch_cb(const int16_t *data, size_t frames) {
    if (!data || frames == 0) return 0;
    if (!g_activity_global || !g_on_audio_batch) return frames;
    JNIEnv *env = get_jni_env();
    if (!env) return frames;
    jshortArray arr = (*env)->NewShortArray(env, (jsize)(frames * 2));
    if (!arr) return frames;
    (*env)->SetShortArrayRegion(env, arr, 0, (jsize)(frames * 2), (const jshort *)data);
    (*env)->CallVoidMethod(env, g_activity_global, g_on_audio_batch, arr, (jint)frames);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, arr);
    return frames;
}

/* Bridge-step breadcrumb (v1.4.7): record the last graphics-setup
 * step in SharedPreferences via the activity, so a native crash
 * inside the core's GL init still leaves a durable trace naming the
 * step it died in. Called from handle_set_hw_render /
 * create_gl_context_locked, i.e. on the core thread during
 * retro_load_game — before any Java code could report anything. The
 * write uses commit() (in onBridgeStep) because the crash can land
 * milliseconds after the write. */
static void record_bridge_step(const char *step) {
    LOGI("bridge step: %s", step);
    /* Keep a C-side copy too: the crash handler (v1.4.9) can only
     * read plain memory, never call into Java. */
    if (step) snprintf(g_last_bridge_step, sizeof g_last_bridge_step, "%s", step);
    if (!g_activity_global || !g_on_bridge_step) return;
    JNIEnv *env = get_jni_env();
    if (!env) return;
    jstring jstep = (*env)->NewStringUTF(env, step);
    if (!jstep) return;
    (*env)->CallVoidMethod(env, g_activity_global, g_on_bridge_step, jstep);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, jstep);
}

/* ---------- native crash recorder (v1.4.9) ----------
 *
 * A native crash (SIGSEGV in a core) kills the whole process, so no
 * Java code can report it — the v1.4.7/1.4.8 silent deaths. A signal
 * handler writes the crash spot to filesDir/ps2-crash.txt, and
 * MainActivity reads it on the next launch and reports it. The
 * handler uses ONLY async-signal-safe calls plus write(). The file
 * is opened inside the handler, on the crash (open() is not
 * signal-safe, but neither is the _Unwind_Backtrace below — the
 * same pragmatic choice as v1.4.9). The backtrace uses
 * _Unwind_Backtrace into a fixed static buffer — not strictly
 * async-signal-safe, but the standard pragmatic choice; it never
 * allocates on the common path. Library load bases are captured at
 * init by parsing /proc/self/maps, so the handler only subtracts.
 * The file is NOT opened at init (v1.4.11): the old code truncated
 * it on every launch, so testing one game wiped the previous crash
 * record before anyone read it. A record now survives launches
 * until a new crash replaces it. After recording, the handler
 * restores the default disposition and re-raises, so the process
 * still dies normally (Android writes its tombstone too). */

#define CRASH_MAX_FRAMES 32
/* 7 named libs + vdso (v1.4.13: libc.so added; vdso recorded
 * separately, not via the names array). */
#define CRASH_MAX_LIBS 8
static int g_crash_fd = -1;
static char g_crash_path[PATH_MAX] = "";
static char g_crash_core[64] = "";
static volatile sig_atomic_t g_crash_handling = 0;
static struct {
    const char *name;
    uintptr_t start;
    uintptr_t end;
} g_crash_libs[CRASH_MAX_LIBS];
static int g_crash_lib_count = 0;

/* Write a string with write() only — safe inside a signal handler. */
static void crash_write_str(const char *s) {
    if (g_crash_fd < 0 || !s) return;
    size_t n = 0;
    while (s[n]) n++;
    while (n > 0) {
        ssize_t w = write(g_crash_fd, s, n);
        if (w <= 0) return;
        s += w;
        n -= (size_t)w;
    }
}

/* Write a small integer in decimal, with no libc formatting (snprintf
 * is not async-signal-safe). */
static void crash_write_dec(int v) {
    if (v == 0) { crash_write_str("0"); return; }
    if (v < 0) { crash_write_str("-"); v = -v; }
    char rev[12];
    int n = 0;
    while (v > 0 && n < 12) { rev[n++] = (char)('0' + (v % 10)); v /= 10; }
    char buf[13];
    int i = 0;
    while (n > 0) buf[i++] = rev[--n];
    buf[i] = '\0';
    crash_write_str(buf);
}

/* Write a pointer-sized value in hex ("0x..."), no libc formatting. */
static void crash_write_hex(uintptr_t v) {
    crash_write_str("0x");
    if (v == 0) { crash_write_str("0"); return; }
    char rev[16];
    int n = 0;
    while (v && n < 16) {
        unsigned d = (unsigned)(v & 0xF);
        rev[n++] = (char)(d < 10 ? '0' + d : 'a' + (d - 10));
        v >>= 4;
    }
    char buf[17];
    int i = 0;
    while (n > 0) buf[i++] = rev[--n];
    buf[i] = '\0';
    crash_write_str(buf);
}

struct crash_unwind_state {
    uintptr_t *pcs;
    int count;
    int max;
};

static _Unwind_Reason_Code crash_unwind_cb(struct _Unwind_Context *ctx, void *arg) {
    struct crash_unwind_state *st = (struct crash_unwind_state *)arg;
    if (st->count >= st->max) return _URC_END_OF_STACK;
    uintptr_t ip = (uintptr_t)_Unwind_GetIP(ctx);
    if (ip != 0) st->pcs[st->count++] = ip;
    return _URC_NO_REASON;
}

static void crash_handler(int sig, siginfo_t *info, void *ucontext) {
    /* v2.0.3: the faulting instruction pointer, taken from the
     * signal context. si_addr (the "fault" line) is the DATA
     * address a bad load/store touched — often ~0 — which cannot
     * name the library that crashed. The PC can: resolved against
     * the captured bases it is written as the "pc" line
     * (library+offset), so the report names the faulting library,
     * not just the signal. Reading uc_mcontext here is a plain
     * memory read of the kernel-filled struct — no calls, safe
     * enough for this handler's pragmatic rules. */
    uintptr_t fault_pc = 0;
#if defined(__aarch64__)
    if (ucontext) fault_pc = (uintptr_t)((ucontext_t *)ucontext)->uc_mcontext.pc;
#elif defined(__arm__)
    if (ucontext) fault_pc = (uintptr_t)((ucontext_t *)ucontext)->uc_mcontext.arm_pc;
#endif
    if (g_crash_handling) {
        /* A second signal while recording: die at once, no recursion. */
        signal(sig, SIG_DFL);
        raise(sig);
        _exit(128 + sig);
    }
    g_crash_handling = 1;
    /* Open the file here, on the crash — not at init (v1.4.11):
     * the previous record survives launches until a new crash
     * replaces it. If the open fails the write below is skipped
     * (g_crash_fd stays -1) and the process still dies normally. */
    if (g_crash_fd < 0 && g_crash_path[0]) {
        g_crash_fd = open(g_crash_path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    }
    if (g_crash_fd >= 0) {
        crash_write_str("signal ");
        crash_write_dec(sig);
        crash_write_str("\ncode ");
        crash_write_dec(info ? info->si_code : 0);
        crash_write_str("\nfault ");
        crash_write_hex(info ? (uintptr_t)info->si_addr : 0);
        /* v2.0.3: the faulting library + offset (see above). An
         * unmatched PC is written as a bare address — that itself
         * is diagnostic (anonymous JIT code, or a stack guard
         * page: a stack overflow's PC lands in a named library
         * while its fault address sits at the stack edge). */
        crash_write_str("\npc ");
        if (fault_pc) {
            int pc_found = 0;
            for (int i = 0; i < g_crash_lib_count; i++) {
                if (fault_pc >= g_crash_libs[i].start &&
                    fault_pc < g_crash_libs[i].end) {
                    crash_write_str(g_crash_libs[i].name);
                    crash_write_str("+");
                    crash_write_hex(fault_pc - g_crash_libs[i].start);
                    pc_found = 1;
                    break;
                }
            }
            if (!pc_found) crash_write_hex(fault_pc);
        } else {
            crash_write_str("0x0");
        }
        crash_write_str("\ncore ");
        crash_write_str(g_crash_core[0] ? g_crash_core : "(none)");
        /* v1.5.0 (N64 bridge): name the GLES version actually
           created alongside the core, so a future failure reads
           e.g. "play GLES3". g_hw_active is only true once the
           context exists, so a
           crash before any context was created carries no version
           (rather than a misleading default). Folded into the
           "core" line because MainActivity's crash-summary parser
           displays that line and ignores unknown ones. */
        if (g_hw_active) {
            crash_write_str(" GLES");
            crash_write_dec(g_gl_actual_version);
        }
        crash_write_str("\ntitle ");
        crash_write_str(g_title[0] ? g_title : "(none)");
        crash_write_str("\nstep ");
        crash_write_str(g_last_bridge_step[0] ? g_last_bridge_step : "(none)");
        crash_write_str("\nbases:");
        for (int i = 0; i < g_crash_lib_count; i++) {
            crash_write_str(" ");
            crash_write_str(g_crash_libs[i].name);
            crash_write_str(" ");
            crash_write_hex(g_crash_libs[i].start);
            crash_write_str("-");
            crash_write_hex(g_crash_libs[i].end);
        }
        crash_write_str("\ntrace:\n");
        uintptr_t pcs[CRASH_MAX_FRAMES];
        struct crash_unwind_state st;
        st.pcs = pcs;
        st.count = 0;
        st.max = CRASH_MAX_FRAMES;
        _Unwind_Backtrace(crash_unwind_cb, &st);
        for (int i = 0; i < st.count; i++) {
            uintptr_t pc = pcs[i];
            int found = 0;
            for (int j = 0; j < g_crash_lib_count; j++) {
                if (pc >= g_crash_libs[j].start && pc < g_crash_libs[j].end) {
                    crash_write_str(g_crash_libs[j].name);
                    crash_write_str("+");
                    crash_write_hex(pc - g_crash_libs[j].start);
                    crash_write_str("\n");
                    found = 1;
                    break;
                }
            }
            if (!found) {
                crash_write_hex(pc);
                crash_write_str("\n");
            }
        }
    }
    /* Die normally: restore the default disposition and re-raise so
     * Android still writes its tombstone. */
    signal(sig, SIG_DFL);
    raise(sig);
    _exit(128 + sig);
}

static void crash_install_handlers(void) {
    static int installed = 0;
    if (installed) return;
    installed = 1;
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_sigaction = crash_handler;
    sa.sa_flags = SA_SIGINFO;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGBUS, &sa, NULL);
    sigaction(SIGABRT, &sa, NULL);
    sigaction(SIGFPE, &sa, NULL);
    sigaction(SIGILL, &sa, NULL);
}

/* Capture each .so's load base (lowest mapped address) at init time
 * by parsing /proc/self/maps. Offsets in the crash file are PC minus
 * base, so addr2line resolves them against the shipped .so files.
 * Only the directory of the first sighting of a basename is kept:
 * the same basename could exist in two places (e.g. libEGL in
 * /system and /vendor) and the loaded one is the first mapped. */
static void crash_capture_bases(void) {
    static const char *names[CRASH_MAX_LIBS] = {
        "liblynxos_ps2_jni.so",
        "play_libretro_android.so",
        "libEGL.so",
        "libGLESv3.so",
        "libGLESv2.so",
        "libc.so"
    };
    static char first_dir[CRASH_MAX_LIBS][PATH_MAX];
    g_crash_lib_count = 0;
    FILE *f = fopen("/proc/self/maps", "r");
    if (!f) return;
    char line[1024];
    while (fgets(line, sizeof line, f)) {
        unsigned long start = 0, end = 0;
        if (sscanf(line, "%lx-%lx", &start, &end) != 2) continue;
        /* [vdso] (v1.4.13): its maps line has no '/' path, so the
         * basename scan below would skip it. Record it as "vdso". */
        if (strstr(line, "[vdso]")) {
            int idx = -1;
            for (int j = 0; j < g_crash_lib_count; j++) {
                if (strcmp(g_crash_libs[j].name, "vdso") == 0) { idx = j; break; }
            }
            if (idx < 0) {
                if (g_crash_lib_count >= CRASH_MAX_LIBS) continue;
                idx = g_crash_lib_count++;
                g_crash_libs[idx].name = "vdso";
                g_crash_libs[idx].start = (uintptr_t)start;
                g_crash_libs[idx].end = (uintptr_t)end;
                first_dir[idx][0] = '\0';
            } else {
                if ((uintptr_t)start < g_crash_libs[idx].start) g_crash_libs[idx].start = (uintptr_t)start;
                if ((uintptr_t)end > g_crash_libs[idx].end) g_crash_libs[idx].end = (uintptr_t)end;
            }
            continue;
        }
        char *path = strchr(line, '/');
        if (!path) continue;
        /* Trim the trailing newline for an exact basename match. */
        size_t plen = strlen(path);
        while (plen > 0 && (path[plen - 1] == '\n' || path[plen - 1] == '\r')) path[--plen] = '\0';
        for (int i = 0; i < CRASH_MAX_LIBS; i++) {
            if (!names[i]) continue;
            size_t nl = strlen(names[i]);
            if (plen < nl || strcmp(path + plen - nl, names[i]) != 0) continue;
            /* Directory of this sighting (everything before the name). */
            char dir[PATH_MAX];
            size_t dlen = plen - nl;
            if (dlen >= sizeof dir) dlen = sizeof dir - 1;
            memcpy(dir, path, dlen);
            dir[dlen] = '\0';
            int idx = -1;
            for (int j = 0; j < g_crash_lib_count; j++) {
                if (g_crash_libs[j].name == names[i]) { idx = j; break; }
            }
            if (idx < 0) {
                if (g_crash_lib_count >= CRASH_MAX_LIBS) break;
                idx = g_crash_lib_count++;
                g_crash_libs[idx].name = names[i];
                g_crash_libs[idx].start = (uintptr_t)start;
                g_crash_libs[idx].end = (uintptr_t)end;
                snprintf(first_dir[idx], sizeof first_dir[idx], "%s", dir);
            } else if (strcmp(first_dir[idx], dir) == 0) {
                if ((uintptr_t)start < g_crash_libs[idx].start) g_crash_libs[idx].start = (uintptr_t)start;
                if ((uintptr_t)end > g_crash_libs[idx].end) g_crash_libs[idx].end = (uintptr_t)end;
            }
            break;
        }
    }
    fclose(f);

    /* Bridge base via dladdr (v1.4.12): this .so is mapped straight
     * from base.apk, so its /proc/self/maps path ends in "base.apk"
     * and the basename scan above never sees it. dladdr on a
     * function in this file gives the load base directly. The end
     * (v1.4.13) is derived from the base.apk maps ranges: the .so's
     * segments are contiguous APK-path ranges starting at
     * dli_fbase, so the run's max end is the .so's end — without
     * it the attribution check (pc >= start && pc < end) never
     * matches a bridge PC. Only add the entry when the scan did
     * not find one: a device that extracts the .so to a real path
     * already has a real start AND end. */
    {
        Dl_info info;
        if (dladdr((const void *)crash_capture_bases, &info) && info.dli_fbase) {
            int found = 0;
            for (int j = 0; j < g_crash_lib_count; j++) {
                if (g_crash_libs[j].name == names[0]) { found = 1; break; }
            }
            if (!found && g_crash_lib_count < CRASH_MAX_LIBS) {
                int idx = g_crash_lib_count++;
                g_crash_libs[idx].name = names[0];
                g_crash_libs[idx].start = (uintptr_t)info.dli_fbase;
                g_crash_libs[idx].end = 0;
                /* Second maps pass: walk the contiguous run of
                 * base.apk ranges starting at dli_fbase. Ranges
                 * are address-ordered, so the run ends at the
                 * first gap (another .so from the same APK lives
                 * past it and must not be included). */
                FILE *mf = fopen("/proc/self/maps", "r");
                if (mf) {
                    char mline[1024];
                    uintptr_t run_end = 0;
                    while (fgets(mline, sizeof mline, mf)) {
                        unsigned long ms = 0, me = 0;
                        if (sscanf(mline, "%lx-%lx", &ms, &me) != 2) continue;
                        char *mpath = strchr(mline, '/');
                        if (!mpath) continue;
                        size_t mplen = strlen(mpath);
                        while (mplen > 0 && (mpath[mplen - 1] == '\n' || mpath[mplen - 1] == '\r')) mpath[--mplen] = '\0';
                        if (mplen < 8 || strcmp(mpath + mplen - 8, "base.apk") != 0) continue;
                        if ((uintptr_t)ms == (uintptr_t)info.dli_fbase) {
                            run_end = (uintptr_t)me;
                        } else if (run_end && (uintptr_t)ms == run_end) {
                            run_end = (uintptr_t)me;
                        } else if (run_end && (uintptr_t)ms > run_end) {
                            break;
                        }
                    }
                    fclose(mf);
                    g_crash_libs[idx].end = run_end;
                }
            }
        }
    }
}

/* Resolve the crash file path and capture the .so bases at init.
 * The file itself is NOT opened here (v1.4.11): opening it with
 * O_TRUNC on every launch wiped the previous crash record before
 * anyone read it. The handler opens it (O_TRUNC) only when a crash
 * actually happens. If anything here fails the recorder simply
 * stays off — it must never break a launch. */
static void crash_setup(JNIEnv *env, jobject activity) {
    if (g_crash_fd >= 0) {
        close(g_crash_fd);
        g_crash_fd = -1;
    }
    jclass clazz = (*env)->GetObjectClass(env, activity);
    if (clazz) {
        jmethodID getFilesDir = (*env)->GetMethodID(env, clazz, "getFilesDir", "()Ljava/io/File;");
        if (!getFilesDir) {
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        } else {
            jobject dirObj = (*env)->CallObjectMethod(env, activity, getFilesDir);
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            if (dirObj) {
                jclass fileClazz = (*env)->GetObjectClass(env, dirObj);
                jmethodID getAbsPath = fileClazz ? (*env)->GetMethodID(env, fileClazz, "getAbsolutePath", "()Ljava/lang/String;") : NULL;
                if (!getAbsPath) {
                    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                } else {
                    jstring jpath = (jstring)(*env)->CallObjectMethod(env, dirObj, getAbsPath);
                    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                    if (jpath) {
                        const char *cpath = (*env)->GetStringUTFChars(env, jpath, NULL);
                        if (cpath) {
                            snprintf(g_crash_path, sizeof g_crash_path, "%s/ps2-crash.txt", cpath);
                            (*env)->ReleaseStringUTFChars(env, jpath, cpath);
                        }
                        (*env)->DeleteLocalRef(env, jpath);
                    }
                }
                (*env)->DeleteLocalRef(env, dirObj);
            }
        }
    }
    crash_capture_bases();
    crash_install_handlers();
    LOGI("crash recorder armed: %s (file opens on crash)", g_crash_path);
}

static void input_poll_cb(void) {
    /* State is read directly in input_state_cb; nothing to poll. */
}

static int16_t input_state_cb(unsigned port, unsigned device, unsigned index, unsigned id) {
    if (port != 0) return 0;
    if (g_input_log_count < 20) {
        g_input_log_count++;
        LOGI("input_state #%d: device=%u index=%u id=%u",
             g_input_log_count, device, index, id);
    }
    if (device == LR_DEVICE_JOYPAD) {
        if (id < 16) return g_pad[id];
        return 0;
    }
    if (device == LR_DEVICE_ANALOG) {
        if (index == LR_ANALOG_LEFT)
            return id == LR_ANALOG_X ? g_analog_lx : (id == LR_ANALOG_Y ? g_analog_ly : 0);
        if (index == LR_ANALOG_RIGHT)
            return id == LR_ANALOG_X ? g_analog_rx : (id == LR_ANALOG_Y ? g_analog_ry : 0);
        return 0;
    }
    return 0;
}

/* get_proc_address: the core asks for GL entry points; EGL answers.
 * A NULL return is logged once per symbol name. */
#define MAX_MISSING_SYMS 64
static char g_missing_syms[MAX_MISSING_SYMS][64];
static int g_missing_sym_count;

static retro_proc_address_t lynxos_get_proc_address(const char *sym) {
    retro_proc_address_t p = (retro_proc_address_t)eglGetProcAddress(sym);
    if (!p) {
        int seen = 0;
        for (int i = 0; i < g_missing_sym_count; i++) {
            if (strcmp(g_missing_syms[i], sym) == 0) { seen = 1; break; }
        }
        if (!seen) {
            LOGW("get_proc_address NULL: %s", sym);
            if (g_missing_sym_count < MAX_MISSING_SYMS) {
                snprintf(g_missing_syms[g_missing_sym_count],
                         sizeof g_missing_syms[0], "%s", sym);
                g_missing_sym_count++;
            }
        }
    }
    return p;
}

/* The framebuffer the core renders into (v2.0.6): the bridge's
 * own presentation FBO, sized to the core's frame — the libretro
 * contract's model, the way RetroArch fronts this core. Up to
 * v2.0.5 this returned 0 (the window's default framebuffer) and
 * Play! drew its frame-sized picture into the corner of the much
 * bigger window, because a core is never told the window size and
 * presents for exactly the frame size it reports. When no FBO
 * exists (ES2 context, or its creation failed) this still returns
 * 0 and the bridge presents directly, as before. The core calls
 * this in GS InitializeImpl and in FlipImpl, both null-checked in
 * the binary; the id is stable for the life of the GL context. */
static uintptr_t lynxos_get_current_framebuffer(void) {
    return (uintptr_t)g_present_fbo;
}

/* Pre-warm: resolve the GL entry points the cores will ask for
 * through lynxos_get_proc_address, before loadGame hands control to
 * the core. A missing one is a clean, diagnosable failure — not a
 * segfault inside the core later (a NULL proc address called by the
 * core kills the whole process, and no Java reporting ever runs).
 *
 * The lists are carried over from the N64 bridge: the intersection
 * of the OpenGL ES core API for that version with the function
 * names in the N64 cores' string tables. Every name in them is an
 * ES 2.0 / ES 3.0 core function, so a conformant driver resolves
 * them all; the Play! core's own extra entry points still resolve
 * lazily through lynxos_get_proc_address (which logs any miss).
 *
 * v2.0.3: the lists now also cover the Play! core's ENTIRE direct
 * GL import set — all 70 gl* names in the shipped binary's dynamic
 * symbol table (it links libGLESv3 directly; verified 2026-12-13
 * against the v2.0.2 APK's core). glValidateProgram (ES 2.0),
 * glVertexAttribIPointer and glRenderbufferStorageMultisample
 * (both ES 3.0) were the three names the N64-derived lists missed.
 * With them in, every GL entry point this core can call is
 * pre-checked: a driver that cannot resolve one fails the load
 * cleanly with the function's name instead of dying inside the
 * core mid-frame.
 * Extension names (EXT/OES/KHR/...) are deliberately excluded:
 * eglGetProcAddress may legitimately return NULL for an unsupported
 * extension, and the cores check extensions themselves. ES 3.1/3.2
 * functions are excluded for the same reason — the context is ES 3.0.
 * Every name here is a core function of the context version it is
 * checked under, so a conformant driver must resolve it: a NULL here
 * is a real failure, never a false positive. */
static const char *PREWARM_SYMS_ES2[] = {
    "glActiveTexture", "glAttachShader", "glBindAttribLocation", "glBindBuffer",
    "glBindFramebuffer", "glBindRenderbuffer", "glBindTexture", "glBlendColor",
    "glBlendEquationSeparate", "glBlendFunc", "glBlendFuncSeparate", "glBufferData",
    "glBufferSubData", "glCheckFramebufferStatus", "glClear", "glClearColor",
    "glClearDepthf", "glColorMask", "glCompileShader", "glCopyTexImage2D",
    "glCopyTexSubImage2D", "glCreateProgram", "glCreateShader", "glCullFace",
    "glDeleteBuffers", "glDeleteFramebuffers", "glDeleteProgram", "glDeleteRenderbuffers",
    "glDeleteShader", "glDeleteTextures", "glDepthFunc", "glDepthMask",
    "glDepthRangef", "glDetachShader", "glDisable", "glDisableVertexAttribArray",
    "glDrawArrays", "glDrawElements", "glEnable", "glEnableVertexAttribArray",
    "glFinish", "glFlush", "glFramebufferRenderbuffer", "glFramebufferTexture2D",
    "glFrontFace", "glGenBuffers", "glGenFramebuffers", "glGenRenderbuffers",
    "glGenTextures", "glGenerateMipmap", "glGetError", "glGetFloatv",
    "glGetFramebufferAttachmentParameteriv", "glGetIntegerv", "glGetProgramInfoLog", "glGetProgramiv",
    "glGetShaderInfoLog", "glGetShaderiv", "glGetString", "glGetTexParameteriv",
    "glGetUniformLocation", "glGetVertexAttribPointerv", "glGetVertexAttribiv", "glIsProgram",
    "glLineWidth", "glLinkProgram", "glPixelStorei", "glPolygonOffset",
    "glReadPixels", "glRenderbufferStorage", "glScissor", "glShaderSource",
    "glStencilFunc", "glStencilMask", "glStencilOp", "glTexImage2D",
    "glTexParameterf", "glTexParameteri", "glTexSubImage2D", "glUniform1f",
    "glUniform1i", "glUniform1iv", "glUniform2f", "glUniform2i",
    "glUniform3f", "glUniform3fv", "glUniform4f", "glUniform4fv",
    "glUniform4i", "glUseProgram", "glValidateProgram", "glVertexAttrib1f",
    "glVertexAttrib4f", "glVertexAttrib4fv", "glVertexAttribPointer", "glViewport"
};

static const char *PREWARM_SYMS_ES3[] = {
    "glBindBufferBase", "glBindVertexArray", "glBlitFramebuffer", "glClientWaitSync",
    "glDeleteSync", "glDeleteVertexArrays", "glDrawBuffers", "glFenceSync",
    "glFlushMappedBufferRange", "glGenVertexArrays", "glGetActiveUniformBlockiv", "glGetActiveUniformsiv",
    "glGetProgramBinary", "glGetStringi", "glGetUniformBlockIndex", "glGetUniformIndices",
    "glInvalidateFramebuffer", "glMapBufferRange", "glProgramBinary", "glProgramParameteri",
    "glReadBuffer", "glRenderbufferStorageMultisample", "glTexStorage2D", "glUniformBlockBinding",
    "glUnmapBuffer", "glVertexAttribIPointer"
};

static bool prewarm_syms(const char **syms, size_t count) {
    for (size_t i = 0; i < count; i++) {
        void *p = (void *)eglGetProcAddress(syms[i]);
        if (!p) {
            LOGE("pre-warm: %s is missing", syms[i]);
            snprintf(g_last_error, sizeof g_last_error,
                     "The graphics could not start: %s is missing.", syms[i]);
            return false;
        }
    }
    return true;
}

/* The context version create_gl_context_locked really created is in
 * g_gl_actual_version (declared with the EGL state above, v1.5.0). */

static bool prewarm_gl(void) {
    if (!prewarm_syms(PREWARM_SYMS_ES2,
                      sizeof PREWARM_SYMS_ES2 / sizeof PREWARM_SYMS_ES2[0])) {
        return false;
    }
    if (g_gl_actual_version >= 3) {
        if (!prewarm_syms(PREWARM_SYMS_ES3,
                          sizeof PREWARM_SYMS_ES3 / sizeof PREWARM_SYMS_ES3[0])) {
            return false;
        }
    }
    return true;
}

/* ---------- presentation FBO (v2.0.6) ----------
 *
 * The bridge owns the framebuffer the core renders into and
 * stretches it to the window itself — the libretro contract's
 * presentation model. All functions here run on the core thread
 * with the GL context current and g_gl_mutex held (the *_locked
 * convention of the EGL helpers below). A failure at any point
 * deletes the objects and leaves the ids zeroed: the bridge then
 * presents directly to the window, as it did up to v2.0.5. The
 * FBO is never a reason to fail a load. */

/* Create the FBO objects if needed and (re-)specify their storage
 * at w x h. Re-specifying keeps the same ids — the core may have
 * cached the framebuffer id at GS init — only the backing store
 * changes size. */
static void present_fbo_alloc_locked(int w, int h) {
    if (w <= 0) w = 640;
    if (h <= 0) h = 448;
    if (!g_present_fbo) {
        glGenFramebuffers(1, &g_present_fbo);
        glGenTextures(1, &g_present_tex);
        if (g_hw.depth || g_hw.stencil) glGenRenderbuffers(1, &g_present_depth);
        if (!g_present_fbo || !g_present_tex) {
            LOGE("present FBO: could not create GL objects");
            g_present_fbo = 0;
            g_present_tex = 0;
            g_present_depth = 0;
            return;
        }
    }
    glBindTexture(GL_TEXTURE_2D, g_present_tex);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA,
                 GL_UNSIGNED_BYTE, NULL);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glBindFramebuffer(GL_FRAMEBUFFER, g_present_fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                           GL_TEXTURE_2D, g_present_tex, 0);
    if (g_present_depth) {
        GLenum attachment;
        glBindRenderbuffer(GL_RENDERBUFFER, g_present_depth);
        if (g_hw.depth && g_hw.stencil) {
            glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH24_STENCIL8, w, h);
            attachment = GL_DEPTH_STENCIL_ATTACHMENT;
        } else if (g_hw.depth) {
            glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, w, h);
            attachment = GL_DEPTH_ATTACHMENT;
        } else {
            glRenderbufferStorage(GL_RENDERBUFFER, GL_STENCIL_INDEX8, w, h);
            attachment = GL_STENCIL_ATTACHMENT;
        }
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, attachment,
                                  GL_RENDERBUFFER, g_present_depth);
        glBindRenderbuffer(GL_RENDERBUFFER, 0);
    }
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
        LOGE("present FBO incomplete at %dx%d; presenting directly", w, h);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glDeleteFramebuffers(1, &g_present_fbo);
        glDeleteTextures(1, &g_present_tex);
        if (g_present_depth) glDeleteRenderbuffers(1, &g_present_depth);
        g_present_fbo = 0;
        g_present_tex = 0;
        g_present_depth = 0;
        g_present_w = 0;
        g_present_h = 0;
        return;
    }
    g_present_w = w;
    g_present_h = h;
    LOGI("present FBO ready: %dx%d (depth %d, stencil %d)",
         w, h, g_hw.depth ? 1 : 0, g_hw.stencil ? 1 : 0);
}

/* First allocation for a fresh GL context, sized from the core's
 * declared geometry (max if known, else base, else a 1024x1024
 * speculation a PS2 frame at 1x cannot exceed; a bigger frame
 * grows the storage before the next retro_run). The blit path
 * needs ES3 (glBlitFramebuffer); on an ES2 context the bridge
 * presents directly, as before. */
static void present_fbo_create_locked(void) {
    if (g_present_fbo) return;
    if (g_gl_actual_version < 3) return;
    int w = (int)g_av.geometry.max_width;
    int h = (int)g_av.geometry.max_height;
    if (w <= 0 || h <= 0) {
        w = (int)g_av.geometry.base_width;
        h = (int)g_av.geometry.base_height;
    }
    if (w <= 0 || h <= 0) {
        w = 1024;
        h = 1024;
    }
    present_fbo_alloc_locked(w, h);
}

/* Delete the FBO objects (context teardown). The context is still
 * current here; afterwards the ids are zero and a recreated
 * context allocates a fresh FBO before the core's context_reset
 * runs, so a framebuffer id the core cached dies with its own
 * context, never across one. */
static void present_fbo_destroy_locked(void) {
    if (!g_present_fbo) return;
    if (g_context != EGL_NO_CONTEXT) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glDeleteFramebuffers(1, &g_present_fbo);
        glDeleteTextures(1, &g_present_tex);
        if (g_present_depth) glDeleteRenderbuffers(1, &g_present_depth);
    }
    g_present_fbo = 0;
    g_present_tex = 0;
    g_present_depth = 0;
    g_present_w = 0;
    g_present_h = 0;
}

/* Present the frame the core just reported: blit the presentation
 * FBO into the window, fit-centre letterboxed. The fit is computed
 * from the surface's CURRENT size (queried here, every frame) and
 * the core's reported aspect (the same rule as
 * nativeGetAspectRatio), so a resize or a geometry change lands
 * on the very next frame. The core's picture is upright in the
 * FBO exactly as it was when it rendered to the window directly
 * (bottom_left_origin), and a blit copies GL-space to GL-space,
 * so the orientation carries over unchanged. */
static void present_to_window_locked(void) {
    EGLint sw = 0, sh = 0;
    eglQuerySurface(g_display, g_surface, EGL_WIDTH, &sw);
    eglQuerySurface(g_display, g_surface, EGL_HEIGHT, &sh);
    if (sw <= 0 || sh <= 0 || g_frame_w == 0 || g_frame_h == 0) return;
    float aspect;
    if (g_av.geometry.aspect_ratio > 0) {
        aspect = g_av.geometry.aspect_ratio;
    } else if (g_av.geometry.base_width > 0 && g_av.geometry.base_height > 0) {
        aspect = (float)g_av.geometry.base_width / (float)g_av.geometry.base_height;
    } else {
        aspect = 4.0f / 3.0f;
    }
    int dst_w, dst_h;
    if ((float)sw / (float)sh > aspect) {
        dst_h = (int)sh;
        dst_w = (int)(sh * aspect);
    } else {
        dst_w = (int)sw;
        dst_h = (int)(sw / aspect);
    }
    if (dst_w <= 0) dst_w = 1;
    if (dst_h <= 0) dst_h = 1;
    int dst_x = ((int)sw - dst_w) / 2;
    int dst_y = ((int)sh - dst_h) / 2;
    glBindFramebuffer(GL_READ_FRAMEBUFFER, g_present_fbo);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
    glDisable(GL_SCISSOR_TEST);
    /* The letterbox bars: clear the whole window black first, so
     * no remnant of an earlier, differently-shaped frame survives
     * outside the blit's rectangle. */
    glViewport(0, 0, sw, sh);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    glBlitFramebuffer(0, 0, (GLint)g_frame_w, (GLint)g_frame_h,
                      dst_x, dst_y, dst_x + dst_w, dst_y + dst_h,
                      GL_COLOR_BUFFER_BIT, GL_LINEAR);
    /* Leave the core's framebuffer bound, the state its next
     * frame expects to find. */
    glBindFramebuffer(GL_FRAMEBUFFER, g_present_fbo);
}

/* Create the EGL context + window surface for the already-set window.
 * Caller must hold g_gl_mutex and run on the core thread. */
static bool create_gl_context_locked(void) {
    if (g_display == EGL_NO_DISPLAY) {
        g_display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        log_egl("eglGetDisplay");
        if (g_display == EGL_NO_DISPLAY) {
            set_error("No graphics display is available.");
            return false;
        }
        if (!eglInitialize(g_display, NULL, NULL)) {
            log_egl("eglInitialize");
            set_error("The graphics system could not start.");
            return false;
        }
    }
    int version = g_hw_gl_version >= 3 ? 3 : 2;
    EGLint renderable = (version == 3) ? EGL_OPENGL_ES3_BIT : EGL_OPENGL_ES2_BIT;
    const EGLint attribs[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RENDERABLE_TYPE, renderable,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_DEPTH_SIZE, 24, EGL_STENCIL_SIZE, 8,
        EGL_NONE
    };
    EGLConfig config = NULL;
    EGLint ncfg = 0;
    if (!eglChooseConfig(g_display, attribs, &config, 1, &ncfg) || ncfg < 1) {
        log_egl("eglChooseConfig");
        if (version == 3) {
            /* F2 (v1.4.8): never hand an ES2 context to a core that
               asked for ES3 — it segfaults on its first ES3 call.
               Fail cleanly so the player reports it instead. */
            set_error("The device has no ES3 graphics mode.");
            return false;
        }
        /* Fall back to an ES2 renderable type and try once more. */
        const EGLint attribs2[] = {
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_DEPTH_SIZE, 24, EGL_STENCIL_SIZE, 8,
            EGL_NONE
        };
        if (!eglChooseConfig(g_display, attribs2, &config, 1, &ncfg) || ncfg < 1) {
            log_egl("eglChooseConfig (fallback)");
            set_error("No graphics mode is available on this device.");
            return false;
        }
        version = 2;
    }
    /* The version that really got created (F2 v1.4.8: an ES3 request
     * no longer falls back to ES2 — it fails cleanly instead);
     * prewarm_gl checks symbols against this, not the requested
     * version. */
    g_gl_actual_version = version;
    /* F2 (v1.4.8): record the version that really got created, so a
       future silent death names it. */
    {
        char step[48];
        snprintf(step, sizeof step, "graphics mode chosen (GLES %d)", version);
        record_bridge_step(step);
    }
    EGLint depth = 0, stencil = 0, visual = 0;
    eglGetConfigAttrib(g_display, config, EGL_DEPTH_SIZE, &depth);
    eglGetConfigAttrib(g_display, config, EGL_STENCIL_SIZE, &stencil);
    eglGetConfigAttrib(g_display, config, EGL_NATIVE_VISUAL_ID, &visual);
    LOGI("EGL config: depth %d stencil %d visual %d (GLES %d)",
         depth, stencil, visual, version);
    ANativeWindow_setBuffersGeometry(g_window, 0, 0, visual);
    LOGI("surface size: %dx%d",
         ANativeWindow_getWidth(g_window), ANativeWindow_getHeight(g_window));
    g_surface = eglCreateWindowSurface(g_display, config, g_window, NULL);
    log_egl("eglCreateWindowSurface");
    if (g_surface == EGL_NO_SURFACE) {
        set_error("The game screen could not be created.");
        return false;
    }
    const EGLint ctx_attribs[] = { EGL_CONTEXT_CLIENT_VERSION, version, EGL_NONE };
    g_context = eglCreateContext(g_display, config, EGL_NO_CONTEXT, ctx_attribs);
    log_egl("eglCreateContext");
    if (g_context == EGL_NO_CONTEXT) {
        set_error("The graphics context could not be created.");
        return false;
    }
    if (!eglMakeCurrent(g_display, g_surface, g_surface, g_context)) {
        log_egl("eglMakeCurrent");
        set_error("The graphics context could not be started.");
        return false;
    }
    /* Swap interval 1, deliberately (v2.0.7 audit): presents lock
     * to the display's refresh, so a finished frame never tears
     * and is never queued more than one vsync out. Frame pacing
     * above the swap lives in the Activity (absolute-deadline
     * sleep plus dynamic rate control against the audio clock);
     * interval 0 would only let the core burn power rendering
     * frames the panel cannot show any sooner. On a 90 Hz panel
     * the swap wait is at most ~11 ms of the 16.7 ms frame
     * budget, and when the core is the slow side the swap never
     * waits at all. */
    if (!eglSwapInterval(g_display, 1)) log_egl("eglSwapInterval");
    LOGI("GL context ready (GLES %d)", version);
    record_bridge_step("graphics context ready");
    /* v2.0.6: the presentation FBO belongs to the context — it is
     * allocated here, while the context is current, so it exists
     * before the core's context_reset can ask for it (the reset is
     * deferred past retro_load_game, or fired by nativeRunFrame
     * right after a recreation). A failure leaves the ids zeroed
     * and the bridge presents directly; it never fails the load. */
    present_fbo_create_locked();
    return true;
}

/* Tear the GL objects down. Caller must hold g_gl_mutex and run on
 * the core thread (the context is current there). Releases the window. */
static void destroy_gl_context_locked(void) {
    if (g_context != EGL_NO_CONTEXT && g_hw.context_destroy) {
        g_hw.context_destroy();
    }
    /* v2.0.6: the presentation FBO dies with the context, after
     * the core's own teardown, while the context is still
     * current. */
    present_fbo_destroy_locked();
    if (g_display != EGL_NO_DISPLAY) {
        eglMakeCurrent(g_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        log_egl("eglMakeCurrent(none)");
        if (g_context != EGL_NO_CONTEXT) {
            eglDestroyContext(g_display, g_context);
            log_egl("eglDestroyContext");
            g_context = EGL_NO_CONTEXT;
        }
        if (g_surface != EGL_NO_SURFACE) {
            eglDestroySurface(g_display, g_surface);
            log_egl("eglDestroySurface");
            g_surface = EGL_NO_SURFACE;
        }
    }
    if (g_window) {
        ANativeWindow_release(g_window);
        g_window = NULL;
    }
}

static bool handle_set_hw_render(void *data) {
    struct retro_hw_render_callback *cb = (struct retro_hw_render_callback *)data;
    if (!cb) return false;
    LOGI("SET_HW_RENDER: type %d version %u.%u depth %d stencil %d "
         "bottom_left %d cache %d",
         cb->context_type, cb->version_major, cb->version_minor,
         cb->depth, cb->stencil, cb->bottom_left_origin, cb->cache_context);
    int version;
    switch (cb->context_type) {
        case RETRO_HW_CONTEXT_OPENGLES2:
            version = 2;
            break;
        case RETRO_HW_CONTEXT_OPENGL_CORE:
            /* v1.5.0 (N64 bridge): desktop GL 3.x core profile —
               the closest this bridge can build is an ES 3.0
               context. The Android build of the Play! core asks
               for OPENGLES3 (verified in its source: GLES_
               COMPATIBILITY builds set RETRO_HW_CONTEXT_OPENGLES3,
               version 3.2), so this case never fires for it; it
               is a safety net for a core that asks for a core
               profile instead of failing it cleanly. */
            version = 3;
            break;
        case RETRO_HW_CONTEXT_OPENGLES3:
            version = 3;
            break;
        case RETRO_HW_CONTEXT_OPENGLES_VERSION:
            version = cb->version_major >= 3 ? 3 : 2;
            break;
        default:
            set_error("This game needs a graphics mode this player does not support.");
            return false;
    }
    /* The window arrives via nativeSetSurface as g_pending_window and
     * is normally promoted by the first nativeRunFrame — but
     * SET_HW_RENDER is called during retro_load_game, BEFORE any
     * frame runs, so the first load always saw a NULL window here
     * and failed with "The game screen was not ready." Promote the
     * pending window now so the EGL context can be created during
     * load. nativeRunFrame's own promotion then finds nothing left
     * to do (g_pending_window is NULL), so ownership transfers once. */
    pthread_mutex_lock(&g_gl_mutex);
    if (!g_window && g_pending_window) {
        g_window = g_pending_window;
        g_pending_window = NULL;
        g_surface_new = 0;
    }
    pthread_mutex_unlock(&g_gl_mutex);
    if (!g_window) {
        set_error("The game screen was not ready.");
        return false;
    }
    /* F4 (v1.4.8): a 0-size window makes a 0-size EGL surface;
       fail cleanly instead of finding out later in retro_run. */
    int winW = ANativeWindow_getWidth(g_window);
    int winH = ANativeWindow_getHeight(g_window);
    if (winW <= 0 || winH <= 0) {
        set_error("The game screen has no size yet.");
        return false;
    }
    {
        char step[48];
        snprintf(step, sizeof step, "game screen %dx%d", winW, winH);
        record_bridge_step(step);
    }
    record_bridge_step("starting graphics setup");
    /* F1 (v1.4.8): the two frontend-owned callbacks must be written
       back into the CORE's struct as well as our copy — glsm reads
       its own struct, and with NULL pointers there context_reset
       segfaults (the v1.4.7 silent death). */
    g_hw = *cb; /* copy: the core's struct is filled in, we add ours */
    cb->get_proc_address = lynxos_get_proc_address;
    cb->get_current_framebuffer = lynxos_get_current_framebuffer;
    g_hw.get_proc_address = lynxos_get_proc_address;
    g_hw.get_current_framebuffer = lynxos_get_current_framebuffer;
    g_hw_gl_version = version;
    g_hw_active = true;
    pthread_mutex_lock(&g_gl_mutex);
    bool ok = create_gl_context_locked();
    if (ok && !prewarm_gl()) {
        destroy_gl_context_locked();
        ok = false;
    }
    pthread_mutex_unlock(&g_gl_mutex);
    if (!ok) {
        g_hw_active = false;
        return false;
    }
    record_bridge_step("graphics functions checked");
    /* v1.4.9: do NOT call context_reset here. SET_HW_RENDER fires
     * in the middle of retro_load_game, before the ROM is loaded
     * and before either core's emulator init (both cores gate
     * their init on first_context_reset, set only at the END of
     * retro_load_game). Calling it now runs the video plugin's GL
     * init on uninitialized core state and crashes (v1.4.8). The
     * reset is deferred to nativeLoadGame, after retro_load_game
     * returns — the moment the libretro contract and both cores
     * expect. The EGL context stays created here. */
    g_context_reset_pending = true;
    record_bridge_step("graphics context ready, reset deferred");
    LOGI("HW render ready, context_reset deferred");
    return true;
}

static bool environment_cb(unsigned cmd, void *data) {
    switch (cmd) {
        case LR_ENV_GET_CAN_DUPE:
            if (data) *(bool *)data = true;
            return true;
        case LR_ENV_GET_JIT_CAPABLE:
            /* v2.0.8: answer truthfully instead of letting the
             * query fall through to the default "unsupported".
             * The Play! core checks this during load and refuses
             * to run without JIT ("Cannot run without JIT") — its
             * EE/VU executors are the CodeGen JIT by construction,
             * there is no interpreter mode. Android permits the
             * anonymous executable mappings the JIT needs (the
             * games demonstrably run their compiled blocks), so
             * the honest answer is yes; the old silence only
             * worked because the core treats an unanswered query
             * as "proceed anyway". */
            if (data) *(bool *)data = true;
            return true;
        case LR_ENV_SET_MESSAGE: {
            struct retro_message *m = (struct retro_message *)data;
            if (m && m->msg) LOGI("core message: %s", m->msg);
            return true;
        }
        case LR_ENV_SHUTDOWN:
            g_shutdown = true;
            return true;
        case LR_ENV_SET_PERFORMANCE_LEVEL:
        case LR_ENV_SET_INPUT_DESCRIPTORS:
        case LR_ENV_SET_CONTROLLER_INFO:
        case LR_ENV_SET_MEMORY_MAPS:
        case LR_ENV_SET_SERIALIZATION_QUIRKS:
        case LR_ENV_SET_CORE_OPTIONS_DISPLAY:
        case LR_ENV_SET_SUPPORT_NO_GAME:
        case LR_ENV_SET_PIXEL_FORMAT:
            /* Accepted; the core carries on without them. */
            return true;
        case LR_ENV_GET_SYSTEM_DIRECTORY:
            if (data) *(const char **)data = g_system_dir;
            return true;
        case LR_ENV_GET_SAVE_DIRECTORY:
            if (data) *(const char **)data = g_save_dir;
            return true;
        case LR_ENV_GET_LOG_INTERFACE:
            if (data) ((struct retro_log_callback *)data)->log = core_log;
            return true;
        case LR_ENV_GET_VARIABLE: {
            /* Per the header this call "returns true if the
             * environment call is available, even if the key is not
             * found" — but every real frontend answers false for an
             * unknown key so the core falls back to its default, and
             * the cores do exactly that. */
            struct retro_variable *var = (struct retro_variable *)data;
            if (!var || !var->key) return true;
            const char *value = find_option(var->key);
            if (!value) return false;
            var->value = value;
            LOGI("GET_VARIABLE %s = %s", var->key, value);
            return true;
        }
        case LR_ENV_SET_VARIABLES: {
            const struct retro_variable *vars = (const struct retro_variable *)data;
            int n = 0;
            if (vars) {
                while (vars[n].key) n++;
            }
            LOGI("SET_VARIABLES: %d options offered by the core", n);
            return true;
        }
        case LR_ENV_GET_VARIABLE_UPDATE:
            /* Options are load-time only; they never change mid-game. */
            if (data) *(bool *)data = false;
            return true;
        case LR_ENV_SET_SYSTEM_AV_INFO:
            if (data) {
                g_av = *(struct retro_system_av_info *)data;
                LOGI("SET_SYSTEM_AV_INFO: fps=%.2f sample_rate=%.0f "
                     "geometry %ux%u (max %ux%u)",
                     g_av.timing.fps, g_av.timing.sample_rate,
                     g_av.geometry.base_width, g_av.geometry.base_height,
                     g_av.geometry.max_width, g_av.geometry.max_height);
            }
            return true;
        case LR_ENV_SET_GEOMETRY:
            if (data) {
                g_av.geometry = *(struct retro_game_geometry *)data;
                LOGI("SET_GEOMETRY: %ux%u (max %ux%u)",
                     g_av.geometry.base_width, g_av.geometry.base_height,
                     g_av.geometry.max_width, g_av.geometry.max_height);
            }
            return true;
        case LR_ENV_GET_LANGUAGE:
            if (data) *(unsigned *)data = 0; /* English */
            return true;
        case LR_ENV_GET_AUDIO_VIDEO_ENABLE:
            if (data) *(int *)data = 3; /* video + audio */
            return true;
        case LR_ENV_GET_CORE_OPTIONS_VERSION:
            /* Legacy options (the mode both cores use here). */
            if (data) *(unsigned *)data = 0;
            return true;
        case LR_ENV_SET_HW_RENDER:
            return handle_set_hw_render(data);
        case LR_ENV_GET_PREFERRED_HW_RENDER:
            /* Declined: both cores take the GL path without it. */
            return false;
        default:
            return false;
    }
}

/* ---------- save RAM ---------- */

static void srm_path(char *out, size_t out_size) {
    char safe[256];
    size_t n = 0;
    for (size_t i = 0; g_title[i] && n < sizeof safe - 1; i++) {
        char c = g_title[i];
        safe[n++] = ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
                     (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-')
                    ? c : '_';
    }
    safe[n] = '\0';
    if (n == 0) snprintf(safe, sizeof safe, "game");
    snprintf(out, out_size, "%s/%s.srm", g_save_dir, safe);
}

static void load_ram(void) {
    if (!g_core_loaded || !g_retro_get_memory_data || !g_retro_get_memory_size) return;
    void *data = g_retro_get_memory_data(LR_MEMORY_SAVE_RAM);
    size_t size = g_retro_get_memory_size(LR_MEMORY_SAVE_RAM);
    if (!data || size == 0) {
        LOGI("no save RAM exposed by this core");
        return;
    }
    char path[PATH_MAX];
    srm_path(path, sizeof path);
    FILE *f = fopen(path, "rb");
    if (!f) {
        LOGI("no save file yet (%s)", path);
        return;
    }
    size_t got = fread(data, 1, size, f);
    fclose(f);
    LOGI("loaded %zu save bytes from %s", got, path);
}

static void save_ram(void) {
    if (!g_core_loaded || !g_retro_get_memory_data || !g_retro_get_memory_size) return;
    void *data = g_retro_get_memory_data(LR_MEMORY_SAVE_RAM);
    size_t size = g_retro_get_memory_size(LR_MEMORY_SAVE_RAM);
    if (!data || size == 0) {
        LOGI("no save RAM to store");
        return;
    }
    char path[PATH_MAX];
    srm_path(path, sizeof path);
    FILE *f = fopen(path, "wb");
    if (!f) {
        LOGW("could not write save file %s", path);
        return;
    }
    size_t wrote = fwrite(data, 1, size, f);
    fclose(f);
    LOGI("saved %zu bytes to %s", wrote, path);
}

/* ---------- JNI entry points ---------- */

JNIEXPORT jboolean JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeInit(JNIEnv *env, jobject thiz, jobject activity) {
    (void)thiz;
    if ((*env)->GetJavaVM(env, &g_vm) != JNI_OK || !g_vm) {
        set_error("The PlayStation 2 player could not start.");
        return JNI_FALSE;
    }
    if (!g_jni_key_created) {
        if (pthread_key_create(&g_jni_key, jni_detach) == 0) g_jni_key_created = 1;
    }
    jobject local = (*env)->NewGlobalRef(env, activity);
    if (!local) {
        set_error("The PlayStation 2 player could not start.");
        return JNI_FALSE;
    }
    if (g_activity_global) (*env)->DeleteGlobalRef(env, g_activity_global);
    g_activity_global = local;
    jclass clazz = (*env)->GetObjectClass(env, activity);
    g_on_audio_batch = (*env)->GetMethodID(env, clazz, "onAudioBatch", "([SI)V");
    if (!g_on_audio_batch) {
        LOGE("onAudioBatch method not found");
        set_error("The PlayStation 2 player could not start.");
        return JNI_FALSE;
    }
    /* Bridge-step breadcrumb (v1.4.7): diagnostic only — if the
     * method is missing the player still works, the step just won't
     * be recorded. A failed lookup leaves an exception pending, so
     * clear it. */
    g_on_bridge_step = (*env)->GetMethodID(env, clazz, "onBridgeStep", "(Ljava/lang/String;)V");
    if (!g_on_bridge_step) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        LOGE("onBridgeStep method not found; bridge steps will not be recorded");
    }
    /* Crash recorder (v1.4.9): arm the signal handler now that the
     * activity is known. A failure here never fails the launch. */
    crash_setup(env, activity);
    LOGI("nativeInit ok");
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeSetSurface(JNIEnv *env, jobject thiz, jobject surface) {
    (void)thiz;
    pthread_mutex_lock(&g_gl_mutex);
    if (surface == NULL) {
        g_surface_lost = 1;
    } else {
        ANativeWindow *w = ANativeWindow_fromSurface(env, surface);
        if (w) {
            if (g_pending_window) ANativeWindow_release(g_pending_window);
            g_pending_window = w;
            g_surface_new = 1;
            if (g_window) g_surface_lost = 1; /* old surface goes away first */
        }
    }
    pthread_mutex_unlock(&g_gl_mutex);
}

/* v2.0.1: mkdir -p for one absolute path. Best effort — failures
 * are logged by the caller, never fatal here: the point is that
 * the paths exist before the core's constructor tries to create
 * them itself. */
static void make_dirs(const char *path) {
    if (!path || !path[0]) return;
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof tmp, "%s", path);
    size_t len = strlen(tmp);
    while (len > 1 && tmp[len - 1] == '/') tmp[--len] = '\0';
    for (size_t i = 1; i <= len; i++) {
        if (tmp[i] == '/' || tmp[i] == '\0') {
            char save = tmp[i];
            tmp[i] = '\0';
            mkdir(tmp, 0755);
            tmp[i] = save;
        }
    }
}

/* v2.0.1: pre-create the directory tree the Play! core builds
 * under its AppConfig base path ("<files dir>/Play Data Files")
 * inside its CPS2VM constructor — vfs/rom0, vfs/host, vfs/mc0,
 * vfs/mc1, vfs/hdd, arcaderoms and states/ (the defaults in
 * PS2VM.cpp, plus GetStateDirectoryPath). With the files dir
 * redirected into app-private storage (see nativeLoadCore) these
 * creates would succeed anyway; doing them first means the core's
 * own EnsurePathExists calls find every path already present. */
static void prepare_core_home(const char *files_dir_root) {
    static const char *subs[] = {
        "Play Data Files",
        "Play Data Files/vfs",
        "Play Data Files/vfs/rom0",
        "Play Data Files/vfs/host",
        "Play Data Files/vfs/mc0",
        "Play Data Files/vfs/mc1",
        "Play Data Files/vfs/hdd",
        "Play Data Files/arcaderoms",
        "Play Data Files/states",
        NULL
    };
    char path[PATH_MAX];
    for (int i = 0; subs[i]; i++) {
        snprintf(path, sizeof path, "%s/%s", files_dir_root, subs[i]);
        make_dirs(path);
    }
    LOGI("core home prepared under %s", files_dir_root);
}

JNIEXPORT jboolean JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeLoadCore(JNIEnv *env, jobject thiz,
        jstring jcore_path, jstring jsystem_dir, jstring jsave_dir) {
    (void)thiz;
    /* Fresh launch in a reused process: clear the previous game's state. */
    if (g_core_handle) {
        dlclose(g_core_handle);
        g_core_handle = NULL;
    }
    g_core_loaded = false;
    g_closed = false;
    g_shutdown = false;
    g_game_loaded = false;
    g_frame_ready = 0;
    g_video_cb_count = 0;
    g_video_cb_total = 0;
    g_frames_presented = 0;
    g_run_step_recorded = 0;
    g_frame_w = 0;
    g_frame_h = 0;
    g_present_grow = 0;
    g_input_log_count = 0;
    g_missing_sym_count = 0;
    g_fps_frames = 0;
    g_fps_second = 0;
    g_hw_active = false;
    g_context_reset_pending = false;
    g_surface_lost = 0;
    g_surface_new = 0;
    memset(&g_av, 0, sizeof g_av);
    for (int i = 0; i < g_option_count; i++) {
        free(g_options[i].key);
        free(g_options[i].value);
    }
    g_option_count = 0;

    const char *core_path = (*env)->GetStringUTFChars(env, jcore_path, NULL);
    const char *system_dir = (*env)->GetStringUTFChars(env, jsystem_dir, NULL);
    const char *save_dir = (*env)->GetStringUTFChars(env, jsave_dir, NULL);
    if (system_dir) snprintf(g_system_dir, sizeof g_system_dir, "%s", system_dir);
    if (save_dir) snprintf(g_save_dir, sizeof g_save_dir, "%s", save_dir);
    if (!core_path) {
        set_error("No game core file to load.");
        goto out;
    }
    /* Crash recorder: remember which core was attempted, so a crash
     * during load still names it. */
    if (strstr(core_path, "play_libretro")) {
        snprintf(g_crash_core, sizeof g_crash_core, "play");
    } else {
        snprintf(g_crash_core, sizeof g_crash_core, "(unknown)");
    }
    g_core_handle = dlopen(core_path, RTLD_NOW | RTLD_LOCAL);
    if (!g_core_handle) {
        LOGE("dlopen failed: %s", dlerror());
        set_error("The PlayStation 2 game core could not be loaded.");
        goto out;
    }
    /* Crash recorder (v1.4.12): the core .so is only mapped now, so
     * re-capture the .so bases — the init-time scan ran before any
     * core was loaded and could not see it. Without this, the trace
     * frames in a core crash cannot be attributed to the core. */
    crash_capture_bases();
#define LOAD_SYM(name) do { \
        g_##name = dlsym(g_core_handle, #name); \
        if (!g_##name) { \
            snprintf(g_last_error, sizeof g_last_error, \
                     "The game core is missing its %s entry point.", #name); \
            LOGE("%s", g_last_error); \
            dlclose(g_core_handle); \
            g_core_handle = NULL; \
            goto out; \
        } \
    } while (0)
    LOAD_SYM(retro_api_version);
    LOAD_SYM(retro_set_environment);
    LOAD_SYM(retro_set_video_refresh);
    LOAD_SYM(retro_set_audio_sample);
    LOAD_SYM(retro_set_audio_sample_batch);
    LOAD_SYM(retro_set_input_poll);
    LOAD_SYM(retro_set_input_state);
    LOAD_SYM(retro_init);
    LOAD_SYM(retro_deinit);
    LOAD_SYM(retro_get_system_info);
    LOAD_SYM(retro_get_system_av_info);
    LOAD_SYM(retro_set_controller_port_device);
    LOAD_SYM(retro_reset);
    LOAD_SYM(retro_run);
    LOAD_SYM(retro_load_game);
    LOAD_SYM(retro_unload_game);
    LOAD_SYM(retro_get_memory_data);
    LOAD_SYM(retro_get_memory_size);
#undef LOAD_SYM
    if (g_retro_api_version() != 1) {
        set_error("The game core uses an unknown interface version.");
        dlclose(g_core_handle);
        g_core_handle = NULL;
        goto out;
    }
    g_retro_set_environment(environment_cb);
    g_retro_set_video_refresh(video_cb);
    g_retro_set_audio_sample(audio_sample_cb);
    g_retro_set_audio_sample_batch(audio_batch_cb);
    g_retro_set_input_poll(input_poll_cb);
    g_retro_set_input_state(input_state_cb);
    /* v2.0.1 (see the header): the core derives its whole data
     * home from getenv("EXTERNAL_STORAGE") inside retro_init and
     * creates directories under it while constructing the VM.
     * Point that at the app-private system dir the Activity passed
     * in (it is already created), and pre-create the core's tree,
     * BEFORE retro_init runs. Without this the core tries to
     * create "/storage/emulated/0/Play Data Files/..." with no
     * shared-storage access, the create throws inside the VM
     * constructor, and the process dies with SIGABRT during this
     * call — the v2.0.0 crash. The breadcrumb steps bracket
     * retro_init so a repeat abort still names the sub-stage in
     * the crash file. */
    record_bridge_step("core file opened");
    /* v2.0.2 (see the header): the core's VM thread attaches
     * itself to the JVM through Framework::CJavaVM, whose m_vm
     * the core never sets itself — the host app is expected to
     * hand it over via the exported CJavaVM::SetJavaVM (the
     * standalone Play! app does exactly this from its JNI
     * layer). Left null, the VM thread dereferences a null
     * JavaVM inside retro_init and takes the process down.
     * Give the core this process's JavaVM before retro_init. */
    {
        JavaVM *jvm = NULL;
        if ((*env)->GetJavaVM(env, &jvm) == JNI_OK && jvm) {
            typedef void (*set_java_vm_fn)(JavaVM *);
            set_java_vm_fn set_java_vm = (set_java_vm_fn) dlsym(
                g_core_handle, "_ZN9Framework7CJavaVM9SetJavaVMEP7_JavaVM");
            if (set_java_vm) {
                set_java_vm(jvm);
                LOGI("core JavaVM handed over");
                record_bridge_step("core javavm set");
            } else {
                LOGW("core has no CJavaVM::SetJavaVM export; VM thread attach will fail");
            }
        } else {
            LOGW("could not get this process's JavaVM for the core");
        }
    }
    if (g_system_dir[0]) {
        const char *old_home = getenv("EXTERNAL_STORAGE");
        LOGI("core home: EXTERNAL_STORAGE was %s", old_home ? old_home : "(unset)");
        if (setenv("EXTERNAL_STORAGE", g_system_dir, 1) != 0) {
            LOGW("could not redirect the core home; the core will use the shared storage root");
        } else {
            LOGI("core home redirected to %s", g_system_dir);
        }
        prepare_core_home(g_system_dir);
    } else {
        LOGW("no system dir handed over; core home left as-is");
    }
    record_bridge_step("core home ready");
    record_bridge_step("core starting");
    g_retro_init();
    record_bridge_step("core started");
    {
        struct retro_system_info info;
        memset(&info, 0, sizeof info);
        g_retro_get_system_info(&info);
        g_need_fullpath = info.need_fullpath;
        LOGI("core: %s %s (need_fullpath=%d)",
             info.library_name ? info.library_name : "?",
             info.library_version ? info.library_version : "?",
             info.need_fullpath);
    }
    g_core_loaded = true;
    LOGI("core loaded: %s", core_path);
out:
    if (core_path) (*env)->ReleaseStringUTFChars(env, jcore_path, core_path);
    if (system_dir) (*env)->ReleaseStringUTFChars(env, jsystem_dir, system_dir);
    if (save_dir) (*env)->ReleaseStringUTFChars(env, jsave_dir, save_dir);
    return g_core_loaded ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeSetOption(JNIEnv *env, jobject thiz,
        jstring jkey, jstring jvalue) {
    (void)thiz;
    if (g_option_count >= MAX_OPTIONS) {
        LOGW("too many core options, ignoring one");
        return;
    }
    const char *key = (*env)->GetStringUTFChars(env, jkey, NULL);
    const char *value = (*env)->GetStringUTFChars(env, jvalue, NULL);
    if (!key || !value) {
        if (key) (*env)->ReleaseStringUTFChars(env, jkey, key);
        if (value) (*env)->ReleaseStringUTFChars(env, jvalue, value);
        return;
    }
    /* A later set wins for the same key. */
    for (int i = 0; i < g_option_count; i++) {
        if (strcmp(g_options[i].key, key) == 0) {
            free(g_options[i].value);
            g_options[i].value = strdup(value);
            goto done;
        }
    }
    g_options[g_option_count].key = strdup(key);
    g_options[g_option_count].value = strdup(value);
    g_option_count++;
done:
    if (key) (*env)->ReleaseStringUTFChars(env, jkey, key);
    if (value) (*env)->ReleaseStringUTFChars(env, jvalue, value);
}

JNIEXPORT jboolean JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeLoadGame(JNIEnv *env, jobject thiz,
        jstring jpath, jstring jtitle) {
    (void)thiz;
    if (!g_core_loaded) {
        set_error("The game core was not loaded.");
        return JNI_FALSE;
    }
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    const char *title = (*env)->GetStringUTFChars(env, jtitle, NULL);
    if (path) snprintf(g_game_path, sizeof g_game_path, "%s", path);
    if (title) snprintf(g_title, sizeof g_title, "%s", title);
    /* DEVIATION from the N64 bridge, on purpose: the N64 cores
     * need the ROM bytes in memory (Mupen declares
     * need_fullpath=false), but Play! declares need_fullpath=true
     * and streams the disc image from the path itself — a PS2 DVD
     * image can be 4+ GB and must never be malloc'd. So when the
     * core declares need_fullpath, verify the file exists and is
     * non-empty, then pass path only (data NULL, size 0), which
     * is the libretro contract for fullpath cores. The in-memory
     * path below stays for any core that declares otherwise. */
    free(g_game_data);
    g_game_data = NULL;
    g_game_size = 0;
    if (g_need_fullpath) {
        errno = 0;
        FILE *img = fopen(g_game_path, "rb");
        int open_errno = errno;
        off_t img_size = -1;
        int size_errno = 0;
        if (img) {
            errno = 0;
            if (fseeko(img, 0, SEEK_END) == 0) img_size = ftello(img);
            else size_errno = errno;
            fclose(img);
        }
        if (img_size <= 0) {
            /* v2.0.5: fopen failure and size-probe failure are
             * different failures with different causes — say which,
             * in plain words, with the errno kept for diagnosis. */
            if (img_size == 0) {
                set_error("The game file is empty.");
            } else if (!img) {
                set_open_error(g_game_path, open_errno);
            } else {
                char errbuf[320];
                snprintf(errbuf, sizeof errbuf,
                         "The game file could not be read: its size could not be checked (system error %d).",
                         size_errno);
                set_error(errbuf);
            }
            if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
            if (title) (*env)->ReleaseStringUTFChars(env, jtitle, title);
            return JNI_FALSE;
        }
        LOGI("fullpath load: %s (%lld bytes, streamed by the core)", g_game_path, (long long)img_size);
    } else {
        errno = 0;
        FILE *rom = fopen(g_game_path, "rb");
        int open_errno = errno;
        off_t rom_size = -1;
        if (rom) {
            if (fseeko(rom, 0, SEEK_END) == 0) rom_size = ftello(rom);
            if (rom_size > 0) {
                fseeko(rom, 0, SEEK_SET);
                g_game_data = malloc((size_t)rom_size);
                if (g_game_data && fread(g_game_data, 1, (size_t)rom_size, rom) != (size_t)rom_size) {
                    free(g_game_data);
                    g_game_data = NULL;
                }
            }
            fclose(rom);
        }
        if (!g_game_data || rom_size <= 0) {
            free(g_game_data);
            g_game_data = NULL;
            if (rom_size == 0) {
                set_error("The game file is empty.");
            } else if (!rom) {
                set_open_error(g_game_path, open_errno);
            } else {
                set_error("The game file could not be read.");
            }
            if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
            if (title) (*env)->ReleaseStringUTFChars(env, jtitle, title);
            return JNI_FALSE;
        }
        g_game_size = (size_t)rom_size;
    }
    struct retro_game_info info;
    info.path = g_game_path;
    info.data = g_game_data;
    info.size = g_game_size;
    info.meta = NULL;
    /* A stale pending flag from a failed earlier load must not fire
     * a reset for this one; handle_set_hw_render arms it again
     * during this load if the core asks for hardware rendering. */
    g_context_reset_pending = false;
    record_bridge_step("game loading");
    bool ok = g_retro_load_game(&info);
    record_bridge_step("game loaded");
    if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (title) (*env)->ReleaseStringUTFChars(env, jtitle, title);
    if (!ok) {
        if (!g_last_error[0]) set_error("The game could not be loaded.");
        return JNI_FALSE;
    }
    if (!g_hw_active) {
        /* The Play! core renders with OpenGL only; a load that
         * never asked for hardware rendering would run blind.
         * Fail loudly. (Play!'s retro_load_game returns true even
         * when SET_HW_RENDER failed, so this check is what keeps
         * a failed GL handshake from looking like a black-screen
         * success.) */
        set_error("The game did not ask for hardware graphics.");
        return JNI_FALSE;
    }
    /* v1.4.9: the deferred context_reset (see handle_set_hw_render).
     * retro_load_game has returned, so the core's own state is
     * ready and its GS handler init (Play! creates its OpenGL GS
     * handler inside context_reset) runs after the load — the
     * order RetroArch uses. */
    if (g_context_reset_pending) {
        g_context_reset_pending = false;
        if (g_hw.context_reset) {
            record_bridge_step("core graphics starting");
            g_hw.context_reset();
            record_bridge_step("core graphics started");
        }
    }
    g_game_loaded = true;
    g_retro_set_controller_port_device(0, LR_DEVICE_JOYPAD);
    load_ram();
    {
        struct retro_system_av_info av;
        memset(&av, 0, sizeof av);
        g_retro_get_system_av_info(&av);
        if (av.timing.fps > 0) g_av = av;
        LOGI("av_info: fps=%.2f sample_rate=%.0f geometry %ux%u (max %ux%u)",
             g_av.timing.fps, g_av.timing.sample_rate,
             g_av.geometry.base_width, g_av.geometry.base_height,
             g_av.geometry.max_width, g_av.geometry.max_height);
    }
    /* v2.0.3: from here on, everything happens inside retro_run
     * (VM boot on the first call, then per-frame GS work). A crash
     * after this step but before the first presented frame is a
     * boot/first-frame crash; the RunFrame side upgrades the step
     * to "game running" once a frame is really on screen. */
    record_bridge_step("game starting");
    LOGI("game loaded: %s", g_game_path);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeRunFrame(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    if (!g_core_loaded || !g_game_loaded || g_shutdown) return JNI_FALSE;
    pthread_mutex_lock(&g_gl_mutex);
    if (g_surface_lost) {
        g_surface_lost = 0;
        destroy_gl_context_locked(); /* releases the old window */
    }
    if (g_surface_new && g_pending_window) {
        g_window = g_pending_window;
        g_pending_window = NULL;
        g_surface_new = 0;
    }
    if (g_hw_active && g_context == EGL_NO_CONTEXT && g_window) {
        if (!create_gl_context_locked()) {
            pthread_mutex_unlock(&g_gl_mutex);
            return JNI_FALSE; /* reason already in g_last_error */
        }
        if (g_hw.context_reset) g_hw.context_reset();
        LOGI("GL context recreated, context_reset called");
    }
    int have_context = (g_context != EGL_NO_CONTEXT);
    pthread_mutex_unlock(&g_gl_mutex);
    if (!have_context) {
        /* No screen to draw to (Home pressed, rotating): pause the
         * game instead of running blind. The next surface recreates
         * the context and play resumes. */
        struct timespec ts;
        ts.tv_sec = 0;
        ts.tv_nsec = 16000000L;
        nanosleep(&ts, NULL);
        return JNI_TRUE;
    }
    /* v2.0.6: a frame bigger than the presentation FBO's storage
     * (flagged by video_cb) grows the storage now — same object
     * ids, before the core renders into it again. */
    if (g_present_fbo && g_present_grow) {
        pthread_mutex_lock(&g_gl_mutex);
        if (g_context != EGL_NO_CONTEXT)
            present_fbo_alloc_locked((int)g_frame_w, (int)g_frame_h);
        g_present_grow = 0;
        pthread_mutex_unlock(&g_gl_mutex);
    }
    g_frame_ready = 0;
    g_retro_run();
    if (g_frame_ready) {
        pthread_mutex_lock(&g_gl_mutex);
        if (g_context != EGL_NO_CONTEXT && g_surface != EGL_NO_SURFACE) {
            /* v2.0.6: stretch the core's frame to the window
             * (fit-centre) before the swap; with no FBO the core
             * rendered to the window itself and there is nothing
             * to present. */
            if (g_present_fbo) present_to_window_locked();
            if (eglSwapBuffers(g_display, g_surface)) {
                g_frames_presented++;
                /* v2.0.3: the first frame is on screen — the run
                 * phase is proven reached (see nativeLoadGame). */
                if (g_frames_presented == 1 && !g_run_step_recorded) {
                    g_run_step_recorded = 1;
                    record_bridge_step("game running");
                }
            }
            else log_egl("eglSwapBuffers");
        }
        pthread_mutex_unlock(&g_gl_mutex);
        g_fps_frames++;
        long now = (long)(time(NULL));
        if (g_fps_second == 0) g_fps_second = now;
        if (now - g_fps_second >= 1) {
            LOGI("fps: %ld (target %.2f)", g_fps_frames, g_av.timing.fps);
            g_fps_frames = 0;
            g_fps_second = now;
        }
    }
    return g_shutdown ? JNI_FALSE : JNI_TRUE;
}

JNIEXPORT jdouble JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeGetFps(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return g_av.timing.fps;
}

JNIEXPORT jdouble JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeGetSampleRate(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return g_av.timing.sample_rate;
}

JNIEXPORT jfloat JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeGetAspectRatio(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    /* libretro: aspect_ratio 0 means "use base_width/base_height".
     * The geometry arrives via SET_SYSTEM_AV_INFO / SET_GEOMETRY
     * during load and retro_get_system_av_info at the end of
     * nativeLoadGame, so this is only meaningful after load. */
    if (g_av.geometry.aspect_ratio > 0) return g_av.geometry.aspect_ratio;
    if (g_av.geometry.base_width > 0 && g_av.geometry.base_height > 0)
        return (float)g_av.geometry.base_width / (float)g_av.geometry.base_height;
    return 4.0f / 3.0f;
}

JNIEXPORT void JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeSetButton(JNIEnv *env, jobject thiz,
        jint id, jboolean pressed) {
    (void)env;
    (void)thiz;
    if (id >= 0 && id < 16) g_pad[id] = pressed ? 1 : 0;
}

JNIEXPORT void JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeSetAnalog(JNIEnv *env, jobject thiz,
        jint index, jint x, jint y) {
    (void)env;
    (void)thiz;
    if (x < -32767) x = -32767;
    if (x > 32767) x = 32767;
    if (y < -32767) y = -32767;
    if (y > 32767) y = 32767;
    if (index == LR_ANALOG_LEFT) {
        g_analog_lx = (int16_t)x;
        g_analog_ly = (int16_t)y;
    } else if (index == LR_ANALOG_RIGHT) {
        g_analog_rx = (int16_t)x;
        g_analog_ry = (int16_t)y;
    }
}

JNIEXPORT jstring JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeGetLastError(JNIEnv *env, jobject thiz) {
    (void)thiz;
    return (*env)->NewStringUTF(env, g_last_error);
}

/* Video diagnostics for the Kotlin 5 s check (see g_video_cb_total /
 * g_frames_presented above). */
JNIEXPORT jlong JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeGetVideoCallbacks(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jlong)g_video_cb_total;
}

JNIEXPORT jlong JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeGetFramesPresented(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jlong)g_frames_presented;
}

/* ----- Fast-core pinning (v2.0.11) -----
 *
 * The phone (Dimensity 6300) mixes two fast Cortex-A76 cores
 * with six slow Cortex-A55s, and the Android scheduler is free
 * to park the emulation thread on the slow cluster — where a
 * core that is already the bottleneck loses roughly another
 * factor of two. The bridge cannot raise the engine's ceiling,
 * but it can stop the scheduler from lowering the floor: this
 * entry, called by the core thread itself as its first action,
 * reads every online CPU's maximum frequency from sysfs, finds
 * the fastest cluster, and restricts the calling thread to it
 * with sched_setaffinity.
 *
 * Everything fails soft: unreadable sysfs, a single uniform
 * cluster (the TV's identical cores — pinning would restrict
 * the thread to the set it already has, so it is reported as
 * no pin), or a refused affinity call all leave scheduling
 * exactly as the system chose it. The return value says what
 * happened: the number of fast cores pinned to, or 0 when no
 * pin was applied. Only the core thread is pinned; the audio
 * drain thread keeps its own priority and its tiny workload on
 * whatever core the scheduler likes, so it never contends with
 * the core for the fast pair. */
static long read_cpu_max_freq(int cpu) {
    static const char *const names[] = { "cpuinfo_max_freq", "scaling_max_freq" };
    char path[128];
    for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); i++) {
        snprintf(path, sizeof(path),
                 "/sys/devices/system/cpu/cpu%d/cpufreq/%s", cpu, names[i]);
        FILE *f = fopen(path, "r");
        if (!f) continue;
        long value = -1;
        if (fscanf(f, "%ld", &value) != 1) value = -1;
        fclose(f);
        if (value > 0) return value;
    }
    return -1;
}

JNIEXPORT jint JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativePinCurrentThreadToFastCores(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    long online_l = sysconf(_SC_NPROCESSORS_ONLN);
    if (online_l <= 0) online_l = sysconf(_SC_NPROCESSORS_CONF);
    if (online_l <= 0 || online_l > CPU_SETSIZE) {
        LOGW("fast-core pin: cannot count CPUs (%ld), leaving scheduling alone", online_l);
        return 0;
    }
    int online = (int)online_l;
    long freqs[CPU_SETSIZE];
    long fastest = -1;
    int readable = 0;
    for (int i = 0; i < online; i++) {
        freqs[i] = read_cpu_max_freq(i);
        if (freqs[i] > 0) {
            readable++;
            if (freqs[i] > fastest) fastest = freqs[i];
        }
    }
    if (readable == 0 || fastest <= 0) {
        LOGW("fast-core pin: no CPU frequencies readable, leaving scheduling alone");
        return 0;
    }
    cpu_set_t fast_set;
    CPU_ZERO(&fast_set);
    int fast_count = 0;
    for (int i = 0; i < online; i++) {
        if (freqs[i] == fastest) {
            CPU_SET(i, &fast_set);
            fast_count++;
        }
    }
    if (fast_count <= 0 || fast_count >= online) {
        /* One uniform cluster (or, impossibly, none at the top):
         * pinning would not move the thread anywhere it cannot
         * already go, so report "no pin" rather than claim a
         * tweak that did nothing. */
        LOGI("fast-core pin: %d of %d CPUs share the top frequency - uniform cluster, no pin",
             fast_count, online);
        return 0;
    }
    if (sched_setaffinity(0, sizeof(fast_set), &fast_set) != 0) {
        LOGW("fast-core pin: sched_setaffinity failed (%s), leaving scheduling alone",
             strerror(errno));
        return 0;
    }
    LOGI("fast-core pin: core thread pinned to %d fast CPU(s) at %ld kHz", fast_count, fastest);
    return fast_count;
}

JNIEXPORT void JNICALL
Java_com_lynxosretro_app_NativePs2PlayerActivity_nativeClose(JNIEnv *env, jobject thiz) {
    (void)thiz;
    /* Idempotent: the Kotlin side calls this once from the core
     * thread's finally block, but a second call must be harmless. */
    static pthread_mutex_t close_mutex = PTHREAD_MUTEX_INITIALIZER;
    pthread_mutex_lock(&close_mutex);
    if (g_closed) {
        pthread_mutex_unlock(&close_mutex);
        return;
    }
    g_closed = true;
    pthread_mutex_unlock(&close_mutex);
    save_ram();
    if (g_core_loaded) {
        if (g_game_loaded) {
            g_retro_unload_game();
            g_game_loaded = false;
        }
        g_retro_deinit();
        g_core_loaded = false;
    }
    pthread_mutex_lock(&g_gl_mutex);
    if (g_context != EGL_NO_CONTEXT || g_surface != EGL_NO_SURFACE) {
        destroy_gl_context_locked();
    }
    if (g_pending_window) {
        ANativeWindow_release(g_pending_window);
        g_pending_window = NULL;
    }
    pthread_mutex_unlock(&g_gl_mutex);
    if (g_core_handle) {
        dlclose(g_core_handle);
        g_core_handle = NULL;
    }
    free(g_game_data);
    g_game_data = NULL;
    g_game_size = 0;
    if (g_activity_global) {
        (*env)->DeleteGlobalRef(env, g_activity_global);
        g_activity_global = NULL;
    }
    g_on_audio_batch = NULL;
    /* The PS2 player exited cleanly: forget which core/game was
     * loaded, so a later native crash in another player is not
     * mislabelled as a PS2 crash. The crash file itself is
     * left alone — MainActivity owns reading it. */
    g_crash_core[0] = '\0';
    g_title[0] = '\0';
    LOGI("nativeClose done");
}
