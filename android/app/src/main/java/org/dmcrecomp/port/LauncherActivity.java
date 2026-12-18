package org.dmcrecomp.port;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Context;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.os.BatteryManager;
import android.os.PowerManager;
import android.view.PixelCopy;
import android.widget.Toast;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Launcher + Game Activity for DmC: Devil May Cry (arm64-v8a static recomp).
 * The launcher UI is portrait (game logo read at runtime from the user's own .exe,
 * "Made by Sinn" credit + watermark); pressing START rotates to sensorLandscape and
 * waits for the landscape layout before the engine boots, and gameplay stays landscape.
 * Also handles immersive shortEdges fullscreen, BYOD folder selection with 16-binary
 * SHA-256 verification, 6-DLC badges, mobile DevilEngine.ini generation, Splash DIB
 * presentation, and XInput gamepad bridging.
 */
public class LauncherActivity extends Activity
        implements SurfaceHolder.Callback,
                   NativeEngineBridge.EngineCallbacks,
                   GamepadInputMapper.OnPhysicalStateListener {

    private static final String PREFS_NAME     = "dmc_recomp_launcher";
    private static final String KEY_GAME_DIR   = "game_dir";
    private static final String KEY_PRESET     = "graphics_preset";
    private static final String KEY_PERF_BOOST = "perf_boost";
    private static final String KEY_FPS_IDX    = "fps_idx";
    private static final String KEY_SKIP_MOVIE = "skip_movies";
    private static final String KEY_TOGGLE_ST  = "toggle_stances";
    private static final String KEY_CAM_SENS   = "camera_sens_x10";   /* 3..30 = 0.3x..3.0x */
    private static final String KEY_VK_DRIVER  = "vulkan_driver_id";
    private static final String KEY_UI_SOUNDS  = "ui_sounds";
    private static final String KEY_TRAINER_FAB = "trainer_fab";
    /* Dmc.Hellgate extras: saved directly by their own controls */
    private static final String KEY_LANG        = "ui_language";      /* system | en | ar */
    private static final String KEY_HUD_SIZE    = "hud_size_pct";     /* 70..130 */
    private static final String KEY_HUD_OPACITY = "hud_opacity_pct";  /* 30..100 */
    private static final String KEY_HAPTICS     = "hud_haptics";
    private static final String KEY_SHOT_FAB    = "screenshot_fab";
    private static final String KEY_PERF_DETAIL = "perf_details";
    private static final String KEY_AUTO_THERM  = "auto_thermal";
    private static final String KEY_OVERHEATED  = "overheated_last_session";
    private static final String KEY_UPD_LAST    = "update_check_ms";
    private static final String KEY_HUD_STYLE   = "hud_style";
    private static final String KEY_HIDE_PAD    = "hide_with_controller";
    private static final String KEY_ADPF        = "adpf_hints";
    private static final String KEY_HIGH_HZ     = "high_refresh";
    private static final int REQ_BACKUP_SAVES   = 2101;
    private static final int REQ_RESTORE_SAVES  = 2102;
    private static final int    CAM_SENS_MIN_X10 = 3;
    private static final int    CAM_SENS_DEF_X10 = 10;

    private static final int REQ_PICK_GAME_DIR    = 2001;
    private static final int REQ_STORAGE_PERM     = 2002;
    private static final int REQ_MANAGE_ALL_FILES = 2003;
    private static final int REQ_PICK_DRIVER_ZIP  = 2004;

    /* Spinner order (low -> high resolution), preserving canonical preset IDs
     * (0=720p, 1=900p, 2=1080p, 3=540p) for SharedPreferences and JNI/C parity. */
    private static final int[] PRESET_VALUES = new int[] {
            ConfigGenerator.PRESET_ULTRA_PERFORMANCE_540P,
            ConfigGenerator.PRESET_PERFORMANCE_720P,
            ConfigGenerator.PRESET_BALANCED_900P,
            ConfigGenerator.PRESET_HIGH_1080P
    };
    private static final int[] FPS_CAP_VALUES = new int[] { 60, 30, 0, 90, 120 };

    private final NativeEngineBridge engineBridge = new NativeEngineBridge();
    private final GamepadInputMapper gamepadMapper = new GamepadInputMapper();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();

    private SurfaceView vulkanSurfaceView;
    private SplashSurfaceView splashSurfaceView;
    private View launcherContainer;
    private TouchGamepadOverlayView touchGamepadOverlay;
    private TextView txtFpsCounter;

    private final Handler fpsHandler = new Handler(Looper.getMainLooper());
    private long lastFpsSampleMs = 0L;
    private long lastFpsPresents = 0L;
    private boolean fpsPolling = false;
    private final Runnable fpsPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!fpsPolling || !gameplayActive) {
                return;
            }
            long nowMs = SystemClock.elapsedRealtime();
            long nowPresents = NativeEngineBridge.nativeGetPresentCount();
            if (lastFpsSampleMs > 0L && nowMs > lastFpsSampleMs) {
                long dtMs = nowMs - lastFpsSampleMs;
                long df = Math.max(0L, nowPresents - lastFpsPresents);
                double fps = (df * 1000.0) / (double) dtMs;
                int fpsRounded = (int) Math.round(fps);
                String text = (fps >= 0.5)
                        ? String.format(Locale.US, "%d FPS · %.1f ms", fpsRounded, 1000.0 / fps)
                        : "0 FPS";
                boolean movie = false;
                try {
                    movie = (NativeEngineBridge.nativeGetUiContext() & NativeEngineBridge.UICTX_FULLSCREEN_MOVIE) != 0;
                } catch (Throwable ignored) { }
                if (movie) {
                    /* Bink movies play at their own 30 fps: not a performance drop */
                    text = String.format(Locale.US, "🎬 %d FPS", fpsRounded);
                }
                int thermal = currentThermalStatus();
                if (chkPerfDetails != null && chkPerfDetails.isChecked()) {
                    text = text + batteryText() + (thermal >= PowerManager.THERMAL_STATUS_SEVERE ? " 🔥" : "");
                }
                if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) {
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putBoolean(KEY_OVERHEATED, true).apply();
                    if (!hotWarned) {
                        hotWarned = true;
                        Toast.makeText(LauncherActivity.this, R.string.thermal_hot_toast, Toast.LENGTH_LONG).show();
                    }
                }
                txtFpsCounter.setText(text);
                if (perfHints != null && chkAdpf != null && chkAdpf.isChecked() && fps >= 0.5) {
                    perfHints.tick((long) (1_000_000_000.0 / fps));
                }
                if (movie) {
                    txtFpsCounter.setTextColor(Color.parseColor("#CBD5E1"));
                } else if (fps >= 50.0) {
                    txtFpsCounter.setTextColor(Color.parseColor("#4ADE80"));
                } else if (fps >= 30.0) {
                    txtFpsCounter.setTextColor(Color.parseColor("#FACC15"));
                } else {
                    txtFpsCounter.setTextColor(Color.parseColor("#F87171"));
                }
            }
            lastFpsSampleMs = nowMs;
            lastFpsPresents = nowPresents;
            fpsHandler.postDelayed(this, 500L);
        }
    };

    private View storageBanner;
    private Button btnGrantStorage;
    private Button btnSelectGameDir;
    private Button btnStart;
    private ProgressBar launchProgress;
    private TextView txtGameDirStatus;
    private TextView txtEngineStatus;
    private TextView txtViewportInfo;
    private Spinner spnGraphicsPreset;
    private Spinner spnFpsCap;
    private CheckBox chkPerfBoost;
    private TextView txtPerfBoostHint;
    private Spinner spnVulkanDriver;
    private Button btnAddDriver;
    private Button btnRemoveDriver;
    private TextView txtDriverStatus;
    private TextView chipVulkan;
    private CheckBox chkSkipMovies;
    private CheckBox chkToggleStances;
    private SeekBar seekCameraSens;
    private TextView txtCameraSensValue;
    private TextView[] dlcBadges;
    private ImageView imgGameLogo;
    private ImageView imgLogoWatermark;
    private TextView txtDeviceInfo;
    private TextView txtGamepadStatus;
    private String logoLoadedForDir;
    private Runnable pendingLandscapeLaunch;

    /* ---- Dmc.Hellgate launcher ---- */
    private LoopingVideoView themeVideo;
    private View contentPanel;
    private View[] pages;
    private Button[] menuButtons;
    private int currentPage = -1;
    private UiSfx sfx;
    private CheckBox chkUiSounds;
    private CheckBox chkTrainerButton;
    private TextView txtTabletHint;
    private View btnTrainerFab;
    private FrameLayout trainerHost;
    private TrainerPanel trainerPanel;
    private CheckBox chkHaptics, chkScreenshotButton, chkPerfDetails, chkAutoThermal;
    private SeekBar seekHudSize, seekHudOpacity;
    private TextView txtHudSizeValue, txtHudOpacityValue, txtUpdateStatus, txtSavesStatus;
    private View btnScreenshotFab;
    private TextView btnSlowFab;
    private CheckBox chkGyro, chkGyroInvX, chkGyroInvY;
    private SeekBar seekGyroSens;
    private TextView txtGyroSens;
    private CheckBox chkSlowButton;
    private LinearLayout hudEditBar;
    private static final String KEY_HUD_CUSTOM = "hud_custom_layout";
    private static final String KEY_SLOW_FAB = "slow_fab";
    private boolean hotWarned = false;
    private CheckBox chkHideWithController;
    private CheckBox chkAdpf, chkHighRefresh;
    private PerfHints perfHints;
    private Spinner spnResolution, spnShadows, spnTextures, spnAniso, spnPostFx, spnCloth, spnScreenMode;
    private LoopingVideoView splashVideo;
    private View splashCover;
    /** True from Start until the game is playable: the video covers splash + loading. */
    private boolean splashVideoSession = false;
    private CheckBox chkSplashVideo;
    private static final int[] RES_HEIGHTS = { 0, 540, 630, 720, 810, 900, 1008, 1080 };
    private int hudStyle = 0;
    private boolean l3Down = false, r3Down = false;

    private String selectedGameDir;
    private boolean gameDirValid;
    private boolean launchBusy;
    private boolean gameplayActive;

    private final boolean isAdrenoDevice = VulkanDriverManager.isAdrenoDevice();
    private List<VulkanDriverManager.DriverEntry> driverEntries = new ArrayList<>();
    private String selectedDriverId = VulkanDriverManager.ID_BUNDLED_TURNIP;
    private boolean driverImportBusy = false;
    private boolean suppressDriverSpinnerEvent = false;
    private boolean savedPerfBoostPref = false;
    private boolean suppressGraphicsUiEvents = false;

    private int panelWidth    = 1280;
    private int panelHeight   = 720;
    private int surfaceWidth  = 1280;
    private int surfaceHeight = 720;
    private boolean surfaceReady = false;

    private boolean engineEverStarted = false;
    private boolean exitDialogShown = false;

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (closeHudEditor(false)) return;
        if (gameplayActive || launchBusy) {
            confirmExitGame();
            return;
        }
        super.onBackPressed();
    }

    private void confirmExitGame() {
        if (exitDialogShown) return;
        exitDialogShown = true;
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.exit_game_title)
                .setMessage(R.string.exit_game_msg)
                .setPositiveButton(R.string.exit_game_yes, (d, w) -> exitProcessCleanly())
                .setNegativeButton(R.string.exit_game_no, null)
                .setOnDismissListener(d -> {
                    exitDialogShown = false;
                    applyImmersiveFullscreen();
                })
                .show();
    }

    /** Ends the app without running the engine teardown (see onDestroy). */
    private void exitProcessCleanly() {
        try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putLong(CrashReport.KEY_INTENTIONAL_EXIT, System.currentTimeMillis()).commit();
        } catch (Exception ignored) { }
        try { finishAndRemoveTask(); } catch (Exception ignored) { }
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    /** Keeps the system back gesture away from the move stick and the action buttons. */
    private void installGestureExclusion() {
        if (touchGamepadOverlay == null) return;
        touchGamepadOverlay.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l, h = b - t;
            if (w <= 0 || h <= 0) return;
            float dens = getResources().getDisplayMetrics().density;
            int edge = Math.round(56 * dens), tall = Math.round(200 * dens);
            java.util.List<android.graphics.Rect> rects = new java.util.ArrayList<>();
            rects.add(new android.graphics.Rect(0, Math.max(0, h - tall), edge, h));
            rects.add(new android.graphics.Rect(w - edge, Math.max(0, h - tall), w, h));
            v.setSystemGestureExclusionRects(rects);
        });
    }

    /** Applies the language chosen on the System page (system default, English or Arabic). */
    @Override
    protected void attachBaseContext(Context base) {
        String lang = "system";
        try {
            lang = base.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_LANG, "system");
        } catch (Exception ignored) { }
        if ("en".equals(lang) || "ar".equals(lang)) {
            Locale loc = new Locale(lang);
            Locale.setDefault(loc);
            Configuration cfg = new Configuration(base.getResources().getConfiguration());
            cfg.setLocale(loc);
            base = base.createConfigurationContext(cfg);
        }
        super.attachBaseContext(base);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashReport.install(this);   /* before anything native loads */
        /* Dmc.Hellgate: the launcher is landscape like the game (tablet first). */
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        NativeEngineBridge.nativeSetRuntimePaths(getApplicationInfo().nativeLibraryDir);

        setContentView(R.layout.activity_launcher);
        applyImmersiveFullscreen();

        engineBridge.setCallbacks(this);
        gamepadMapper.setListener(this);

        initViews();
        initLandscapeMetrics();
        initBrandingAndDeviceInfo();
        restoreSavedPreferences();
        updateStoragePermissionBanner();
        gamepadMapper.detectConnectedGamepads();
        updateGamepadStatusLabel();
        refreshStartButtonState();
        getWindow().getDecorView().post(() -> CrashReport.showIfAny(this));
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveFullscreen();
        updateStoragePermissionBanner();
        gamepadMapper.detectConnectedGamepads();
        updateGamepadStatusLabel();
        if (gameplayActive) {
            startFpsOverlay();
            startGyro();
        } else if (themeVideo != null && launcherContainer.getVisibility() == View.VISIBLE) {
            themeVideo.resumePlayback();
        }
    }

    @Override
    protected void onPause() {
        stopFpsOverlay(false);
        if (touchGamepadOverlay != null) touchGamepadOverlay.stopGyro();
        if (themeVideo != null) themeVideo.pausePlayback();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveFullscreen();
        }
    }

    @Override
    protected void onDestroy() {
        stopFpsOverlay(true);
        if (sfx != null) sfx.release();
        if (engineEverStarted) {
            /* Dmc.Hellgate: tearing the engine down while its game threads still run made them
             * hit unmapped memory / unregistered HLE slots (SIGSEGV, [HLE_UNBOUND] abort).
             * Once the game has run, leave by ending the process instead. */
            exitProcessCleanly();
            return;
        }
        NativeEngineBridge.nativeShutdown();
        ioExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int kc = event.getKeyCode();
        /* Back (button or edge-swipe gesture) during the game asks first instead of closing. */
        if (kc == KeyEvent.KEYCODE_BACK && (gameplayActive || launchBusy)
                && (trainerHost == null || trainerHost.getVisibility() != View.VISIBLE)) {
            if (event.getAction() == KeyEvent.ACTION_UP) confirmExitGame();
            return true;
        }
        /* Controller: L3 + R3 together toggles the trainer; B closes it. */
        if (kc == KeyEvent.KEYCODE_BUTTON_THUMBL || kc == KeyEvent.KEYCODE_BUTTON_THUMBR) {
            boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
            if (kc == KeyEvent.KEYCODE_BUTTON_THUMBL) l3Down = down; else r3Down = down;
            if (down && l3Down && r3Down && event.getRepeatCount() == 0 && gameplayActive) {
                if (trainerHost != null && trainerHost.getVisibility() == View.VISIBLE) closeTrainer();
                else openTrainer();
                return true;
            }
        }
        if (kc == KeyEvent.KEYCODE_BUTTON_B && trainerHost != null && trainerHost.getVisibility() == View.VISIBLE) {
            if (event.getAction() == KeyEvent.ACTION_UP) closeTrainer();
            return true;
        }
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (trainerHost != null && trainerHost.getVisibility() == View.VISIBLE) {
                if (event.getAction() == KeyEvent.ACTION_UP) closeTrainer();
                return true;
            }
            if (!gameplayActive && currentPage >= 0) {
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    if (sfx != null) sfx.back();
                    showPage(-1);
                }
                return true;
            }
        }
        if (trainerHost != null && trainerHost.getVisibility() == View.VISIBLE) {
            return super.dispatchKeyEvent(event);   /* trainer open: keys go to its widgets */
        }
        if (gamepadMapper.onKeyEvent(event)) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (gamepadMapper.onGenericMotionEvent(event)) {
            return true;
        }
        return super.dispatchGenericMotionEvent(event);
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveFullscreen() {
        Window window = getWindow();
        if (window == null) return;

        WindowManager.LayoutParams lp = window.getAttributes();
        lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        window.setAttributes(lp);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    private void initViews() {
        vulkanSurfaceView   = findViewById(R.id.vulkanSurfaceView);
        splashSurfaceView   = findViewById(R.id.splashSurfaceView);
        launcherContainer   = findViewById(R.id.launcherContainer);
        touchGamepadOverlay = findViewById(R.id.touchGamepadOverlay);
        txtFpsCounter       = findViewById(R.id.txtFpsCounter);

        storageBanner       = findViewById(R.id.storageBanner);
        btnGrantStorage     = findViewById(R.id.btnGrantStorage);
        btnSelectGameDir    = findViewById(R.id.btnSelectGameDir);
        btnStart            = findViewById(R.id.btnStart);
        launchProgress      = findViewById(R.id.launchProgress);
        txtGameDirStatus    = findViewById(R.id.txtGameDirStatus);
        txtEngineStatus     = findViewById(R.id.txtEngineStatus);
        txtViewportInfo     = findViewById(R.id.txtViewportInfo);
        spnGraphicsPreset   = findViewById(R.id.spnGraphicsPreset);
        spnFpsCap           = findViewById(R.id.spnFpsCap);
        chkPerfBoost        = findViewById(R.id.chkPerfBoost);
        txtPerfBoostHint    = findViewById(R.id.txtPerfBoostHint);
        spnVulkanDriver     = findViewById(R.id.spnVulkanDriver);
        btnAddDriver        = findViewById(R.id.btnAddDriver);
        btnRemoveDriver     = findViewById(R.id.btnRemoveDriver);
        txtDriverStatus     = findViewById(R.id.txtDriverStatus);
        chipVulkan          = findViewById(R.id.chipVulkan);
        chkSkipMovies       = findViewById(R.id.chkSkipMovies);
        chkToggleStances    = findViewById(R.id.chkToggleStances);
        seekCameraSens      = findViewById(R.id.seekCameraSens);
        txtCameraSensValue  = findViewById(R.id.txtCameraSensValue);
        seekCameraSens.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                updateCameraSensLabel();
            }
            @Override
            public void onStartTrackingTouch(SeekBar sb) { }
            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                savePreferences();
            }
        });
        imgGameLogo         = findViewById(R.id.imgGameLogo);
        imgLogoWatermark    = findViewById(R.id.imgLogoWatermark);
        txtDeviceInfo       = findViewById(R.id.txtDeviceInfo);
        txtGamepadStatus    = findViewById(R.id.txtGamepadStatus);

        dlcBadges = new TextView[] {
                findViewById(R.id.badgeDlcVergil),
                findViewById(R.id.badgeDlcBloody),
                findViewById(R.id.badgeDlcDante),
                findViewById(R.id.badgeDlcBone),
                findViewById(R.id.badgeDlcSamurai),
                findViewById(R.id.badgeDlcGold)
        };

        ArrayAdapter<String> presetAdapter = new ArrayAdapter<>(
                this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[] {
                        "Ultra Performance (540p • Max FPS)",
                        "Performance (720p • Low RAM)",
                        "Balanced (900p • APEX Cloth)",
                        "High (1080p • High Shadows)"
                });
        spnGraphicsPreset.setAdapter(presetAdapter);
        spnGraphicsPreset.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                int preset = presetForSpinnerPosition(position);
                updatePerfBoostUiState();
                if (!suppressGraphicsUiEvents) {
                    savePreferences();
                }
                if (!launchBusy && !gameplayActive) {
                    applyPresetSurfaceSize(preset);
                }
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        chkPerfBoost.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (suppressGraphicsUiEvents) return;
            if (selectedGraphicsPreset() != ConfigGenerator.PRESET_ULTRA_PERFORMANCE_540P) {
                savedPerfBoostPref = isChecked;
                savePreferences();
            }
            updateViewportLabel();
        });

        ArrayAdapter<String> fpsAdapter = new ArrayAdapter<>(
                this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[] { "60 FPS (Recommended)", "30 FPS (Battery)", "Uncapped", "90 FPS", "120 FPS" });
        spnFpsCap.setAdapter(fpsAdapter);

        spnVulkanDriver.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (suppressDriverSpinnerEvent) return;
                if (position >= 0 && position < driverEntries.size()) {
                    VulkanDriverManager.DriverEntry entry = driverEntries.get(position);
                    if (entry.id.equals(selectedDriverId)) return;
                    selectedDriverId = entry.id;
                    savePreferences();
                    updateDriverUiState(null, false);
                }
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        vulkanSurfaceView.getHolder().addCallback(this);

        btnGrantStorage.setOnClickListener(v -> requestStorageAccess());
        btnSelectGameDir.setOnClickListener(v -> openGameDirPicker());
        btnAddDriver.setOnClickListener(v -> openDriverZipPicker());
        btnRemoveDriver.setOnClickListener(v -> removeSelectedCustomDriver());
        btnStart.setOnClickListener(v -> startEngineLaunch());
        initHellgateUi();
    }

    @SuppressWarnings("deprecation")
    private void initLandscapeMetrics() {
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int w = Math.max(dm.widthPixels, dm.heightPixels);
        int h = Math.max(1, Math.min(dm.widthPixels, dm.heightPixels));
        panelWidth    = Math.max(w, 2);
        panelHeight   = Math.max(h, 2);
        surfaceWidth  = panelWidth;
        surfaceHeight = panelHeight;
        updateViewportLabel();
    }

    private void initBrandingAndDeviceInfo() {
        String version = "?";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException ignored) {}
        TextView chipVersion = findViewById(R.id.chipVersion);
        chipVersion.setText(getString(R.string.chip_version_fmt, version));

        TextView txtCopyright = findViewById(R.id.txtCopyright);
        txtCopyright.setText(getString(R.string.copyright_fmt, Calendar.getInstance().get(Calendar.YEAR)));

        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        if (am != null) am.getMemoryInfo(mi);
        double ramGb = mi.totalMem / (1024.0 * 1024.0 * 1024.0);

        String soc = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                ? (Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL) : Build.HARDWARE;
        String abi = (Build.SUPPORTED_ABIS.length > 0) ? Build.SUPPORTED_ABIS[0] : "?";

        txtDeviceInfo.setText(String.format(Locale.US,
                "Model    %s %s\nAndroid  %s (API %d)\nSoC      %s\nRAM      %.1f GB\nABI      %s\nPanel    %d × %d",
                Build.MANUFACTURER, Build.MODEL,
                Build.VERSION.RELEASE, Build.VERSION.SDK_INT,
                soc, ramGb, abi, panelWidth, panelHeight));
    }

    private void updateGamepadStatusLabel() {
        if (txtGamepadStatus == null) return;
        boolean physical = gamepadMapper.isPhysicalConnected();
        txtGamepadStatus.setText(physical ? R.string.gamepad_physical : R.string.gamepad_touch);
        txtGamepadStatus.setTextColor(getColor(physical ? R.color.status_ok : R.color.text_secondary));
    }

    /** Loads the logo from the user's own DMC-DevilMayCry.exe icon resources (BYOD, never bundled). */
    private void loadGameLogoAsync(final String dirPath) {
        if (dirPath.equals(logoLoadedForDir)) return;
        ioExecutor.execute(() -> {
            final Bitmap logo = GameLogoExtractor.loadFromGameDir(dirPath);
            if (logo == null) return;
            runOnUiThread(() -> {
                logoLoadedForDir = dirPath;
                imgGameLogo.setImageBitmap(logo);
                imgLogoWatermark.setImageBitmap(logo);
            });
        });
    }

    private int presetForSpinnerPosition(int pos) {
        if (pos < 0 || pos >= PRESET_VALUES.length) {
            return ConfigGenerator.PRESET_PERFORMANCE_720P;
        }
        return PRESET_VALUES[pos];
    }

    private int selectedGraphicsPreset() {
        if (spnGraphicsPreset == null) return ConfigGenerator.PRESET_PERFORMANCE_720P;
        return presetForSpinnerPosition(spnGraphicsPreset.getSelectedItemPosition());
    }

    private int spinnerPositionForPreset(int preset) {
        for (int i = 0; i < PRESET_VALUES.length; ++i) {
            if (PRESET_VALUES[i] == preset) return i;
        }
        return 1; /* ConfigGenerator.PRESET_PERFORMANCE_720P */
    }

    private boolean isPerformanceBoostEffective(int preset) {
        return preset == ConfigGenerator.PRESET_ULTRA_PERFORMANCE_540P || savedPerfBoostPref;
    }

    private void updatePerfBoostUiState() {
        if (chkPerfBoost == null) return;
        int preset = selectedGraphicsPreset();
        boolean isUltra = (preset == ConfigGenerator.PRESET_ULTRA_PERFORMANCE_540P);
        boolean busy = launchBusy || driverImportBusy;
        boolean prevSuppress = suppressGraphicsUiEvents;
        suppressGraphicsUiEvents = true;
        chkPerfBoost.setChecked(isUltra || savedPerfBoostPref);
        chkPerfBoost.setEnabled(!busy && !isUltra);
        chkPerfBoost.setAlpha(isUltra ? 0.72f : (busy ? 0.5f : 1.0f));
        suppressGraphicsUiEvents = prevSuppress;
        if (txtPerfBoostHint != null) {
            txtPerfBoostHint.setText(isUltra ? R.string.chk_perf_boost_ultra_hint : R.string.chk_perf_boost_hint);
        }
    }

    private void updateViewportLabel() {
        if (txtViewportInfo == null) return;
        int preset = selectedGraphicsPreset();
        int[] render = effectiveRenderSize(preset);
        String base = (render[0] == panelWidth && render[1] == panelHeight)
                ? getString(R.string.viewport_fmt, panelWidth, panelHeight)
                : String.format(Locale.US, "Render: %d × %d → Panel: %d × %d",
                        render[0], render[1], panelWidth, panelHeight);
        txtViewportInfo.setText(isPerformanceBoostEffective(preset)
                ? (base + " • Shadows/Post-FX Off")
                : base);
    }

    /** Render size from the preset, or from Advanced Graphics → Render resolution when set. */
    private int[] effectiveRenderSize(int preset) {
        int customH = (spnResolution != null) ? customRenderHeight() : 0;
        if (customH > 0) {
            return new int[] { Math.max(customH, Math.round(panelWidth * (customH / (float) panelHeight))) & ~1, customH };
        }
        return ConfigGenerator.computeRenderSize(preset, panelWidth, panelHeight);
    }

    private void applyPresetSurfaceSize(int preset) {
        int[] render = effectiveRenderSize(preset);
        if (vulkanSurfaceView != null && surfaceReady) {
            vulkanSurfaceView.getHolder().setFixedSize(render[0], render[1]);
        }
        updateViewportLabel();
    }

    private void restoreSavedPreferences() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        suppressGraphicsUiEvents = true;
        int savedPreset = prefs.getInt(KEY_PRESET, ConfigGenerator.PRESET_PERFORMANCE_720P);
        spnGraphicsPreset.setSelection(spinnerPositionForPreset(savedPreset), false);
        savedPerfBoostPref = prefs.getBoolean(KEY_PERF_BOOST, false);
        spnFpsCap.setSelection(Math.max(0, Math.min(FPS_CAP_VALUES.length - 1, prefs.getInt(KEY_FPS_IDX, 0))));
        chkSkipMovies.setChecked(prefs.getBoolean(KEY_SKIP_MOVIE, true));
        chkToggleStances.setChecked(prefs.getBoolean(KEY_TOGGLE_ST, true));
        chkUiSounds.setChecked(prefs.getBoolean(KEY_UI_SOUNDS, true));
        sfx.setEnabled(chkUiSounds.isChecked());
        chkTrainerButton.setChecked(prefs.getBoolean(KEY_TRAINER_FAB, true));
        int sensX10 = Math.max(CAM_SENS_MIN_X10, Math.min(CAM_SENS_MIN_X10 + seekCameraSens.getMax(),
                prefs.getInt(KEY_CAM_SENS, CAM_SENS_DEF_X10)));
        seekCameraSens.setProgress(sensX10 - CAM_SENS_MIN_X10);
        suppressGraphicsUiEvents = false;
        updatePerfBoostUiState();
        updateCameraSensLabel();
        updateViewportLabel();

        selectedDriverId = prefs.getString(KEY_VK_DRIVER, VulkanDriverManager.ID_BUNDLED_TURNIP);
        reloadDriverList(selectedDriverId, null, false);

        String savedDir = prefs.getString(KEY_GAME_DIR, null);
        if (savedDir != null && !savedDir.isEmpty()) {
            validateGameDirAsync(savedDir);
        }
    }

    private void savePreferences() {
        SharedPreferences.Editor ed = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit();
        if (selectedGameDir != null) {
            ed.putString(KEY_GAME_DIR, selectedGameDir);
        }
        ed.putInt(KEY_PRESET, selectedGraphicsPreset());
        ed.putBoolean(KEY_PERF_BOOST, savedPerfBoostPref);
        ed.putInt(KEY_FPS_IDX, spnFpsCap.getSelectedItemPosition());
        ed.putBoolean(KEY_SKIP_MOVIE, chkSkipMovies.isChecked());
        ed.putBoolean(KEY_TOGGLE_ST, chkToggleStances.isChecked());
        ed.putBoolean(KEY_UI_SOUNDS, chkUiSounds.isChecked());
        ed.putBoolean(KEY_TRAINER_FAB, chkTrainerButton.isChecked());
        ed.putInt(KEY_CAM_SENS, cameraSensX10());
        ed.putString(KEY_VK_DRIVER, selectedDriverId);
        ed.apply();
    }

    private int cameraSensX10() {
        return CAM_SENS_MIN_X10 + (seekCameraSens != null ? seekCameraSens.getProgress() : CAM_SENS_DEF_X10 - CAM_SENS_MIN_X10);
    }

    private void updateCameraSensLabel() {
        if (txtCameraSensValue == null) return;
        int v = cameraSensX10();
        txtCameraSensValue.setText(getString(R.string.camera_sens_value, v / 10, v % 10));
    }

    private boolean hasFullStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void updateStoragePermissionBanner() {
        storageBanner.setVisibility(hasFullStorageAccess() ? View.GONE : View.VISIBLE);
    }

    private void requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivityForResult(intent, REQ_MANAGE_ALL_FILES);
        } else {
            requestPermissions(
                    new String[] {
                            Manifest.permission.READ_EXTERNAL_STORAGE,
                            Manifest.permission.WRITE_EXTERNAL_STORAGE
                    },
                    REQ_STORAGE_PERM);
        }
    }

    private void openGameDirPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, REQ_PICK_GAME_DIR);
    }

    private void openDriverZipPicker() {
        if (launchBusy || driverImportBusy) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(intent, REQ_PICK_DRIVER_ZIP);
    }

    private VulkanDriverManager.DriverEntry getSelectedDriver() {
        if (driverEntries.isEmpty()) {
            driverEntries = VulkanDriverManager.listDrivers(this);
        }
        return VulkanDriverManager.findById(driverEntries, selectedDriverId);
    }

    private void reloadDriverList(String selectId, String overrideStatus, boolean isError) {
        driverEntries = VulkanDriverManager.listDrivers(this);
        VulkanDriverManager.DriverEntry chosen = VulkanDriverManager.findById(driverEntries, selectId);
        selectedDriverId = chosen.id;

        List<String> labels = new ArrayList<>(driverEntries.size());
        int chosenIdx = 0;
        for (int i = 0; i < driverEntries.size(); ++i) {
            VulkanDriverManager.DriverEntry e = driverEntries.get(i);
            labels.add(e.dropdownLabel());
            if (e.id.equals(chosen.id)) {
                chosenIdx = i;
            }
        }

        suppressDriverSpinnerEvent = true;
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this,
                android.R.layout.simple_spinner_dropdown_item,
                labels);
        spnVulkanDriver.setAdapter(adapter);
        spnVulkanDriver.setSelection(chosenIdx, false);
        suppressDriverSpinnerEvent = false;

        updateDriverUiState(overrideStatus, isError);
    }

    private void updateDriverUiState(String overrideStatus, boolean isError) {
        VulkanDriverManager.DriverEntry active = getSelectedDriver();
        boolean controlsEnabled = !launchBusy && !driverImportBusy;
        if (spnVulkanDriver != null) spnVulkanDriver.setEnabled(controlsEnabled);
        if (btnAddDriver != null)    btnAddDriver.setEnabled(controlsEnabled);
        if (btnRemoveDriver != null) {
            boolean canRemove = controlsEnabled && active.isCustom();
            btnRemoveDriver.setEnabled(canRemove);
            btnRemoveDriver.setAlpha(canRemove ? 1.0f : 0.4f);
        }
        if (chipVulkan != null) {
            if (active.mode == NativeEngineBridge.VK_DRIVER_SYSTEM) {
                chipVulkan.setText(R.string.chip_vulkan_system);
            } else if (active.isCustom()) {
                chipVulkan.setText(R.string.chip_vulkan_custom);
            } else {
                chipVulkan.setText(R.string.chip_vulkan);
            }
        }
        if (txtDriverStatus != null) {
            if (overrideStatus != null && !overrideStatus.isEmpty()) {
                txtDriverStatus.setText(overrideStatus);
                txtDriverStatus.setTextColor(getColor(isError ? R.color.status_err : R.color.status_ok));
            } else {
                txtDriverStatus.setText(active.detailText(isAdrenoDevice));
                int color = (active.isCustom() && isAdrenoDevice)
                        ? R.color.status_ok
                        : ((!isAdrenoDevice && active.isCustom()) ? R.color.status_warn : R.color.text_secondary);
                txtDriverStatus.setTextColor(getColor(color));
            }
        }
    }

    private void importDriverZipsAsync(final List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        driverImportBusy = true;
        refreshStartButtonState();
        updateDriverUiState(null, false);
        txtDriverStatus.setText(R.string.status_importing_driver);
        txtDriverStatus.setTextColor(getColor(R.color.status_warn));

        ioExecutor.execute(() -> {
            VulkanDriverManager.DriverEntry lastImported = null;
            int okCount = 0;
            String lastError = null;

            for (Uri uri : uris) {
                try {
                    lastImported = VulkanDriverManager.importFromUri(LauncherActivity.this, uri);
                    okCount++;
                } catch (IOException e) {
                    lastError = e.getMessage();
                }
            }

            final VulkanDriverManager.DriverEntry finalImported = lastImported;
            final int finalOkCount = okCount;
            final String finalError = lastError;

            runOnUiThread(() -> {
                driverImportBusy = false;
                if (finalImported != null) {
                    selectedDriverId = finalImported.id;
                    savePreferences();
                    String msg;
                    if (finalOkCount == 1 && finalError == null) {
                        msg = "Imported & selected: " + finalImported.dropdownLabel()
                                + " (" + finalImported.libraryName + ")";
                    } else if (finalError == null) {
                        msg = String.format(Locale.US,
                                "Imported %d drivers • Active: %s (%s)",
                                finalOkCount, finalImported.dropdownLabel(), finalImported.libraryName);
                    } else {
                        msg = String.format(Locale.US,
                                "Imported %d driver(s), some failed (%s) • Active: %s",
                                finalOkCount, finalError, finalImported.dropdownLabel());
                    }
                    reloadDriverList(finalImported.id, msg, false);
                } else {
                    String err = (finalError != null && !finalError.isEmpty())
                            ? ("Import failed: " + finalError)
                            : "Import failed: invalid driver .zip";
                    reloadDriverList(selectedDriverId, err, true);
                }
                refreshStartButtonState();
            });
        });
    }

    private void removeSelectedCustomDriver() {
        if (launchBusy || driverImportBusy) return;
        VulkanDriverManager.DriverEntry active = getSelectedDriver();
        if (!active.isCustom()) return;
        final String targetId = active.id;
        final String targetName = active.dropdownLabel();

        driverImportBusy = true;
        refreshStartButtonState();
        updateDriverUiState(null, false);

        ioExecutor.execute(() -> {
            final boolean removed = VulkanDriverManager.removeCustomDriver(LauncherActivity.this, targetId);
            runOnUiThread(() -> {
                driverImportBusy = false;
                if (removed) {
                    selectedDriverId = VulkanDriverManager.ID_BUNDLED_TURNIP;
                    savePreferences();
                    reloadDriverList(selectedDriverId, "Removed driver: " + targetName, false);
                } else {
                    reloadDriverList(selectedDriverId, "Failed to remove driver", true);
                }
                refreshStartButtonState();
            });
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        updateStoragePermissionBanner();

        if (requestCode == REQ_PICK_GAME_DIR && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            String resolved = tryResolveTreePath(data.getData());
            if (resolved == null) {
                gameDirValid = false;
                selectedGameDir = null;
                updateDlcBadges(0);
                txtGameDirStatus.setText(R.string.err_tree_path_resolve);
                txtGameDirStatus.setTextColor(getColor(R.color.status_err));
                refreshStartButtonState();
                return;
            }
            validateGameDirAsync(resolved);
        } else if ((requestCode == REQ_BACKUP_SAVES || requestCode == REQ_RESTORE_SAVES)
                && resultCode == RESULT_OK && data != null && data.getData() != null) {
            onSaveDocumentPicked(requestCode, data.getData());
        } else if (requestCode == REQ_PICK_DRIVER_ZIP && resultCode == RESULT_OK && data != null) {
            List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null && clip.getItemCount() > 0) {
                for (int i = 0; i < clip.getItemCount(); ++i) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            if (!uris.isEmpty()) {
                importDriverZipsAsync(uris);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        updateStoragePermissionBanner();
    }

    private String tryResolveTreePath(Uri treeUri) {
        if ("file".equalsIgnoreCase(treeUri.getScheme())) {
            return treeUri.getPath();
        }
        if (!"com.android.externalstorage.documents".equals(treeUri.getAuthority())) {
            return null;
        }
        String docId = DocumentsContract.getTreeDocumentId(treeUri);
        if (docId == null) return null;
        int colon = docId.indexOf(':');
        if (colon < 0) return null;
        String volume = docId.substring(0, colon);
        String rel    = docId.substring(colon + 1);
        String base   = "primary".equalsIgnoreCase(volume)
                ? Environment.getExternalStorageDirectory().getAbsolutePath()
                : ("/storage/" + volume);
        return rel.isEmpty() ? base : (base + "/" + rel);
    }

    private void validateGameDirAsync(final String dirPath) {
        gameDirValid = false;
        selectedGameDir = null;
        txtGameDirStatus.setText(R.string.status_validating_dir);
        txtGameDirStatus.setTextColor(getColor(R.color.text_secondary));
        refreshStartButtonState();

        ioExecutor.execute(() -> {
            /* Dmc.Hellgate: accept the game root, Binaries/, Binaries/Win32/, or a folder
             * that holds the game folder one or two levels down. */
            String root = findGameRoot(dirPath);
            String raw = NativeEngineBridge.nativeValidateGameDir(root != null ? root : dirPath);
            if (root == null) {
                raw = withWhereWeLooked(raw, dirPath);
            }
            applyValidationResult(root != null ? root : dirPath, raw);
        });
    }

    /** Case-insensitive child lookup (Android storage is case-sensitive, Windows copies are not). */
    private static File childCi(File dir, String name) {
        File exact = new File(dir, name);
        if (exact.exists()) return exact;
        String[] names = dir.list();
        if (names == null) return null;
        for (String n : names) {
            if (n.equalsIgnoreCase(name)) return new File(dir, n);
        }
        return null;
    }

    private static boolean hasGameExe(File root) {
        File b = childCi(root, "Binaries");
        File w = (b != null) ? childCi(b, "Win32") : null;
        File e = (w != null) ? childCi(w, "DMC-DevilMayCry.exe") : null;
        return e != null && e.isFile();
    }

    private static String findGameRoot(String picked) {
        if (picked == null) return null;
        File p = new File(picked);
        if (hasGameExe(p)) return p.getAbsolutePath();
        /* picked Binaries/ or Binaries/Win32/ */
        File up = p;
        for (int i = 0; i < 2 && up != null; i++) {
            up = up.getParentFile();
            if (up != null && hasGameExe(up)) return up.getAbsolutePath();
        }
        /* picked a parent folder: search two levels down */
        File[] kids = p.listFiles();
        if (kids == null) return null;
        for (File k : kids) {
            if (!k.isDirectory()) continue;
            if (hasGameExe(k)) return k.getAbsolutePath();
        }
        for (File k : kids) {
            if (!k.isDirectory()) continue;
            File[] grand = k.listFiles();
            if (grand == null) continue;
            for (File g : grand) {
                if (g.isDirectory() && hasGameExe(g)) return g.getAbsolutePath();
            }
        }
        return null;
    }

    /** Adds the checked path and what is inside it, so a wrong pick is easy to spot. */
    private static String withWhereWeLooked(String raw, String picked) {
        File p = new File(picked);
        String[] names = p.list();
        String inside;
        if (names == null) {
            inside = p.exists() ? "cannot read this folder: allow All files access"
                    : "folder does not exist";
        } else if (names.length == 0) {
            inside = "folder is empty";
        } else {
            java.util.Arrays.sort(names, String.CASE_INSENSITIVE_ORDER);
            StringBuilder sb = new StringBuilder();
            int shown = Math.min(names.length, 6);
            for (int i = 0; i < shown; i++) {
                if (i > 0) sb.append(", ");
                sb.append(names[i]);
            }
            if (names.length > shown) sb.append(", …");
            inside = "contains: " + sb;
        }
        String base = (raw != null) ? raw : "FAIL|0|Validation failed";
        return base + "\nChecked: " + picked + "\n" + inside;
    }

    private void applyValidationResult(final String dirPath, final String raw) {
        final String[] parts = (raw != null) ? raw.split("\\|", 4) : new String[0];
        final boolean ok = parts.length >= 3 && "OK".equals(parts[0]);
        int maskTmp = 0;
        if (parts.length >= 2) {
            try { maskTmp = Integer.parseInt(parts[1]); } catch (NumberFormatException ignored) {}
        }
        final int dlcMask = maskTmp;
        final String msg = (parts.length >= 4)
                ? (parts[2] + " (" + parts[3] + ")")
                : ((parts.length >= 3) ? parts[2] : "Validation failed");

        runOnUiThread(() -> {
            gameDirValid = ok;
            selectedGameDir = ok ? dirPath : null;
            updateDlcBadges(ok ? dlcMask : 0);
            txtGameDirStatus.setText(ok ? (dirPath + "\n" + msg) : msg);
            txtGameDirStatus.setTextColor(getColor(ok ? R.color.status_ok : R.color.status_err));
            if (ok) {
                savePreferences();
                loadGameLogoAsync(dirPath);
            }
            refreshStartButtonState();
        });
    }

    private void updateDlcBadges(int dlcMask) {
        for (int i = 0; i < dlcBadges.length; ++i) {
            boolean present = (dlcMask & (1 << i)) != 0;
            dlcBadges[i].setBackgroundResource(present ? R.drawable.bg_badge_on : R.drawable.bg_badge_off);
            dlcBadges[i].setTextColor(getColor(present ? R.color.status_ok : R.color.text_secondary));
        }
    }

    private void refreshStartButtonState() {
        boolean busy = launchBusy || driverImportBusy;
        btnStart.setEnabled(gameDirValid && !busy);
        btnSelectGameDir.setEnabled(!busy);
        spnGraphicsPreset.setEnabled(!busy);
        spnFpsCap.setEnabled(!busy);
        updatePerfBoostUiState();
        if (spnVulkanDriver != null) spnVulkanDriver.setEnabled(!busy);
        if (btnAddDriver != null)    btnAddDriver.setEnabled(!busy);
        if (btnRemoveDriver != null) {
            boolean canRemove = !busy && getSelectedDriver().isCustom();
            btnRemoveDriver.setEnabled(canRemove);
            btnRemoveDriver.setAlpha(canRemove ? 1.0f : 0.4f);
        }
        if (!launchBusy) {
            btnStart.setText(R.string.btn_start);
            launchProgress.setVisibility(View.GONE);
        }
    }

    private void startEngineLaunch() {
        if (!gameDirValid || selectedGameDir == null || launchBusy) {
            return;
        }
        savePreferences();
        /* video starts right away, before the engine shows its splash picture */
        startSplashVideoSession();

        /* The launcher is portrait; the game must boot on a landscape layout. Rotate
         * first, then start the engine once the window is actually landscape. */
        launchBusy = true;
        refreshStartButtonState();
        btnStart.setText(R.string.status_starting);
        txtEngineStatus.setText(R.string.status_starting);
        txtEngineStatus.setTextColor(getColor(R.color.text_secondary));
        showPage(-1);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        runWhenLandscape(this::launchEngineInLandscape);
    }

    private void runWhenLandscape(final Runnable action) {
        final View root = getWindow().getDecorView();
        final long deadline = SystemClock.uptimeMillis() + 2500L;
        cancelPendingLandscapeLaunch();
        pendingLandscapeLaunch = new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed() || pendingLandscapeLaunch != this) return;
                boolean landscape = root.getWidth() > root.getHeight()
                        && vulkanSurfaceView.getWidth() > vulkanSurfaceView.getHeight();
                if (landscape || SystemClock.uptimeMillis() >= deadline) {
                    pendingLandscapeLaunch = null;
                    /* Short settle so surfaceChanged() for the rotation lands first. */
                    fpsHandler.postDelayed(action, landscape ? 150L : 0L);
                } else {
                    fpsHandler.postDelayed(this, 50L);
                }
            }
        };
        fpsHandler.post(pendingLandscapeLaunch);
    }

    private void cancelPendingLandscapeLaunch() {
        if (pendingLandscapeLaunch != null) {
            fpsHandler.removeCallbacks(pendingLandscapeLaunch);
            pendingLandscapeLaunch = null;
        }
    }

    private void returnToPortraitLauncher() {
        if (touchGamepadOverlay != null) touchGamepadOverlay.stopGyro();
        /* Name kept from upstream; Dmc.Hellgate stays landscape. */
        cancelPendingLandscapeLaunch();
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        closeTrainer();
        if (btnTrainerFab != null) btnTrainerFab.setVisibility(View.GONE);
        if (btnScreenshotFab != null) btnScreenshotFab.setVisibility(View.GONE);
        TrainerPanel.forgetSession();
        if (perfHints != null) perfHints.close();
        applyRefreshRate(-1);
        if (themeVideo != null) themeVideo.resumePlayback();
    }

    private void launchEngineInLandscape() {
        if (isFinishing() || isDestroyed()) return;
        int preset  = selectedGraphicsPreset();
        boolean perfBoost = isPerformanceBoostEffective(preset);
        int fpsIdx  = Math.max(0, Math.min(FPS_CAP_VALUES.length - 1, spnFpsCap.getSelectedItemPosition()));
        int fpsCap  = FPS_CAP_VALUES[fpsIdx];
        boolean skipMovies   = chkSkipMovies.isChecked();
        boolean toggleStance = chkToggleStances.isChecked();

        touchGamepadOverlay.setAngelDemonToggleMode(toggleStance);
        touchGamepadOverlay.setCameraSensitivity(cameraSensX10() / 10.0f);

        /* Match Android SurfaceHolder fixed buffer resolution to the selected preset
         * so DXVK Vulkan swapchain == D3D9 backbuffer (1:1 m_fsCopy) and Android's
         * hardware display compositor (MDP/SurfaceFlinger) scales fullscreen at 0 GPU cost. */
        /* Custom render resolution: the engine sizes its backbuffer from (preset, panel) and
         * caps the height at the preset target, so High (1080) + a panel scaled to the chosen
         * height gives exactly that resolution, while the quality settings still follow the
         * preset chosen above (written by ConfigGenerator + overrides). */
        applyScreenMode();
        int enginePreset = preset, launchW = panelWidth, launchH = panelHeight;
        int customH = customRenderHeight();
        if (customH > 0) {
            int[] cr = effectiveRenderSize(preset);
            enginePreset = ConfigGenerator.PRESET_HIGH_1080P;
            launchW = cr[0];
            launchH = cr[1];
        }
        buildGraphicsOverrides(customH > 0 ? launchW : 0, customH);
        applyPresetSurfaceSize(preset);
        if (perfHints != null) perfHints.setTargetFps(fpsCap);
        applyRefreshRate(chkHighRefresh != null && chkHighRefresh.isChecked() ? fpsCap : -1);

        try {
            ConfigGenerator.writeMobileConfigs(
                    getFilesDir(), preset, fpsCap, panelWidth, panelHeight, perfBoost);
        } catch (IOException e) {
            onEngineError("Failed writing mobile DevilEngine.ini: " + e.getMessage());
            return;
        }

        btnStart.setText(R.string.status_starting);
        launchProgress.setProgress(5);
        launchProgress.setVisibility(View.VISIBLE);

        NativeEngineBridge.startEngineLog(new java.io.File(getFilesDir(), "hellgate_engine.log"));
        engineEverStarted = true;
        VulkanDriverManager.DriverEntry activeDriver = getSelectedDriver();
        String res = NativeEngineBridge.nativeStartEngine(
                engineBridge,
                selectedGameDir,
                getFilesDir().getAbsolutePath(),
                enginePreset,
                fpsCap,
                skipMovies,
                toggleStance,
                launchW,
                launchH,
                activeDriver.mode,
                activeDriver.driverDir,
                activeDriver.libraryName);

        if (res == null || !res.startsWith("OK|")) {
            String err = (res != null && res.contains("|")) ? res.substring(res.indexOf('|') + 1) : "Launch failed";
            onEngineError(err);
        }
    }

    private void updateFpsPillPosition() {
        if (txtFpsCounter == null) return;
        ViewGroup.LayoutParams rawLp = txtFpsCounter.getLayoutParams();
        if (rawLp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) rawLp;
            float density = getResources().getDisplayMetrics().density;
            int leftDp = gamepadMapper.isPhysicalConnected() ? 42 : 148;
            lp.setMarginStart(Math.round(leftDp * density));
            lp.topMargin = Math.round(14 * density);
            txtFpsCounter.setLayoutParams(lp);
        }
    }

    private void startFpsOverlay() {
        if (txtFpsCounter == null) return;
        updateFpsPillPosition();
        txtFpsCounter.setVisibility(View.VISIBLE);
        if (!fpsPolling) {
            fpsPolling = true;
            lastFpsSampleMs = SystemClock.elapsedRealtime();
            lastFpsPresents = NativeEngineBridge.nativeGetPresentCount();
            fpsHandler.removeCallbacks(fpsPollRunnable);
            fpsHandler.postDelayed(fpsPollRunnable, 500L);
        }
    }

    private void stopFpsOverlay(boolean hideView) {
        fpsPolling = false;
        fpsHandler.removeCallbacks(fpsPollRunnable);
        if (hideView && txtFpsCounter != null) {
            txtFpsCounter.setVisibility(View.GONE);
        }
    }

    @Override
    public void onEngineStageChanged(final int stage, final String message) {
        runOnUiThread(() -> {
            if (stage < 0) {
                launchBusy = false;
                gameplayActive = false;
                returnToPortraitLauncher();
                stopFpsOverlay(true);
                splashSurfaceView.setVisibility(View.GONE);
                showSplashVideo(false);
                touchGamepadOverlay.setVisibility(View.GONE);
                launcherContainer.setVisibility(View.VISIBLE);
                txtEngineStatus.setText(message);
                txtEngineStatus.setTextColor(getColor(R.color.text_secondary));
                refreshStartButtonState();
            } else if (stage >= 100) {
                launchBusy = false;
                gameplayActive = true;
                splashSurfaceView.setVisibility(View.GONE);
                showSplashVideo(false);
                launcherContainer.setVisibility(View.GONE);
                if (themeVideo != null) themeVideo.pausePlayback();
                touchGamepadOverlay.setVisibility(
                        gamepadMapper.isPhysicalConnected() ? View.GONE : View.VISIBLE);
                applyHudLayout();
                fpsHandler.post(this::refreshInGameExtras);   /* after startFpsOverlay shows the pill */
                hotWarned = false;
                /* remembered for the crash report of this session */
                fpsHandler.postDelayed(() -> hgPrefs().edit()
                        .putString("last_session_info", NativeEngineBridge.stackHookSummary()).apply(), 3000L);
                /* intro logos are over by now: let menu movies (upgrade previews) play again */
                if (chkSkipMovies != null && chkSkipMovies.isChecked()) {
                    fpsHandler.postDelayed(NativeEngineBridge::enableMenuMovies, 20000L);
                }
                startGyro();
                startFpsOverlay();
                txtEngineStatus.setText(message);
                txtEngineStatus.setTextColor(getColor(R.color.status_ok));
            } else {
                launchProgress.setProgress(Math.max(0, Math.min(100, stage)));
                txtEngineStatus.setText(message);
                btnStart.setText(getString(R.string.btn_loading_stage_fmt, stage));
                txtEngineStatus.setTextColor(getColor(R.color.text_secondary));
            }
        });
    }

    @Override
    public void onSplashVisibilityChanged(final boolean visible) {
        runOnUiThread(() -> {
            if (visible) {
                launcherContainer.setVisibility(View.GONE);
                if (themeVideo != null) themeVideo.pausePlayback();
                splashSurfaceView.setVisibility(View.VISIBLE);
                showSplashVideo(true);
            } else {
                splashSurfaceView.setVisibility(View.GONE);
                showSplashVideo(false);
                if (!gameplayActive && !splashVideoSession) {
                    launcherContainer.setVisibility(View.VISIBLE);
                }
            }
        });
    }

    @Override
    public void onEngineError(final String message) {
        runOnUiThread(() -> {
            launchBusy = false;
            gameplayActive = false;
            returnToPortraitLauncher();
            stopFpsOverlay(true);
            splashSurfaceView.setVisibility(View.GONE);
            touchGamepadOverlay.setVisibility(View.GONE);
            launcherContainer.setVisibility(View.VISIBLE);
            txtEngineStatus.setText(message);
            txtEngineStatus.setTextColor(getColor(R.color.status_err));
            refreshStartButtonState();
        });
    }

    @Override
    public void onPhysicalGamepadActiveChanged(final boolean active) {
        runOnUiThread(() -> {
            updateGamepadStatusLabel();
            if (gameplayActive) {
                touchGamepadOverlay.setVisibility(active ? View.GONE : View.VISIBLE);
                updateFpsPillPosition();
                refreshInGameExtras();
            }
        });
    }

    /* ================================================================
     * Dmc.Hellgate: menu pages, theme video, sounds, tablet tuning, trainer
     * ================================================================ */

    private void initHellgateUi() {
        sfx = new UiSfx(this);

        themeVideo = findViewById(R.id.themeVideo);
        themeVideo.setVideoResource(R.raw.hellgate_theme);
        contentPanel = findViewById(R.id.contentPanel);
        pages = new View[] {
                findViewById(R.id.pageGame),
                findViewById(R.id.pageGraphics),
                findViewById(R.id.pageControls),
                findViewById(R.id.pageTrainer),
                findViewById(R.id.pageSystem)
        };
        menuButtons = new Button[] {
                findViewById(R.id.btnMenuGame),
                findViewById(R.id.btnMenuGraphics),
                findViewById(R.id.btnMenuControls),
                findViewById(R.id.btnMenuTrainer),
                findViewById(R.id.btnMenuSystem)
        };
        for (int i = 0; i < menuButtons.length; i++) {
            final int page = i;
            menuButtons[i].setOnClickListener(v -> showPage(currentPage == page ? -1 : page));
            menuButtons[i].setOnFocusChangeListener((v, hasFocus) -> {
                if (hasFocus) sfx.hover();
            });
        }
        btnStart.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) sfx.hover();
        });
        Button btnExit = findViewById(R.id.btnMenuExit);
        btnExit.setOnClickListener(v -> {
            sfx.back();
            finishAndRemoveTask();
        });

        chkUiSounds = findViewById(R.id.chkUiSounds);
        chkUiSounds.setOnCheckedChangeListener((b, on) -> {
            sfx.setEnabled(on);
            if (!suppressGraphicsUiEvents) savePreferences();   /* not while restoring prefs */
        });
        chkTrainerButton = findViewById(R.id.chkTrainerButton);
        chkTrainerButton.setOnCheckedChangeListener((b, on) -> {
            if (!suppressGraphicsUiEvents) savePreferences();
            if (gameplayActive) refreshInGameExtras();
        });

        txtTabletHint = findViewById(R.id.txtTabletHint);
        Button btnTablet = findViewById(R.id.btnTabletPreset);
        btnTablet.setOnClickListener(v -> applyTabletTuning());

        btnTrainerFab = findViewById(R.id.btnTrainerFab);
        btnTrainerFab.setOnClickListener(v -> openTrainer());
        trainerHost = findViewById(R.id.trainerHost);

        initHellgateExtras();
        installGestureExclusion();

        /* Click sound on every control of the launcher (listeners are not replaced). */
        sfx.attach(launcherContainer);
        showPage(-1);
        btnStart.requestFocus();
    }

    private SharedPreferences hgPrefs() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
    }

    private void initHellgateExtras() {
        final SharedPreferences sp = hgPrefs();

        /* ---- touch HUD layout ---- */
        seekHudSize = findViewById(R.id.seekHudSize);
        seekHudOpacity = findViewById(R.id.seekHudOpacity);
        txtHudSizeValue = findViewById(R.id.txtHudSizeValue);
        txtHudOpacityValue = findViewById(R.id.txtHudOpacityValue);
        chkHaptics = findViewById(R.id.chkHaptics);
        chkScreenshotButton = findViewById(R.id.chkScreenshotButton);
        seekHudSize.setProgress(Math.max(0, Math.min(60, sp.getInt(KEY_HUD_SIZE, 100) - 70)));
        seekHudOpacity.setProgress(Math.max(0, Math.min(70, sp.getInt(KEY_HUD_OPACITY, 100) - 30)));
        chkHaptics.setChecked(sp.getBoolean(KEY_HAPTICS, true));
        chkScreenshotButton.setChecked(sp.getBoolean(KEY_SHOT_FAB, true));
        updateHudLabels();
        SeekBar.OnSeekBarChangeListener hudListener = new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int p, boolean user) { updateHudLabels(); }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) {
                sp.edit().putInt(KEY_HUD_SIZE, 70 + seekHudSize.getProgress())
                        .putInt(KEY_HUD_OPACITY, 30 + seekHudOpacity.getProgress()).apply();
                applyHudLayout();
            }
        };
        seekHudSize.setOnSeekBarChangeListener(hudListener);
        seekHudOpacity.setOnSeekBarChangeListener(hudListener);
        chkHaptics.setOnCheckedChangeListener((b, on) -> {
            sp.edit().putBoolean(KEY_HAPTICS, on).apply();
            applyHudLayout();
        });
        chkScreenshotButton.setOnCheckedChangeListener((b, on) -> sp.edit().putBoolean(KEY_SHOT_FAB, on).apply());
        applyHudLayout();

        btnScreenshotFab = findViewById(R.id.btnScreenshotFab);
        btnScreenshotFab.setOnClickListener(v -> takeScreenshot());

        /* ---- per-button layout editor + slow-motion quick button ---- */
        touchGamepadOverlay.setLayoutString(sp.getString(KEY_HUD_CUSTOM, ""));
        findViewById(R.id.btnEditHud).setOnClickListener(v -> openHudEditor());
        /* ---- gyroscope camera ---- */
        chkGyro = findViewById(R.id.chkGyro);
        chkGyroInvX = findViewById(R.id.chkGyroInvX);
        chkGyroInvY = findViewById(R.id.chkGyroInvY);
        seekGyroSens = findViewById(R.id.seekGyroSens);
        txtGyroSens = findViewById(R.id.txtGyroSens);
        chkGyro.setChecked(sp.getBoolean("gyro_on", false));
        chkGyroInvX.setChecked(sp.getBoolean("gyro_inv_x", false));
        chkGyroInvY.setChecked(sp.getBoolean("gyro_inv_y", false));
        seekGyroSens.setProgress(Math.max(0, Math.min(28, sp.getInt("gyro_sens", 8))));
        Runnable gyroChanged = () -> {
            sp.edit().putBoolean("gyro_on", chkGyro.isChecked())
                    .putBoolean("gyro_inv_x", chkGyroInvX.isChecked())
                    .putBoolean("gyro_inv_y", chkGyroInvY.isChecked())
                    .putInt("gyro_sens", seekGyroSens.getProgress()).apply();
            txtGyroSens.setText(getString(R.string.label_gyro_sens, gyroSensValue()));
            applyGyroSettings();
            if (gameplayActive) { if (chkGyro.isChecked()) startGyro(); else touchGamepadOverlay.stopGyro(); }
        };
        chkGyro.setOnCheckedChangeListener((b, on) -> gyroChanged.run());
        chkGyroInvX.setOnCheckedChangeListener((b, on) -> gyroChanged.run());
        chkGyroInvY.setOnCheckedChangeListener((b, on) -> gyroChanged.run());
        seekGyroSens.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) { if (user) gyroChanged.run(); }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        txtGyroSens.setText(getString(R.string.label_gyro_sens, gyroSensValue()));
        applyGyroSettings();

        chkSlowButton = findViewById(R.id.chkSlowButton);
        chkSlowButton.setChecked(sp.getBoolean(KEY_SLOW_FAB, false));
        chkSlowButton.setOnCheckedChangeListener((b, on) -> {
            sp.edit().putBoolean(KEY_SLOW_FAB, on).apply();
            if (gameplayActive) refreshInGameExtras();
        });
        btnSlowFab = findViewById(R.id.btnSlowFab);
        btnSlowFab.setOnClickListener(v -> {
            boolean on = !TrainerPanel.isSlowMo();
            TrainerPanel.setSlowMo(on);
            updateSlowFab();
            Toast.makeText(this, on ? R.string.slow_on : R.string.slow_off, Toast.LENGTH_SHORT).show();
        });
        updateSlowFab();
        pinInGameLayers();

        chkHideWithController = findViewById(R.id.chkHideWithController);
        chkHideWithController.setChecked(sp.getBoolean(KEY_HIDE_PAD, true));
        chkHideWithController.setOnCheckedChangeListener((b, on) -> {
            sp.edit().putBoolean(KEY_HIDE_PAD, on).apply();
            if (gameplayActive) refreshInGameExtras();
        });
        Spinner spnHudStyle = findViewById(R.id.spnHudStyle);
        spnHudStyle.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[] { "Original", "Neon", "Neon Hexagon", "Minimal" }));
        hudStyle = Math.max(0, Math.min(3, sp.getInt(KEY_HUD_STYLE, 0)));
        spnHudStyle.setSelection(hudStyle, false);
        spnHudStyle.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position == hudStyle) return;
                hudStyle = position;
                sp.edit().putInt(KEY_HUD_STYLE, position).apply();
                touchGamepadOverlay.setHudStyle(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        touchGamepadOverlay.setHudStyle(hudStyle);

        /* ---- performance overlay + thermal ---- */
        chkPerfDetails = findViewById(R.id.chkPerfDetails);
        chkAutoThermal = findViewById(R.id.chkAutoThermal);
        chkPerfDetails.setChecked(sp.getBoolean(KEY_PERF_DETAIL, true));
        chkAutoThermal.setChecked(sp.getBoolean(KEY_AUTO_THERM, true));
        chkPerfDetails.setOnCheckedChangeListener((b, on) -> sp.edit().putBoolean(KEY_PERF_DETAIL, on).apply());
        chkAutoThermal.setOnCheckedChangeListener((b, on) -> sp.edit().putBoolean(KEY_AUTO_THERM, on).apply());

        perfHints = new PerfHints(this);
        chkAdpf = findViewById(R.id.chkAdpf);
        chkHighRefresh = findViewById(R.id.chkHighRefresh);
        chkAdpf.setChecked(sp.getBoolean(KEY_ADPF, true) && perfHints.available());
        chkAdpf.setEnabled(perfHints.available());
        chkHighRefresh.setChecked(sp.getBoolean(KEY_HIGH_HZ, true));
        chkAdpf.setOnCheckedChangeListener((b, on) -> {
            sp.edit().putBoolean(KEY_ADPF, on).apply();
            if (!on && perfHints != null) perfHints.close();
        });
        chkHighRefresh.setOnCheckedChangeListener((b, on) -> sp.edit().putBoolean(KEY_HIGH_HZ, on).apply());

        /* ---- advanced graphics ---- */
        spnResolution = setupPrefSpinner(R.id.spnResolution, "gfx_res",
                new String[] { "Auto", "540p", "630p", "720p", "810p", "900p", "1008p", "1080p" });
        spnShadows = setupPrefSpinner(R.id.spnShadows, "gfx_shadows", new String[] { "Auto", "Off", "Low", "Medium", "High" });
        spnTextures = setupPrefSpinner(R.id.spnTextures, "gfx_textures", new String[] { "Auto", "Low", "Medium", "High" });
        spnAniso = setupPrefSpinner(R.id.spnAniso, "gfx_aniso", new String[] { "Auto", "Off", "2x", "4x", "8x", "16x" });
        spnPostFx = setupPrefSpinner(R.id.spnPostFx, "gfx_postfx",
                new String[] { "Auto", "All on", "No motion blur", "All off" });
        spnCloth = setupPrefSpinner(R.id.spnCloth, "gfx_cloth", new String[] { "Auto", "On", "Off" });
        spnScreenMode = setupPrefSpinner(R.id.spnScreenMode, "screen_mode", new String[] {
                getString(R.string.screen_mode_full), "16:9", "4:3" });
        chkSplashVideo = findViewById(R.id.chkSplashVideo);
        chkSplashVideo.setChecked(sp.getBoolean("splash_video", true));
        chkSplashVideo.setOnCheckedChangeListener((b, on) -> sp.edit().putBoolean("splash_video", on).apply());
        splashVideo = findViewById(R.id.splashVideo);
        splashCover = findViewById(R.id.splashCover);

        /* ---- language ---- */
        final String[] langCodes = { "system", "en", "ar" };
        Spinner spnLanguage = findViewById(R.id.spnLanguage);
        spnLanguage.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[] { "System / النظام", "English", "العربية" }));
        String cur = sp.getString(KEY_LANG, "system");
        int curIdx = 0;
        for (int i = 0; i < langCodes.length; i++) if (langCodes[i].equals(cur)) curIdx = i;
        spnLanguage.setSelection(curIdx, false);
        final int startIdx = curIdx;
        spnLanguage.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position == startIdx || launchBusy || gameplayActive) return;
                sp.edit().putString(KEY_LANG, langCodes[position]).commit();
                restartApp();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });

        /* ---- updates ---- */
        txtUpdateStatus = findViewById(R.id.txtUpdateStatus);
        Button btnCheckUpdate = findViewById(R.id.btnCheckUpdate);
        btnCheckUpdate.setOnClickListener(v -> checkForUpdate(true));
        txtUpdateStatus.setText(UpdateChecker.installedName(this));
        if (System.currentTimeMillis() - sp.getLong(KEY_UPD_LAST, 0L) > 12L * 3600L * 1000L) {
            checkForUpdate(false);
        }

        /* ---- save backup ---- */
        txtSavesStatus = findViewById(R.id.txtSavesStatus);
        Button btnBackup = findViewById(R.id.btnBackupSaves);
        Button btnRestore = findViewById(R.id.btnRestoreSaves);
        btnBackup.setOnClickListener(v -> {
            if (!SaveBackup.userDataDir(this).isDirectory()) {
                txtSavesStatus.setText(R.string.err_backup_empty);
                return;
            }
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/zip");
            i.putExtra(Intent.EXTRA_TITLE, "DmcHellgate-saves-"
                    + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new java.util.Date()) + ".zip");
            startActivityForResult(i, REQ_BACKUP_SAVES);
        });
        btnRestore.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed",
                    "application/octet-stream" });
            startActivityForResult(i, REQ_RESTORE_SAVES);
        });

        applyThermalStepDown();
    }

    /** Trainer/screenshot buttons and FPS pill: hidden with a controller if the user wants a clean screen. */
    private void refreshInGameExtras() {
        if (!gameplayActive) return;
        boolean trainerOpen = trainerHost != null && trainerHost.getVisibility() == View.VISIBLE;
        boolean clean = chkHideWithController != null && chkHideWithController.isChecked()
                && gamepadMapper.isPhysicalConnected();
        if (btnTrainerFab != null) {
            btnTrainerFab.setVisibility(!clean && !trainerOpen && NativeEngineBridge.TRAINER_AVAILABLE
                    && chkTrainerButton.isChecked() ? View.VISIBLE : View.GONE);
        }
        if (btnScreenshotFab != null) {
            btnScreenshotFab.setVisibility(!clean && !trainerOpen && chkScreenshotButton.isChecked()
                    ? View.VISIBLE : View.GONE);
        }
        if (btnSlowFab != null) {
            btnSlowFab.setVisibility(!clean && !trainerOpen && NativeEngineBridge.TRAINER_AVAILABLE
                    && chkSlowButton != null && chkSlowButton.isChecked() ? View.VISIBLE : View.GONE);
            updateSlowFab();
        }
        if (txtFpsCounter != null) txtFpsCounter.setVisibility(clean ? View.GONE : View.VISIBLE);
    }

    private float dpf(float v) { return v * getResources().getDisplayMetrics().density; }

    /** In-game buttons and the trainer always sit above the touch HUD, whatever the order. */
    private void pinInGameLayers() {
        float z = dpf(12);
        for (View v : new View[] { btnTrainerFab, btnScreenshotFab, btnSlowFab, txtFpsCounter }) {
            if (v != null) v.setTranslationZ(z);
        }
        if (trainerHost != null) trainerHost.setTranslationZ(dpf(20));
    }

    private float gyroSensValue() {
        return seekGyroSens == null ? 1f : 0.2f + seekGyroSens.getProgress() * 0.1f;
    }

    private void applyGyroSettings() {
        if (touchGamepadOverlay == null || chkGyroInvX == null) return;
        touchGamepadOverlay.setGyroSettings(gyroSensValue(), chkGyroInvX.isChecked(), chkGyroInvY.isChecked());
    }

    private boolean gyroWarned = false;

    private void startGyro() {
        if (touchGamepadOverlay == null || chkGyro == null || !chkGyro.isChecked() || !gameplayActive) return;
        applyGyroSettings();
        if (!touchGamepadOverlay.startGyro() && !gyroWarned) {
            gyroWarned = true;
            Toast.makeText(this, R.string.gyro_missing, Toast.LENGTH_SHORT).show();
        }
    }

    private void updateSlowFab() {
        if (btnSlowFab == null) return;
        btnSlowFab.setAlpha(TrainerPanel.isSlowMo() ? 1f : 0.6f);
        btnSlowFab.setText(TrainerPanel.isSlowMo() ? "🐢" : "🐇");
    }

    /* ------------------------------------------------------------ HUD layout editor */

    private void openHudEditor() {
        if (gameplayActive || touchGamepadOverlay == null) return;
        touchGamepadOverlay.setVisibility(View.VISIBLE);
        /* raise with Z instead of bringToFront(): reordering children for good put the HUD
         * above the trainer / screenshot buttons and swallowed their taps */
        touchGamepadOverlay.setTranslationZ(dpf(6));
        applyHudLayout();
        FrameLayout root = (FrameLayout) touchGamepadOverlay.getParent();
        final float d = getResources().getDisplayMetrics().density;
        hudEditBar = new LinearLayout(this);
        hudEditBar.setOrientation(LinearLayout.HORIZONTAL);
        hudEditBar.setGravity(Gravity.CENTER_VERTICAL);
        hudEditBar.setPadding((int) (10 * d), (int) (6 * d), (int) (10 * d), (int) (6 * d));
        hudEditBar.setBackgroundResource(R.drawable.bg_glass_panel);
        final TextView hint = new TextView(this);
        hint.setText(R.string.hud_edit_hint);
        hint.setTextColor(0xFFE8E0F0);
        hint.setTextSize(12);
        hint.setMaxWidth((int) (260 * d));
        hudEditBar.addView(hint);
        final Button bigger = editBarButton(R.string.hud_edit_bigger, d);
        final Button smaller = editBarButton(R.string.hud_edit_smaller, d);
        Button reset = editBarButton(R.string.hud_edit_reset, d);
        Button save = editBarButton(R.string.hud_edit_save, d);
        bigger.setOnClickListener(v -> touchGamepadOverlay.scaleSelected(1.1f));
        smaller.setOnClickListener(v -> touchGamepadOverlay.scaleSelected(1f / 1.1f));
        reset.setOnClickListener(v -> touchGamepadOverlay.resetLayout());
        save.setOnClickListener(v -> closeHudEditor(true));
        hudEditBar.addView(bigger);
        hudEditBar.addView(smaller);
        hudEditBar.addView(reset);
        hudEditBar.addView(save);
        bigger.setEnabled(false);
        smaller.setEnabled(false);
        /* centre of the screen: the top row holds the pause / menu buttons */
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(hudEditBar, lp);
        hudEditBar.setTranslationZ(dpf(30));       /* above the raised HUD, or its buttons can't be tapped */
        touchGamepadOverlay.setEditMode(true, () -> {
            boolean s = touchGamepadOverlay.hasEditSelection();
            bigger.setEnabled(s);
            smaller.setEnabled(s);
        });
        if (sfx != null) sfx.click();
    }

    private Button editBarButton(int text, float d) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(0xFFFFFFFF);
        b.setTextSize(13);
        b.setBackgroundResource(R.drawable.bg_neon_button);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, (int) (40 * d));
        lp.leftMargin = (int) (8 * d);
        b.setMinWidth((int) (72 * d));
        b.setLayoutParams(lp);
        return b;
    }

    /** Returns true if the editor was open (so Back closes it instead of the launcher). */
    private boolean closeHudEditor(boolean save) {
        if (touchGamepadOverlay == null || !touchGamepadOverlay.isEditMode()) return false;
        touchGamepadOverlay.setEditMode(false, null);
        if (save) {
            hgPrefs().edit().putString(KEY_HUD_CUSTOM, touchGamepadOverlay.getLayoutString()).apply();
            Toast.makeText(this, R.string.hud_edit_saved, Toast.LENGTH_SHORT).show();
        } else {
            touchGamepadOverlay.setLayoutString(hgPrefs().getString(KEY_HUD_CUSTOM, ""));
        }
        if (hudEditBar != null) {
            ((ViewGroup) hudEditBar.getParent()).removeView(hudEditBar);
            hudEditBar = null;
        }
        touchGamepadOverlay.setTranslationZ(0f);
        if (!gameplayActive) touchGamepadOverlay.setVisibility(View.GONE);
        return true;
    }

    /** Dmc.Hellgate start-up video over the engine's Splash.bmp while the game loads. */
    private void startSplashVideoSession() {
        if (splashVideo == null || chkSplashVideo == null || !chkSplashVideo.isChecked()) return;
        splashVideoSession = true;
        if (splashCover != null) {
            splashCover.setVisibility(View.VISIBLE);
            splashCover.setTranslationZ(dpf(40));
        }
        splashVideo.setVolume(1f);
        splashVideo.setVisibility(View.VISIBLE);
        splashVideo.setTranslationZ(dpf(41));
        splashVideo.setVideoResource(R.raw.hellgate_splash);
        splashVideo.restart();
    }

    /** on=true: splash shown by the engine (video already running if enabled).
     *  on=false: only ends the video when the game is playable or the launch failed. */
    private void showSplashVideo(boolean on) {
        if (splashVideo == null) return;
        if (on) {
            if (!splashVideoSession) startSplashVideoSession();
            return;
        }
        if (!splashVideoSession) return;
        if (!gameplayActive && launchBusy) return;          /* splash closed, still loading: keep video */
        splashVideoSession = false;
        splashVideo.pausePlayback();
        splashVideo.setVisibility(View.GONE);
        splashVideo.setTranslationZ(0f);
        if (splashCover != null) { splashCover.setVisibility(View.GONE); splashCover.setTranslationZ(0f); }
    }

    /** Screen option: fill the whole panel (default) or keep 16:9 / 4:3 with black side bars. */
    private void applyScreenMode() {
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int w = Math.max(dm.widthPixels, dm.heightPixels);
        int h = Math.max(1, Math.min(dm.widthPixels, dm.heightPixels));
        int mode = spnScreenMode == null ? 0 : spnScreenMode.getSelectedItemPosition();
        int bw = w, bh = h;
        if (mode == 1 || mode == 2) {
            float aspect = mode == 1 ? 16f / 9f : 4f / 3f;
            bw = Math.round(h * aspect);
            if (bw > w) { bw = w; bh = Math.round(w / aspect); }
            bw &= ~1;
            bh &= ~1;
        }
        for (View v : new View[] { vulkanSurfaceView, splashSurfaceView }) {
            if (v == null) continue;
            FrameLayout.LayoutParams lp = (mode == 0)
                    ? new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    : new FrameLayout.LayoutParams(bw, bh, Gravity.CENTER);
            v.setLayoutParams(lp);
        }
        panelWidth = Math.max(bw, 2);
        panelHeight = Math.max(bh, 2);
    }

    private Spinner setupPrefSpinner(int id, final String key, String[] items) {
        final Spinner sp = findViewById(id);
        sp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, items));
        int saved = Math.max(0, Math.min(items.length - 1, hgPrefs().getInt(key, 0)));
        sp.setSelection(saved, false);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                hgPrefs().edit().putInt(key, position).apply();
                updateViewportLabel();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        return sp;
    }

    private static int sel(Spinner s) { return s == null ? 0 : s.getSelectedItemPosition(); }

    /** Render height chosen in Advanced Graphics (0 = from preset), clamped to the panel. */
    private int customRenderHeight() {
        int i = sel(spnResolution);
        if (i <= 0 || i >= RES_HEIGHTS.length) return 0;
        return Math.min(RES_HEIGHTS[i], Math.max(360, panelHeight));
    }

    /** Fills ConfigGenerator's override maps from the Advanced Graphics spinners. */
    private void buildGraphicsOverrides(int renderW, int renderH) {
        java.util.Map<String, String> sys = ConfigGenerator.sExtraSystem;
        java.util.Map<String, String> eng = ConfigGenerator.sExtraEngine;
        sys.clear();
        eng.clear();
        if (renderH > 0) {
            sys.put("ResX", String.valueOf(renderW));
            sys.put("ResY", String.valueOf(renderH));
        }
        switch (sel(spnShadows)) {
            case 1:
                for (String k : new String[] { "DynamicShadows", "LightEnvironmentShadows",
                        "bAllowWholeSceneDominantShadows", "bEnableForegroundShadowsOnWorld" }) sys.put(k, "False");
                break;
            case 2: case 3: case 4: {
                int res = sel(spnShadows) == 2 ? 256 : sel(spnShadows) == 3 ? 512 : 1024;
                for (String k : new String[] { "DynamicShadows", "LightEnvironmentShadows",
                        "bAllowWholeSceneDominantShadows", "bEnableForegroundShadowsOnWorld" }) sys.put(k, "True");
                sys.put("MaxShadowResolution", String.valueOf(res));
                sys.put("MaxWholeSceneDominantShadowResolution", String.valueOf(res == 1024 ? 1344 : res));
                sys.put("bEnableHighResolutionShadows", res == 1024 ? "True" : "False");
                break;
            }
            default: break;
        }
        int tex = sel(spnTextures);
        if (tex > 0) {
            int lod = tex == 1 ? 512 : tex == 2 ? 1024 : 2048;
            int bias = tex == 1 ? 2 : tex == 2 ? 1 : 0;
            sys.put("bEnableHighResolutionTextures", tex == 3 ? "True" : "False");
            for (String g : new String[] { "World", "WorldNormalMap", "WorldSpecular", "Character",
                    "CharacterNormalMap", "Weapon", "WeaponNormalMap" }) {
                sys.put("TEXTUREGROUP_" + g, ConfigGenerator.texGroup(lod, bias, "aniso", null));
            }
        }
        int an = sel(spnAniso);
        if (an > 0) sys.put("MaxAnisotropy", String.valueOf(new int[] { 0, 1, 2, 4, 8, 16 }[an]));
        int fx = sel(spnPostFx);
        if (fx > 0) {
            boolean on = fx != 3;
            for (String k : new String[] { "Bloom", "DepthOfField", "Distortion", "FilteredDistortion",
                    "bAllowLightShafts", "LensFlares", "AllowRadialBlur", "AllowSubsurfaceScattering",
                    "AllowImageReflections", "DynamicDecals" }) sys.put(k, on ? "True" : "False");
            boolean blur = fx == 1;
            sys.put("MotionBlur", blur ? "True" : "False");
            sys.put("MotionBlurPause", blur ? "True" : "False");
            sys.put("MotionBlurSkinning", blur ? "2" : "0");
            sys.put("DropParticleDistortion", on ? "False" : "True");
        }
        int cl = sel(spnCloth);
        if (cl > 0) eng.put("bEnableApexClothing", cl == 1 ? "True" : "False");
    }

    /**
     * Picks the display mode for the game: the lowest refresh rate that still covers the frame
     * cap (60 cap -> 60 Hz, 90 -> 90/120 Hz, uncapped -> highest). -1 restores the system choice.
     */
    @SuppressWarnings("deprecation")
    private void applyRefreshRate(int fpsCap) {
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            if (fpsCap < 0) {
                lp.preferredDisplayModeId = 0;
                getWindow().setAttributes(lp);
                return;
            }
            android.view.Display d = getWindowManager().getDefaultDisplay();
            android.view.Display.Mode cur = d.getMode();
            float want = fpsCap == 0 ? 1000f : Math.max(60f, fpsCap);
            android.view.Display.Mode best = null, highest = null;
            for (android.view.Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() != cur.getPhysicalWidth() || m.getPhysicalHeight() != cur.getPhysicalHeight()) continue;
                if (highest == null || m.getRefreshRate() > highest.getRefreshRate()) highest = m;
                if (m.getRefreshRate() + 0.5f >= want && (best == null || m.getRefreshRate() < best.getRefreshRate())) best = m;
            }
            if (best == null) best = highest;
            if (best != null) {
                lp.preferredDisplayModeId = best.getModeId();
                getWindow().setAttributes(lp);
            }
        } catch (Exception ignored) { }
    }

    private void updateHudLabels() {
        txtHudSizeValue.setText(getString(R.string.pct_fmt, 70 + seekHudSize.getProgress()));
        txtHudOpacityValue.setText(getString(R.string.pct_fmt, 30 + seekHudOpacity.getProgress()));
    }

    private void applyHudLayout() {
        if (touchGamepadOverlay == null || seekHudSize == null) return;
        touchGamepadOverlay.setHudLayout((70 + seekHudSize.getProgress()) / 100f,
                (30 + seekHudOpacity.getProgress()) / 100f, chkHaptics.isChecked());
    }

    private int currentThermalStatus() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return (pm != null) ? pm.getCurrentThermalStatus() : PowerManager.THERMAL_STATUS_NONE;
    }

    /** " · 41°C · 78%" from the sticky battery broadcast (no receiver kept). */
    private String batteryText() {
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null) return "";
        int t10 = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        int lvl = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        StringBuilder sb = new StringBuilder();
        if (t10 != Integer.MIN_VALUE) sb.append(String.format(Locale.US, " · %.0f°C", t10 / 10.0));
        if (lvl >= 0 && scale > 0) sb.append(String.format(Locale.US, " · %d%%", Math.round(lvl * 100f / scale)));
        return sb.toString();
    }

    /** After an overheated session, start one preset lower (if Auto thermal protection is on). */
    private void applyThermalStepDown() {
        SharedPreferences sp = hgPrefs();
        if (!sp.getBoolean(KEY_OVERHEATED, false)) return;
        sp.edit().putBoolean(KEY_OVERHEATED, false).apply();
        if (!chkAutoThermal.isChecked()) return;
        int preset = sp.getInt(KEY_PRESET, ConfigGenerator.PRESET_PERFORMANCE_720P);
        int lower;
        String name;
        if (preset == ConfigGenerator.PRESET_HIGH_1080P) {
            lower = ConfigGenerator.PRESET_BALANCED_900P; name = "Balanced 900p";
        } else if (preset == ConfigGenerator.PRESET_BALANCED_900P) {
            lower = ConfigGenerator.PRESET_PERFORMANCE_720P; name = "Performance 720p";
        } else if (preset == ConfigGenerator.PRESET_PERFORMANCE_720P) {
            lower = ConfigGenerator.PRESET_ULTRA_PERFORMANCE_540P; name = "Ultra Performance 540p";
        } else {
            return;
        }
        sp.edit().putInt(KEY_PRESET, lower).apply();
        String msg = getString(R.string.thermal_lowered_fmt, name);
        txtEngineStatus.setText(msg);
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private void checkForUpdate(final boolean manual) {
        if (manual) txtUpdateStatus.setText("…");
        /* own thread: a slow network must not delay game-folder validation on ioExecutor */
        new Thread(() -> {
            final UpdateChecker.Result r = UpdateChecker.check(this);
            hgPrefs().edit().putLong(KEY_UPD_LAST, System.currentTimeMillis()).apply();
            runOnUiThread(() -> {
                if (isFinishing()) return;
                String mine = UpdateChecker.installedName(this);
                if (!r.ok) {
                    if (manual) txtUpdateStatus.setText(R.string.update_failed);
                    return;
                }
                if (!r.newer) {
                    if (manual) txtUpdateStatus.setText(getString(R.string.update_none) + " (" + mine + ")");
                    return;
                }
                String msg = getString(R.string.update_available_fmt, r.latestName, mine);
                txtUpdateStatus.setText(msg);
                if (gameplayActive || launchBusy) return;
                new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(R.string.section_updates)
                        .setMessage(msg)
                        .setPositiveButton(R.string.btn_download, (d, w) -> {
                            try {
                                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(r.apkUrl)));
                            } catch (Exception ignored) { }
                        })
                        .setNegativeButton(R.string.btn_cancel, null)
                        .show();
            });
        }, "HellgateUpdate").start();
    }

    private void onSaveDocumentPicked(final int requestCode, final Uri uri) {
        if (requestCode == REQ_RESTORE_SAVES) {
            new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(R.string.btn_restore)
                    .setMessage(R.string.restore_confirm)
                    .setPositiveButton(R.string.btn_replace, (d, w) -> runSaveJob(requestCode, uri))
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show();
        } else {
            runSaveJob(requestCode, uri);
        }
    }

    private void runSaveJob(final int requestCode, final Uri uri) {
        if (gameplayActive || launchBusy) return;
        txtSavesStatus.setText("…");
        ioExecutor.execute(() -> {
            String msg;
            try {
                if (requestCode == REQ_BACKUP_SAVES) {
                    int n = SaveBackup.backup(this, uri);
                    msg = (n == 0) ? getString(R.string.err_backup_empty) : getString(R.string.backup_done_fmt, n);
                } else {
                    msg = getString(R.string.restore_done_fmt, SaveBackup.restore(this, uri));
                }
            } catch (Exception e) {
                msg = getString(R.string.err_backup_fmt, String.valueOf(e.getMessage()));
            }
            final String fmsg = msg;
            runOnUiThread(() -> txtSavesStatus.setText(fmsg));
        });
    }

    /** Copies the game surface (PixelCopy) to Pictures/Dmc.Hellgate. */
    private void takeScreenshot() {
        if (!gameplayActive || vulkanSurfaceView == null || !surfaceReady) return;
        if (sfx != null) sfx.click();
        int w = Math.max(1, surfaceWidth), h = Math.max(1, surfaceHeight);
        final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(vulkanSurfaceView, bmp, result -> {
                if (result != PixelCopy.SUCCESS) {
                    Toast.makeText(this, R.string.screenshot_failed, Toast.LENGTH_SHORT).show();
                    bmp.recycle();
                    return;
                }
                ioExecutor.execute(() -> {
                    boolean ok = saveScreenshot(bmp);
                    bmp.recycle();
                    runOnUiThread(() -> Toast.makeText(this,
                            ok ? R.string.screenshot_saved : R.string.screenshot_failed, Toast.LENGTH_SHORT).show());
                });
            }, fpsHandler);
        } catch (Exception e) {
            Toast.makeText(this, R.string.screenshot_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private boolean saveScreenshot(Bitmap bmp) {
        android.content.ContentValues cv = new android.content.ContentValues();
        String name = "DmcHellgate_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new java.util.Date()) + ".png";
        cv.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name);
        cv.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png");
        cv.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Dmc.Hellgate");
        cv.put(android.provider.MediaStore.Images.Media.IS_PENDING, 1);
        android.content.ContentResolver cr = getContentResolver();
        Uri uri = cr.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) return false;
        try (java.io.OutputStream os = cr.openOutputStream(uri)) {
            if (os == null || !bmp.compress(Bitmap.CompressFormat.PNG, 100, os)) return false;
        } catch (Exception e) {
            cr.delete(uri, null, null);
            return false;
        }
        cv.clear();
        cv.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0);
        cr.update(uri, cv, null, null);
        return true;
    }

    /** Restarts the whole process (used after a language change) so native state starts clean. */
    private void restartApp() {
        Intent i = new Intent(this, LauncherActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 7, i,
                PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (am != null) am.set(AlarmManager.RTC, System.currentTimeMillis() + 400L, pi);
        finishAffinity();
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    /** Shows one content page next to the menu, or hides the panel for page -1. */
    private void showPage(int page) {
        if (pages == null) return;
        currentPage = page;
        for (int i = 0; i < pages.length; i++) {
            pages[i].setVisibility(i == page ? View.VISIBLE : View.GONE);
            menuButtons[i].setSelected(i == page);
        }
        if (page < 0) {
            contentPanel.setVisibility(View.GONE);
            return;
        }
        if (contentPanel.getVisibility() != View.VISIBLE) {
            contentPanel.setAlpha(0f);
            contentPanel.setTranslationX(-40f);
            contentPanel.setVisibility(View.VISIBLE);
            contentPanel.animate().alpha(1f).translationX(0f).setDuration(180).start();
        }
        View scroll = findViewById(R.id.launcherScroll);
        if (scroll != null) scroll.scrollTo(0, 0);
    }

    /**
     * One-tap tuning by SoC class. Snapdragon 8 Elite / 8 Elite Gen 5 / 8 Gen 3 (e.g. REDMAGIC
     * Astra, SM8750) get the High 1080p preset with full effects at 60 FPS; 8 Gen 2 / 8+ Gen 1
     * get Balanced 900p; anything else gets Performance 720p with Performance Boost.
     */
    private void applyTabletTuning() {
        String soc = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ? Build.SOC_MODEL : "";
        if (soc == null) soc = "";
        String s = soc.toUpperCase(Locale.US);
        int preset;
        boolean boost;
        String label;
        if (s.startsWith("SM8750") || s.startsWith("SM8850") || s.startsWith("SM8650") || s.startsWith("SM8735")) {
            preset = ConfigGenerator.PRESET_HIGH_1080P;
            boost = false;
            label = "High 1080p • 60 FPS • full effects";
        } else if (s.startsWith("SM8550") || s.startsWith("SM8475") || s.startsWith("SM7675") || s.startsWith("SM8635")) {
            preset = ConfigGenerator.PRESET_BALANCED_900P;
            boost = false;
            label = "Balanced 900p • 60 FPS";
        } else {
            preset = ConfigGenerator.PRESET_PERFORMANCE_720P;
            boost = true;
            label = "Performance 720p • 60 FPS • Performance Boost";
        }
        suppressGraphicsUiEvents = true;
        spnGraphicsPreset.setSelection(spinnerPositionForPreset(preset), false);
        spnFpsCap.setSelection(0, false);   /* 60 FPS */
        savedPerfBoostPref = boost;
        suppressGraphicsUiEvents = false;
        updatePerfBoostUiState();
        applyPresetSurfaceSize(preset);
        savePreferences();
        String socName = soc.isEmpty() ? Build.HARDWARE : soc;
        txtTabletHint.setText(getString(R.string.tablet_applied_fmt, label + "  (" + socName + ")"));
        txtTabletHint.setTextColor(getColor(R.color.status_ok));
    }

    private void openTrainer() {
        if (!gameplayActive || trainerHost == null || !NativeEngineBridge.TRAINER_AVAILABLE) return;
        sfx.click();
        if (trainerPanel == null) {
            trainerPanel = new TrainerPanel(this);
            trainerPanel.setSfx(sfx);
            trainerPanel.setOnClose(this::closeTrainer);
            trainerHost.addView(trainerPanel, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        trainerPanel.refresh();
        trainerHost.setVisibility(View.VISIBLE);
        btnTrainerFab.setVisibility(View.GONE);
        if (btnScreenshotFab != null) btnScreenshotFab.setVisibility(View.GONE);
    }

    private void closeTrainer() {
        if (trainerHost == null || trainerHost.getVisibility() != View.VISIBLE) return;
        trainerHost.setVisibility(View.GONE);
        applyImmersiveFullscreen();   /* the number keyboard may have shown the system bars */
        refreshInGameExtras();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        int w = vulkanSurfaceView.getWidth();
        int h = vulkanSurfaceView.getHeight();
        if (w > 0 && h > 0) {
            panelWidth  = Math.max(w, h);
            panelHeight = Math.min(w, h);
        }
        int preset = selectedGraphicsPreset();
        int[] render = effectiveRenderSize(preset);
        holder.setFixedSize(render[0], render[1]);
        surfaceWidth  = render[0];
        surfaceHeight = render[1];
        updateViewportLabel();
        NativeEngineBridge.nativeOnSurfaceCreated(holder.getSurface(), surfaceWidth, surfaceHeight);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (width > 0 && height > 0) {
            surfaceWidth  = Math.max(width, height);
            surfaceHeight = Math.min(width, height);
        }
        updateViewportLabel();
        NativeEngineBridge.nativeOnSurfaceChanged(surfaceWidth, surfaceHeight);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        NativeEngineBridge.nativeOnSurfaceDestroyed();
    }
}
