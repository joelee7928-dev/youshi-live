package com.youshi.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * App 整包自更新：从 GitHub 仓库 joelee7928-dev/youshi-live 的 Release
 * 查最新版本，按构建形态严格选包（电视版只选 -tv 包、本地源服务器版只选
 * -server-arm64-v8a 包），下载到应用缓存、校验包名后调系统安装器安装。
 * 本地源服务器版内置 iptv 服务端的代码热更新仍走 Updater，两者互不干扰。
 *
 * <p>Release 约定：tag 用 {@code v<版本>}；附件名固定为
 * {@code YoushiLive-v<版本>-tv.apk} 与
 * {@code YoushiLive-v<版本>-server-arm64-v8a.apk}；Release 正文显示在更新弹窗里。
 */
public final class AppUpdater {

    public interface Listener {
        /** 主线程回调：发现新版本。 */
        void onUpdateAvailable(String current, String latest, String body, String apkName);

        /** 主线程回调：检查/下载结果。ok=true 表示已触发安装。 */
        void onDone(boolean ok, String message);
    }

    private static final String TAG = "ysp-appupd";
    private static final String PREFS = "youshi_prefs";
    private static final String KEY_LAST_APP_CHECK = "app_upd_last";
    private static final String KEY_SKIP_APP = "app_upd_skip";
    private static final String KEY_DOWNLOAD_MIRROR = "app_upd_mirror";
    private static final String KEY_AUTO_DISABLED = "app_upd_auto_disabled";

    /**
     * 下载线路：空前缀 = 直连 GitHub 官方地址；其余为第三方加速镜像
     * （在官方下载地址前加前缀）。直连在国内常很慢甚至不通，故在升级
     * 弹窗里让用户选，选加速时下载失败会自动回退直连重试一次。
     */
    private static final String[] MIRROR_LABELS = {
            "直连 GitHub（官方）",
            "第三方加速（gh-proxy.com）",
    };
    private static final String[] MIRROR_PREFIXES = {
            "",
            "https://gh-proxy.com/",
    };

    private static final String RELEASES_API =
            "https://api.github.com/repos/joelee7928-dev/youshi-live/releases/latest";
    private static final String DOWNLOAD_BASE =
            "https://github.com/joelee7928-dev/youshi-live/releases/download/v";

    private static final long CHECK_INTERVAL_MS = 30 * 60 * 1000L; // 30min, was 12h causing missed same-day releases
    private static final int TIMEOUT_MS = 30_000;

    private static final ExecutorService pool = Executors.newSingleThreadExecutor();
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean busy = new AtomicBoolean(false);

    private AppUpdater() {}

    private static android.content.SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 静默检查（冷启动限频 30 分钟；点过「取消」后不再自动弹）。 */
    public static void checkSilently(final Activity act, final Listener l) {
        final Context ctx = act.getApplicationContext();
        // 用户在升级弹窗点过「取消」后不再自动检查弹出，后续手动检查
        if (prefs(ctx).getBoolean(KEY_AUTO_DISABLED, false)) return;
        long last = prefs(ctx).getLong(KEY_LAST_APP_CHECK, 0);
        if (System.currentTimeMillis() - last < CHECK_INTERVAL_MS) return;
        check(act, l, true);
    }

    /** 检查更新。silent=true 时失败/已最新都不打扰用户。 */
    public static void check(final Activity act, final Listener l, final boolean silent) {
        if (!busy.compareAndSet(false, true)) return;
        pool.execute(new Runnable() {
            @Override public void run() {
                String latest = null, body = "", apkName = null, err = null;
                try {
                    String json;
                    try { json = httpGet(RELEASES_API); }
                    catch (Throwable e1) {
                        // 直连 api.github.com 国内常不通，失败改走第三方加速再试
                        json = httpGet("https://gh-proxy.com/" + RELEASES_API);
                    }
                    prefs(act.getApplicationContext()).edit()
                            .putLong(KEY_LAST_APP_CHECK, System.currentTimeMillis()).apply();
                    latest = jsonField(json, "tag_name");
                    body = jsonField(json, "body");
                    if (latest != null && !latest.isEmpty()) {
                        latest = latest.replaceFirst("^v", "");
                        apkName = pickApk(json, Variant.TV, latest);
                    } else {
                        latest = null;
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "release api failed", t);
                    err = "网络不通（直连 GitHub 可能较慢）";
                }
                final String fLatest = latest, fBody = body, fApk = apkName, fErr = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        busy.set(false);
                        if (l == null) return;
                        if (fLatest == null) {
                            if (!silent) l.onDone(false, fErr);
                            return;
                        }
                        // 注意：不能拿 versionCode（30 这类小整数）与解析出的
                        // 语义版本（2.0.0→2000000）比，否则已是最新版也会反复提示。
                        int cur = versionCodeOf(versionNameOf(act.getApplicationContext()));
                        if (cur >= versionCodeOf(fLatest)) {
                            if (!silent) l.onDone(true, "已是最新版本 v" + versionNameOf(act));
                            return;
                        }
                        if (fLatest.equals(prefs(act.getApplicationContext())
                                .getString(KEY_SKIP_APP, ""))) {
                            if (!silent) l.onDone(true,
                                    "已忽略此版本 v" + fLatest + "（当前 v"
                                            + versionNameOf(act) + "）");
                            return;
                        }
                        if (fApk == null) {
                            // 有新版但 Release 缺本形态安装包：绝不下错包
                            if (!silent) l.onDone(false, "发现新版本 v" + fLatest
                                    + "，但发布页缺少"
                                    + (Variant.TV ? "电视版" : "本地源服务器版")
                                    + "安装包 " + expectedApkName(fLatest, Variant.TV));
                            return;
                        }
                        l.onUpdateAvailable(versionNameOf(act), fLatest, fBody, fApk);
                    }
                });
            }
        });
    }

    /** 上次选择的下载线路下标（默认直连）。 */
    private static int savedMirrorIndex(Context ctx) {
        int i = prefs(ctx).getInt(KEY_DOWNLOAD_MIRROR, 0);
        return (i >= 0 && i < MIRROR_PREFIXES.length) ? i : 0;
    }

    /** 下载 APK 并调起系统安装器（用上次选择的线路）。 */
    public static void downloadAndInstall(final Activity act, final String version,
                                          final String apkName, final Listener l) {
        downloadAndInstall(act, version, apkName,
                savedMirrorIndex(act.getApplicationContext()), l);
    }

    /**
     * 下载 APK 并调起系统安装器。apkName 来自 check 阶段解析出的真实附件名；
     * mirrorIndex 选下载线路（0=直连，其余为第三方加速镜像），加速失败
     * 自动回退直连重试一次。
     */
    public static void downloadAndInstall(final Activity act, final String version,
                                          final String apkName, final int mirrorIndex,
                                          final Listener l) {
        if (!busy.compareAndSet(false, true)) return;
        prefs(act.getApplicationContext())
                .edit().putInt(KEY_DOWNLOAD_MIRROR, mirrorIndex).apply();
        pool.execute(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                String msg;
                try {
                    String name = expectedApkName(version, Variant.TV);
                    if (!name.equals(apkName)) {
                        throw new Exception("安装包与本形态不匹配，已取消下载");
                    }
                    String directUrl = DOWNLOAD_BASE + version + "/" + name;
                    String prefix = (mirrorIndex > 0
                            && mirrorIndex < MIRROR_PREFIXES.length)
                            ? MIRROR_PREFIXES[mirrorIndex] : "";
                    File out;
                    try {
                        out = downloadToCache(act.getApplicationContext(),
                                prefix + directUrl, name);
                    } catch (Throwable t) {
                        if (prefix.isEmpty()) throw t;
                        Log.w(TAG, "mirror download failed, retry direct", t);
                        toast(act, "加速线路下载失败，改直连重试…");
                        out = downloadToCache(act.getApplicationContext(),
                                directUrl, name);
                    }
                    verifyPackage(act.getApplicationContext(), out);
                    installApk(act, out);
                    ok = true;
                    msg = "已准备安装 " + name;
                } catch (Throwable t) {
                    Log.e(TAG, "download/install failed", t);
                    msg = String.valueOf(t.getMessage());
                }
                final boolean fok = ok;
                final String fmsg = msg;
                ui.post(new Runnable() {
                    @Override public void run() {
                        busy.set(false);
                        if (l != null) l.onDone(fok, fmsg);
                    }
                });
            }
        });
    }

    public static void skip(Context ctx, String version) {
        prefs(ctx).edit().putString(KEY_SKIP_APP, version).apply();
    }

    /** 标准更新弹窗：立即更新 / 忽略此版本 / 取消。 */
    public static void showUpdateDialog(final Activity act, final String current,
                                        final String latest, final String body,
                                        final String apkName) {
        StringBuilder sb = new StringBuilder();
        sb.append("发现新版本\n\n")
          .append("当前：v").append(current).append('\n')
          .append("最新：v").append(latest).append('\n');
        if (apkName != null && !apkName.isEmpty()) {
            sb.append("安装包：").append(apkName).append('\n');
        }
        if (body != null && !body.isEmpty()) {
            sb.append('\n').append(body).append('\n');
        }
        sb.append("\n下载完成后会打开系统安装界面，点「安装」即可完成升级。");
        sb.append("\n\n提示：点「取消」后将不再自动检查弹出更新，后续可在设置里手动检查更新。");
        sb.append("\n\n选择下载线路（直连较慢时可换第三方加速，加速失败会自动改直连）：");

        // 自定义视图：说明文字 + 下载线路单选（记住上次选择）
        float density = act.getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);
        LinearLayout layout = new LinearLayout(act);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, pad, pad, pad);
        TextView text = new TextView(act);
        text.setText(sb.toString());
        text.setTextSize(15);
        layout.addView(text, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        final RadioGroup group = new RadioGroup(act);
        group.setOrientation(RadioGroup.VERTICAL);
        for (int i = 0; i < MIRROR_LABELS.length; i++) {
            RadioButton rb = new RadioButton(act);
            rb.setId(i + 1); // RadioGroup 用 id 区分，0 不是合法 id
            rb.setText(MIRROR_LABELS[i]);
            rb.setTextSize(16);
            rb.setPadding((int) (8 * density), (int) (10 * density),
                    (int) (8 * density), (int) (10 * density));
            group.addView(rb, new RadioGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        group.check(savedMirrorIndex(act.getApplicationContext()) + 1);
        LinearLayout.LayoutParams groupLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        groupLp.topMargin = (int) (8 * density);
        layout.addView(group, groupLp);
        ScrollView scroll = new ScrollView(act);
        scroll.addView(layout);

        new AlertDialog.Builder(act)
                .setTitle("应用更新")
                .setView(scroll)
                .setPositiveButton("立即更新", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        int mirrorIndex = Math.max(0, group.getCheckedRadioButtonId() - 1);
                        toast(act, "正在下载更新…");
                        downloadAndInstall(act, latest, apkName, mirrorIndex, new Listener() {
                            @Override public void onUpdateAvailable(String c, String lt, String b, String a) {}
                            @Override public void onDone(boolean ok, String message) {
                                if (!ok) toast(act, "更新失败：" + message);
                            }
                        });
                    }
                })
                .setNeutralButton("忽略此版本", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        skip(act.getApplicationContext(), latest);
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        prefs(act.getApplicationContext()).edit()
                                .putBoolean(KEY_AUTO_DISABLED, true).apply();
                    }
                })
                .show();
    }

    // ===================== 工具 =====================

    private static String versionNameOf(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** "1.5.3" → 1*1000000 + 5*1000 + 3；容忍 "v" 前缀与不足三段。 */
    private static int versionCodeOf(String v) {
        if (v == null) return 0;
        String s = v.trim().replaceFirst("^v", "");
        String[] ps = s.split("[.\\-]");
        int out = 0;
        int[] w = {1000000, 1000, 1};
        for (int i = 0; i < 3 && i < ps.length; i++) {
            try {
                out += Integer.parseInt(ps[i].trim()) * w[i];
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /**
     * 本形态对应的 Release 附件名（固定命名约定）。
     * 电视版只认 -tv 包，本地源服务器版只认 -arm64-v8a 包，
     * 按构建形态判定，不按设备类型猜，资产乱序也不会下错。
     */
    static String expectedApkName(String version, boolean tv) {
        return "YoushiLive-v" + version + (tv ? "-tv.apk" : "-server-arm64-v8a.apk");
    }

    /**
     * 从 Release JSON 资产列表里严格匹配本形态附件名；
     * 缺失返回 null（调用方明确提示，绝不退回其他附件）。
     */
    static String pickApk(String json, boolean tv, String version) {
        if (json == null || version == null) return null;
        String expected = expectedApkName(version, tv);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "\"name\"\\s*:\\s*\"([^\"]+\\.apk)\"").matcher(json);
        while (m.find()) {
            if (expected.equals(m.group(1))) return expected;
        }
        return null;
    }

    /** 安装前校验下载包的包名，防下错/被替换。 */
    private static void verifyPackage(Context ctx, File apk) throws Exception {
        android.content.pm.PackageInfo info = ctx.getPackageManager()
                .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
        if (info == null || !"com.youshi.app".equals(info.packageName)) {
            //noinspection ResultOfMethodCallIgnored
            apk.delete();
            throw new Exception("下载包校验失败（包名不符），已取消安装");
        }
    }

    private static String jsonField(String json, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                .matcher(json);
        if (!m.find()) return "";
        String v = m.group(1).replace("\\n", "\n").replace("\\r", "")
                .replace("\\t", "\t").replace("\\\"", "\"")
                .replace("\\\\", "\\");
        java.util.regex.Matcher u = java.util.regex.Pattern
                .compile("\\\\u([0-9a-fA-F]{4})").matcher(v);
        StringBuffer sb = new StringBuffer();
        while (u.find()) {
            u.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(
                    String.valueOf((char) Integer.parseInt(u.group(1), 16))));
        }
        u.appendTail(sb);
        return sb.toString();
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "youshi-live-app");
        c.setRequestProperty("Accept", "*/*");
        int code = c.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        InputStream in = c.getInputStream();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int k;
        while ((k = in.read(buf)) > 0) bo.write(buf, 0, k);
        in.close();
        c.disconnect();
        return new String(bo.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static File downloadToCache(Context ctx, String url, String name) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS * 6);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "youshi-live-app");
        int code = c.getResponseCode();
        // GitHub release 附件会 302 到 objects.githubusercontent.com，手动跟进
        if (code == 301 || code == 302) {
            String loc = c.getHeaderField("Location");
            c.disconnect();
            return downloadToCache(ctx, loc, name);
        }
        if (code != 200) throw new Exception("HTTP " + code);

        File dir = new File(ctx.getCacheDir(), "update");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, name);
        InputStream in = c.getInputStream();
        FileOutputStream fo = new FileOutputStream(out);
        byte[] buf = new byte[65536];
        int k;
        while ((k = in.read(buf)) > 0) fo.write(buf, 0, k);
        fo.close();
        in.close();
        c.disconnect();
        return out;
    }

    private static void installApk(Activity act, File apk) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        Uri uri = Uri.parse("content://" + act.getPackageName()
                + ".fileprovider/update/" + Uri.encode(apk.getName()));
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_ACTIVITY_NEW_TASK);
        act.startActivity(intent);
    }

    private static void toast(final Activity act, final String msg) {
        if (act.isFinishing()) return;
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_LONG).show();
            }
        });
    }
}
