package org.dmcrecomp.port;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.util.AttributeSet;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;

/**
 * Silent, endlessly looping background video for the launcher (res/raw/hellgate_theme).
 * A TextureView is used instead of VideoView so it composes like a normal view and never
 * fights the game's Vulkan SurfaceView for z-order. The video is scaled "center-crop"
 * so the 16:9 clip fills a 16:10 tablet panel without black bars.
 */
public class LoopingVideoView extends TextureView implements TextureView.SurfaceTextureListener {

    private static final String TAG = "HellgateVideo";

    private MediaPlayer player;
    private Surface surface;
    private int rawRes = 0;
    private int videoW = 1920, videoH = 1080;
    private boolean wantPlaying = true;
    private float volume = 0f;

    /** 0 = silent background (default), 1 = full volume (start-up video). */
    public void setVolume(float v) {
        volume = v;
        if (player != null) {
            try { player.setVolume(v, v); } catch (IllegalStateException ignored) { }
        }
    }

    /** Plays from the beginning (start-up video each time a game starts). */
    public void restart() {
        wantPlaying = true;
        if (player != null) {
            try { player.seekTo(0); player.start(); return; } catch (IllegalStateException ignored) { }
        }
        if (surface != null) startPlayer();
    }

    public LoopingVideoView(Context ctx) { this(ctx, null); }

    public LoopingVideoView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        setSurfaceTextureListener(this);
        setOpaque(true);
    }

    public void setVideoResource(int res) {
        rawRes = res;
        if (surface != null) startPlayer();
    }

    /** Pauses decoding (launcher hidden / activity paused) to save battery and GPU. */
    public void pausePlayback() {
        wantPlaying = false;
        if (player != null) {
            try { if (player.isPlaying()) player.pause(); } catch (IllegalStateException ignored) { }
        }
    }

    public void resumePlayback() {
        wantPlaying = true;
        if (player != null) {
            try { player.start(); } catch (IllegalStateException ignored) { }
        } else if (surface != null) {
            startPlayer();
        }
    }

    private void startPlayer() {
        releasePlayer();
        if (rawRes == 0 || surface == null) return;
        try {
            MediaPlayer mp = new MediaPlayer();
            AssetFileDescriptor afd = getContext().getResources().openRawResourceFd(rawRes);
            mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            afd.close();
            mp.setSurface(surface);
            mp.setLooping(true);
            mp.setVolume(volume, volume);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer p) {
                    if (p.getVideoWidth() > 0 && p.getVideoHeight() > 0) {
                        videoW = p.getVideoWidth();
                        videoH = p.getVideoHeight();
                    }
                    applyCenterCrop();
                    if (wantPlaying) p.start();
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer p, int what, int extra) {
                    Log.w(TAG, "background video error " + what + "/" + extra);
                    return true;   /* keep the static launcher, no crash dialogs */
                }
            });
            mp.prepareAsync();
            player = mp;
        } catch (Exception e) {
            Log.w(TAG, "background video unavailable: " + e);
            releasePlayer();
        }
    }

    private void applyCenterCrop() {
        float vw = getWidth(), vh = getHeight();
        if (vw <= 0 || vh <= 0 || videoW <= 0 || videoH <= 0) return;
        float scale = Math.max(vw / videoW, vh / videoH);
        float sx = (videoW * scale) / vw;
        float sy = (videoH * scale) / vh;
        Matrix m = new Matrix();
        m.setScale(sx, sy, vw / 2f, vh / 2f);
        setTransform(m);
    }

    private void releasePlayer() {
        if (player != null) {
            try { player.release(); } catch (Exception ignored) { }
            player = null;
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        applyCenterCrop();
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        surface = new Surface(st);
        startPlayer();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
        applyCenterCrop();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        releasePlayer();
        if (surface != null) {
            surface.release();
            surface = null;
        }
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) { }
}
