package com.youshi.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;

public class MainActivity extends Activity {

    private static final String TAG = "ysp-app";

    /** 低于这个主版本号的内核会被直接提示——央视频的播放器用到了较新的媒体能力。 */
    private static final int MIN_CHROME_MAJOR = 80;

    /** 出画面超时：20 秒没画面就切备用源。 */
    private static final long SWITCH_TIMEOUT_MS = 20_000L;

    /** 播放器确实在加载（已挂片源/在缓冲）时，额外宽限的时间。 */
    private static final long EXTRA_WAIT_MS = 10_000L;

    /** 长按 ▲▼ 连换台的最小间隔，避免一路飞过去。 */
    private static final long ZAP_THROTTLE_MS = 380L;

    /** 刚发出换台指令后的一小段时间内，忽略「正在播放」上报（那还可能是上一个台的画面）。 */
    private static final long PLAYING_GUARD_MS = 1100L;

    /** 数字选台输入缓冲后到自动跳台的间隔。 */
    private static final long DIGIT_COMMIT_MS = 1200L;

    /** 连按两次返回键退出的时间窗口。 */
    private static final long BACK_EXIT_MS = 2200L;

    private FrameLayout root;
    private TextView clockView;
    private TextView adjOsd;
    private WebView web;
    private SwitchOverlay overlay;
    private ChannelPanel panel;
    /** 盖在 WebView 上的透明手势层：手机上滑/下滑换台、单击开列表、双击收藏。 */
    private View touchLayer;
    /** 数字选台的屏显（右上角小数字牌）。 */
    private TextView digitOsd;

    private List<Channel> channels = Collections.emptyList();
    private List<Channel> webChannels = Collections.emptyList();
    private List<Channel> builtinChannels = Collections.emptyList();
    private List<Channel> externalChannels = Collections.emptyList();
    private ChannelPanel.SourceState builtinState =
            ChannelPanel.SourceState.loading(0, "");
    private ChannelPanel.SourceState externalState =
            ChannelPanel.SourceState.notAdded();
    private String externalUrl = "";
    private boolean builtinManualToast;
    private boolean cleaningBuiltin;
    private boolean cleaningExternal;
    private boolean externalManualToast;
    private String pendingLastPid = "";
    private boolean userChangedChannel;
    private EpgManager epg;
    private IptvSource iptv = new IptvSource();
    /** 播放器页（assets/player.html）待播放的 m3u8 地址。 */
    private String pendingPlayUrl = null;
    /** 当前 WebView 是否在播放器页（而不是央视频网页）。 */
    private boolean onPlayerPage = false;
    /** mpv 原生播放视图（覆盖在 WebView 之上，仅用于外部 m3u 源）。 */
    private MpvPlayerView mpvView = null;
    /** 外部 m3u 源是否优先使用 mpv 原生播放器。 */
    private boolean preferMpv = true;
    /** 当前是否由 mpv 实际播放（此时 WebView 必须已停，避免双声音）。 */
    private boolean mpvActive = false;
    /** mpv 模式下轮询播放状态、撤黑幕的任务。 */
    private Runnable mpvPoll;

    private String desktopUa = "";
    private String chromeVersion = "";

    private int currentIndex = 0;
    /** 当前频道正在用的源序号（0 主源，其余备用源）。 */
    private int altIndex = 0;
    private int digitBuf = -1;
    private long lastBackAt = 0L;
    /** 0 = 主源（央视频），1 = 备用源（央视网）。 */
    private int attempt = 0;
    /** 正在等画面。 */
    private boolean waiting = false;
    /** 主源 + 备用源都没出画面，停下来等用户按 OK 重试。 */
    private boolean stuck = false;
    private boolean jsReady = false;
    private long ignorePlayingUntil = 0L;
    private long lastZapAt = 0L;
    private String domProgram = "";
    /** 网页上报的播放器加载进度，用来区分「在缓冲」和「彻底没动静」。 */
    private int lastReadyState = -1;
    private boolean lastHasSrc = false;
    /** 本次换台是否已经给过一次额外宽限。 */
    private boolean grantedExtra = false;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private long okDownAt = 0L;
    private boolean okLongHandled;
    private String pendingReplayPid = "";
    private EpgManager.Program pendingReplayProgram;
    private long pendingReplayDeadline = 0L;
    private int pendingReplayRetries = 0;

    /** 独立 :iptv 进程的连接（用于感知子进程死亡）。 */
    /** 数字选台：停止输入 1.2 秒后自动跳台。 */
    private final Runnable digitCommit = new Runnable() {
        @Override public void run() {
            commitDigit();
        }
    };
    private Runnable watchdog;
    private Runnable epgTick;
    private String injectJs = "";

    // ============================================================
    // 生命周期
    // ============================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashGuard.install(this);
        final boolean lastBootFailed = CrashGuard.beginBoot(this);
        try {
            initUi();
        } catch (Throwable t) {
            // 走到这里说明是 Java 层崩溃：把堆栈落盘并直接告诉用户，别再静默闪退
            Log.e(TAG, "onCreate failed", t);
            CrashGuard.recordFatal(this, t);
            showStartupError(t);
            return;
        }
        // 启动先弹开源说明（可关闭）；关掉后再报上次启动异常，避免两个弹窗叠在一起。
        final boolean needReport =
                lastBootFailed || CrashGuard.lastCrash(this).length() > 0;
        showStartupNotice(new Runnable() {
            @Override public void run() {
                if (needReport) reportLastBoot();
            }
        });
    }

    /**
     * 启动弹窗：开源说明 + 公众号二维码，每次启动显示，可点「知道了」
     * 或按返回键关闭。横屏（电视）左文案右二维码，竖屏（手机）上下排。
     */
    private void showStartupNotice(final Runnable after) {
        if (getSharedPreferences("youshi_prefs", MODE_PRIVATE)
                .getBoolean("startup_notice_hidden", false)) {
            if (after != null) after.run();
            return;
        }
        showStartupNoticeForce(after);
    }

    /** 设置里重看开源说明（忽略不再提示）。 */
    void showStartupNoticeForce(final Runnable after) {
        try {
            float density = getResources().getDisplayMetrics().density;
            int pad = (int) (20 * density);
            boolean landscape = getResources().getDisplayMetrics().widthPixels
                    > getResources().getDisplayMetrics().heightPixels;
            // 字号/二维码按屏幕自适应：手机(小屏)小字，电视(大屏)大字
            float swDp = Math.min(getResources().getDisplayMetrics().widthPixels,
                    getResources().getDisplayMetrics().heightPixels) / density;
            float scale = swDp >= 720 ? 1.0f : (swDp >= 600 ? 0.85f : 0.68f);
            float textSp = (landscape ? 18 : 16) * scale;
            float capSp = (landscape ? 16 : 14) * scale;

            LinearLayout layout = new LinearLayout(this);
            layout.setOrientation(landscape
                    ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            layout.setPadding(pad, pad, pad, pad);

            TextView text = new TextView(this);
            text.setText("本软件为开源软件，免费使用，禁止商用倒卖。\n\n"
                    + "基于开源项目二次开发，遵循原项目开源协议。\n\n"
                    + "所有资源均来源于网络收集，仅供学习交流使用。\n\n"
                    + "资源版权归原作者所有，如有侵权请联系删除。\n\n"
                    + "关注作者公众号获取更新与反馈。");
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
            text.setLineSpacing(0, 1.15f);
            LinearLayout.LayoutParams textLp = landscape
                    ? new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    : new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            if (landscape) textLp.rightMargin = pad;
            else textLp.bottomMargin = pad;
            layout.addView(text, textLp);

            LinearLayout qrCol = new LinearLayout(this);
            qrCol.setOrientation(LinearLayout.VERTICAL);
            qrCol.setGravity(Gravity.CENTER_HORIZONTAL);
            int qrSize = (int) ((landscape ? 250 : 220) * scale * density);
            int maxQr = (int) (getResources().getDisplayMetrics().heightPixels * 0.52f);
            if (qrSize > maxQr) qrSize = maxQr;
            ImageView qr = new ImageView(this);
            qr.setImageResource(R.drawable.wechat_qr);
            qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
            qr.setAdjustViewBounds(true);
            qr.setBackgroundColor(0xFFFFFFFF);
            int qrPad = (int) (8 * density);
            qr.setPadding(qrPad, qrPad, qrPad, qrPad);
            qr.setContentDescription("公众号二维码");
            // 二维码图为 860x775 完整方形名片图:按原比例给高,整图显示不裁切
            qrCol.addView(qr, new LinearLayout.LayoutParams(
                    qrSize, (int) (qrSize * 775f / 860f)));

            TextView caption = new TextView(this);
            caption.setText("微信扫码关注公众号「折腾开源笔记」");
            caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, capSp);
            caption.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            capLp.topMargin = (int) (10 * density);
            qrCol.addView(caption, capLp);

            final android.widget.CheckBox noMore = new android.widget.CheckBox(this);
            noMore.setText("不再提示");
            noMore.setChecked(getSharedPreferences("youshi_prefs", MODE_PRIVATE)
                    .getBoolean("startup_notice_hidden", false));
            // 勾选即落盘(commit同步写)，不能只等点「知道了」——
            // 之前只读不写，勾了每次启动仍弹。
            noMore.setOnCheckedChangeListener(
                    new android.widget.CompoundButton.OnCheckedChangeListener() {
                        @Override public void onCheckedChanged(
                                android.widget.CompoundButton b, boolean checked) {
                            getSharedPreferences("youshi_prefs", MODE_PRIVATE)
                                    .edit()
                                    .putBoolean("startup_notice_hidden", checked)
                                    .commit();
                        }
                    });
            noMore.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16 * scale);
            qrCol.addView(noMore);
            layout.addView(qrCol, new LinearLayout.LayoutParams(
                    landscape ? ViewGroup.LayoutParams.WRAP_CONTENT
                            : ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));

            ScrollView scroll = new ScrollView(this);
            scroll.addView(layout);

            final boolean[] done = {false};
            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setTitle("开源说明")
                    .setView(scroll)
                    .setCancelable(true)
                    .setPositiveButton("知道了", null)
                    .setOnDismissListener(new DialogInterface.OnDismissListener() {
                        @Override public void onDismiss(DialogInterface d) {
                            getSharedPreferences("youshi_prefs", MODE_PRIVATE)
                                    .edit()
                                    .putBoolean("startup_notice_hidden",
                                            noMore.isChecked())
                                    .commit();
                            if (!done[0]) {
                                done[0] = true;
                                if (after != null) after.run();
                            }
                        }
                    })
                    .create();
            dialog.show();
            if (dialog.getWindow() != null) {
                int dw = (int) (getResources().getDisplayMetrics().widthPixels
                        * (landscape ? 0.86f : 0.94f));
                dialog.getWindow().setLayout(dw,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            // 遥控器默认焦点落在「知道了」，OK 即可关闭
            android.widget.Button ok =
                    dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            if (ok != null) ok.requestFocus();
        } catch (Throwable t) {
            Log.w(TAG, "startup notice failed", t);
            if (after != null) after.run();
        }
    }

    /** 原来 onCreate 的主体；外面包了一层兜底。 */
    private void initUi() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        goFullscreen();

        webChannels = Channel.all();
        externalUrl = IptvSource.externalUrl(this);
        externalState = externalUrl.trim().isEmpty()
                ? ChannelPanel.SourceState.notAdded()
                : ChannelPanel.SourceState.loading(0, externalUrl);
        channels = numberedChannels(webChannels,
                Collections.<Channel>emptyList(), Collections.<Channel>emptyList());
        injectJs = readAsset("inject.js");
        buildUserAgent();

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        preferMpv = getSharedPreferences("youshi_prefs", MODE_PRIVATE)
                .getBoolean("prefer_mpv", true);
        mpvView = new MpvPlayerView(this);
        mpvView.setVisibility(View.GONE);
        root.addView(mpvView, 1, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 触屏手势层：盖在 WebView 之上（网页自身不需要接收触摸），
        // 遥控器按键照常走 dispatchKeyEvent，触屏操作走这里。
        touchLayer = new View(this);
        root.addView(touchLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setupGestures();

        overlay = new SwitchOverlay(this);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        digitOsd = buildDigitOsd();
        float k = getResources().getDisplayMetrics().heightPixels / 1080f;
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        dlp.topMargin = (int) (40 * k);
        dlp.rightMargin = (int) (40 * k);
        root.addView(digitOsd, dlp);

        clockView = buildClock();
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        clp.topMargin = (int) (24 * k);
        clp.rightMargin = (int) (36 * k);
        root.addView(clockView, clp);
        startClock();

        adjOsd = buildDigitOsd();
        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        root.addView(adjOsd, alp);

        panel = new ChannelPanel(this);
        panel.mpvEnabled = preferMpv;
        root.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);

        setupWebView();
        setupPanel();

        epg = new EpgManager(desktopUa);
        epg.setListener(new EpgManager.Listener() {
            @Override public void onEpgUpdated() {
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (panel.isOpen()) panel.refreshPrograms();
                        Channel cur = currentChannel();
                        if (overlay.isShowing() && cur != null && cur.isWeb()) {
                            overlay.updateProgram(epg.nowPlaying(cur.pid));
                        }
                    }
                });
            }
        });

        checkWebViewVersion();
    }

    /** 启动阶段就崩了：给一个原生对话框（不依赖 WebView），把原因说清楚。 */
    private void showStartupError(final Throwable t) {
        try {
            String msg = "启动时发生错误，应用无法继续运行。\n\n"
                    + "错误类型：" + t.getClass().getSimpleName() + "\n"
                    + "信息：" + String.valueOf(t.getMessage()) + "\n\n"
                    + "详细信息已保存，可反馈给开发者。";
            new AlertDialog.Builder(this)
                    .setTitle("启动失败")
                    .setMessage(msg)
                    .setCancelable(false)
                    .setPositiveButton("退出", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { finish(); }
                    })
                    .show();
        } catch (Throwable ignored) {
            finish();
        }
    }

    /**
     * 上一次启动没有正常走完（多半是原生库加载时被系统杀掉）。
     * 把系统记录的退出原因（ApplicationExitInfo，native 崩溃也能查到）
     * 和当前设备信息一起摆出来，避免用户继续对着黑屏猜。
     */
    private void reportLastBoot() {
        final String crash = CrashGuard.lastCrash(this);
        final String exit = CrashGuard.lastExitInfo(this);
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (isFinishing()) return;
                StringBuilder sb = new StringBuilder();
                sb.append("上一次启动没有正常完成。\n\n");
                sb.append("系统记录的退出原因：\n").append(exit).append('\n');
                if (crash.length() > 0) {
                    sb.append("\n应用内捕获的异常：\n")
                      .append(crash.length() > 1200 ? crash.substring(0, 1200) + "\n…" : crash);
                }
                sb.append("\n————\n优视直播电视版")
                  .append("\n\n诊断日志位置：/sdcard/Android/data/com.youshi.app/files/");

                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("上次启动异常")
                        .setMessage(sb.toString())
                        .setPositiveButton("知道了", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                CrashGuard.clearCrash(MainActivity.this);
                            }
                        })
                        .setNeutralButton("复制诊断信息", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                copyToClipboard("优视直播电视版"
                                        + "\n\n退出原因：\n" + CrashGuard.lastExitInfo(
                                                MainActivity.this)
                                        + "\n\n" + crash);
                                Toast.makeText(MainActivity.this, "已复制",
                                        Toast.LENGTH_SHORT).show();
                            }
                        })
                        .show();
            }
        }, 1200);
    }

    private void copyToClipboard(String text) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("ysp", text));
        } catch (Throwable ignored) {
        }
    }

    /** 内核版本检查：太旧就直接告诉用户，别让他对着黑屏等。 */
    private void checkWebViewVersion() {
        int major = 0;
        try {
            major = Integer.parseInt(chromeVersion.split("\\.")[0]);
        } catch (Throwable ignored) {
        }

        if (major >= MIN_CHROME_MAJOR && major > 0) {
            start();
            return;
        }

        String shown = chromeVersion.isEmpty() ? "未知" : chromeVersion;
        StringBuilder sb = new StringBuilder();
        sb.append("检测到本机网页内核版本：").append(shown).append("（Android System WebView / Chrome）\n\n");
        if (major == 0) {
            sb.append("系统没能报出 Chrome 版本号，说明网页内核非常旧。\n\n");
        } else {
            sb.append("央视频的直播播放器需要内核主版本 ≥ ").append(MIN_CHROME_MAJOR)
              .append("，当前 ")
              .append(major)
              .append(" 很可能黑屏或一直转圈。\n\n");
        }
        sb.append("建议到电视的应用商店（或「设置 → 应用 → Android System WebView」）"
                + "把系统 WebView / Chrome 更新到最新版，再回到本应用。\n\n"
                + "仍要继续吗？（不推荐）");

        new AlertDialog.Builder(this)
                .setTitle("网页内核版本过旧")
                .setMessage(sb.toString())
                .setCancelable(false)
                .setPositiveButton("仍然继续", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        start();
                    }
                })
                .setNegativeButton("退出", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        finish();
                    }
                })
                .show();
    }

    /** 正式启动：拉节目单、恢复上次频道，并后台加载内置源/外部源。 */
    private void start() {
        // EPG 只拉央视网页直播 48 台，不对数千个 m3u 频道逐个请求。
        ui.post(new Runnable() {
            @Override public void run() {
                epg.refreshAll(webChannels);
            }
        });
        epgTick = new Runnable() {
            @Override public void run() {
                epg.refreshAll(webChannels);
                refreshBuiltinSource(false);
                if (!externalUrl.trim().isEmpty()) refreshExternalSource(false);
                ui.postDelayed(this, 10 * 60 * 1000L);
            }
        };
        ui.postDelayed(epgTick, 10 * 60 * 1000L);

        // 上次频道按稳定 ID 恢复。m3u 频道尚未加载时先播第一个网页频道，
        // 对应来源加载完成且用户未手动换台时再自动切过去。
        pendingLastPid = Favorites.lastPid(this);
        int last = indexOfPid(pendingLastPid);
        if (last >= 0) {
            pendingLastPid = "";
            switchTo(last, false);
        } else {
            switchTo(0, false);
        }

        refreshBuiltinSource(false);
        // 静默检查应用更新（30 分钟限频；点过「取消」后不再自动弹）
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                AppUpdater.checkSilently(MainActivity.this, appUpdListener);
            }
        }, 15_000);
        if (!externalUrl.trim().isEmpty()) {
            refreshExternalSource(false);
        } else {
            clearPendingIfSource(Channel.SOURCE_EXTERNAL);
            syncPanelData();
        }
    }

    private Channel currentChannel() {
        if (channels.isEmpty()) return null;
        return channels.get(Math.max(0, Math.min(channels.size() - 1, currentIndex)));
    }

    private int indexOfPid(String pid) {
        if (pid == null || pid.isEmpty()) return -1;
        for (int i = 0; i < channels.size(); i++) {
            if (pid.equals(channels.get(i).pid)) return i;
        }
        return -1;
    }

    private static List<Channel> numberedChannels(List<Channel> web,
                                                  List<Channel> builtin,
                                                  List<Channel> external) {
        List<Channel> out = new ArrayList<>(web.size() + builtin.size() + external.size());
        int no = 1;
        for (Channel ch : web) out.add(ch.withNo(no++));
        for (Channel ch : builtin) out.add(ch.withNo(no++));
        for (Channel ch : external) out.add(ch.withNo(no++));
        return out;
    }

    private void syncPanelData() {
        if (panel == null) return;
        panel.setChannels(channels, currentIndex);
        panel.setSourceStates(builtinState, externalState);
        panel.setFavorites(Favorites.all(this));
    }

    /**
     * 三来源合并后统一编号，并按稳定 ID 重映射当前频道。
     * 当前 m3u 频道因删除/刷新消失时安全切回第一个网页频道；
     * 启动时待恢复的 m3u 频道在来源到达后自动切换（用户已手动换台则放弃）。
     */
    private void rebuildChannels() {
        Channel old = currentChannel();
        String oldPid = old == null ? "" : old.pid;
        channels = numberedChannels(webChannels, builtinChannels, externalChannels);

        int remapped = indexOfPid(oldPid);
        if (remapped >= 0) {
            currentIndex = remapped;
        } else if (old != null && !old.isWeb() && !channels.isEmpty()) {
            currentIndex = 0;
            syncPanelData();
            switchTo(0, false);
            return;
        } else {
            currentIndex = Math.max(0, Math.min(channels.size() - 1, currentIndex));
        }
        syncPanelData();

        if (!pendingLastPid.isEmpty()) {
            int pending = indexOfPid(pendingLastPid);
            if (pending >= 0) {
                String pid = pendingLastPid;
                pendingLastPid = "";
                if (!userChangedChannel && !pid.equals(oldPid)) {
                    switchTo(pending, false);
                }
            }
        }
    }

    private void clearPendingIfSource(int source) {
        String prefix = source == Channel.SOURCE_BUILTIN ? "builtin:" : "external:";
        if (pendingLastPid.startsWith(prefix)) pendingLastPid = "";
    }

    private void refreshBuiltinSource(boolean manual) {
        builtinManualToast = manual;
        builtinState = ChannelPanel.SourceState.loading(
                builtinChannels.size(), "");
        syncPanelData();
        iptv.refreshBuiltin(sourceListener);
    }

    private void refreshExternalSource(boolean manual) {
        if (externalUrl.trim().isEmpty()) return;
        externalManualToast = manual;
        externalState = ChannelPanel.SourceState.loading(
                externalChannels.size(), externalUrl);
        syncPanelData();
        iptv.refreshExternal(this, sourceListener);
    }

    /** 轻量测活：只判断源地址是否可返回 200，不解析、不重建频道列表。 */
    private void testPlaylist(final String url, final boolean builtin) {
        final String label = builtin ? "内置源" : "外部源";
        final String target = IptvSource.playlistUrl(url);
        final long t0 = System.currentTimeMillis();
        new Thread(new Runnable() {
            @Override public void run() {
                java.net.HttpURLConnection c = null;
                try {
                    c = (java.net.HttpURLConnection) new java.net.URL(target).openConnection();
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(8000);
                    c.setInstanceFollowRedirects(true);
                    c.setRequestProperty("User-Agent",
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                                    + "AppleWebKit/537.36 (KHTML, like Gecko) "
                                    + "Chrome/131.0.0.0 Safari/537.36");
                    c.setRequestProperty("Range", "bytes=0-65535");
                    int code = c.getResponseCode();
                    final long ms = System.currentTimeMillis() - t0;
                    final boolean ok = code >= 200 && code < 300;
                    final String msg;
                    if (ok) {
                        msg = label + "可达（HTTP " + code + "，" + ms + " ms）";
                    } else {
                        msg = label + "不可达（HTTP " + code + "）";
                    }
                    final String fmsg = msg;
                    final boolean fok = ok;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (isFinishing()) return;
                            Toast.makeText(MainActivity.this, fmsg, Toast.LENGTH_LONG).show();
                            // 测活不重建频道，只刷新面板状态为 READY/FAILED
                            if (builtin) {
                                builtinState = new ChannelPanel.SourceState(
                                        fok ? ChannelPanel.STATE_READY : ChannelPanel.STATE_FAILED,
                                        builtinChannels.size(), fok ? "" : fmsg, "");
                                syncPanelData();
                            } else {
                                externalState = new ChannelPanel.SourceState(
                                        fok ? ChannelPanel.STATE_READY : ChannelPanel.STATE_FAILED,
                                        externalChannels.size(), fok ? "" : fmsg, externalUrl);
                                syncPanelData();
                            }
                        }
                    });
                } catch (Throwable t) {
                    final long ms = System.currentTimeMillis() - t0;
                    final String msg = label + "测试失败："
                            + (t.getMessage() == null
                                    ? t.getClass().getSimpleName() : t.getMessage())
                            + "（" + ms + " ms）";
                    final String fmsg = msg;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (isFinishing()) return;
                            Toast.makeText(MainActivity.this, fmsg, Toast.LENGTH_LONG).show();
                            if (builtin) {
                                builtinState = new ChannelPanel.SourceState(
                                        ChannelPanel.STATE_FAILED,
                                        builtinChannels.size(), fmsg, "");
                                syncPanelData();
                            } else {
                                externalState = new ChannelPanel.SourceState(
                                        ChannelPanel.STATE_FAILED,
                                        externalChannels.size(), fmsg, externalUrl);
                                syncPanelData();
                            }
                        }
                    });
                } finally {
                    if (c != null) c.disconnect();
                }
            }
        }, "ysp-test-" + (builtin ? "builtin" : "external")).start();
    }

    private void testBuiltinSource() {
        String u = IptvSource.builtinUrl();
        if (u == null || u.isEmpty()) {
            Toast.makeText(this, "内置源地址为空", Toast.LENGTH_SHORT).show();
            return;
        }
        builtinState = ChannelPanel.SourceState.loading(builtinChannels.size(), "");
        syncPanelData();
        testPlaylist(u, true);
    }

    private void testExternalSource() {
        if (externalUrl.trim().isEmpty()) {
            Toast.makeText(this, "未添加外部源", Toast.LENGTH_SHORT).show();
            return;
        }
        externalState = ChannelPanel.SourceState.loading(externalChannels.size(), externalUrl);
        syncPanelData();
        testPlaylist(externalUrl, false);
    }

    /**
     * 清理失效源：按菜单上下文清理内置源或外部源。后台并发逐个测试频道
     * 的全部源地址（主源+备用源），只移除失效地址，全部失效才移除频道；
     * 失效地址以哈希存入 prefs 黑名单，自动刷新解析时过滤，不会被恢复；
     * 手动刷新源时清除黑名单恢复全部。清理在后台进行，不阻塞播放。
     */
    private void cleanInvalidSource(final boolean builtin) {
        final String label = builtin ? "内置源" : "外部源";
        if (!builtin && externalUrl.trim().isEmpty()) {
            Toast.makeText(this, "未添加外部源", Toast.LENGTH_SHORT).show();
            return;
        }
        if (builtin ? cleaningBuiltin : cleaningExternal) {
            Toast.makeText(this, "正在清理" + label + "失效源，请稍候",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        final List<Channel> snapshot = new ArrayList<>(
                builtin ? builtinChannels : externalChannels);
        if (snapshot.isEmpty()) {
            Toast.makeText(this, label + "暂无频道", Toast.LENGTH_SHORT).show();
            return;
        }
        if (builtin) cleaningBuiltin = true; else cleaningExternal = true;
        setCleanState(builtin, snapshot.size(),
                "正在清理" + label + "失效源… 0/" + snapshot.size());
        Toast.makeText(this, "正在清理" + label + "失效源（共 "
                + snapshot.size() + " 个频道）…", Toast.LENGTH_LONG).show();

        final java.util.Set<String> dead = Collections.synchronizedSet(
                new java.util.HashSet<String>());
        final AtomicInteger removedChannels = new AtomicInteger(0);
        final AtomicInteger removedUrls = new AtomicInteger(0);
        final AtomicInteger tested = new AtomicInteger(0);
        final int concurrency = Math.min(16, snapshot.size());
        final ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        final CountDownLatch latch = new CountDownLatch(snapshot.size());
        for (final Channel ch : snapshot) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        int alive = 0;
                        for (int i = 0; i < ch.urlCount(); i++) {
                            String url = ch.urlAt(i);
                            if (testUrlConnect(url)) {
                                alive++;
                            } else {
                                dead.add(urlHash(url));
                                removedUrls.incrementAndGet();
                            }
                        }
                        if (alive == 0) removedChannels.incrementAndGet();
                    } finally {
                        int done = tested.incrementAndGet();
                        if (done % 100 == 0 && done < snapshot.size()) {
                            final int fdone = done;
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (isFinishing()) return;
                                    if (builtin ? cleaningBuiltin : cleaningExternal) {
                                        setCleanState(builtin, snapshot.size(),
                                                "正在清理" + label + "失效源… "
                                                        + fdone + "/" + snapshot.size());
                                    }
                                }
                            });
                        }
                        latch.countDown();
                    }
                }
            });
        }
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    latch.await();
                } catch (InterruptedException ignored) {}
                pool.shutdown();
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (builtin) cleaningBuiltin = false;
                        else cleaningExternal = false;
                        if (isFinishing()) return;
                        // 合并进黑名单并持久化；对当前列表过滤（清理期间
                        // 若自动刷新换了新列表，同样生效，不回退旧快照）。
                        java.util.Set<String> merged = deadHashes(builtin);
                        merged.addAll(dead);
                        saveDeadHashes(builtin, merged);
                        List<Channel> filtered = filterDeadChannels(
                                builtin ? builtinChannels : externalChannels, merged);
                        if (builtin) builtinChannels = filtered;
                        else externalChannels = filtered;
                        rebuildChannels();
                        String msg = removedUrls.get() > 0
                                ? "已清理 " + removedChannels.get() + " 个失效频道、"
                                        + removedUrls.get() + " 个失效源，剩余 "
                                        + filtered.size() + " 个频道"
                                : "全部连通，共 " + filtered.size() + " 个频道";
                        ChannelPanel.SourceState state = new ChannelPanel.SourceState(
                                filtered.isEmpty()
                                        ? ChannelPanel.STATE_EMPTY
                                        : ChannelPanel.STATE_READY,
                                filtered.size(), msg, builtin ? "" : externalUrl);
                        if (builtin) builtinState = state; else externalState = state;
                        syncPanelData();
                        Toast.makeText(MainActivity.this,
                                label + "清理完成：" + msg, Toast.LENGTH_LONG).show();
                    }
                });
            }
        }, "ysp-clean-invalid-" + (builtin ? "builtin" : "external")).start();
    }

    private void setCleanState(boolean builtin, int count, String message) {
        ChannelPanel.SourceState state = new ChannelPanel.SourceState(
                ChannelPanel.STATE_LOADING, count, message,
                builtin ? "" : externalUrl);
        if (builtin) builtinState = state; else externalState = state;
        syncPanelData();
    }

    // ===================== 失效源黑名单（持久化） =====================

    private static String deadKey(boolean builtin) {
        return builtin ? "dead_url_hashes_builtin" : "dead_url_hashes_external";
    }

    private java.util.Set<String> deadHashes(boolean builtin) {
        java.util.Set<String> set = getSharedPreferences("youshi_prefs", MODE_PRIVATE)
                .getStringSet(deadKey(builtin), null);
        return set == null ? new java.util.HashSet<String>()
                : new java.util.HashSet<>(set);
    }

    private void saveDeadHashes(boolean builtin, java.util.Set<String> hashes) {
        getSharedPreferences("youshi_prefs", MODE_PRIVATE).edit()
                .putStringSet(deadKey(builtin), new java.util.HashSet<>(hashes))
                .apply();
    }

    private void clearDeadHashes(boolean builtin) {
        getSharedPreferences("youshi_prefs", MODE_PRIVATE).edit()
                .remove(deadKey(builtin)).apply();
    }

    /** 失效地址只存 SHA-256 哈希，不在 prefs 里留明文流地址。 */
    private static String urlHash(String url) {
        try {
            byte[] b = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((url == null ? "" : url)
                            .getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString((url == null ? "" : url).hashCode());
        }
    }

    /** 按黑名单过滤频道：只去掉失效地址，全部失效的频道才移除。 */
    private List<Channel> filterDeadChannels(List<Channel> list,
                                             java.util.Set<String> dead) {
        if (list == null || list.isEmpty() || dead == null || dead.isEmpty()) {
            return list == null ? Collections.<Channel>emptyList() : list;
        }
        List<Channel> out = new ArrayList<>(list.size());
        for (Channel ch : list) {
            List<String> alive = new ArrayList<>();
            for (int i = 0; i < ch.urlCount(); i++) {
                String url = ch.urlAt(i);
                if (!dead.contains(urlHash(url))) alive.add(url);
            }
            if (alive.isEmpty()) continue;
            if (alive.size() == ch.urlCount()) {
                out.add(ch);
            } else {
                out.add(new Channel(ch.no, ch.name, ch.pid, alive.get(0),
                        ch.group, ch.source,
                        alive.subList(1, alive.size())));
            }
        }
        return out;
    }

    /** 单 URL 连通性测试：GET 带 Range 头，判断是否返回 2xx。超时 5 秒。 */
    private boolean testUrlConnect(String url) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                            + "AppleWebKit/537.36 (KHTML, like Gecko) "
                            + "Chrome/131.0.0.0 Safari/537.36");
            c.setRequestProperty("Range", "bytes=0-65535");
            int code = c.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Throwable t) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private final IptvSource.Listener sourceListener = new IptvSource.Listener() {
        @Override public void onLoaded(int source, boolean ok,
                                       List<Channel> list, String message,
                                       String requestUrl) {
            if (source == Channel.SOURCE_BUILTIN) {
                boolean manual = builtinManualToast;
                builtinManualToast = false;
                if (ok) {
                    // 手动刷新成功视为重新拉取：清黑名单恢复全部频道；
                    // 10 分钟自动刷新不清除，清理效果不会被冲掉。
                    if (manual) clearDeadHashes(true);
                    builtinChannels = filterDeadChannels(list, deadHashes(true));
                    builtinState = new ChannelPanel.SourceState(
                            builtinChannels.isEmpty()
                                    ? ChannelPanel.STATE_EMPTY
                                    : ChannelPanel.STATE_READY,
                            builtinChannels.size(), message, "");
                    rebuildChannels();
                    clearPendingIfSource(Channel.SOURCE_BUILTIN);
                    if (manual) {
                        Toast.makeText(MainActivity.this,
                                "内置源已刷新：" + builtinChannels.size() + " 个频道",
                                Toast.LENGTH_SHORT).show();
                    }
                } else {
                    // 刷新失败保留旧频道，避免正在看的台被清掉。
                    builtinState = new ChannelPanel.SourceState(
                            ChannelPanel.STATE_FAILED, builtinChannels.size(),
                            message, "");
                    clearPendingIfSource(Channel.SOURCE_BUILTIN);
                    syncPanelData();
                    if (manual) {
                        Toast.makeText(MainActivity.this,
                                "内置源刷新失败：" + message,
                                Toast.LENGTH_LONG).show();
                    }
                }
                return;
            }

            // 外部源地址已修改/删除时，旧请求结果直接丢弃。
            if (externalUrl.trim().isEmpty()
                    || !externalUrl.equals(requestUrl)) return;
            boolean manual = externalManualToast;
            externalManualToast = false;
            if (ok) {
                if (manual) clearDeadHashes(false);
                externalChannels = filterDeadChannels(list, deadHashes(false));
                externalState = new ChannelPanel.SourceState(
                        externalChannels.isEmpty()
                                ? ChannelPanel.STATE_EMPTY
                                : ChannelPanel.STATE_READY,
                        externalChannels.size(), message, externalUrl);
                rebuildChannels();
                clearPendingIfSource(Channel.SOURCE_EXTERNAL);
                if (manual) {
                    Toast.makeText(MainActivity.this,
                            "外部源已加载：" + externalChannels.size() + " 个频道",
                            Toast.LENGTH_SHORT).show();
                }
            } else {
                externalState = new ChannelPanel.SourceState(
                        ChannelPanel.STATE_FAILED, externalChannels.size(),
                        message, externalUrl);
                clearPendingIfSource(Channel.SOURCE_EXTERNAL);
                syncPanelData();
                if (manual) {
                    Toast.makeText(MainActivity.this,
                            "外部源加载失败：" + message,
                            Toast.LENGTH_LONG).show();
                }
            }
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        goFullscreen();
        if (web != null) {
            web.onResume();
            web.resumeTimers();
        }
        // 界面稳定存活一段时间后，才算这次启动成功（用于「上次启动异常」检测）
        ui.removeCallbacks(markBootOk);
        ui.postDelayed(markBootOk, 20_000L);
    }

    /** 启动成功标记：清除 boot-pending，下次启动就不会再报「上次异常」。 */
    private final Runnable markBootOk = new Runnable() {
        @Override public void run() {
            CrashGuard.endBoot(MainActivity.this);
        }
    };

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) goFullscreen();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        goFullscreen();
    }

    @Override
    protected void onDestroy() {
        if (watchdog != null) ui.removeCallbacks(watchdog);
        if (epgTick != null) ui.removeCallbacks(epgTick);
        ui.removeCallbacks(markBootOk);
        // 正常退出（走到 onDestroy）说明应用本身没出问题，别让下次启动误报「上次启动异常」。
        // 真正的崩溃/被系统杀掉不会走到这里，boot-pending 会留着，下次启动就能发现。
        CrashGuard.endBoot(this);
        if (epg != null) epg.shutdown();
        if (iptv != null) iptv.shutdown();
        if (mpvView != null) {
            try { mpvView.release(); } catch (Throwable ignored) {}
            mpvView = null;
        }
        if (web != null) {
            try {
                web.loadUrl("about:blank");
                web.destroy();
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }

    private void goFullscreen() {
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    // ============================================================
    // User-Agent：伪装成电脑浏览器，但版本号取设备真实内核
    // ============================================================

    private void buildUserAgent() {
        String def = null;
        try {
            def = WebSettings.getDefaultUserAgent(this);
        } catch (Throwable t) {
            Log.w(TAG, "getDefaultUserAgent failed", t);
        }

        // 从系统默认 UA 里抠出真实的 Chrome/<version>
        // 例：Mozilla/5.0 (Linux; Android 12; ...) AppleWebKit/537.36 (KHTML, like Gecko)
        //     Version/4.0 Chrome/113.0.5672.162 Mobile Safari/537.36
        if (def != null) {
            Matcher m = Pattern.compile("Chrome/([0-9]+(?:\\.[0-9]+)*)").matcher(def);
            if (m.find()) chromeVersion = m.group(1);
        }
        if (chromeVersion.isEmpty()) {
            // Android 4.x 时代的内核 UA 里只有 Version/4.0，没有 Chrome/x.y.z
            chromeVersion = "";
        }

        // 关键点：
        // 1) 不能出现 Android / Mobile —— 央视频首页的 isMobile() 命中这两个词就会把人
        //    踢到「下载 App」页；
        // 2) Chrome 版本号必须是设备真实内核版本，写死版本号会被判定成伪造 UA。
        StringBuilder ua = new StringBuilder();
        ua.append("Mozilla/5.0 (Windows NT 10.0; Win64; x64) ")
          .append("AppleWebKit/537.36 (KHTML, like Gecko) Chrome/");
        if (chromeVersion.isEmpty()) {
            // 兜底：实在取不到就退回到一个保守的版本，同时 checkWebViewVersion() 会拦住用户
            ua.append("80.0.0.0");
        } else {
            ua.append(chromeVersion);
        }
        ua.append(" Safari/537.36");
        desktopUa = ua.toString();

        Log.i(TAG, "device webview chrome=" + (chromeVersion.isEmpty() ? "n/a" : chromeVersion)
                + "  ua=" + desktopUa);
    }

    // ============================================================
    // WebView
    // ============================================================

    private void setupWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        // 外部直播源播放页（file:///android_asset/player.html）需要跨域拉 m3u8
        s.setAllowFileAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        // 直播是自动起播的，不能要求用户先点一下
        s.setMediaPlaybackRequiresUserGesture(false);
        // 允许 https 页面里混用 http 资源（部分 CDN 回源是明文）
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        // 桌面版布局
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(desktopUa);

        web.setBackgroundColor(0xFF000000);
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.addJavascriptInterface(new Bridge(), "AndroidTV");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                return handleNavigation(req.getUrl() == null ? null : req.getUrl().toString());
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return handleNavigation(url);
            }

            @Override
            public void onPageStarted(WebView v, String url, Bitmap favicon) {
                jsReady = false;
                onPlayerPage = url != null && url.contains("player.html");
                // mpv 播放中 WebView 已停到空白页，不要再注入/上报
                if (!onPlayerPage && !mpvActive) inject();
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                // mpv 播放中：播放页晚加载完也不能在 WebView 里重播同一频道（双声音）
                if (mpvActive) return;
                if (onPlayerPage) {
                    jsReady = true;
                    playExternal(pendingPlayUrl);
                } else {
                    inject();
                    ui.postDelayed(new Runnable() {
                        @Override public void run() { maybeExecutePendingReplay(); }
                    }, 900);
                }
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
                if (req != null && req.isForMainFrame()) {
                    Log.w(TAG, "main frame error: " + err.getDescription());
                }
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                Log.d(TAG, "js: " + cm.message());
                return true;
            }
        });
    }

    /** 只放行央视频/央视网自身；应用下载跳转、intent:// 一律拦掉。 */
    private boolean handleNavigation(String url) {
        if (url == null) return true;
        String u = url.toLowerCase(Locale.ROOT);
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            return true; // intent:// market:// tg:// ... 别跳出应用
        }
        // 「下载客户端」横幅、App 引导页 —— 拦下，否则会把播放页顶掉
        if (u.contains("download") || u.contains("dowload")) return true;
        if (u.contains("m.yangshipin.cn/static/m")) return true;
        if (u.contains("app.yangshipin.cn")) return true;
        return false;
    }

    private void inject() {
        if (injectJs.isEmpty()) return;
        web.evaluateJavascript(injectJs, null);
        jsReady = true;
        // 注入后同步一次当前网页频道，避免硬跳转（如备用源）之后两边状态不一致
        Channel cur = currentChannel();
        int webIndex = cur != null && cur.isWeb() ? cur.no - 1 : -1;
        String pid = cur != null && cur.isWeb() ? cur.pid : "";
        web.evaluateJavascript("window.__YSPTV&&window.__YSPTV.setChannel(" + webIndex
                + "," + JSONObject.quote(pid) + ")", null);
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int k;
            while ((k = in.read(b)) > 0) bo.write(b, 0, k);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Log.e(TAG, "read asset failed: " + name, t);
            return "";
        }
    }

    // ============================================================
    // 与网页的桥
    // ============================================================

    private final class Bridge {
        @JavascriptInterface
        public void onState(final String json) {
            ui.post(new Runnable() {
                @Override public void run() {
                    handleState(json);
                }
            });
        }

        @JavascriptInterface
        public void log(String msg) {
            Log.d(TAG, "page: " + msg);
        }
    }

    private void handleState(String json) {
        if (json == null || mpvActive) return;
        try {
            JSONObject o = new JSONObject(json);

            String phase = o.optString("phase", "");
            if ("no_audio".equals(phase) || "no_compatible_level".equals(phase)
                    || "audio_only".equals(phase) || "fatal".equals(phase)) {
                // 有声无画/无兼容档/播放致命错误：先自动切同名备用源，全部试完才提示
                Channel cur = currentChannel();
                if (cur != null && cur.isExternal() && altIndex + 1 < cur.urlCount()) {
                    altIndex++;
                    Toast.makeText(this, "正在切换备用源（" + (altIndex + 1) + "/"
                            + cur.urlCount() + "）…", Toast.LENGTH_SHORT).show();
                    waiting = true;
                    ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;
                    navigateExternal(cur);
                } else if (!"fatal".equals(phase)) {
                    String ac = o.optString("audioCodec", "");
                    String vc = o.optString("codec", "");
                    String msg = "audio_only".equals(phase)
                            ? "该频道只有声音没有画面"
                                + (vc.startsWith("hev") || vc.startsWith("hvc")
                                    ? "（视频编码本机可能不支持）" : "，可换其它频道/源")
                            : "该频道没有声音" + (ac.isEmpty() ? "" : "（音频编码 " + ac + " 本机可能不支持）");
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                }
            }

            String now = o.optString("now", "");
            if (now.length() > 0 && !now.equals(domProgram)) {
                domProgram = now;
                // 网页里读到的「正在播」优先于 EPG
                overlay.updateProgram(now);
                if (panel.isOpen()) panel.refreshPrograms();
            }

            boolean playing = o.optBoolean("playing", false);
            boolean switching = o.optBoolean("switching", false);

            // 只在「播放器已经为新频道重新加载」之后才采信加载进度
            if (!switching) {
                lastReadyState = o.optInt("readyState", -1);
                lastHasSrc = o.optBoolean("hasSrc", false);
            }

            if (!playing || switching) return;
            if (SystemClock.uptimeMillis() < ignorePlayingUntil) return;
            maybeExecutePendingReplay();
            if (!waiting) return;

            // 画面出来了 —— 立刻撤掉黑幕
            waiting = false;
            stuck = false;
            attempt = 0;
            cancelWatchdog();
            overlay.hide();
        } catch (Throwable t) {
            // 网页状态解析失败不影响播放
        }
    }

    // ============================================================
    // 换台
    // ============================================================

    private void switchTo(int index) {
        switchTo(index, true);
    }

    private void switchTo(int index, boolean userInitiated) {
        if (index < 0 || index >= channels.size()) return;
        if (userInitiated) {
            userChangedChannel = true;
            pendingLastPid = "";
            clearPendingReplay();
        }
        currentIndex = index;
        altIndex = 0;
        Channel ch = channels.get(index);

        attempt = 0;
        stuck = false;
        waiting = true;
        domProgram = "";
        ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;

        String prog = epg == null || !ch.isWeb() ? "" : epg.nowPlaying(ch.pid);
        overlay.show(ch, prog);

        lastReadyState = -1;
        lastHasSrc = false;
        grantedExtra = false;
        Favorites.saveLastChannel(this, index, channels);
        if (panel != null) panel.setChannels(channels, currentIndex);
        startWatchdog(ch);
        navigate(ch);
    }

    private void zap(int delta) {
        int n = channels.size();
        switchTo(((currentIndex + delta) % n + n) % n);
    }

    private void cancelWatchdog() {
        if (watchdog != null) {
            ui.removeCallbacks(watchdog);
            watchdog = null;
        }
    }

    private void startWatchdog(final Channel ch) {
        cancelWatchdog();
        watchdog = new Runnable() {
            @Override public void run() {
                if (!waiting) return;

                if (mpvActive) {
                    // mpv 模式没有 WebView 上报：直接查 mpv 状态，播起来就撤黑幕
                    if (mpvIsPlaying()) {
                        waiting = false;
                        stuck = false;
                        attempt = 0;
                        cancelWatchdog();
                        overlay.hide();
                        return;
                    }
                    // 超时仍没播起来：有备用源先切备用源，全部试完才明确提示
                    if (ch.isExternal() && altIndex + 1 < ch.urlCount()) {
                        altIndex++;
                        Toast.makeText(MainActivity.this, "正在切换备用源（" + (altIndex + 1)
                                + "/" + ch.urlCount() + "）…", Toast.LENGTH_SHORT).show();
                        ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;
                        navigateExternal(ch);
                        ui.postDelayed(this, SWITCH_TIMEOUT_MS);
                    } else {
                        fail("这个频道暂时出不来画面，按 OK 重试");
                    }
                    return;
                }

                // 超时了。但如果播放器明明在正常加载（片源已挂上、正在缓冲），
                // 说明是「慢」不是「死」，多给一次宽限，别把能播的台切走。
                boolean loading = lastHasSrc || lastReadyState >= 1;
                if (attempt == 0 && loading && !grantedExtra) {
                    grantedExtra = true;
                    overlay.setStatus("画面还在加载，再等一会儿…");
                    ui.postDelayed(this, EXTRA_WAIT_MS);
                    return;
                }

                if (attempt == 0) {
                    String fb = ch.fallbackUrl();
                    if (fb != null) {
                        // 20 秒没画面 → 自动切央视网备用源（黑幕一直盖着，用户看不到跳转过程）
                        attempt = 1;
                        grantedExtra = false;
                        lastReadyState = -1;
                        lastHasSrc = false;
                        overlay.setStatus("20 秒没出画面，已切换央视网备用源…");
                        ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;
                        web.loadUrl(fb);
                        ui.postDelayed(this, SWITCH_TIMEOUT_MS);
                    } else if (!fbAttempted) {
                        // 卫视在央视网没有对应源，原样重试一次
                        fbAttempted = true;
                        attempt = 1;
                        grantedExtra = false;
                        lastReadyState = -1;
                        lastHasSrc = false;
                        overlay.setStatus("20 秒没出画面，正在重试…");
                        ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;
                        navigate(ch);
                        ui.postDelayed(this, SWITCH_TIMEOUT_MS);
                    } else {
                        fail("这个频道暂时出不来画面，按 OK 重试");
                    }
                } else {
                    fail(ch.fallbackUrl() != null
                            ? "主源和备用源都没出画面，按 OK 重试"
                            : "这个频道暂时出不来画面，按 OK 重试");
                }
            }
        };
        fbAttempted = false;
        ui.postDelayed(watchdog, SWITCH_TIMEOUT_MS);
    }

    /** 当前这次换台是否已经重试过（卫视没有央视网备用源时用）。 */
    private boolean fbAttempted = false;

    private void fail(String msg) {
        waiting = false;
        stuck = true;
        cancelWatchdog();
        overlay.setFailed(msg);
    }

    /**
     * 让「播放器组件」自己重新加载，页面本身不动。
     *
     * <p>注入脚本会先尝试点站点自带的频道项（站内正常换台路径，文档不刷新），
     * 失败才退回整页跳转；整页跳转时原生黑幕盖满全屏，用户看不到网页原貌闪一下。
     */
    private void navigate(final Channel ch) {
        if (ch.isExternal()) {
            navigateExternal(ch);
            return;
        }
        mpvActive = false;
        hideMpv();
        final String url = ch.primaryUrl();
        if (!jsReady) {
            web.loadUrl(url);
            return;
        }
        StringBuilder labels = new StringBuilder("[");
        String[] ls = ch.pageLabels();
        for (int i = 0; i < ls.length; i++) {
            if (i > 0) labels.append(',');
            labels.append(JSONObject.quote(ls[i]));
        }
        labels.append(']');

        String expr = "(function(){try{return window.__YSPTV?window.__YSPTV.go("
                + JSONObject.quote(url) + "," + labels + "):'NOJS';}catch(e){return 'ERR';}})()";
        try {
            web.evaluateJavascript(expr, value -> {
                if (value == null) return;
                String v = value.replace("\"", "");
                if (v.contains("NOJS") || v.contains("ERR")) {
                    web.loadUrl(url);
                }
            });
        } catch (Throwable t) {
            web.loadUrl(url);
        }
    }

    /** 停止 mpv 播放并隐藏原生视图，切回 WebView。 */
    private void hideMpv() {
        cancelMpvPoll();
        if (mpvView == null || mpvView.getVisibility() == View.GONE) return;
        try { mpvView.stop(); } catch (Throwable ignored) {}
        mpvView.setVisibility(View.GONE);
    }

    /**
     * 真正停掉 WebView 播放：mpv 出声前必须调用，否则 WebView 残留的
     * 央视网页/上一频道声音会与 mpv 同时响（双声音）。player.html 有定时
     * unmute，静音压不住，只能停流并清页。
     */
    private void stopWebPlayback() {
        try {
            web.evaluateJavascript("(function(){try{window.YSPPLAY&&window.YSPPLAY.stop();}catch(e){}"
                    + "try{var m=document.querySelectorAll('video,audio');"
                    + "for(var i=0;i<m.length;i++){m[i].pause();m[i].removeAttribute('src');m[i].load();}}catch(e){}})()", null);
        } catch (Throwable ignored) {}
        try { web.stopLoading(); } catch (Throwable ignored) {}
        jsReady = false;
        onPlayerPage = false;
        try { web.loadUrl("about:blank"); } catch (Throwable ignored) {}
    }

    /** mpv 是否已在实际播放（有播放进度且不在空转）。 */
    private boolean mpvIsPlaying() {
        if (mpvView == null || !mpvActive) return false;
        try {
            String t = mpvView.getProperty("playback-time");
            if (t != null && Double.parseDouble(t) > 0) return true;
            String idle = mpvView.getProperty("core-idle");
            String path = mpvView.getProperty("path");
            return "no".equals(idle) && path != null && !path.isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void cancelMpvPoll() {
        if (mpvPoll != null) {
            ui.removeCallbacks(mpvPoll);
            mpvPoll = null;
        }
    }

    /** mpv 模式下等画面出来就撤黑幕（不等 WebView 上报，也不用等看门狗超时）。 */
    private void startMpvPoll() {
        cancelMpvPoll();
        mpvPoll = new Runnable() {
            @Override public void run() {
                if (!mpvActive) return;
                if (mpvIsPlaying()) {
                    if (waiting) {
                        waiting = false;
                        stuck = false;
                        attempt = 0;
                        cancelWatchdog();
                        overlay.hide();
                    }
                    return;
                }
                ui.postDelayed(this, 500);
            }
        };
        ui.postDelayed(mpvPoll, 500);
    }

    /** 外部直播源频道：优先 mpv 原生播放，可切换回内置 hls.js 播放页。 */
    private void navigateExternal(final Channel ch) {
        pendingPlayUrl = ch.urlAt(altIndex);
        if (preferMpv && mpvView != null && mpvView.isAvailable()) {
            // 先停 WebView 再让 mpv 出声，避免两个播放器同时响
            mpvActive = true;
            stopWebPlayback();
            mpvView.setVisibility(View.VISIBLE);
            mpvView.play(pendingPlayUrl);
            startMpvPoll();
            return;
        }
        mpvActive = false;
        hideMpv();
        String cur = null;
        try { cur = web.getUrl(); } catch (Throwable ignored) {}
        if (jsReady && cur != null && cur.contains("player.html")) {
            // 播放页已在：只让播放器换流，页面不动
            playExternal(pendingPlayUrl);
        } else {
            web.loadUrl("file:///android_asset/player.html");
        }
    }

    private void playExternal(String url) {
        if (url == null || url.isEmpty()) return;
        try {
            web.evaluateJavascript("(function(){try{window.YSPPLAY&&window.YSPPLAY.play("
                    + JSONObject.quote(url) + ");}catch(e){}})()", null);
            web.evaluateJavascript("(function(){try{var v=document.getElementById('v');"
                    + "if(v){v.muted=false;v.volume=1;if(v.paused)v.play().catch(function(){});}}catch(e){}})()", null);
        } catch (Throwable ignored) {}
    }

    // ============================================================
    // 频道列表
    // ============================================================

    private void setupPanel() {
        panel.setProgramProvider(new ChannelPanel.ProgramProvider() {
            @Override public String nowPlaying(Channel channel) {
                if (channel == null || !channel.isWeb()) return "";
                Channel cur = currentChannel();
                if (cur != null && channel.pid.equals(cur.pid)
                        && domProgram.length() > 0) return domProgram;
                return epg == null ? "" : epg.nowPlaying(channel.pid);
            }

            @Override public java.util.List<EpgManager.Program> programsOf(
                    Channel channel) {
                if (channel == null || !channel.isWeb() || epg == null) {
                    return Collections.emptyList();
                }
                return epg.programs(channel.pid);
            }
        });
        panel.setCallback(new ChannelPanel.Callback() {
            @Override public void onConfirm(int index) {
                switchTo(index);
            }

            @Override public void onReplay(int index,
                                           EpgManager.Program program,
                                           boolean live) {
                playReplay(index, program, live);
            }

            @Override public void onToggleFavorite(int index) {
                toggleFavorite(index);
            }

            @Override public void onExternalPrompt() {
                Toast.makeText(MainActivity.this, "请在设置里添加外部源",
                        Toast.LENGTH_SHORT).show();
            }

            @Override public void onSettingsAction(int action) {
                handleSettingsAction(action);
            }
        });
        syncPanelData();
    }

    private void handleSettingsAction(int action) {
        switch (action) {
            case ChannelPanel.ACTION_ADD_EXTERNAL:
                showExternalEditor(false);
                break;
            case ChannelPanel.ACTION_MODIFY_EXTERNAL:
                showExternalEditor(true);
                break;
            case ChannelPanel.ACTION_DELETE_EXTERNAL:
                confirmDeleteExternal();
                break;
            case ChannelPanel.ACTION_REFRESH_EXTERNAL:
                Toast.makeText(this, "正在刷新外部源…", Toast.LENGTH_SHORT).show();
                refreshExternalSource(true);
                break;
            case ChannelPanel.ACTION_REFRESH_BUILTIN:
                Toast.makeText(this, "正在刷新内置源…", Toast.LENGTH_SHORT).show();
                refreshBuiltinSource(true);
                break;
            case ChannelPanel.ACTION_TEST_EXTERNAL:
                testExternalSource();
                break;
            case ChannelPanel.ACTION_TEST_BUILTIN:
                testBuiltinSource();
                break;
            case ChannelPanel.ACTION_CLEAN_INVALID_BUILTIN:
                cleanInvalidSource(true);
                break;
            case ChannelPanel.ACTION_CLEAN_INVALID_EXTERNAL:
                cleanInvalidSource(false);
                break;
            case ChannelPanel.ACTION_TOGGLE_MPV:
                preferMpv = !preferMpv;
                getSharedPreferences("youshi_prefs", MODE_PRIVATE).edit()
                        .putBoolean("prefer_mpv", preferMpv).apply();
                panel.mpvEnabled = preferMpv;
                hideMpv();
                // 切内核后用新内核重播当前外部源频道，旧内核声音随之停掉，不留双声音
                Channel curCh = currentChannel();
                if (curCh != null && curCh.isExternal()) {
                    waiting = true;
                    ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;
                    startWatchdog(curCh);
                    navigateExternal(curCh);
                }
                Toast.makeText(this,
                        preferMpv ? "已切换为 mpv 原生播放" : "已切换为 WebView 播放",
                        Toast.LENGTH_SHORT).show();
                break;
            case ChannelPanel.ACTION_CHECK_UPDATE:
                Toast.makeText(this, "正在检查应用更新…", Toast.LENGTH_LONG).show();
                AppUpdater.check(this, appUpdListener, false);
                break;
            default:
                break;
        }
    }

    /** 应用更新检查结果（静默时只有发现新版才弹窗）。 */
    private final AppUpdater.Listener appUpdListener = new AppUpdater.Listener() {
        @Override public void onUpdateAvailable(String current, String latest,
                                                String body, String apkName) {
            if (isFinishing()) return;
            AppUpdater.showUpdateDialog(MainActivity.this, current, latest, body, apkName);
        }

        @Override public void onDone(boolean ok, String message) {
            if (isFinishing() || message == null || message.isEmpty()) return;
            Toast.makeText(MainActivity.this,
                    ok ? message : "检查应用更新失败：" + message,
                    Toast.LENGTH_LONG).show();
        }
    };

    /** 添加/修改外部源。校验通过才关闭弹窗并立即加载。 */
    private void showExternalEditor(final boolean modify) {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        input.setSingleLine(true);
        input.setHint("https://example.com/live.m3u");
        input.setText(modify ? externalUrl : "");
        input.setSelection(input.getText().length());
        input.setTextSize(16);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(modify ? "修改外部源" : "添加外部源")
                .setMessage("填写外部直播源地址（m3u / m3u8）。\n"
                        + "保存后立即加载，频道分组会显示在「外部源」里。")
                .setView(input)
                .setPositiveButton("保存并加载", null)
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        panel.openSettings();
                    }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override public void onCancel(DialogInterface d) {
                        panel.openSettings();
                    }
                })
                .create();
        dialog.show();
        android.widget.Button save =
                dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        if (save != null) {
            save.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    String url = input.getText().toString().trim();
                    if (!IptvSource.isValidHttpUrl(url)) {
                        Toast.makeText(MainActivity.this,
                                "地址无效，请输入 http:// 或 https:// 开头的直播源地址",
                                Toast.LENGTH_LONG).show();
                        input.requestFocus();
                        return;
                    }
                    dialog.dismiss();
                    saveExternalSource(url);
                }
            });
        }
        input.requestFocus();
    }

    private void saveExternalSource(String url) {
        iptv.invalidateExternal();
        externalUrl = url.trim();
        IptvSource.setExternalUrl(this, externalUrl);
        externalChannels = Collections.emptyList();
        externalState = ChannelPanel.SourceState.loading(0, externalUrl);
        rebuildChannels();
        panel.openSettings();
        Toast.makeText(this, "正在加载外部源…", Toast.LENGTH_SHORT).show();
        refreshExternalSource(true);
    }

    private void confirmDeleteExternal() {
        new AlertDialog.Builder(this)
                .setTitle("删除外部源")
                .setMessage("删除后将清除外部源地址和已加载的外部频道，确定吗？")
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        deleteExternalSource();
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        panel.openSettings();
                    }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override public void onCancel(DialogInterface d) {
                        panel.openSettings();
                    }
                })
                .show();
    }

    private void deleteExternalSource() {
        iptv.invalidateExternal();
        externalUrl = "";
        clearDeadHashes(false);
        IptvSource.clearExternalUrl(this);
        externalChannels = Collections.emptyList();
        externalState = ChannelPanel.SourceState.notAdded();
        externalManualToast = false;
        rebuildChannels();
        panel.openSettings();
        Toast.makeText(this, "外部源已删除", Toast.LENGTH_SHORT).show();
    }

    // ============================================================
    // 第四级回看
    // ============================================================

    private void playReplay(int index, EpgManager.Program program, boolean live) {
        if (index < 0 || index >= channels.size() || program == null) return;
        Channel ch = channels.get(index);
        if (!ch.isWeb()) {
            Toast.makeText(this, "该频道暂不支持回看", Toast.LENGTH_SHORT).show();
            return;
        }
        clearPendingReplay();
        if (live) {
            switchTo(index);
            Toast.makeText(this, "已返回直播：" + ch.name, Toast.LENGTH_SHORT).show();
            return;
        }
        // 央视频网页节目单条目不可点（无回放入口），央视回看改走央视网
        // 播放器时移；卫视在央视网无对应源，明确不支持，不再假装能点。
        if (ch.cctvSlug == null || program.st <= 0) {
            Toast.makeText(this, "该频道暂不支持回看", Toast.LENGTH_SHORT).show();
            return;
        }
        Log.i(TAG, "replay request " + ch.name + " st=" + program.st);
        switchTo(index, false);
        userChangedChannel = true;
        pendingLastPid = "";
        // switchTo 会清掉待回看状态，所以在换台之后再登记；
        // 随后整页加载央视网直播页，页面就绪后注入脚本按 st 时移回看。
        pendingReplayPid = ch.pid;
        pendingReplayProgram = program;
        pendingReplayDeadline = SystemClock.uptimeMillis() + 45_000L;
        pendingReplayRetries = 0;
        web.loadUrl(ch.fallbackUrl());
    }

    private void clearPendingReplay() {
        pendingReplayPid = "";
        pendingReplayProgram = null;
        pendingReplayDeadline = 0L;
        pendingReplayRetries = 0;
    }

    private void maybeExecutePendingReplay() {
        if (pendingReplayProgram == null || pendingReplayPid.isEmpty()) return;
        if (SystemClock.uptimeMillis() > pendingReplayDeadline) {
            clearPendingReplay();
            Toast.makeText(this, "回看入口加载超时，请重新选择节目",
                    Toast.LENGTH_LONG).show();
            return;
        }
        Channel cur = currentChannel();
        if (cur == null || !cur.isWeb()
                || !pendingReplayPid.equals(cur.pid)
                || !jsReady || onPlayerPage) return;

        final EpgManager.Program program = pendingReplayProgram;
        String expr = "window.__YSPTV?window.__YSPTV.replay("
                + JSONObject.quote(program.name) + ","
                + JSONObject.quote(program.startText == null ? "" : program.startText)
                + "," + program.st + "):'NOJS'";
        try {
            web.evaluateJavascript(expr, new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String v) {
                    Log.i(TAG, "replay result " + v + " url="
                            + (web.getUrl() == null ? "" : web.getUrl()));
                    if (v != null && v.contains("CLICK")) {
                        clearPendingReplay();
                        waiting = false;
                        stuck = false;
                        cancelWatchdog();
                        overlay.hide();
                        Toast.makeText(MainActivity.this,
                                "正在回看：" + program.name,
                                Toast.LENGTH_SHORT).show();
                    } else if (pendingReplayProgram == program
                            && pendingReplayRetries < 20) {
                        pendingReplayRetries++;
                        ui.postDelayed(new Runnable() {
                            @Override public void run() {
                                maybeExecutePendingReplay();
                            }
                        }, 1500);
                    } else if (pendingReplayProgram == program) {
                        clearPendingReplay();
                        Toast.makeText(MainActivity.this,
                                "该节目在页面节目单里没找到回放入口，可能不支持回看",
                                Toast.LENGTH_LONG).show();
                    }
                }
            });
        } catch (Throwable t) {
            clearPendingReplay();
        }
    }

    // ============================================================
    // 触屏手势（手机 / 平板）
    // ============================================================

    private TextView buildClock() {
        float k = getResources().getDisplayMetrics().heightPixels / 1080f;
        TextView t = new TextView(this);
        t.setTextColor(0xE6FFFFFF);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 40 * k);
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setShadowLayer(6f, 0f, 2f, 0xAA000000);
        return t;
    }

    private void startClock() {
        final java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA);
        ui.post(new Runnable() {
            @Override public void run() {
                if (clockView != null)
                    clockView.setText(fmt.format(new java.util.Date()));
                ui.postDelayed(this, 1000);
            }
        });
    }

    private void showAdjOsd(String text) {
        adjOsd.setText(text);
        adjOsd.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideAdj);
        ui.postDelayed(hideAdj, 1200);
    }

    private final Runnable hideAdj = new Runnable() {
        @Override public void run() { if (adjOsd != null) adjOsd.setVisibility(View.GONE); }
    };

    private void setupGestures() {
        final GestureDetector gd = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {

            /** 单击（排除双击的第一下）：开/关频道列表；卡住状态时单击 = 重试。 */
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                // 连接不上/重试界面下也能单击打开频道列表换台
                if (panel.isOpen()) panel.close();
                else panel.open(currentIndex);
                return true;
            }

            /** 双击 = 收藏 / 取消收藏当前台。 */
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (!stuck) toggleFavorite(currentIndex);
                return true;
            }

            /** 上下快速滑动 = 换台。上滑下一个台，下滑上一个台。 */
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2,
                                             float vx, float vy) {
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                float min = getResources().getDisplayMetrics().heightPixels * 0.12f;
                if (Math.abs(dy) > min && Math.abs(dy) > Math.abs(dx) * 1.3f) {
                    if (panel.isOpen()) return false;
                    zap(dy < 0 ? +1 : -1);
                    return true;
                }
                return false;
            }
        });

        touchLayer.setOnTouchListener(new View.OnTouchListener() {
            private float startY, startVal;
            private boolean adjusting;
            @Override public boolean onTouch(View v, MotionEvent ev) {
                int w = v.getWidth(), h = v.getHeight();
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startY = ev.getY(); adjusting = false;
                        if (ev.getX() < w / 2f) {
                            float b = getWindow().getAttributes().screenBrightness;
                            startVal = b < 0 ? 0.5f : b;
                        } else {
                            android.media.AudioManager am = (android.media.AudioManager)
                                    getSystemService(Context.AUDIO_SERVICE);
                            startVal = am.getStreamVolume(
                                    android.media.AudioManager.STREAM_MUSIC);
                        }
                        break;
                    case MotionEvent.ACTION_MOVE: {
                        float dy = startY - ev.getY();
                        if (!adjusting && Math.abs(dy) > h * 0.06f
                                && !panel.isOpen()) adjusting = true;
                        if (adjusting) {
                            float frac = dy / (h * 0.7f);
                            if (ev.getX() < w / 2f) {
                                float b = Math.max(0.02f, Math.min(1f, startVal + frac));
                                WindowManager.LayoutParams lp = getWindow().getAttributes();
                                lp.screenBrightness = b;
                                getWindow().setAttributes(lp);
                                showAdjOsd("亮度 " + Math.round(b * 100) + "%");
                            } else {
                                android.media.AudioManager am = (android.media.AudioManager)
                                        getSystemService(Context.AUDIO_SERVICE);
                                int max = am.getStreamMaxVolume(
                                        android.media.AudioManager.STREAM_MUSIC);
                                int vol = Math.max(0, Math.min(max,
                                        Math.round(startVal + frac * max)));
                                am.setStreamVolume(
                                        android.media.AudioManager.STREAM_MUSIC, vol, 0);
                                showAdjOsd("音量 " + Math.round(vol * 100f / max) + "%");
                            }
                            return true;
                        }
                        break;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (adjusting) { adjusting = false; return true; }
                        break;
                }
                gd.onTouchEvent(ev);
                return true; // 网页不需要触摸，全部收下
            }
        });
    }

    /** 收藏 / 取消收藏指定频道，并同步到四级菜单。 */
    private void toggleFavorite(int index) {
        if (index < 0 || index >= channels.size()) return;
        Channel ch = channels.get(index);
        boolean fav = Favorites.toggle(this, ch.pid);
        panel.setFavorites(Favorites.all(this));
        Toast.makeText(this, (fav ? "已收藏 " : "已取消收藏 ") + ch.name,
                Toast.LENGTH_SHORT).show();
    }

    // ============================================================
    // 数字选台（遥控器数字键）
    // ============================================================

    private TextView buildDigitOsd() {
        float k = getResources().getDisplayMetrics().heightPixels / 1080f;
        TextView t = new TextView(this);
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 72 * k);
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setBackgroundColor(0xB3000000);
        t.setPadding((int) (24 * k), (int) (10 * k), (int) (24 * k), (int) (14 * k));
        t.setVisibility(View.GONE);
        return t;
    }

    private void pushDigit(int d) {
        if (panel.isOpen()) panel.close();
        ui.removeCallbacks(digitCommit);
        digitBuf = digitBuf < 0 ? d : digitBuf * 10 + d;
        if (digitBuf > 9999) {
            digitBuf = -1;
            digitOsd.setVisibility(View.GONE);
            return;
        }
        digitOsd.setText(String.valueOf(digitBuf));
        digitOsd.setVisibility(View.VISIBLE);
        ui.postDelayed(digitCommit, DIGIT_COMMIT_MS);
    }

    private void commitDigit() {
        ui.removeCallbacks(digitCommit);
        int no = digitBuf;
        digitBuf = -1;
        digitOsd.setVisibility(View.GONE);
        if (no <= 0) return;
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).no == no) {
                switchTo(i);
                return;
            }
        }
        Toast.makeText(this, "没有 " + no + " 号频道", Toast.LENGTH_SHORT).show();
    }

    private static boolean isDigitKey(int code) {
        return (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9)
                || (code >= KeyEvent.KEYCODE_NUMPAD_0 && code <= KeyEvent.KEYCODE_NUMPAD_9);
    }

    // ============================================================
    // 遥控器
    // ============================================================

    private static boolean isOkKey(int code) {
        return code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER
                || code == KeyEvent.KEYCODE_SPACE;
    }

    private void onOkShortPress() {
        if (panel.isOpen()) {
            panel.confirm();
        } else if (stuck || !overlay.isShowing()) {
            panel.open(currentIndex);
        }
    }

    private void onOkLongPress() {
        if (panel.isOpen()) {
            panel.longPressOk();
        } else if (!stuck) {
            toggleFavorite(currentIndex);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();

        // 频道搜索框聚焦时:返回清空退出、↓/OK 落到结果列,其余按键
        // (字母/数字/删除)交给输入框与输入法,不触发换台/选台。
        if (panel != null && panel.isOpen() && panel.isSearchFocused()) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                if (code == KeyEvent.KEYCODE_BACK) {
                    panel.exitSearch(true);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN || isOkKey(code)) {
                    panel.exitSearch(false);
                    return true;
                }
            } else if (e.getAction() == KeyEvent.ACTION_UP
                    && (code == KeyEvent.KEYCODE_BACK
                            || code == KeyEvent.KEYCODE_DPAD_DOWN
                            || isOkKey(code))) {
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
        if (e.getAction() == KeyEvent.ACTION_DOWN
                && code == KeyEvent.KEYCODE_SEARCH
                && panel != null && panel.isOpen()) {
            panel.enterSearch();
            return true;
        }

        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN: {
                    long now = SystemClock.uptimeMillis();
                    if (e.getRepeatCount() > 0 && now - lastZapAt < ZAP_THROTTLE_MS) {
                        return true;
                    }
                    lastZapAt = now;
                    int d = code == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1;
                    if (panel.isOpen()) {
                        panel.move(d);
                    } else {
                        stuck = false;
                        zap(d);
                    }
                    return true;
                }

                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                case KeyEvent.KEYCODE_SPACE: {
                    // 短按动作延迟到抬起时执行，这样长按收藏不会先误触发确认/开菜单。
                    if (e.getRepeatCount() == 0) {
                        okDownAt = SystemClock.uptimeMillis();
                        okLongHandled = false;
                    } else if (!okLongHandled && okDownAt > 0
                            && SystemClock.uptimeMillis() - okDownAt >= 450L) {
                        okLongHandled = true;
                        onOkLongPress();
                    }
                    return true;
                }

                case KeyEvent.KEYCODE_SETTINGS: {
                    // 设置键由应用消费，定位到第一级「设置」→ 外部源操作，
                    // 不能落到电视系统设置。
                    panel.openSettings();
                    return true;
                }

                case KeyEvent.KEYCODE_MENU: {
                    if (panel.isOpen()) panel.openSettings();
                    else panel.openReplay(currentIndex);
                    return true;
                }

                case KeyEvent.KEYCODE_MEDIA_REWIND: {
                    if (panel.isOpen()) panel.focusReplay();
                    else panel.openReplay(currentIndex);
                    return true;
                }

                case KeyEvent.KEYCODE_BACK: {
                    if (panel.isOpen()) {
                        panel.back();
                        return true;
                    }
                    long now = SystemClock.uptimeMillis();
                    if (now - lastBackAt < BACK_EXIT_MS) {
                        finish();
                    } else {
                        lastBackAt = now;
                        Toast.makeText(this, "再按一次退出",
                                Toast.LENGTH_SHORT).show();
                    }
                    return true;
                }

                case KeyEvent.KEYCODE_DPAD_LEFT: {
                    if (panel.isOpen()) panel.back();
                    return true;
                }

                case KeyEvent.KEYCODE_DPAD_RIGHT: {
                    if (panel.isOpen()) panel.right();
                    return true;
                }

                default: {
                    if (isDigitKey(code)) {
                        int d = code >= KeyEvent.KEYCODE_NUMPAD_0
                                && code <= KeyEvent.KEYCODE_NUMPAD_9
                                ? code - KeyEvent.KEYCODE_NUMPAD_0
                                : code - KeyEvent.KEYCODE_0;
                        pushDigit(d);
                        return true;
                    }
                }
            }
        } else if (e.getAction() == KeyEvent.ACTION_UP) {
            if (isDigitKey(code)) return true;
            if (isOkKey(code)) {
                boolean wasDown = okDownAt > 0;
                boolean longHandled = okLongHandled;
                okDownAt = 0L;
                okLongHandled = false;
                if (wasDown && !longHandled) onOkShortPress();
                return true;
            }
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                case KeyEvent.KEYCODE_SETTINGS:
                case KeyEvent.KEYCODE_MENU:
                case KeyEvent.KEYCODE_MEDIA_REWIND:
                case KeyEvent.KEYCODE_BACK:
                    return true;
            }
        }

        return super.dispatchKeyEvent(e);
    }

}
