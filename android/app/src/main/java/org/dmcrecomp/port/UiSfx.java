package org.dmcrecomp.port;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.Spinner;

/** Short UI sound effects for the Dmc.Hellgate launcher (click / hover / back). */
public final class UiSfx {

    private final SoundPool pool;
    private final int sndClick;
    private final int sndHover;
    private final int sndBack;
    private boolean enabled = true;
    private long lastHoverMs = 0L;

    public UiSfx(Context ctx) {
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        pool = new SoundPool.Builder().setMaxStreams(4).setAudioAttributes(attrs).build();
        sndClick = pool.load(ctx, R.raw.ui_click, 1);
        sndHover = pool.load(ctx, R.raw.ui_hover, 1);
        sndBack  = pool.load(ctx, R.raw.ui_back, 1);
    }

    public void setEnabled(boolean on) { enabled = on; }
    public boolean isEnabled() { return enabled; }

    public void click() { play(sndClick, 0.55f); }
    public void back()  { play(sndBack, 0.55f); }

    public void hover() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastHoverMs < 60L) return;   /* no machine-gun sound while scrolling focus */
        lastHoverMs = now;
        play(sndHover, 0.35f);
    }

    private void play(int id, float vol) {
        if (!enabled || id == 0) return;
        pool.play(id, vol, vol, 1, 0, 1.0f);
    }

    /**
     * Walks the view tree and adds a click sound to every clickable control without
     * replacing its existing listeners (the touch listener never consumes the event).
     */
    @SuppressLint("ClickableViewAccessibility")
    public void attach(View v) {
        if (v == null) return;
        boolean control = v.isClickable() || v instanceof CompoundButton || v instanceof Spinner;
        if (control && !(v instanceof ViewGroup && !(v instanceof Spinner))) {
            v.setOnTouchListener(new View.OnTouchListener() {
                @Override
                public boolean onTouch(View view, MotionEvent e) {
                    if (e.getActionMasked() == MotionEvent.ACTION_DOWN && view.isEnabled()) {
                        click();
                    }
                    return false;
                }
            });
        }
        if (v instanceof ViewGroup && !(v instanceof Spinner)) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                attach(g.getChildAt(i));
            }
        }
    }

    public void release() {
        pool.release();
    }
}
