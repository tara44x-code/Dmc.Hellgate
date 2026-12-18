package org.dmcrecomp.port;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * In-game trainer overlay for Dmc.Hellgate.
 *
 * Left column: named cheats (Infinite Health, Devil Trigger, Red Orbs, ...). Each one is
 * "linked" to a memory address found with the search on the right, then switched on to lock it.
 * Right column: classic value search (first scan, then narrow with =, up, down, changed ...).
 *
 * Addresses are only valid for the current play session (the game allocates its objects
 * dynamically), so cheats may need to be linked again after restarting the game.
 */
public class TrainerPanel extends FrameLayout {

    /* ---- named cheats ---- */
    private static final class Cheat {
        final String name;
        final String hint;
        final int preferredType;
        final boolean freezeCurrent;     /* true: keep the value it had when switched on */
        final double fixedValue;         /* used when freezeCurrent == false */
        int addr = 0;
        int type;
        boolean on = false;
        Switch sw;
        TextView status;

        Cheat(String name, String hint, int type, boolean freezeCurrent, double fixedValue) {
            this.name = name;
            this.hint = hint;
            this.preferredType = type;
            this.type = type;
            this.freezeCurrent = freezeCurrent;
            this.fixedValue = fixedValue;
        }
    }

    /* Kept static so links survive closing/opening the panel during one game session. */
    private static final Cheat[] CHEATS = new Cheat[] {
            new Cheat("دم لا نهائي", "اربط قيمة الدم وفعّله وانت دمك كامل",
                    NativeEngineBridge.TRAINER_TYPE_FLOAT, true, 0),
            new Cheat("Devil Trigger لا نهائي", "اربطه وفعّله والعداد مليان",
                    NativeEngineBridge.TRAINER_TYPE_FLOAT, true, 0),
            new Cheat("Red Orbs بلا حدود", "يثبّتها على 999,999",
                    NativeEngineBridge.TRAINER_TYPE_INT32, false, 999999),
            new Cheat("نقاط المهارات", "يثبّتها على 99",
                    NativeEngineBridge.TRAINER_TYPE_INT32, false, 99),
            new Cheat("Gold Orbs", "يثبّتها على 9",
                    NativeEngineBridge.TRAINER_TYPE_INT32, false, 9),
            new Cheat("White Orbs", "يثبّتها على 999",
                    NativeEngineBridge.TRAINER_TYPE_INT32, false, 999),
    };

    private static final int MAX_SHOWN = 40;

    private static final int COL_BG      = Color.argb(235, 12, 6, 14);
    private static final int COL_PANEL   = Color.argb(200, 30, 10, 22);
    private static final int COL_CRIMSON = Color.rgb(230, 40, 70);
    private static final int COL_VIOLET  = Color.rgb(170, 90, 255);
    private static final int COL_TEXT    = Color.rgb(240, 232, 240);
    private static final int COL_DIM     = Color.rgb(170, 150, 170);

    private final Handler ui = new Handler(Looper.getMainLooper());
    /* Low priority so a memory scan never competes with the game threads. */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "HellgateScan");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    /** True after an "unknown value" scan: each result is an int or a float (bit 0 of its address). */
    private boolean autoMode = false;

    private int resultType(int rawAddr) {
        if (autoMode) {
            return (rawAddr & 1) != 0 ? NativeEngineBridge.TRAINER_TYPE_FLOAT : NativeEngineBridge.TRAINER_TYPE_INT32;
        }
        return searchType;
    }

    private static int resultAddr(int rawAddr) { return rawAddr & ~3; }
    private UiSfx sfx;
    private Runnable onClose;

    private int searchType = NativeEngineBridge.TRAINER_TYPE_INT32;
    private boolean busy = false;
    private boolean haveScan = false;

    private Button btnTypeInt, btnTypeFloat;
    private EditText edtValue;
    private TextView txtStatus;
    private LinearLayout resultsBox;
    private Button[] scanButtons;

    private final int[] resAddrs = new int[MAX_SHOWN];
    private final int[] resVals = new int[MAX_SHOWN];

    public TrainerPanel(Context ctx) {
        super(ctx);
        setBackgroundColor(COL_BG);
        setClickable(true);   /* swallow touches so they never reach the game HUD */
        build();
    }

    public void setSfx(UiSfx s) { sfx = s; }
    public void setOnClose(Runnable r) { onClose = r; }

    /** Called when the game session ends: links point at memory that no longer exists. */
    public static void forgetSession() {
        if (!NativeEngineBridge.TRAINER_AVAILABLE) return;
        NativeEngineBridge.nativeTrainerUnlockAll();
        for (Cheat c : CHEATS) {
            c.on = false;
            c.addr = 0;
            c.type = c.preferredType;
        }
    }

    public void refresh() {
        if (busy) return;   /* a scan holds the native lock; never block the UI thread on it */
        for (Cheat c : CHEATS) updateCheatRow(c);
        if (haveScan) showResults();
        if (pendingCheat != null) txtStatus.setText(nextStepText());
    }

    /* ================================================================ auto-find */

    /** Cheat being searched for by the guided "auto" flow, or null. */
    private Cheat pendingCheat = null;

    private boolean isFloatCheat(Cheat c) { return c.preferredType == NativeEngineBridge.TRAINER_TYPE_FLOAT; }

    private String nextStepText() {
        Cheat c = pendingCheat;
        if (c == null) return "";
        if (isFloatCheat(c)) {
            return "🔍 «" + c.name + "»: ارجع للعبة، وخلي " + (c == CHEATS[0] ? "عدو يضربك" : "عداد Devil Trigger ينقص")
                    + "، وبعدين افتح ⚡ واضغط «نقصت ▼». ولما ما يتغير شي اضغط «ما تغيّرت». كرر لحد ما ألكاه.";
        }
        return "🔍 «" + c.name + "»: اكتب العدد اللي تشوفه هسه واضغط «بحث جديد». بعدين غيّره باللعبة (اجمع أو اصرف)، "
                + "اكتب العدد الجديد واضغط «= القيمة». كرر لحد ما ألكاه.";
    }

    private void startAutoFind(Cheat c) {
        if (busy) return;
        if (sfx != null) sfx.click();
        pendingCheat = c;
        setSearchType(c.preferredType);
        if (isFloatCheat(c)) {
            runUnknownScan();
        } else {
            NativeEngineBridge.nativeTrainerReset();
            autoMode = false;
            haveScan = false;
            resultsBox.removeAllViews();
            edtValue.setText("");
            edtValue.requestFocus();
        }
        txtStatus.setText(nextStepText());
    }

    /** After a scan in the auto flow: link automatically once 1..3 candidates are left. */
    private boolean tryAutoLink(long n) {
        Cheat c = pendingCheat;
        if (c == null || n < 1 || n > 3) return false;
        int got = NativeEngineBridge.nativeTrainerGetResults(resAddrs, resVals);
        int pick = -1;
        for (int i = 0; i < got && pick < 0; i++) {
            if (resultType(resAddrs[i]) == NativeEngineBridge.TRAINER_TYPE_FLOAT) {
                float v = Float.intBitsToFloat(resVals[i]);
                if (v > 0.5f && v < 1.0e6f) pick = i;
            } else {
                int v = resVals[i];
                if (v >= 1 && v <= 1000000) pick = i;
            }
        }
        if (pick < 0) return false;
        int slot = indexOf(c);
        if (c.on) NativeEngineBridge.nativeTrainerUnlock(slot);
        c.on = false;
        c.addr = resultAddr(resAddrs[pick]);
        c.type = resultType(resAddrs[pick]);
        pendingCheat = null;
        if (c.freezeCurrent) {
            txtStatus.setText("✅ لكيت «" + c.name + "». املي العداد (دمك كامل) وشغّل المفتاح.");
        } else {
            setCheat(c, true);
            txtStatus.setText("✅ لكيت «" + c.name + "» وتفعّل.");
        }
        updateCheatRow(c);
        return true;
    }

    /* ================================================================ layout */

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private GradientDrawable neon(int stroke, int fill) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(10));
        d.setColor(fill);
        d.setStroke(dp(1.5f), stroke);
        return d;
    }

    private TextView label(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(getContext());
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String s, int stroke) {
        Button b = new Button(getContext());
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(COL_TEXT);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setBackground(neon(stroke, Color.argb(150, 20, 8, 20)));
        b.setMinHeight(dp(40));
        b.setMinimumHeight(dp(40));
        b.setPadding(dp(10), 0, dp(10), 0);
        return b;
    }

    private void build() {
        LinearLayout root = new LinearLayout(getContext());
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(12), dp(18), dp(12));
        addView(root, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        /* header */
        LinearLayout head = new LinearLayout(getContext());
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label("HELLGATE TRAINER", 20, COL_CRIMSON, true);
        title.setLetterSpacing(0.15f);
        title.setShadowLayer(dp(8), 0, 0, COL_CRIMSON);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button off = button("إيقاف الكل", COL_DIM);
        off.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                NativeEngineBridge.nativeTrainerUnlockAll();
                for (Cheat c : CHEATS) c.on = false;
                refresh();
            }
        });
        head.addView(off);
        Button close = button("✕ رجوع للعبة", COL_CRIMSON);
        close.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                if (sfx != null) sfx.back();
                if (onClose != null) onClose.run();
            }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMarginStart(dp(8));
        head.addView(close, clp);
        root.addView(head);

        LinearLayout cols = new LinearLayout(getContext());
        cols.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams colsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        colsLp.topMargin = dp(10);
        root.addView(cols, colsLp);

        cols.addView(buildCheatColumn(), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        searchGap = new View(getContext());
        cols.addView(searchGap, new LinearLayout.LayoutParams(dp(14), 1));
        searchCol = buildSearchColumn();
        cols.addView(searchCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.25f));
        applyManualVisibility();
    }

    /* The manual search is for experts; the smart switches are the normal way. */
    private static boolean manualShown = false;
    private View searchCol, searchGap, manualBox;
    private Button btnManual;

    private void applyManualVisibility() {
        int v = manualShown ? View.VISIBLE : View.GONE;
        if (searchCol != null) searchCol.setVisibility(v);
        if (searchGap != null) searchGap.setVisibility(v);
        if (manualBox != null) manualBox.setVisibility(v);
        if (btnManual != null) btnManual.setText(manualShown ? "🔧 إخفاء البحث اليدوي" : "🔧 البحث اليدوي (للمتقدمين)");
    }

    private View buildCheatColumn() {
        ScrollView sv = new ScrollView(getContext());
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        box.setBackground(neon(Color.argb(160, 230, 40, 70), COL_PANEL));
        sv.addView(box);

        buildSmartSection(box);

        btnManual = button("", COL_DIM);
        btnManual.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                if (sfx != null) sfx.click();
                manualShown = !manualShown;
                applyManualVisibility();
            }
        });
        box.addView(btnManual);

        LinearLayout outerBox = box;
        box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(10), 0, 0);
        outerBox.addView(box);
        manualBox = box;

        box.addView(label("التفعيلات بالبحث", 15, COL_TEXT, true));
        TextView how = label("1) دوّر على القيمة من جهة اليسار  2) اضغط «ربط» على النتيجة  3) فعّل المفتاح هنا",
                11, COL_DIM, false);
        how.setPadding(0, dp(2), 0, dp(8));
        box.addView(how);

        for (final Cheat c : CHEATS) {
            LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(10), dp(8), dp(10), dp(8));
            row.setBackground(neon(Color.argb(90, 170, 90, 255), Color.argb(120, 10, 4, 12)));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(8);

            LinearLayout top = new LinearLayout(getContext());
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(label(c.name, 14, COL_TEXT, true),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            c.sw = new Switch(getContext());
            c.sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                    if (checked == c.on) return;
                    if (sfx != null) sfx.click();
                    setCheat(c, checked);
                }
            });
            top.addView(c.sw);
            row.addView(top);

            c.status = label("", 11, COL_DIM, false);
            row.addView(c.status);
            Button auto = button("🔍 دوّر عليه تلقائياً", COL_CRIMSON);
            auto.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { startAutoFind(c); }
            });
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            alp.topMargin = dp(6);
            row.addView(auto, alp);
            box.addView(row, rlp);
            updateCheatRow(c);
        }
        return sv;
    }

    /* ================================================================ smart (engine-aware) cheats */

    /* Kept static so they survive closing the panel; the native rules keep running. */
    private static boolean smartGod = false, smartSlow = false, smartDT = false, smartOrbs = false, smartOneHit = false;
    private static boolean smartDmg = false, smartStyle = false, smartPoints = false, smartSpeed = false;

    /* Native rule slots */
    private static final int R_GOD = 0, R_SLOW = 1, R_DT = 2, R_DT2 = 3, R_ORBS = 4, R_ONEHIT = 5;
    private static final int R_DMG = 6, R_STYLE = 7, R_POINTS = 8, R_SPEED = 9;

    /* Names from the engine report (DmC's own objects). */
    private static final String DMG_RULE = "@DVCombat_BehaviourDante|DVCombat_BehaviourVergil|DVCombat_Behaviour*Player*"
            + "@m_StyleDamageDealtMultiplier";
    private static final String STYLE_RULE = "@DVStyleSystem@*StylePoints*|!*Max*|!*Debug*|!*Gained*|!*Last*|!*Mult*"
            + "|!*Previous*|!*Bonus*";
    private static final String POINTS_RULE = "@DVGamerProfile@m_iUnspentUpgradePoints";

    /** Rules on many objects have no "write once": hold the normal value for a moment, then stop. */
    private void restoreThenOff(final int slot, final String prop, final float normal) {
        NativeEngineBridge.nativeUe3SetRuleEx(slot, true, NativeEngineBridge.UE3_SEARCH, prop, null, normal,
                NativeEngineBridge.UE3_MODE_SET);
        ui.postDelayed(() -> {
            boolean stillOff = (slot == R_DMG && !smartDmg) || (slot == R_STYLE && !smartStyle);
            if (stillOff) NativeEngineBridge.nativeUe3SetRule(slot, false, 0, null, null, 0f);
        }, 4000);
    }

    private void setDamage(boolean on) {
        smartDmg = on;
        if (on) {
            NativeEngineBridge.nativeUe3SetRuleEx(R_DMG, true, NativeEngineBridge.UE3_SEARCH, DMG_RULE, null, 10f,
                    NativeEngineBridge.UE3_MODE_SET);
        } else {
            restoreThenOff(R_DMG, DMG_RULE, 1f);
        }
    }

    private void setStyle(boolean on) {
        smartStyle = on;
        if (on) {
            /* just under the maximum (3280 points = SSS) so the rank never drops */
            NativeEngineBridge.nativeUe3SetRuleEx(R_STYLE, true, NativeEngineBridge.UE3_SEARCH, STYLE_RULE, null, 3270f,
                    NativeEngineBridge.UE3_MODE_SET);
        } else {
            NativeEngineBridge.nativeUe3SetRule(R_STYLE, false, 0, null, null, 0f);
        }
    }

    private static void setPoints(boolean on) {
        smartPoints = on;
        NativeEngineBridge.nativeUe3SetRuleEx(R_POINTS, on, NativeEngineBridge.UE3_SEARCH, POINTS_RULE, null, 99f,
                NativeEngineBridge.UE3_MODE_SET);
    }

    private static void setSpeed(boolean on) {
        smartSpeed = on;
        /* Dante's own clock: he moves and attacks 1.5x while the world keeps its speed */
        NativeEngineBridge.nativeUe3SetRule(R_SPEED, on, NativeEngineBridge.UE3_PAWN, "CustomTimeDilation", null, 1.5f);
        if (!on) {
            new Thread(() -> NativeEngineBridge.nativeUe3WriteOnce(NativeEngineBridge.UE3_PAWN, "CustomTimeDilation", 1.0f),
                    "HellgateSpeedOff").start();
        }
    }

    /** Names the engine might use for the Devil Trigger gauge; "!" parts are never touched. */
    private static final String DT_PATTERN =
            "*DevilTrigger*|*DTGauge*|*DevilGauge*|*DTPoints*|*DTMeter*|*DevilMeter*|*DTAmount*"
            + "|!*Max*|!*Time*|!*Uses*|!*Received*|!*Buffer*|!*Denied*|!*Rate*|!*Cost*|!*Speed*"
            + "|!*Scale*|!*Duration*|!*Delay*|!*Token*|!*Victim*|!*Health*|!*Tutorial*|!*Mode*|!*Bonus*"
            + "|!*Threshold*|!*Enabled*|!*Allowed*|!*Unlock*|!*Count*";
    /** DmC keeps the live health in m_fCurrentHealth / m_TotalHealth; engine Health is a fallback. */
    /* From the engine report: Dante is DVPawn_Dante with m_Health / m_MaxHealth; enemies and
     * lost souls use m_fCurrentHealth / m_TotalHealth; engine Health is the last fallback. */
    private static final String HP_PATTERN = "m_Health|m_fCurrentHealth|*CurrentHealth*|Health"
            + "|!*Max*|!*Total*|!*Old*|!*Bonus*|!*Threshold*|!*Scale*|!*Regen*|!*Received*|!*Item*";
    private static final String HP_MAX = "m_MaxHealth|m_TotalHealth|*TotalHealth*|HealthMax|m_fMaxHealth";
    /* Devil Trigger lives in a DVTriggerComponent next to m_MaxTriggerPoints (1800). */
    private static final String DT_COMPONENT = "@*TriggerComponent|!*Def*@*TriggerPoints*"
            + "|!*Max*|!*Base*|!*Extra*|!*Unlock*|!*Cost*|!*Earned*|!*Scale*";
    private static final String DT_COMPONENT_MAX = "m_MaxTriggerPoints|*MaxTriggerPoints*";
    private static final String DT_MAX = "Max*DevilTrigger*|*DevilTrigger*Max*|Max*DT*|*DT*Max*";
    /** Red orb wallet; stats counters (received/used/pickups) and pickup values are left alone. */
    private static final String ORB_PATTERN =
            "*RedOrb*|!*Received*|!*Used*|!*Pickup*|!*FromEnemies*|!*Award*|!*Reward*|!*Value*"
            + "|!*Amount*|!*Drop*|!*Mult*|!*Scale*|!*Chance*|!*Spawn*|!*Class*|!*Template*";

    public static boolean isSlowMo() { return smartSlow; }

    /** Used by the in-game 🐢 button; same effect as the switch in the panel. */
    public static void setSlowMo(boolean on) {
        smartSlow = on;
        NativeEngineBridge.nativeUe3SetRule(R_SLOW, on, NativeEngineBridge.UE3_WORLD, "TimeDilation", null, 0.5f);
        if (!on) {
            new Thread(() -> NativeEngineBridge.nativeUe3WriteOnce(NativeEngineBridge.UE3_WORLD, "TimeDilation", 1.0f),
                    "HellgateSlowOff").start();
        }
    }

    private static void setGod(boolean on) {
        smartGod = on;
        NativeEngineBridge.nativeUe3SetRuleEx(R_GOD, on, NativeEngineBridge.UE3_PAWN, HP_PATTERN, HP_MAX, 0f,
                NativeEngineBridge.UE3_MODE_KEEP_MAX);
    }

    private static void setDT(boolean on) {
        smartDT = on;
        /* main: the trigger component; backup: a DT value on the pawn itself */
        NativeEngineBridge.nativeUe3SetRuleEx(R_DT, on, NativeEngineBridge.UE3_SEARCH, DT_COMPONENT, DT_COMPONENT_MAX,
                0f, NativeEngineBridge.UE3_MODE_KEEP_MAX);
        NativeEngineBridge.nativeUe3SetRuleEx(R_DT2, on, NativeEngineBridge.UE3_PAWN, DT_PATTERN, DT_MAX, 0f,
                NativeEngineBridge.UE3_MODE_KEEP_MAX);
    }

    private static final float ORB_TARGET = 999999f;

    private void setOrbs(boolean on) {
        if (!on) {
            smartOrbs = false;
            NativeEngineBridge.nativeUe3SetRule(R_ORBS, false, 0, null, null, 0f);
            return;
        }
        askOrbCount(false);
    }

    /** The wallet has no plain name: the player types the number on screen, we find it in the
     *  game's state objects, and once 1..8 places are left it is kept at 999,999. */
    private void askOrbCount(final boolean refine) {
        final EditText ed = new EditText(getContext());
        ed.setInputType(InputType.TYPE_CLASS_NUMBER);
        ed.setHint(refine ? "العدد الجديد" : "مثلاً 69");
        ed.setTextColor(COL_TEXT);
        ed.setHintTextColor(COL_DIM);
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        TextView msg = label(refine
                ? "لكيت أكثر من مكان. اصرف أو اجمع أورب باللعبة، وبعدين اكتب العدد الجديد اللي تشوفه."
                : "اكتب عدد الـRed Orbs اللي تشوفه هسه باللعبة (بالمتجر أو بالقائمة).", 13, COL_TEXT, false);
        box.addView(msg);
        box.addView(ed);
        new AlertDialog.Builder(getContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("🔴 Red Orbs")
                .setView(box)
                .setPositiveButton("دوّر", (d, w) -> {
                    int v;
                    try { v = Integer.parseInt(ed.getText().toString().trim()); } catch (Exception e) { v = -1; }
                    if (v < 0) { orbsFailed("اكتب رقم صحيح."); return; }
                    runOrbScan(v, refine);
                })
                .setNegativeButton("إلغاء", (d, w) -> orbsFailed(null))
                .setOnCancelListener(d -> orbsFailed(null))
                .show();
    }

    private void runOrbScan(final int value, final boolean refine) {
        setBusy(true, "يدوّر على الأورب…");
        worker.execute(() -> {
            int n;
            boolean locked = false;
            try {
                n = NativeEngineBridge.nativeUe3ValueScan(value, refine);
                if (n >= 1 && n <= 8) locked = NativeEngineBridge.nativeUe3ValueLock(R_ORBS, ORB_TARGET);
            } catch (Throwable e) { n = -1; }
            final int found = n;
            final boolean ok = locked;
            ui.post(() -> {
                setBusy(false, "");
                if (ok) {
                    smartOrbs = true;
                    smartMsg("✅ لكيت الأورب. صارت 999,999 (تتحدث بالشاشة أول ما تفتح المتجر أو تجمع أورب).");
                    updateSmartStatus();
                } else if (found > 8) {
                    askOrbCount(true);
                } else if (found == 0 && refine) {
                    orbsFailed("الرقم ما طابق. شغّل المفتاح مرة ثانية ونبدي من جديد.");
                } else if (found == 0) {
                    orbsFailed("ما لكيت هذا الرقم. تأكد من العدد ودزلي «فحص المحرك» إذا تكرر.");
                } else {
                    orbsFailed("المحرك مو جاهز. ادخل لمرحلة وجرب مرة ثانية.");
                }
            });
        });
    }

    private void orbsFailed(String why) {
        smartOrbs = false;
        if (orbSwitch != null && orbSwitch.isChecked()) {
            suppressOrbToggle = true;
            orbSwitch.setChecked(false);
            suppressOrbToggle = false;
        }
        if (why != null) smartMsg("⚠️ " + why);
        updateSmartStatus();
    }

    private TextView smartMsgView;

    private void smartMsg(String m) {
        if (smartMsgView == null) return;
        smartMsgView.setText(m);
        smartMsgView.setVisibility(m == null || m.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private Switch orbSwitch;
    private boolean suppressOrbToggle = false;

    private static void setOneHit(boolean on) {
        smartOneHit = on;
        NativeEngineBridge.nativeUe3SetRuleEx(R_ONEHIT, on, NativeEngineBridge.UE3_ENEMIES, HP_PATTERN, null, 1f,
                NativeEngineBridge.UE3_MODE_CLAMP_MAX);
    }

    private final TextView[] smartStatus = new TextView[10];
    private final Runnable statusTick = new Runnable() {
        @Override public void run() {
            updateSmartStatus();
            if (isShown()) ui.postDelayed(this, 1000);
        }
    };

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        ui.removeCallbacks(statusTick);
        ui.post(statusTick);
    }

    @Override protected void onDetachedFromWindow() {
        ui.removeCallbacks(statusTick);
        super.onDetachedFromWindow();
    }

    @Override protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        ui.removeCallbacks(statusTick);
        if (visibility == View.VISIBLE) ui.post(statusTick);
    }

    private void updateSmartStatus() {
        boolean[] on = { smartGod, smartSlow, smartDT, false, smartOrbs, smartOneHit,
                smartDmg, smartStyle, smartPoints, smartSpeed };
        for (int i = 0; i < smartStatus.length; i++) {
            TextView t = smartStatus[i];
            if (t == null) continue;
            if (!on[i]) { t.setText("مطفي"); t.setTextColor(COL_DIM); continue; }
            String st;
            try { st = NativeEngineBridge.nativeUe3RuleStatus(i); } catch (Throwable e) { st = ""; }
            if (i == R_DT) {
                String st2;
                try { st2 = NativeEngineBridge.nativeUe3RuleStatus(R_DT2); } catch (Throwable e) { st2 = ""; }
                if (st == null || !st.startsWith("OK")) st = st2;
            }
            t.setText(statusText(st));
            t.setTextColor(st != null && st.startsWith("OK") ? Color.rgb(120, 230, 140) : Color.rgb(255, 200, 90));
        }
    }

    private static String statusText(String st) {
        if (st == null || st.isEmpty()) return "…";
        if (st.startsWith("OK")) return "✅ شغّال  ·  " + st.substring(2).trim();
        if (st.startsWith("waiting")) return "⏳ ينتظر اللاعب (ادخل لمرحلة)";
        if (st.startsWith("searching")) return "⏳ يدوّر…";
        if (st.startsWith("starting")) return "⏳ يبدي…";
        if (st.startsWith("not found")) return "⚠️ ما لكيته بهاي المرحلة — دوس «فحص المحرك» ودزلي النتيجة";
        return st;
    }

    private void buildSmartSection(LinearLayout box) {
        LinearLayout sec = new LinearLayout(getContext());
        sec.setOrientation(LinearLayout.VERTICAL);
        sec.setPadding(dp(10), dp(8), dp(10), dp(8));
        sec.setBackground(neon(Color.argb(200, 230, 40, 70), Color.argb(140, 40, 6, 16)));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.bottomMargin = dp(12);
        sec.addView(label("⚡ الغشّات (تشتغل وحدها)", 15, COL_CRIMSON, true));
        TextView hint = label("بس شغّل المفتاح وانت داخل مرحلة. تحت كل واحد يبين إذا اشتغل ✅ لو لا.",
                11, COL_DIM, false);
        hint.setPadding(0, dp(2), 0, dp(6));
        sec.addView(hint);

        sec.addView(smartSwitch("❤️ دم لا نهائي", smartGod, R_GOD, TrainerPanel::setGod));
        sec.addView(smartSwitch("😈 Devil Trigger ما يخلص", smartDT, R_DT, TrainerPanel::setDT));
        sec.addView(smartSwitch("💥 دمج عالي (ضرباتك ×10)", smartDmg, R_DMG, this::setDamage));
        sec.addView(smartSwitch("🏆 رتبة SSS دائماً", smartStyle, R_STYLE, this::setStyle));
        sec.addView(smartSwitch("⭐ نقاط مهارات 99 (افتح كل الحركات)", smartPoints, R_POINTS, TrainerPanel::setPoints));
        sec.addView(smartSwitch("⚡ دانتي أسرع ×1.5", smartSpeed, R_SPEED, TrainerPanel::setSpeed));
        sec.addView(smartSwitch("🐢 إبطاء اللعب (نص السرعة)", smartSlow, R_SLOW, TrainerPanel::setSlowMo));

        smartMsgView = label("", 13, COL_TEXT, true);
        smartMsgView.setPadding(0, dp(4), 0, dp(4));
        smartMsgView.setVisibility(View.GONE);
        sec.addView(smartMsgView);

        Button diag = button("🧪 فحص المحرك (دزلي النتيجة إذا شي ما اشتغل)", COL_VIOLET);
        diag.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { runEngineReport(); }
        });
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(6);
        sec.addView(diag, dlp);
        box.addView(sec, slp);
    }

    private interface Toggle { void set(boolean on); }

    private View smartSwitch(String title, boolean initial, int statusSlot, final Toggle t) {
        LinearLayout outer = new LinearLayout(getContext());
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(0, dp(4), 0, dp(6));
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        outer.addView(row);
        TextView st = label(initial ? "…" : "مطفي", 11, COL_DIM, false);
        outer.addView(st);
        smartStatus[statusSlot] = st;
        final boolean isOrbs = statusSlot == R_ORBS;
        row.addView(label(title, 14, COL_TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(getContext());
        sw.setChecked(initial);
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                if (sfx != null) sfx.click();
                t.set(checked);
                ui.postDelayed(statusTick, 300);
            }
        });
        row.addView(sw);
        if (isOrbs) orbSwitch = sw;
        return outer;
    }

    private void runEngineReport() {
        if (busy) return;
        setBusy(true, "جاري فحص المحرك… (ثواني)");
        worker.execute(new Runnable() {
            @Override public void run() {
                String r;
                try { r = NativeEngineBridge.nativeUe3Report(); } catch (Throwable e) { r = "error: " + e; }
                r = r + movieLogTail();
                final String text = r;
                ui.post(new Runnable() {
                    @Override public void run() {
                        setBusy(false, "تم الفحص.");
                        showReportDialog(text);
                    }
                });
            }
        });
    }

    /** Last movie / missing-file lines of the engine log (for menu videos that do not play). */
    private String movieLogTail() {
        java.io.File f = new java.io.File(getContext().getFilesDir(), "hellgate_engine.log");
        if (!f.isFile()) return "";
        java.util.ArrayDeque<String> keep = new java.util.ArrayDeque<>();
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f))) {
            String line;
            while ((line = br.readLine()) != null) {
                String low = line.toLowerCase(Locale.US);
                if (low.contains("bink") || low.contains(".bik") || low.contains("movie")
                        || (low.contains("vfs_miss") && !low.contains("core.int") && !low.contains("vergilhud"))) {
                    keep.addLast(line.length() > 220 ? line.substring(0, 220) : line);
                    if (keep.size() > 40) keep.removeFirst();
                }
            }
        } catch (Exception e) {
            return "\n--- movies ---\n(log: " + e + ")\n";
        }
        StringBuilder sb = new StringBuilder("\n--- movies ---\n");
        for (String l : keep) sb.append(l).append('\n');
        return sb.toString();
    }

    private void showReportDialog(final String text) {
        TextView tv = new TextView(getContext());
        tv.setText(text);
        tv.setTextIsSelectable(true);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        tv.setTextColor(COL_TEXT);
        tv.setPadding(dp(14), dp(10), dp(14), dp(10));
        ScrollView sv = new ScrollView(getContext());
        sv.addView(tv);
        new AlertDialog.Builder(getContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("فحص المحرك")
                .setView(sv)
                .setPositiveButton("نسخ", (d, w) -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            getContext().getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("engine report", text));
                })
                .setNegativeButton("إغلاق", null)
                .show();
    }

    private View buildSearchColumn() {
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        box.setBackground(neon(Color.argb(160, 170, 90, 255), COL_PANEL));

        box.addView(label("البحث عن قيمة", 15, COL_TEXT, true));

        LinearLayout typeRow = new LinearLayout(getContext());
        typeRow.setGravity(Gravity.CENTER_VERTICAL);
        typeRow.setPadding(0, dp(6), 0, dp(6));
        btnTypeInt = button("رقم صحيح (Orbs)", COL_VIOLET);
        btnTypeFloat = button("كسري (دم / DT)", COL_VIOLET);
        btnTypeInt.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { setSearchType(NativeEngineBridge.TRAINER_TYPE_INT32); }
        });
        btnTypeFloat.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { setSearchType(NativeEngineBridge.TRAINER_TYPE_FLOAT); }
        });
        typeRow.addView(btnTypeInt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        View g = new View(getContext());
        typeRow.addView(g, new LinearLayout.LayoutParams(dp(8), 1));
        typeRow.addView(btnTypeFloat, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(typeRow);

        edtValue = new EditText(getContext());
        edtValue.setHint("القيمة اللي تشوفها باللعبة");
        edtValue.setHintTextColor(COL_DIM);
        edtValue.setTextColor(COL_TEXT);
        edtValue.setSingleLine(true);
        edtValue.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
                | InputType.TYPE_NUMBER_FLAG_SIGNED);
        edtValue.setBackground(neon(Color.argb(140, 240, 232, 240), Color.argb(160, 0, 0, 0)));
        edtValue.setPadding(dp(10), dp(8), dp(10), dp(8));
        box.addView(edtValue);

        LinearLayout r1 = new LinearLayout(getContext());
        r1.setPadding(0, dp(6), 0, 0);
        LinearLayout r2 = new LinearLayout(getContext());
        r2.setPadding(0, dp(6), 0, 0);
        Button bFirst   = button("بحث جديد", COL_CRIMSON);
        Button bUnknown = button("قيمة مجهولة", COL_CRIMSON);
        Button bEq      = button("= القيمة", COL_VIOLET);
        Button bUp      = button("زادت ▲", COL_VIOLET);
        Button bDown    = button("نقصت ▼", COL_VIOLET);
        Button bChg     = button("تغيّرت", COL_VIOLET);
        Button bSame    = button("ما تغيّرت", COL_VIOLET);
        scanButtons = new Button[] { bFirst, bUnknown, bEq, bUp, bDown, bChg, bSame };
        addWeighted(r1, bFirst, bUnknown, bEq);
        addWeighted(r2, bUp, bDown, bChg, bSame);
        box.addView(r1);
        box.addView(r2);

        bFirst.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { runFirstScan(); }
        });
        bUnknown.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { runUnknownScan(); }
        });
        bEq.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { runNext(NativeEngineBridge.TRAINER_CMP_EXACT, true); }
        });
        bUp.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { runNext(NativeEngineBridge.TRAINER_CMP_INCREASED, false); }
        });
        bDown.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { runNext(NativeEngineBridge.TRAINER_CMP_DECREASED, false); }
        });
        bChg.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { runNext(NativeEngineBridge.TRAINER_CMP_CHANGED, false); }
        });
        bSame.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { runNext(NativeEngineBridge.TRAINER_CMP_UNCHANGED, false); }
        });

        txtStatus = label("مثال: عندك 1250 Red Orbs ← اكتب 1250 واضغط «بحث جديد»، اجمع orbs، "
                + "اكتب الرقم الجديد واضغط «= القيمة» لحد ما تبقى نتيجة وحدة.", 11, COL_DIM, false);
        txtStatus.setPadding(0, dp(8), 0, dp(6));
        box.addView(txtStatus);

        ScrollView sv = new ScrollView(getContext());
        resultsBox = new LinearLayout(getContext());
        resultsBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(resultsBox);
        box.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setSearchType(searchType);
        return box;
    }

    private void addWeighted(LinearLayout row, Button... bs) {
        for (int i = 0; i < bs.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.setMarginStart(dp(6));
            row.addView(bs[i], lp);
        }
    }

    private void setSearchType(int t) {
        if (busy) return;
        if (t != searchType && haveScan) {
            NativeEngineBridge.nativeTrainerReset();
            autoMode = false;
            haveScan = false;
            resultsBox.removeAllViews();
            txtStatus.setText("تغيّر النوع، ابدأ بحث جديد.");
        }
        searchType = t;
        boolean isInt = t == NativeEngineBridge.TRAINER_TYPE_INT32;
        btnTypeInt.setBackground(neon(COL_VIOLET, isInt ? Color.argb(200, 90, 30, 150) : Color.argb(150, 20, 8, 20)));
        btnTypeFloat.setBackground(neon(COL_VIOLET, !isInt ? Color.argb(200, 90, 30, 150) : Color.argb(150, 20, 8, 20)));
    }

    /* ================================================================ value helpers */

    /** Parses the value box into a raw 32-bit pattern for the given type, or null if invalid. */
    private Integer parseValue(int type) {
        String s = edtValue.getText().toString().trim().replace(",", "");
        if (s.isEmpty()) return null;
        try {
            if (type == NativeEngineBridge.TRAINER_TYPE_FLOAT) {
                float f = Float.parseFloat(s);
                if (Float.isNaN(f) || Float.isInfinite(f)) return null;
                return Float.floatToRawIntBits(f);
            }
            double d = Double.parseDouble(s);
            if (d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) return null;
            return (int) Math.round(d);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String fmt(int type, long bits) {
        if (type == NativeEngineBridge.TRAINER_TYPE_FLOAT) {
            float f = Float.intBitsToFloat((int) bits);
            return String.format(Locale.US, "%.2f", f);
        }
        return String.format(Locale.US, "%,d", (int) bits);
    }

    private static String errText(long code) {
        if (code == -1) return "شغّل اللعبة أول (القائمة تشتغل بس واللعبة شغالة).";
        if (code == -2) return "الذاكرة ما كفّت، سكّر التطبيقات الثانية وجرب.";
        if (code == -3) return "سوّ «بحث جديد» أول.";
        if (code == -4) return "النتائج هواية، استخدم «بحث جديد» بقيمة معروفة بدل المجهولة.";
        return "خطأ " + code;
    }

    /* ================================================================ scanning */

    private void setBusy(boolean b, String msg) {
        busy = b;
        for (Button x : scanButtons) x.setEnabled(!b);
        if (msg != null) txtStatus.setText(msg);
    }

    private void runFirstScan() {
        if (busy) return;
        final Integer bits = parseValue(searchType);
        if (bits == null) {
            txtStatus.setText("اكتب رقم أول.");
            return;
        }
        final int type = searchType;
        setBusy(true, "جاري البحث…");
        worker.execute(new Runnable() {
            @Override public void run() {
                final long n = NativeEngineBridge.nativeTrainerFirstScan(type, bits);
                ui.post(new Runnable() {
                    @Override public void run() {
                        autoMode = false;
                        afterScan(n, false);
                    }
                });
            }
        });
    }

    private void runUnknownScan() {
        if (busy) return;
        final int type = searchType;
        setBusy(true, "جاري قراءة الذاكرة… (ثواني)");
        worker.execute(new Runnable() {
            @Override public void run() {
                final long n = NativeEngineBridge.nativeTrainerUnknownScan(type);
                ui.post(new Runnable() {
                    @Override public void run() {
                        autoMode = n >= 0;
                        afterScan(n, true);
                    }
                });
            }
        });
    }

    private void runNext(final int cmp, boolean needValue) {
        if (busy) return;
        if (!haveScan) {
            txtStatus.setText(errText(-3));
            return;
        }
        int bits = 0;
        if (needValue) {
            Integer b = parseValue(autoMode ? NativeEngineBridge.TRAINER_TYPE_FLOAT : searchType);
            if (b == null) {
                txtStatus.setText("اكتب القيمة الجديدة أول.");
                return;
            }
            bits = b;
        }
        final int fbits = bits;
        setBusy(true, "جاري التصفية…");
        worker.execute(new Runnable() {
            @Override public void run() {
                final long n = NativeEngineBridge.nativeTrainerNextScan(cmp, fbits);
                ui.post(new Runnable() {
                    @Override public void run() { afterScan(n, false); }
                });
            }
        });
    }

    private void afterScan(long n, boolean unknown) {
        setBusy(false, null);
        if (n < 0) {
            if (n != -4) haveScan = false;
            txtStatus.setText(errText(n));
            resultsBox.removeAllViews();
            return;
        }
        haveScan = true;
        if (unknown) {
            txtStatus.setText(pendingCheat != null ? nextStepText()
                    : "تم. خلي القيمة تتغير باللعبة (مثلاً اضربك عدو) ورجع اضغط «نقصت ▼» أو «زادت ▲». (يدوّر على الأرقام الصحيحة والكسرية سوا)");
            resultsBox.removeAllViews();
            return;
        }
        if (tryAutoLink(n)) {
            showResults();
            return;
        }
        if (n == 0) {
            if (pendingCheat != null) {
                txtStatus.setText("ما لكيت شي. اضغط «🔍 دوّر عليه تلقائياً» مرة ثانية ونبدي من جديد.");
                pendingCheat = null;
            } else {
                txtStatus.setText("ما لكيت شي. جرب النوع الثاني (صحيح/كسري) أو ابدأ من جديد.");
            }
        } else if (pendingCheat != null) {
            txtStatus.setText(String.format(Locale.US, "باقي %,d احتمال. ", n) + nextStepText());
        } else if (n > MAX_SHOWN) {
            txtStatus.setText(String.format(Locale.US, "%,d نتيجة. غيّر القيمة باللعبة وصفّي مرة ثانية.", n));
        } else {
            txtStatus.setText(String.format(Locale.US, "%d نتيجة. اضغط «ربط» على الصحيحة.", n));
        }
        showResults();
    }

    private void showResults() {
        resultsBox.removeAllViews();
        int n = NativeEngineBridge.nativeTrainerGetResults(resAddrs, resVals);
        for (int i = 0; i < n; i++) {
            final int addr = resultAddr(resAddrs[i]);
            final int rtype = resultType(resAddrs[i]);
            LinearLayout row = new LinearLayout(getContext());
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(8), dp(4), dp(4), dp(4));
            TextView t = label(String.format(Locale.US, "0x%08X   %s", addr, fmt(rtype, resVals[i])),
                    12, COL_TEXT, false);
            t.setTypeface(Typeface.MONOSPACE);
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            Button set = button("تعديل", COL_DIM);
            set.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { writeOnce(addr, rtype); }
            });
            Button link = button("ربط", COL_CRIMSON);
            link.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { chooseCheatFor(addr, rtype); }
            });
            row.addView(set);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginStart(dp(6));
            row.addView(link, lp);
            resultsBox.addView(row);
        }
    }

    private void writeOnce(int addr, int type) {
        Integer bits = parseValue(type);
        if (bits == null) {
            txtStatus.setText("اكتب القيمة اللي تريدها بالمربع وبعدين اضغط «تعديل».");
            return;
        }
        boolean ok = NativeEngineBridge.nativeTrainerWrite(addr, bits);
        txtStatus.setText(ok ? "تم التعديل." : "ما گدرت أكتب بهذا العنوان.");
        showResults();
    }

    private void chooseCheatFor(final int addr, final int type) {
        String[] names = new String[CHEATS.length];
        for (int i = 0; i < CHEATS.length; i++) names[i] = CHEATS[i].name;
        new AlertDialog.Builder(getContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("اربط هذا العنوان بـ")
                .setItems(names, (d, which) -> {
                    Cheat c = CHEATS[which];
                    if (c.on) NativeEngineBridge.nativeTrainerUnlock(which);
                    c.on = false;
                    c.addr = addr;
                    c.type = type;
                    updateCheatRow(c);
                    txtStatus.setText("تم الربط بـ «" + c.name + "». فعّله من اليمين.");
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    /* ================================================================ cheats */

    private int indexOf(Cheat c) {
        for (int i = 0; i < CHEATS.length; i++) if (CHEATS[i] == c) return i;
        return -1;
    }

    private void setCheat(Cheat c, boolean on) {
        int slot = indexOf(c);
        if (!on) {
            NativeEngineBridge.nativeTrainerUnlock(slot);
            c.on = false;
            updateCheatRow(c);
            return;
        }
        if (c.addr != 0 && (c.addr & 0xFFFFFFFFL) < 0x00401000L) {
            c.addr = 0;   /* old wrong link into the exe header (fixed in hellgate.18) */
        }
        if (c.addr == 0) {
            c.on = false;
            updateCheatRow(c);
            txtStatus.setText("«" + c.name + "» مو مربوط. دوّر على قيمته أول.");
            return;
        }
        int bits;
        if (c.freezeCurrent) {
            long cur = NativeEngineBridge.nativeTrainerRead(c.addr);
            if (cur == NativeEngineBridge.TRAINER_READ_FAILED) {
                c.on = false;
                c.addr = 0;
                updateCheatRow(c);
                txtStatus.setText("العنوان ما بقى صالح (يمكن تغيّرت المرحلة). اربطه من جديد.");
                return;
            }
            bits = (int) cur;
        } else if (c.type == NativeEngineBridge.TRAINER_TYPE_FLOAT) {
            bits = Float.floatToRawIntBits((float) c.fixedValue);
        } else {
            bits = (int) c.fixedValue;
        }
        c.on = NativeEngineBridge.nativeTrainerLock(slot, c.addr, c.type, bits);
        if (!c.on) txtStatus.setText("ما گدرت أثبّت القيمة. اربطه من جديد.");
        updateCheatRow(c);
    }

    private void updateCheatRow(Cheat c) {
        if (c.sw == null) return;
        if (c.sw.isChecked() != c.on) c.sw.setChecked(c.on);
        String st;
        if (c.addr == 0) {
            st = "غير مربوط · " + c.hint;
            c.status.setTextColor(COL_DIM);
        } else {
            long cur = NativeEngineBridge.nativeTrainerRead(c.addr);
            String val = cur == NativeEngineBridge.TRAINER_READ_FAILED ? "؟" : fmt(c.type, cur);
            st = String.format(Locale.US, "%s · 0x%08X · القيمة %s", c.on ? "مفعّل" : "مربوط", c.addr, val);
            c.status.setTextColor(c.on ? Color.rgb(110, 230, 140) : COL_TEXT);
        }
        c.status.setText(st);
    }
}
