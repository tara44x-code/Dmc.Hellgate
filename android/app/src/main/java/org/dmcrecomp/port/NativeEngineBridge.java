package org.dmcrecomp.port;

import android.view.Surface;

/**
 * JNI bridge to libDmCRecomp.so (Phase 1 PE32 multi-module arena loader,
 * SHA-256 validator, Splash DIB presenter, and atomic XInput gamepad bridge).
 */
public class NativeEngineBridge {

    /** True when libhellgate_trainer.so loaded; the trainer UI stays hidden otherwise. */
    public static final boolean TRAINER_AVAILABLE;

    static {
        System.loadLibrary("DmCRecomp");
        boolean trainer;
        try {
            System.loadLibrary("hellgate_trainer");
            trainer = true;
        } catch (UnsatisfiedLinkError e) {
            android.util.Log.w("HellgateTrainer", "trainer library missing: " + e);
            trainer = false;
        }
        TRAINER_AVAILABLE = trainer;
    }

    public interface EngineCallbacks {
        void onEngineStageChanged(int stage, String message);
        void onSplashVisibilityChanged(boolean visible);
        void onEngineError(String message);
    }

    private volatile EngineCallbacks callbacks;

    public void setCallbacks(EngineCallbacks callbacks) {
        this.callbacks = callbacks;
    }

    /* Invoked from native worker thread via JNI */
    @SuppressWarnings("unused")
    void dispatchStageChanged(int stage, String message) {
        EngineCallbacks cb = callbacks;
        if (cb != null) {
            cb.onEngineStageChanged(stage, message);
        }
    }

    @SuppressWarnings("unused")
    void dispatchEngineError(String message) {
        EngineCallbacks cb = callbacks;
        if (cb != null) {
            cb.onEngineError(message);
        }
    }

    @SuppressWarnings("unused")
    void dispatchSplashVisibility(boolean visible) {
        EngineCallbacks cb = callbacks;
        if (cb != null) {
            cb.onSplashVisibilityChanged(visible);
        }
    }

    public static native void nativeSetRuntimePaths(String nativeLibDir);

    public static native String nativeValidateGameDir(String gameDir);

    /** Vulkan driver selection modes matching shims/d3d9_dxvk_bridge.h */
    public static final int VK_DRIVER_BUNDLED_TURNIP = 0;
    public static final int VK_DRIVER_SYSTEM         = 1;
    public static final int VK_DRIVER_CUSTOM         = 2;

    public static native String nativeStartEngine(
            NativeEngineBridge bridge,
            String gameDir,
            String internalDir,
            int graphicsPreset,
            int fpsCap,
            boolean skipMovies,
            boolean angelDemonToggle,
            int surfaceWidth,
            int surfaceHeight,
            int vulkanDriverMode,
            String customDriverDir,
            String customDriverLib);

    public static native void nativeOnSurfaceCreated(Surface surface, int width, int height);
    public static native void nativeOnSurfaceChanged(int width, int height);
    public static native void nativeOnSurfaceDestroyed();

    public static native void nativeOnSplashSurfaceCreated(Surface surface, int width, int height);
    public static native void nativeOnSplashSurfaceChanged(Surface surface, int width, int height);
    public static native void nativeOnSplashSurfaceDestroyed();

    public static native void nativeUpdateXInput(
            int buttons,
            int leftTrigger,
            int rightTrigger,
            int thumbLX,
            int thumbLY,
            int thumbRX,
            int thumbRY,
            boolean physicalActive);

    public static native long nativeGetPresentCount();

    /** UI context bits for the dynamic touch HUD (see jni_bridge.c). */
    public static final int UICTX_FULLSCREEN_MOVIE = 0x1;
    public static final int UICTX_MENU_MOVIE       = 0x2;
    public static final int UICTX_MAP_MASK         = 0xC;
    public static final int UICTX_MAP_FRONTEND     = 0x4;
    public static final int UICTX_MAP_GAMEPLAY     = 0x8;

    public static native int nativeGetUiContext();

    public static native void nativeShutdown();

    /* ---- Dmc.Hellgate trainer (cpp/trainer.c). Values are raw 32-bit patterns:
     * int32 as-is, float via Float.floatToRawIntBits / Float.intBitsToFloat. ---- */
    public static final int TRAINER_TYPE_INT32 = 0;
    public static final int TRAINER_TYPE_FLOAT = 1;
    public static final int TRAINER_CMP_EXACT = 0;
    public static final int TRAINER_CMP_INCREASED = 1;
    public static final int TRAINER_CMP_DECREASED = 2;
    public static final int TRAINER_CMP_CHANGED = 3;
    public static final int TRAINER_CMP_UNCHANGED = 4;
    public static final long TRAINER_READ_FAILED = 0x100000000L;

    /** Returns hit count, or negative: -1 game not running, -2 out of memory, -3 no scan, -4 too many. */
    public static native long nativeTrainerFirstScan(int type, int bits);
    public static native long nativeTrainerUnknownScan(int type);
    public static native long nativeTrainerNextScan(int cmp, int bits);
    public static native int nativeTrainerGetResults(int[] addrs, int[] values);
    public static native void nativeTrainerReset();
    public static native long nativeTrainerRead(int addr);
    public static native boolean nativeTrainerWrite(int addr, int bits);
    public static native boolean nativeTrainerLock(int slot, int addr, int type, int bits);
    public static native void nativeTrainerUnlock(int slot);
    public static native void nativeTrainerUnlockAll();
    /** Low 16 bits: patched stack-size import slots; above: game threads given 1 GB stacks. */
    public static native long nativeStackHookInfo();
    /** Engine log lines (captured from libDmCRecomp) go to this file for the next crash report. */
    public static native void nativeSetEngineLogFile(String path);

    /* ---- engine-aware trainer (cpp/trainer/ue3.c): rules by Unreal property name ---- */
    public static final int UE3_PAWN = 0, UE3_CONTROLLER = 1, UE3_PRI = 2, UE3_WORLD = 3;
    /** Keeps target.prop = target.src (if src is not null) or = value, every 100 ms. */
    public static native boolean nativeUe3SetRule(int slot, boolean on, int target, String prop, String src, float value);
    public static native boolean nativeUe3WriteOnce(int target, String prop, float value);
    public static final int UE3_ENEMIES = 4, UE3_SEARCH = 5;
    public static final int UE3_MODE_SET = 0, UE3_MODE_KEEP_MAX = 1, UE3_MODE_CLAMP_MAX = 2;
    /** Like nativeUe3SetRule; prop/src may be patterns ("*Orb*|!*Used*"), with a mode. */
    public static native boolean nativeUe3SetRuleEx(int slot, boolean on, int target, String prop, String src,
                                                    float value, int mode);
    /** What a rule found, e.g. "OK = 1000" or "searching…". */
    public static native String nativeUe3RuleStatus(int slot);
    /** Orb wallet search inside game-state objects: hits holding <value> (refine keeps matching ones). */
    public static native int nativeUe3ValueScan(int value, boolean refine);
    /** Lets menu movies (upgrade previews) play after the skipped intro logos. 1 on, 0 already, -1 n/a. */
    public static native int nativeEnableMenuMovies();

    public static void enableMenuMovies() {
        if (!TRAINER_AVAILABLE) return;
        try { nativeEnableMenuMovies(); } catch (Throwable ignored) { }
    }
    /** Keeps the current scan hits (1..8) at <value> in rule <slot>. */
    public static native boolean nativeUe3ValueLock(int slot, float value);
    /** Calibration result plus the interesting properties of the player objects. */
    public static native String nativeUe3Report();

    public static void startEngineLog(java.io.File file) {
        if (!TRAINER_AVAILABLE) return;
        try { nativeSetEngineLogFile(file.getAbsolutePath()); } catch (Throwable ignored) { }
    }

    public static String stackHookSummary() {
        if (!TRAINER_AVAILABLE) return "stack hook: library missing";
        try {
            long v = nativeStackHookInfo();
            return "stack hook: " + (v & 0xFFFF) + " slot(s) patched, " + (v >>> 16) + " thread(s) at 1 GB";
        } catch (Throwable t) {
            return "stack hook: unavailable";
        }
    }
}
