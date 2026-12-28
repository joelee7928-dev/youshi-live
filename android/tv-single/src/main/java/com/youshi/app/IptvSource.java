package com.youshi.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * m3u 直播源加载器：固定内置源与用户添加的外部源共用同一套解析逻辑。
 *
 * <p>下载与解析都在后台线程完成；同分组同名合并、后续条目作备用源，非 http/https
 * （如 rtp 组播）直接跳过。频道 ID 带来源前缀，避免内置源与外部源同名
 * 同分组时收藏/上次频道互相串扰。
 */
public final class IptvSource {

    public interface Listener {
        /**
         * 拉取解析完成（无论成败），在主线程回调。
         *
         * @param source     Channel.SOURCE_BUILTIN 或 SOURCE_EXTERNAL
         * @param requestUrl 本次请求的用户填写地址；外部源已修改/删除时
         *                   调用方据此丢弃过期结果
         */
        void onLoaded(int source, boolean ok, List<Channel> channels,
                      String message, String requestUrl);
    }

    private static final String TAG = "ysp-iptv";
    private static final String PREFS = "youshi_prefs";
    private static final String KEY_EXTERNAL_URL = "external_source_url";
    private static final int TIMEOUT_MS = 20_000;
    private static final int MAX_BODY_BYTES = 32 * 1024 * 1024;

    /**
     * 固定内置源地址密文（XOR + Base64，运行时解码，不在设置里修改、
     * 界面不显示）。只防解包直接抄地址，防不住运行时抓包。
     */
    private static final String BUILTIN_ENC =
            "MRsBAxtTY0YCE09dSBxPSBdbBQMXRw06QBkaHgxiBEUQ";
    private static final String BUILTIN_KEY = "YoushiLive-2026-builtin";

    static String builtinUrl() {
        byte[] data = Base64.decode(BUILTIN_ENC, Base64.DEFAULT);
        byte[] key = BUILTIN_KEY.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (data[i] ^ key[i % key.length]);
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean builtinBusy = new AtomicBoolean(false);
    private final AtomicBoolean externalBusy = new AtomicBoolean(false);
    private final AtomicInteger builtinGeneration = new AtomicInteger(0);
    private final AtomicInteger externalGeneration = new AtomicInteger(0);

    // ===================== 外部源地址配置 =====================

    public static String externalUrl(Context ctx) {
        android.content.SharedPreferences sp = ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String url = sp.getString(KEY_EXTERNAL_URL, "");
        if (url != null && !url.trim().isEmpty()) return url;
        // 旧电视版把自填订阅存在 iptv_server：非内置预置、非本机
        // Node 地址时迁移为外部源，用户配置不丢。
        String legacy = sp.getString("iptv_server", "");
        if (legacy == null) return "";
        legacy = legacy.trim();
        if (legacy.isEmpty() || legacy.equals(builtinUrl())
                || legacy.contains("127.0.0.1")) return "";
        return legacy;
    }

    public static boolean hasExternal(Context ctx) {
        return !externalUrl(ctx).trim().isEmpty();
    }

    public static void setExternalUrl(Context ctx, String url) {
        String v = url == null ? "" : url.trim();
        ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_EXTERNAL_URL, v).commit();
    }

    public static void clearExternalUrl(Context ctx) {
        ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_EXTERNAL_URL).commit();
    }

    /** 只接受带主机名的 http/https 地址。 */
    public static boolean isValidHttpUrl(String value) {
        if (value == null) return false;
        String v = value.trim();
        if (v.isEmpty() || v.indexOf(' ') >= 0) return false;
        try {
            URI uri = new URI(v);
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme)
                    || "https".equalsIgnoreCase(scheme))
                    && uri.getHost() != null && !uri.getHost().isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 用户填的可能是完整 m3u 地址，也可能是旧版支持的服务根地址。
     * 完整 .m3u/.m3u8 地址原样使用；其余按服务根地址补 interface.m3u。
     */
    public static String playlistUrl(String value) {
        String v = value == null ? "" : value.trim();
        String lower = v.toLowerCase(Locale.ROOT);
        int q = lower.indexOf('?');
        String path = q >= 0 ? lower.substring(0, q) : lower;
        if (path.endsWith(".m3u") || path.endsWith(".m3u8")) return v;
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        return v + "/interface.m3u";
    }

    // ===================== 拉取与解析 =====================

    public void refreshBuiltin(Listener listener) {
        refresh(Channel.SOURCE_BUILTIN, builtinUrl(), listener);
    }

    public void refreshExternal(Context ctx, Listener listener) {
        String url = externalUrl(ctx);
        if (url.trim().isEmpty()) {
            if (listener != null) {
                listener.onLoaded(Channel.SOURCE_EXTERNAL, false, null,
                        "未添加外部源", url);
            }
            return;
        }
        refresh(Channel.SOURCE_EXTERNAL, url, listener);
    }

    /** 使正在进行的外部源请求失效（修改/删除地址时调用）。 */
    public void invalidateExternal() {
        externalGeneration.incrementAndGet();
        externalBusy.set(false);
    }

    public void shutdown() {
        pool.shutdownNow();
    }

    private void refresh(final int source, final String requestUrl,
                         final Listener listener) {
        final AtomicBoolean busy = source == Channel.SOURCE_BUILTIN
                ? builtinBusy : externalBusy;
        final AtomicInteger generation = source == Channel.SOURCE_BUILTIN
                ? builtinGeneration : externalGeneration;
        if (!busy.compareAndSet(false, true)) return;
        final int gen = generation.incrementAndGet();
        pool.execute(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                List<Channel> list = null;
                String message;
                try {
                    String body = httpGet(playlistUrl(requestUrl));
                    list = parse(body, source);
                    ok = true;
                    message = list.size() + " 个频道";
                } catch (Throwable t) {
                    Log.w(TAG, "fetch m3u failed source=" + source + ": " + t);
                    String m = t.getMessage();
                    message = m == null || m.trim().isEmpty()
                            ? t.getClass().getSimpleName() : m.trim();
                }
                final boolean fok = ok;
                final List<Channel> flist = list;
                final String fmessage = message;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (generation.get() == gen) busy.set(false);
                        if (generation.get() != gen) return;
                        if (listener != null) {
                            listener.onLoaded(source, fok, flist, fmessage, requestUrl);
                        }
                    }
                });
            }
        });
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                            + "AppleWebKit/537.36 (KHTML, like Gecko) "
                            + "Chrome/131.0.0.0 Safari/537.36");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            InputStream in = c.getInputStream();
            try {
                ByteArrayOutputStream bo = new ByteArrayOutputStream(1024 * 1024);
                byte[] buf = new byte[16384];
                int total = 0;
                int k;
                while ((k = in.read(buf)) > 0) {
                    total += k;
                    if (total > MAX_BODY_BYTES) {
                        throw new Exception("播放列表过大");
                    }
                    bo.write(buf, 0, k);
                }
                return new String(bo.toByteArray(), StandardCharsets.UTF_8);
            } finally {
                in.close();
            }
        } finally {
            c.disconnect();
        }
    }

    /**
     * 极简 M3U 解析：取 #EXTINF 的 group-title 与名称，以及紧随其后的 URL。
     * 同分组同名保留第一个；先判协议再去重，避免 rtp 条目占掉同名 http 条目。
     * 台号先占位为 0，由 MainActivity 合并三来源时统一编号。
     */
    public static List<Channel> parse(String m3u, int source) {
        List<Channel> out = new ArrayList<>();
        if (m3u == null || m3u.isEmpty()) return out;

        // 同分组同名合并为一个频道，后续条目保留为备用源（主源失效/有声无画时自动切换）
        Map<String, List<String>> urlsByKey = new LinkedHashMap<>();
        Map<String, String[]> metaByKey = new HashMap<>();
        String pendingGroup = "";
        String pendingName = "";
        boolean hasPending = false;

        String[] lines = m3u.split("\r?\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#")) {
                if (line.startsWith("#EXTINF")) {
                    pendingGroup = attr(line, "group-title").trim();
                    int c = line.lastIndexOf(',');
                    pendingName = c >= 0 && c < line.length() - 1
                            ? line.substring(c + 1).trim() : "";
                    hasPending = true;
                }
                continue;
            }
            if (!hasPending) continue;
            String name = pendingName;
            String group = pendingGroup.isEmpty() ? "未分组" : pendingGroup;
            hasPending = false;
            pendingName = "";
            pendingGroup = "";
            if (name.isEmpty()) continue;
            String lower = line.toLowerCase(Locale.ROOT);
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
                continue;
            }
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
            String prefix = source == Channel.SOURCE_BUILTIN ? "builtin:" : "external:";
            String pid = prefix + md5(source + "|" + e.getKey()).substring(0, 16);
            out.add(new Channel(0, meta[1], pid, urls.get(0), meta[0], source,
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
            for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
