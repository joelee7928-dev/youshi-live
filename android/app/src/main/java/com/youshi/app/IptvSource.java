package com.youshi.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 对接 akiralereal/iptv（Node.js 自托管直播源聚合服务）：
 * 从 <code>http://&lt;host&gt;:1905/interface.m3u</code> 拉播放列表并解析成频道。
 *
 * <p>服务端把央视频/咪咕/地方广电/哔哩哔哩等聚合成上千个台，这里原样接入：
 * 台号接在内置 48 个台之后，播放走内置 hls.js 播放页（assets/player.html）。
 */
public final class IptvSource {

    public interface Listener {
        /** 拉取解析完成（无论成败）。 */
        void onLoaded(boolean ok, List<Channel> channels, String message);
    }

    private static final String TAG = "ysp-iptv";
    private static final String PREFS = "youshi_prefs";
    private static final String KEY_SERVER = "iptv_server";
    /** 内置 Node 服务的地址（NodeRunner 启动在本机 1905 端口）。 */
    public static final String LOCAL_SERVER = "http://127.0.0.1:1905";
    /**
     * 电视版预置默认直播源订阅密文（XOR + Base64，运行时解码；
     * 与电视版四级菜单内置源同一地址、同一加密方式，源码与包内
     * 均不出现明文。只防直接抄地址，防不住运行时抓包）。
     */
    private static final String TV_DEFAULT_ENC =
            "MRsBAxtTY0YCE09dSBxPSBdbBQMXRw06QBkaHgxiBEUQ";
    private static final String TV_DEFAULT_KEY = "YoushiLive-2026-builtin";
    public static final String TV_DEFAULT_SOURCE = decodeTvDefault();

    private static String decodeTvDefault() {
        byte[] data = Base64.decode(TV_DEFAULT_ENC, Base64.DEFAULT);
        byte[] key = TV_DEFAULT_KEY.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (data[i] ^ key[i % key.length]);
        }
        return new String(data, StandardCharsets.UTF_8);
    }
    private static final int TIMEOUT_MS = 15_000;

    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean busy = new AtomicBoolean(false);

    private static volatile String cacheServer = "";

    // ===================== 服务器地址配置 =====================

    /**
     * 当前直播源地址：用户在设置里填了别的地址则用用户的。
     * 本地源服务器版默认本机内置服务；电视版默认预置订阅——从本地源服务器版覆盖
     * 安装过来时，空配置或旧的本机地址都迁移到预置订阅，用户自改的不动。
     */
    public static String server(Context ctx) {
        String s = cacheServer;
        if (s.isEmpty()) {
            s = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_SERVER, "");
            cacheServer = s;
        }
        if (Variant.TV) {
            return (s.isEmpty() || s.equals(LOCAL_SERVER)) ? TV_DEFAULT_SOURCE : s;
        }
        return s.isEmpty() ? LOCAL_SERVER : s;
    }

    /** 是否用内置本机服务（本地源服务器版未在设置里改过地址；电视版恒为 false）。 */
    public static boolean isLocal(Context ctx) {
        return !Variant.TV && server(ctx).equals(LOCAL_SERVER);
    }

    public static void setServer(Context ctx, String url) {
        String v = url == null ? "" : url.trim();
        if (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        // 等于本变体默认值时存空，server() 会回落到默认值
        if (v.equals(LOCAL_SERVER)) v = "";
        if (Variant.TV && v.equals(TV_DEFAULT_SOURCE)) v = "";
        cacheServer = v;
        ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_SERVER, v).apply();
    }

    public static boolean configured(Context ctx) {
        return !server(ctx).isEmpty();
    }

    /** 拼播放列表地址（mpass 部署的密码前缀由用户直接写进地址里）。 */
    public static String playlistUrl(String server) {
        if (server.endsWith("/interface.m3u")) return server;
        if (server.endsWith(".m3u")) return server;
        return server + "/interface.m3u";
    }

    // ===================== 拉取与解析 =====================

    /** 后台拉取最新播放列表；结果回调到主线程。 */
    public void refresh(final Listener listener) {
        if (!busy.compareAndSet(false, true)) return;
        pool.execute(new Runnable() {
            @Override public void run() {
                Result r = null;
                String srv = cacheServer;
                if (srv.isEmpty() || (Variant.TV && srv.equals(LOCAL_SERVER))) {
                    // 空=本变体默认源（本地源服务器版本机服务 / 电视版预置订阅）
                    srv = Variant.TV ? TV_DEFAULT_SOURCE : LOCAL_SERVER;
                }
                {
                    try {
                        String body = httpGet(playlistUrl(srv));
                        // 解析在后台线程做：预置源 6000+ 条、1.1MB，
                        // 放主线程会卡界面（电视盒子更明显）
                        r = new Result(true, parse(body));
                    } catch (Throwable t) {
                        Log.w(TAG, "fetch m3u failed: " + t);
                        r = new Result(false, String.valueOf(t.getMessage()));
                    }
                }
                final Result fr = r;
                ui.post(new Runnable() {
                    @Override public void run() {
                        busy.set(false);
                        if (listener == null) return;
                        if (!fr.ok) {
                            listener.onLoaded(false, null, fr.error);
                            return;
                        }
                        List<Channel> list = fr.channels;
                        listener.onLoaded(true, list, list.size() + " 个频道");
                    }
                });
            }
        });
    }

    private static final class Result {
        final boolean ok;
        final List<Channel> channels;
        final String error;
        Result(boolean ok, List<Channel> list) { this.ok = ok; this.channels = list; this.error = null; }
        Result(boolean ok, String err) { this.ok = ok; this.channels = null; this.error = err; }
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
        int code = c.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        InputStream in = c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int k;
        while ((k = in.read(buf)) > 0) bo.write(buf, 0, k);
        in.close();
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * 极简 M3U 解析：只关心 #EXTINF 的 group-title 与名称、以及紧随其后的 URL 行。
     * 同名同分组合并、后续条目作备用源（主源失效/有声无画时自动切换）。
     */
    public static List<Channel> parse(String m3u) {
        List<Channel> out = new ArrayList<>();
        if (m3u == null || m3u.isEmpty()) return out;

        // 同名同分组合并为一个频道，后续条目保留为备用源
        Map<String, List<String>> urlsByKey = new LinkedHashMap<>();
        Map<String, String[]> metaByKey = new java.util.HashMap<>();
        String pendingGroup = "";
        String pendingName = "";

        String[] lines = m3u.split("\r?\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                if (line.startsWith("#EXTINF")) {
                    pendingGroup = attr(line, "group-title");
                    int c = line.lastIndexOf(',');
                    pendingName = c >= 0 && c < line.length() - 1
                            ? line.substring(c + 1).trim() : "";
                }
                continue;
            }
            if (pendingName.isEmpty()) continue;
            String name = pendingName;
            pendingName = "";
            String group = pendingGroup;
            if (!line.startsWith("http://") && !line.startsWith("https://")) continue;
            String key = group + "|" + name;
            List<String> urls = urlsByKey.get(key);
            if (urls == null) {
                urls = new ArrayList<>();
                urlsByKey.put(key, urls);
                metaByKey.put(key, new String[]{group, name});
            }
            if (!urls.contains(line)) urls.add(line);
        }
        for (Map.Entry<String, List<String>> e : urlsByKey.entrySet()) {
            String[] meta = metaByKey.get(e.getKey());
            List<String> urls = orderUrls(e.getValue());
            String pid = "iptv:" + md5(e.getKey()).substring(0, 12);
            out.add(new Channel(out.size() + 49, meta[1], pid, urls.get(0), meta[0],
                    urls.subList(1, urls.size())));
        }
        return out;
    }

    /** 纯音频流特征（电台聚合等）：这类条目排到同名源最后，避免占掉主源导致有声无画。 */
    static boolean audioLike(String url) {
        String u = url == null ? "" : url.toLowerCase(Locale.ROOT);
        return u.contains("qingting.fm") || u.contains("/64k") || u.contains("radio");
    }

    /** 主源优先非纯音频条目，其余按原顺序作备用源（最多保留 8 个源）。 */
    static java.util.List<String> orderUrls(java.util.List<String> urls) {
        java.util.List<String> out = new ArrayList<>();
        for (String u : urls) if (!audioLike(u) && !out.contains(u)) out.add(u);
        for (String u : urls) if (audioLike(u) && !out.contains(u)) out.add(u);
        return out.size() > 8 ? new ArrayList<>(out.subList(0, 8)) : out;
    }

    /** 取 EXTINF 行的属性值，如 group-title="卫视"。 */
    private static String attr(String line, String key) {
        int i = line.indexOf(key + "=\"");
        if (i < 0) return "";
        int s = i + key.length() + 2;
        int e = line.indexOf('"', s);
        return e > s ? line.substring(s, e) : "";
    }

    private static String md5(String s) {
        try {
            MessageDigest d = MessageDigest.getInstance("MD5");
            byte[] b = d.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Throwable t) {
            return s;
        }
    }
}
