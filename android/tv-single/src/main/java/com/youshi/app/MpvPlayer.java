package com.youshi.app;

import android.content.Context;
import android.util.Log;
import android.view.Surface;

/**
 * mpv 原生播放器 Java 封装。
 *
 * <p>libmpv.so 由 mpv 开源仓库（mpv-player/mpv + mpv-android 构建脚本）交叉编译产出，
 * 与 WebView+hls.js 并存：m3u 直播源走 mpv，央视频网页直播继续走 WebView。
 */
public class MpvPlayer {

    private static final String TAG = "ysp-mpv";

    private final Context ctx;
    private final MpvBridge bridge = new MpvBridge();
    private boolean initialized = false;

    public MpvPlayer(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    /** 原生库是否成功加载；不可用时调用方应退回 WebView。 */
    public boolean isAvailable() {
        return MpvBridge.LIB_AVAILABLE;
    }

    /** 初始化 mpv 实例（不绑定 Surface；Surface 就绪后由 setSurface 绑定）。 */
    public boolean init() {
        if (initialized) return true;
        if (!MpvBridge.LIB_AVAILABLE) return false;
        boolean ok = bridge.nativeInit(ctx);
        initialized = ok;
        return ok;
    }

    /** 加载并播放一个直播 URL。 */
    public boolean load(String url) {
        if (!initialized) return false;
        return bridge.nativeLoad(url);
    }

    public void playPause(boolean play) {
        if (initialized) bridge.nativePlayPause(play);
    }

    public void stop() {
        if (initialized) bridge.nativeStop();
    }

    public void setSurface(Surface s) {
        if (initialized) bridge.nativeSetSurface(s);
    }

    /** 释放 mpv 实例。Activity onDestroy 时调用。 */
    public void release() {
        if (!initialized) return;
        bridge.nativeDestroy();
        initialized = false;
    }

    /** 取播放属性（如 "time-pos"、"duration"、"paused"）。 */
    public String getProperty(String name) {
        return initialized ? bridge.nativeGetProperty(name) : null;
    }

    public boolean isInitialized() {
        return initialized;
    }

    /** JNI 声明。对应的 C++ 实现在 src/main/cpp/mpv_bridge.cpp。 */
    private static final class MpvBridge {
        static final boolean LIB_AVAILABLE;
        static {
            boolean ok = false;
            try {
                System.loadLibrary("mpv");
                System.loadLibrary("mpvbridge");
                ok = true;
            } catch (Throwable t) {
                Log.e(TAG, "mpv native library unavailable, fallback to WebView", t);
            }
            LIB_AVAILABLE = ok;
        }

        native boolean nativeInit(Context appctx);
        native void nativeSetSurface(Object surface);
        native boolean nativeLoad(String url);
        native void nativePlayPause(boolean play);
        native void nativeStop();
        native String nativeGetProperty(String name);
        native void nativeDestroy();
    }
}
