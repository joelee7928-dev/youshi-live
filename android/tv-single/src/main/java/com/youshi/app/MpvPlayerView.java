package com.youshi.app;

import android.content.Context;
import android.util.AttributeSet;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;

/**
 * mpv 原生播放视图：SurfaceView + MpvPlayer，叠加在 WebView 之上用于播放 m3u 直播源。
 */
public class MpvPlayerView extends FrameLayout implements SurfaceHolder.Callback {

    private final SurfaceView surfaceView;
    private final MpvPlayer player;
    private String pendingUrl = null;
    private boolean hasSurface = false;
    private boolean released = false;

    public MpvPlayerView(Context ctx) {
        this(ctx, null);
    }

    public MpvPlayerView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        setBackgroundColor(0xFF000000);
        surfaceView = new SurfaceView(ctx);
        addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        player = new MpvPlayer(ctx);
        surfaceView.getHolder().addCallback(this);
    }

    /** 播放指定 URL；Surface 尚未就绪时先暂存。 */
    public void play(String url) {
        pendingUrl = url;
        // 没有有效 Surface 时先暂存，等 surfaceCreated 再 loadfile，避免 wid=0 黑屏
        if (hasSurface && player.isInitialized() && url != null) {
            player.load(url);
        }
    }

    public void playPause(boolean play) {
        player.playPause(play);
    }

    public void stop() {
        player.stop();
    }

    public boolean isReady() {
        return player.isInitialized();
    }

    public boolean isAvailable() {
        return player.isAvailable();
    }

    /** 读取 mpv 属性（如 playback-time / core-idle），未初始化时返回 null。 */
    public String getProperty(String name) {
        return player.getProperty(name);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (released) return;
        hasSurface = true;
        // 按 mpv-android 官方顺序：先 mpv_initialize，再绑定 Surface（wid）
        if (player.init()) {
            player.setSurface(holder.getSurface());
            if (pendingUrl != null) {
                player.load(pendingUrl);
            }
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        hasSurface = false;
        player.setSurface(null);
    }

    public void release() {
        released = true;
        player.release();
    }
}
