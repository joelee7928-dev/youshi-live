#include <jni.h>
#include <android/log.h>

#include <mpv/client.h>

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>

extern "C" {
#include <libavcodec/jni.h>
}

#define LOG_TAG "ysp-mpv"
#define ALOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* ------------------------------------------------------------------
 * mpv 原生播放器 JNI 桥，按 mpv-android 官方 Android 初始化方式实现：
 *   - JNI_OnLoad 注册 JavaVM 与 Android Application Context
 *   - wid 传 Java Surface 全局引用指针（MPV_FORMAT_INT64）
 *   - mpv_command 使用以 nullptr 结尾的 const char* 数组
 * ------------------------------------------------------------------ */
static mpv_handle *g_mpv = nullptr;
static jobject g_surface = nullptr;   // GlobalRef<android.view.Surface>
static jobject g_appctx = nullptr;    // GlobalRef<android.content.Context>

static void log_mpv_error(const char *what, int err) {
    ALOGE("%s failed: %s (%d)", what, mpv_error_string(err), err);
}

/* ------------------------------------------------------------------ */
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    av_jni_set_java_vm(vm, nullptr);
    ALOGD("JavaVM registered for libmpv");
    return JNI_VERSION_1_6;
}

/* ------------------------------------------------------------------
 * nativeInit(Context appCtx)：只创建并初始化 mpv，Surface 由 nativeSetSurface 绑定
 * ------------------------------------------------------------------ */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_youshi_app_MpvPlayer_00024MpvBridge_nativeInit(
        JNIEnv *env, jobject thiz, jobject appctx) {
    (void)thiz;
    if (g_mpv) return JNI_TRUE;

    if (appctx) {
        if (g_appctx) env->DeleteGlobalRef(g_appctx);
        g_appctx = env->NewGlobalRef(appctx);
        if (g_appctx) av_jni_set_android_app_ctx(g_appctx, nullptr);
    }

    g_mpv = mpv_create();
    if (!g_mpv) {
        ALOGE("mpv_create failed");
        return JNI_FALSE;
    }

    mpv_request_log_messages(g_mpv, "terminal-default");

    // Android 常用选项：gpu + android EGL 上下文，MediaCodec 硬解，AudioTrack 输出
    const char *opts[][2] = {
        {"vo", "gpu"},
        {"gpu-context", "android"},
        {"hwdec", "mediacodec"},
        {"ao", "audiotrack"},
        {"keep-open", "no"},
        {"msg-level", "all=v"},
    };
    for (const auto &o : opts) {
        int r = mpv_set_option_string(g_mpv, o[0], o[1]);
        if (r < 0) log_mpv_error(o[0], r);
    }

    int r = mpv_initialize(g_mpv);
    if (r < 0) {
        log_mpv_error("mpv_initialize", r);
        mpv_terminate_destroy(g_mpv);
        g_mpv = nullptr;
        return JNI_FALSE;
    }

    ALOGD("mpv initialized");
    return JNI_TRUE;
}

/* ------------------------------------------------------------------
 * nativeSetSurface(Surface surface)：wid = Surface jobject 指针
 * ------------------------------------------------------------------ */
extern "C" JNIEXPORT void JNICALL
Java_com_youshi_app_MpvPlayer_00024MpvBridge_nativeSetSurface(
        JNIEnv *env, jobject thiz, jobject surface) {
    (void)thiz;
    if (!g_mpv) return;

    if (g_surface) {
        env->DeleteGlobalRef(g_surface);
        g_surface = nullptr;
    }

    int64_t wid = 0;
    if (surface) {
        g_surface = env->NewGlobalRef(surface);
        if (!g_surface) {
            ALOGE("NewGlobalRef(surface) failed");
            return;
        }
        wid = static_cast<int64_t>(reinterpret_cast<intptr_t>(g_surface));
    }

    int r = mpv_set_option(g_mpv, "wid", MPV_FORMAT_INT64, &wid);
    if (r < 0) log_mpv_error("mpv_set_option(wid)", r);
    else ALOGD("attached surface wid=%lld", (long long)wid);
}

/* ------------------------------------------------------------------
 * nativeLoad(String url)
 * ------------------------------------------------------------------ */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_youshi_app_MpvPlayer_00024MpvBridge_nativeLoad(
        JNIEnv *env, jobject thiz, jstring url) {
    (void)thiz;
    if (!g_mpv || !url) return JNI_FALSE;

    const char *cstr = env->GetStringUTFChars(url, nullptr);
    if (!cstr) return JNI_FALSE;

    const char *args[] = {"loadfile", cstr, "replace", nullptr};
    int r = mpv_command(g_mpv, args);
    env->ReleaseStringUTFChars(url, cstr);

    if (r < 0) {
        log_mpv_error("loadfile", r);
        return JNI_FALSE;
    }
    ALOGD("loadfile issued");
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_youshi_app_MpvPlayer_00024MpvBridge_nativePlayPause(
        JNIEnv *env, jobject thiz, jboolean play) {
    (void)env; (void)thiz;
    if (!g_mpv) return;
    int paused = play ? 0 : 1;
    int r = mpv_set_property(g_mpv, "pause", MPV_FORMAT_FLAG, &paused);
    if (r < 0) log_mpv_error("set pause", r);
}

extern "C" JNIEXPORT void JNICALL
Java_com_youshi_app_MpvPlayer_00024MpvBridge_nativeStop(
        JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    if (!g_mpv) return;
    const char *args[] = {"stop", nullptr};
    int r = mpv_command(g_mpv, args);
    if (r < 0) log_mpv_error("stop", r);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_youshi_app_MpvPlayer_00024MpvBridge_nativeGetProperty(
        JNIEnv *env, jobject thiz, jstring name) {
    (void)thiz;
    if (!g_mpv || !name) return nullptr;
    const char *cstr = env->GetStringUTFChars(name, nullptr);
    if (!cstr) return nullptr;

    char *val = nullptr;
    int r = mpv_get_property(g_mpv, cstr, MPV_FORMAT_STRING, &val);
    jstring out = nullptr;
    if (r >= 0 && val) {
        out = env->NewStringUTF(val);
    }
    if (val) mpv_free(val);
    env->ReleaseStringUTFChars(name, cstr);
    return out;
}

/* ------------------------------------------------------------------
 * nativeDestroy()
 * ------------------------------------------------------------------ */
extern "C" JNIEXPORT void JNICALL
Java_com_youshi_app_MpvPlayer_00024MpvBridge_nativeDestroy(
        JNIEnv *env, jobject thiz) {
    (void)thiz;
    if (g_mpv) {
        mpv_terminate_destroy(g_mpv);
        g_mpv = nullptr;
    }
    if (g_surface) {
        env->DeleteGlobalRef(g_surface);
        g_surface = nullptr;
    }
    if (g_appctx) {
        env->DeleteGlobalRef(g_appctx);
        g_appctx = nullptr;
    }
    ALOGD("mpv destroyed");
}
