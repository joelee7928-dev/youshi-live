package com.youshi.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 四级纵向菜单：第一级来源/功能，第二级分组，第三级频道/设置操作，
 * 第四级回看节目/外部源状态。列从左向右逐级展开。
 *
 * <p>每列只绘制可见行（虚拟化），内置源三千多频道也不会创建数千个 View。
 * 遥控器与触屏共用同一套选中路径：上下移动、右/OK 前进、左/返回后退。
 */
public final class ChannelPanel extends FrameLayout {

    public static final int ROOT_WEB = 0;
    public static final int ROOT_BUILTIN = 1;
    public static final int ROOT_EXTERNAL = 2;
    public static final int ROOT_ALL = 3;
    public static final int ROOT_FAVORITES = 4;
    public static final int ROOT_SETTINGS = 5;

    public static final int ACTION_ADD_EXTERNAL = 1;
    public static final int ACTION_MODIFY_EXTERNAL = 2;
    public static final int ACTION_DELETE_EXTERNAL = 3;
    public static final int ACTION_REFRESH_EXTERNAL = 4;
    public static final int ACTION_CHECK_UPDATE = 5;
    public static final int ACTION_TEST_BUILTIN = 6;
    public static final int ACTION_TEST_EXTERNAL = 7;
    public static final int ACTION_REFRESH_BUILTIN = 8;
    public static final int ACTION_CLEAN_INVALID_BUILTIN = 11;
    public static final int ACTION_CLEAN_INVALID_EXTERNAL = 12;
    public static final int ACTION_TOGGLE_MPV = 10;

    public static final int STATE_NOT_ADDED = 0;
    public static final int STATE_LOADING = 1;
    public static final int STATE_READY = 2;
    public static final int STATE_FAILED = 3;
    public static final int STATE_EMPTY = 4;

    private static final String[] ROOT_LABELS = {
            "央视网页直播", "内置源", "外部源", "全部频道", "收藏", "设置"
    };

    public interface Callback {
        void onConfirm(int index);
        void onReplay(int index, EpgManager.Program program, boolean live);
        void onToggleFavorite(int index);
        void onExternalPrompt();
        void onSettingsAction(int action);
    }

    public interface ProgramProvider {
        String nowPlaying(Channel channel);
        List<EpgManager.Program> programsOf(Channel channel);
    }

    /** 内置源/外部源加载状态，由 MainActivity 同步进来。 */
    public static final class SourceState {
        public final int status;
        public final int count;
        public final String message;
        public final String url;

        public SourceState(int status, int count, String message, String url) {
            this.status = status;
            this.count = count;
            this.message = message == null ? "" : message;
            this.url = url == null ? "" : url;
        }

        public static SourceState notAdded() {
            return new SourceState(STATE_NOT_ADDED, 0, "", "");
        }

        public static SourceState loading(int count, String url) {
            return new SourceState(STATE_LOADING, count, "", url);
        }
    }

    private static final int KIND_NORMAL = 0;
    private static final int KIND_STATE = 1;
    private static final int KIND_CHANNEL = 2;
    private static final int KIND_PROGRAM = 3;
    private static final int KIND_ACTION = 4;
    private static final int KIND_STATUS = 5;

    private static final class Item {
        final String title;
        final String subtitle;
        final int kind;
        final int channelIndex;
        final int action;
        final EpgManager.Program program;
        final boolean live;
        final boolean current;

        Item(String title, String subtitle, int kind) {
            this(title, subtitle, kind, -1, 0, null, false, false);
        }

        Item(String title, String subtitle, int kind, int channelIndex,
             int action, EpgManager.Program program, boolean live, boolean current) {
            this.title = title == null ? "" : title;
            this.subtitle = subtitle == null ? "" : subtitle;
            this.kind = kind;
            this.channelIndex = channelIndex;
            this.action = action;
            this.program = program;
            this.live = live;
            this.current = current;
        }

        String programKey() {
            if (program == null) return title;
            return program.startText + "|" + program.name + "|" + program.st;
        }
    }

    private final float k;
    private final int panelW;
    private final View scrim;
    private final LinearLayout panel;
    private final TextView[] headers = new TextView[4];
    private final VirtualColumn[] columns = new VirtualColumn[4];
    private final LinearLayout[] colLayouts = new LinearLayout[4];
    private final TextView footer;
    private final FrameLayout searchRow;
    private final EditText searchBox;
    private final TextView searchClear;
    private String query = "";
    private boolean searchFocused;

    @SuppressWarnings("unchecked")
    private final List<Item>[] lists = new List[4];
    private final int[] sel = new int[4];
    private int focusLevel = 2;
    private boolean opened;
    private int currentIndex = 0;

    private List<Channel> channels = Collections.emptyList();
    private Set<String> favorites = Collections.emptySet();
    private SourceState builtinState = SourceState.loading(0, "");
    private SourceState externalState = SourceState.notAdded();
    /** 外部 m3u 源是否使用 mpv 原生播放器。 */
    public boolean mpvEnabled = true;
    private Callback callback;
    private ProgramProvider provider;

    public ChannelPanel(Context ctx) {
        super(ctx);
        float byHeight = ctx.getResources().getDisplayMetrics().heightPixels / 1080f;
        float byWidth = ctx.getResources().getDisplayMetrics().widthPixels / 1920f;
        k = Math.max(0.52f, Math.min(1.12f, Math.min(byHeight, byWidth)));

        for (int i = 0; i < 4; i++) lists[i] = new ArrayList<>();

        setVisibility(GONE);
        setBackgroundColor(0x00000000);

        scrim = new View(ctx);
        scrim.setBackgroundColor(0xB4000000);
        scrim.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { close(); }
        });
        addView(scrim, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        panelW = (int) (ctx.getResources().getDisplayMetrics().widthPixels * 0.94f);
        panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xFF10131A);
        panel.setClickable(true);
        LayoutParams plp = new LayoutParams(panelW, LayoutParams.MATCH_PARENT);
        plp.gravity = Gravity.START;
        addView(panel, plp);

        // 频道搜索框:直接显示在当前激活菜单列的上方,随激活列切换对齐移动
        searchRow = new FrameLayout(ctx);
        searchRow.setBackgroundColor(0xFF0B0F16);
        searchBox = new EditText(ctx);
        searchBox.setHint("搜索频道（台名 / 分组 / 节目）…");
        searchBox.setSingleLine(true);
        searchBox.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchBox.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28 * k);
        searchBox.setTextColor(0xFFE8EDF5);
        searchBox.setHintTextColor(0xFF5A6476);
        searchBox.setPadding((int) (18 * k), (int) (6 * k),
                (int) (54 * k), (int) (6 * k));
        searchBox.setBackgroundColor(0xFF1B2230);
        searchBox.setFocusable(true);
        searchBox.setFocusableInTouchMode(true);
        searchBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence cs, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence cs, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                String q = e == null ? "" : e.toString().trim().toLowerCase();
                if (q.equals(query)) return;
                query = q;
                if (!query.isEmpty() && sel[0] == ROOT_SETTINGS) {
                    sel[0] = ROOT_ALL;
                    lists[0] = buildRoot();
                    lists[1] = buildLevel2();
                    sel[1] = 0;
                }
                lists[2] = buildLevel3();
                sel[2] = 0;
                rebuildLevel4(true);
                redraw();
            }
        });
        searchBox.setOnFocusChangeListener(new OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                searchFocused = has;
                redraw();
            }
        });
        searchRow.addView(searchBox, new FrameLayout.LayoutParams(
                400, LayoutParams.MATCH_PARENT));
        searchClear = new TextView(ctx);
        searchClear.setText("✕");
        searchClear.setTextColor(0xFF9DB2D6);
        searchClear.setGravity(Gravity.CENTER);
        searchClear.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28 * k);
        searchClear.setClickable(true);
        searchClear.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                searchBox.setText("");
                enterSearch();
            }
        });
        searchRow.addView(searchClear, new FrameLayout.LayoutParams(
                (int) (54 * k), LayoutParams.MATCH_PARENT));
        panel.addView(searchRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (68 * k)));

        LinearLayout content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.HORIZONTAL);
        panel.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        float[] weights = {1.02f, 1.22f, 1.72f, 1.62f};
        for (int level = 0; level < 4; level++) {
            LinearLayout col = new LinearLayout(ctx);
            colLayouts[level] = col;
            col.setOrientation(LinearLayout.VERTICAL);
            col.setBackgroundColor(level % 2 == 0 ? 0xFF121722 : 0xFF0E121B);

            TextView header = new TextView(ctx);
            header.setTextColor(0xFFFFFFFF);
            header.setTypeface(Typeface.DEFAULT_BOLD);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setSingleLine(true);
            header.setEllipsize(TextUtils.TruncateAt.END);
            header.setTextSize(TypedValue.COMPLEX_UNIT_PX, 33 * k);
            header.setPadding((int) (22 * k), 0, (int) (14 * k), 0);
            header.setBackgroundColor(level == 0 ? 0xFF1A6FE8 : 0xFF1B2230);
            headers[level] = header;
            col.addView(header, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, (int) (66 * k)));

            VirtualColumn vc = new VirtualColumn(ctx, level);
            columns[level] = vc;
            col.addView(vc, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

            content.addView(col, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, weights[level]));
        }

        footer = new TextView(ctx);
        footer.setTextColor(0xFF9DB2D6);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setSingleLine(true);
        footer.setEllipsize(TextUtils.TruncateAt.END);
        footer.setTextSize(TypedValue.COMPLEX_UNIT_PX, 25 * k);
        footer.setPadding((int) (22 * k), 0, (int) (22 * k), 0);
        footer.setBackgroundColor(0xFF0B0F16);
        panel.addView(footer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (52 * k)));

        rebuildAll(true, true);
    }

    // ===================== 对外接口 =====================

    public void setCallback(Callback c) { callback = c; }
    public void setProgramProvider(ProgramProvider p) { provider = p; }
    public boolean isOpen() { return opened; }

    public void setChannels(List<Channel> list, int current) {
        channels = list == null ? Collections.<Channel>emptyList() : list;
        currentIndex = clampCurrent(current);
        rebuildAll(opened, !opened);
    }

    public void setFavorites(Set<String> pids) {
        favorites = pids == null ? Collections.<String>emptySet()
                : new HashSet<>(pids);
        rebuildAll(true, false);
    }

    public void setSourceStates(SourceState builtin, SourceState external) {
        if (builtin != null) builtinState = builtin;
        if (external != null) externalState = external;
        rebuildAll(true, false);
    }

    public void refreshPrograms() {
        rebuildAll(true, false);
    }

    public void open(int current) {
        openAt(current, 2);
    }

    public void openReplay(int current) {
        openAt(current, 3);
    }

    public void openSettings() {
        boolean wasOpen = opened;
        opened = true;
        sel[0] = ROOT_SETTINGS;
        rebuildUpstream();
        focusLevel = 2;
        showPanel(!wasOpen);
        redraw();
    }

    public void focusReplay() {
        if (!opened) return;
        focusLevel = 3;
        redraw();
    }

    private void openAt(int current, int targetLevel) {
        boolean wasOpen = opened;
        opened = true;
        currentIndex = clampCurrent(current);
        Channel ch = currentChannel();
        sel[0] = ch == null ? ROOT_WEB
                : ch.isBuiltin() ? ROOT_BUILTIN
                : ch.isUserExternal() ? ROOT_EXTERNAL : ROOT_WEB;
        rebuildUpstream();
        focusLevel = Math.max(0, Math.min(3, targetLevel));
        showPanel(!wasOpen);
        redraw();
    }

    private void showPanel(boolean animate) {
        setVisibility(VISIBLE);
        if (animate) {
            panel.setTranslationX(-panelW);
            scrim.setAlpha(0f);
            panel.animate().translationX(0f).setDuration(200).start();
            scrim.animate().alpha(1f).setDuration(200).start();
        } else {
            panel.setTranslationX(0f);
            scrim.setAlpha(1f);
        }
        post(new Runnable() {
            @Override public void run() {
                for (VirtualColumn c : columns) c.ensureVisible();
            }
        });
    }

    // ===================== 频道搜索 =====================

    public boolean isSearchFocused() { return searchFocused; }

    /** 焦点进搜索框并弹出输入法(遥控器↑到顶/搜索键/触摸点击)。 */
    public void enterSearch() {
        if (!opened) return;
        searchBox.requestFocus();
        searchBox.setSelection(searchBox.getText().length());
        InputMethodManager imm = (InputMethodManager) getContext()
                .getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(searchBox,
                InputMethodManager.SHOW_IMPLICIT);
    }

    /**
     * 退出搜索:clear=true 清空关键词恢复完整列表(返回键);
     * clear=false 保留过滤结果,焦点落到频道列(↓/OK)。
     */
    public void exitSearch(boolean clear) {
        if (clear && searchBox.getText().length() > 0) searchBox.setText("");
        searchBox.clearFocus();
        InputMethodManager imm = (InputMethodManager) getContext()
                .getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(
                searchBox.getWindowToken(), 0);
        if (!clear) focusLevel = 2;
        redraw();
    }

    /** 搜索框与清空钮对齐到当前激活菜单列的正上方。 */
    private void positionSearch() {
        LinearLayout col = colLayouts[focusLevel];
        int left, width;
        if (col != null && col.getWidth() > 0) {
            left = col.getLeft();
            width = col.getWidth();
        } else {
            float[] w = {1.02f, 1.22f, 1.72f, 1.62f};
            float total = 0f, before = 0f;
            for (int i = 0; i < 4; i++) {
                total += w[i];
                if (i < focusLevel) before += w[i];
            }
            left = (int) (panelW * before / total);
            width = (int) (panelW * w[focusLevel] / total);
        }
        int margin = (int) (10 * k);
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) searchBox.getLayoutParams();
        lp.leftMargin = left + margin;
        lp.width = Math.max((int) (180 * k), width - margin * 2);
        lp.topMargin = (int) (8 * k);
        lp.bottomMargin = (int) (8 * k);
        searchBox.setLayoutParams(lp);
        FrameLayout.LayoutParams clp =
                (FrameLayout.LayoutParams) searchClear.getLayoutParams();
        clp.leftMargin = left + width - margin - (int) (54 * k);
        searchClear.setLayoutParams(clp);
        searchClear.setVisibility(query.isEmpty() ? GONE : VISIBLE);
        searchBox.setBackgroundColor(searchFocused ? 0xFF27415F : 0xFF1B2230);
    }

    public void close() {
        if (!opened) return;
        if (searchFocused || !query.isEmpty()) exitSearch(true);
        opened = false;
        panel.animate().translationX(-panelW).setDuration(170)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        if (!opened) setVisibility(GONE);
                    }
                }).start();
        scrim.animate().alpha(0f).setDuration(170).start();
    }

    // ===================== 遥控器 =====================

    public void move(int delta) {
        if (!opened || delta == 0) return;
        List<Item> list = lists[focusLevel];
        if (list.isEmpty()) return;
        if (delta < 0 && sel[focusLevel] == 0 && focusLevel < 3) {
            enterSearch();
            return;
        }
        int next = ((sel[focusLevel] + delta) % list.size() + list.size()) % list.size();
        if (next == sel[focusLevel]) return;
        sel[focusLevel] = next;
        if (focusLevel == 0) rebuildUpstream();
        else if (focusLevel == 1) rebuildDownstreamFromGroup();
        else if (focusLevel == 2) rebuildLevel4(true);
        redraw();
    }

    public void right() {
        if (!opened) return;
        if (focusLevel == 0 && sel[0] == ROOT_EXTERNAL
                && externalState.status == STATE_NOT_ADDED) {
            promptExternal();
            return;
        }
        if (focusLevel < 3) {
            focusLevel++;
            redraw();
        }
    }

    /** 左键/返回：先退一级，第一级再关闭。 */
    public boolean back() {
        if (!opened) return false;
        if (focusLevel > 0) {
            focusLevel--;
            redraw();
        } else {
            close();
        }
        return true;
    }

    public void confirm() {
        if (!opened) return;
        Item item = selectedItem(focusLevel);
        if (item == null) return;
        if (focusLevel == 0) {
            if (sel[0] == ROOT_EXTERNAL
                    && externalState.status == STATE_NOT_ADDED) {
                promptExternal();
            } else {
                focusLevel = 1;
                redraw();
            }
            return;
        }
        if (focusLevel == 1) {
            if (sel[0] == ROOT_EXTERNAL
                    && externalState.status == STATE_NOT_ADDED) {
                promptExternal();
            } else {
                focusLevel = 2;
                redraw();
            }
            return;
        }
        if (focusLevel == 2) {
            activateLevel3(item);
            return;
        }
        activateLevel4(item);
    }

    /** 长按 OK：只对第三级聚焦频道生效。 */
    public boolean longPressOk() {
        if (!opened || focusLevel != 2) return false;
        Item item = selectedItem(2);
        if (item == null || item.kind != KIND_CHANNEL) return false;
        if (callback != null) callback.onToggleFavorite(item.channelIndex);
        return true;
    }

    private void activateLevel3(Item item) {
        if (item.kind == KIND_CHANNEL) {
            int idx = item.channelIndex;
            close();
            if (callback != null) callback.onConfirm(idx);
        } else if (item.kind == KIND_ACTION) {
            int action = item.action;
            // 测活/刷新/清理是只读诊断动作，不关闭面板，方便用户看到结果后继续操作
            if (action != ACTION_REFRESH_EXTERNAL
                    && action != ACTION_REFRESH_BUILTIN
                    && action != ACTION_TEST_EXTERNAL
                    && action != ACTION_TEST_BUILTIN
                    && action != ACTION_CLEAN_INVALID_BUILTIN
                    && action != ACTION_CLEAN_INVALID_EXTERNAL) close();
            if (callback != null) callback.onSettingsAction(action);
            redraw();
        } else if (sel[0] == ROOT_EXTERNAL
                && externalState.status == STATE_NOT_ADDED) {
            promptExternal();
        }
    }

    private void activateLevel4(Item item) {
        if (item.kind == KIND_PROGRAM) {
            Item ch = selectedItem(2);
            if (ch == null || ch.kind != KIND_CHANNEL) return;
            int idx = ch.channelIndex;
            EpgManager.Program program = item.program;
            boolean live = item.live;
            close();
            if (callback != null) callback.onReplay(idx, program, live);
        }
    }

    private void promptExternal() {
        if (callback != null) callback.onExternalPrompt();
        else Toast.makeText(getContext(), "请在设置里添加外部源",
                Toast.LENGTH_SHORT).show();
    }

    // ===================== 触屏 =====================

    private void onColumnTap(int level, int index) {
        if (!opened || index < 0 || index >= lists[level].size()) return;
        boolean same = sel[level] == index && focusLevel == level;
        sel[level] = index;
        focusLevel = level;
        if (level == 0) {
            rebuildUpstream();
            if (sel[0] == ROOT_EXTERNAL
                    && externalState.status == STATE_NOT_ADDED) {
                promptExternal();
            } else if (same) {
                focusLevel = 1;
            }
            redraw();
        } else if (level == 1) {
            rebuildDownstreamFromGroup();
            if (sel[0] == ROOT_EXTERNAL
                    && externalState.status == STATE_NOT_ADDED) {
                promptExternal();
            } else if (same) {
                focusLevel = 2;
            }
            redraw();
        } else if (level == 2) {
            rebuildLevel4(true);
            redraw();
            activateLevel3(lists[2].get(index));
        } else {
            redraw();
            activateLevel4(lists[3].get(index));
        }
    }

    private void onColumnLongPress(int level, int index) {
        if (!opened || level != 2 || index < 0 || index >= lists[2].size()) return;
        Item item = lists[2].get(index);
        if (item.kind != KIND_CHANNEL) return;
        sel[2] = index;
        focusLevel = 2;
        rebuildLevel4(true);
        redraw();
        if (callback != null) callback.onToggleFavorite(item.channelIndex);
    }

    // ===================== 数据构建 =====================

    private void rebuildUpstream() {
        lists[0] = buildRoot();
        sel[0] = clampIndex(sel[0], lists[0].size());
        lists[1] = buildLevel2();
        sel[1] = chooseGroupForCurrentOrFirst();
        rebuildDownstreamFromGroup();
    }

    private void rebuildDownstreamFromGroup() {
        lists[2] = buildLevel3();
        sel[2] = chooseChannelForCurrentOrFirst();
        rebuildLevel4(true);
        updateHeadersAndFooter();
    }

    private void rebuildLevel4(boolean chooseLive) {
        String oldKey = null;
        Item old = selectedItem(3);
        if (old != null) oldKey = old.programKey();
        lists[3] = buildLevel4();
        if (chooseLive) {
            sel[3] = chooseLiveOrLast();
        } else {
            sel[3] = findProgram(oldKey);
            if (sel[3] < 0) sel[3] = chooseLiveOrLast();
        }
        updateHeadersAndFooter();
    }

    /**
     * 数据刷新时尽量保留原路径；未打开时按当前频道定位。
     */
    private void rebuildAll(boolean preservePath, boolean preferCurrent) {
        String oldGroup = null;
        String oldPid = null;
        int oldAction = 0;
        String oldProgram = null;
        if (preservePath) {
            Item g = selectedItem(1);
            if (g != null) oldGroup = g.title;
            Item c = selectedItem(2);
            if (c != null) {
                oldAction = c.action;
                if (c.channelIndex >= 0 && c.channelIndex < channels.size()) {
                    oldPid = channels.get(c.channelIndex).pid;
                }
            }
            Item p = selectedItem(3);
            if (p != null) oldProgram = p.programKey();
        }

        lists[0] = buildRoot();
        sel[0] = clampIndex(sel[0], lists[0].size());
        lists[1] = buildLevel2();
        if (preferCurrent) {
            sel[1] = chooseGroupForCurrentOrFirst();
        } else {
            sel[1] = findTitle(lists[1], oldGroup);
            if (sel[1] < 0) sel[1] = chooseGroupForCurrentOrFirst();
        }

        lists[2] = buildLevel3();
        if (preferCurrent) {
            sel[2] = chooseChannelForCurrentOrFirst();
        } else {
            sel[2] = findChannelOrAction(oldPid, oldAction);
            if (sel[2] < 0) sel[2] = chooseChannelForCurrentOrFirst();
        }

        lists[3] = buildLevel4();
        sel[3] = findProgram(oldProgram);
        if (sel[3] < 0) sel[3] = chooseLiveOrLast();
        updateHeadersAndFooter();
        redraw();
    }

    private List<Item> buildRoot() {
        List<Item> out = new ArrayList<>();
        out.add(new Item(ROOT_LABELS[0], countSource(Channel.SOURCE_WEB) + " 个频道",
                KIND_NORMAL));
        out.add(new Item(ROOT_LABELS[1], stateSubtitle(builtinState, true),
                KIND_NORMAL));
        out.add(new Item(ROOT_LABELS[2], stateSubtitle(externalState, false),
                KIND_NORMAL));
        out.add(new Item(ROOT_LABELS[3], channels.size() + " 个频道", KIND_NORMAL));
        out.add(new Item(ROOT_LABELS[4], favoriteChannels().size() + " 个频道",
                KIND_NORMAL));
        out.add(new Item(ROOT_LABELS[5],
                (externalState.status == STATE_NOT_ADDED ? "添加外部源" : "外部源管理")
                        + " · 应用更新",
                KIND_NORMAL));
        return out;
    }

    private List<Item> buildLevel2() {
        List<Item> out = new ArrayList<>();
        switch (sel[0]) {
            case ROOT_WEB:
                addGroup(out, "央视", countWebGroup("央视"));
                addGroup(out, "卫视", countWebGroup("卫视"));
                break;
            case ROOT_BUILTIN:
                addSourceGroups(out, Channel.SOURCE_BUILTIN, builtinState, true);
                break;
            case ROOT_EXTERNAL:
                addSourceGroups(out, Channel.SOURCE_EXTERNAL, externalState, false);
                break;
            case ROOT_ALL: {
                Map<String, Integer> counts = new LinkedHashMap<>();
                counts.put("央视", 0);
                counts.put("卫视", 0);
                for (Channel ch : channels) {
                    Integer n = counts.get(ch.group);
                    counts.put(ch.group, n == null ? 1 : n + 1);
                }
                for (Map.Entry<String, Integer> e : counts.entrySet()) {
                    if (e.getValue() > 0) addGroup(out, e.getKey(), e.getValue());
                }
                if (out.isEmpty()) out.add(new Item("暂无频道", "", KIND_STATE));
                break;
            }
            case ROOT_FAVORITES: {
                int web = 0, builtin = 0, external = 0;
                for (Channel ch : favoriteChannels()) {
                    if (ch.isWeb()) web++;
                    else if (ch.isBuiltin()) builtin++;
                    else external++;
                }
                if (web > 0) addGroup(out, "央视网页直播", web);
                if (builtin > 0) addGroup(out, "内置源", builtin);
                if (external > 0) addGroup(out, "外部源", external);
                if (out.isEmpty()) {
                    out.add(new Item("暂无收藏", "长按 OK 收藏频道", KIND_STATE));
                }
                break;
            }
            case ROOT_SETTINGS:
                out.add(new Item("内置源",
                        stateSubtitle(builtinState, true),
                        KIND_NORMAL));
                out.add(new Item("外部源",
                        externalState.status == STATE_NOT_ADDED
                                ? "未添加" : stateSubtitle(externalState, false),
                        KIND_NORMAL));
                out.add(new Item("应用更新", "检查新版本", KIND_NORMAL));
                out.add(new Item("播放内核", mpvEnabled ? "mpv 原生" : "WebView", KIND_NORMAL));
                break;
            default:
                out.add(new Item("暂无分组", "", KIND_STATE));
        }
        return out;
    }

    private void addSourceGroups(List<Item> out, int source,
                                 SourceState state, boolean builtin) {
        Map<String, Integer> counts = groupCounts(source);
        if (!counts.isEmpty()) {
            for (Map.Entry<String, Integer> e : counts.entrySet()) {
                addGroup(out, e.getKey(), e.getValue());
            }
            return;
        }
        String label = builtin ? "内置源" : "外部源";
        if (state.status == STATE_NOT_ADDED) {
            out.add(new Item("请在设置里添加外部源", "", KIND_STATE));
        } else if (state.status == STATE_LOADING) {
            out.add(new Item("正在加载" + label + "…", "", KIND_STATE));
        } else if (state.status == STATE_FAILED) {
            out.add(new Item(label + "加载失败", state.message, KIND_STATE));
        } else {
            out.add(new Item(label + "暂无频道", state.message, KIND_STATE));
        }
    }

    private List<Item> buildLevel3() {
        List<Item> out = new ArrayList<>();
        if (sel[0] == ROOT_SETTINGS) {
            if (sel[1] == 2) {
                out.add(new Item("检查更新", "直连 / 第三方加速可选",
                        KIND_ACTION, -1, ACTION_CHECK_UPDATE, null, false, false));
            } else if (sel[1] == 3) {
                out.add(new Item(mpvEnabled ? "切换到 WebView 播放" : "切换到 mpv 原生播放",
                        "仅影响外部 m3u 直播源",
                        KIND_ACTION, -1, ACTION_TOGGLE_MPV, null, false, false));
            } else if (sel[1] == 1) {
                // 外部源管理
                if (externalState.status == STATE_NOT_ADDED) {
                    out.add(new Item("添加外部源", "填写 m3u 直播源地址",
                            KIND_ACTION, -1, ACTION_ADD_EXTERNAL, null, false, false));
                } else {
                    out.add(new Item("修改外部源", externalState.url,
                            KIND_ACTION, -1, ACTION_MODIFY_EXTERNAL, null, false, false));
                    out.add(new Item("删除外部源", "清除地址和外部频道",
                            KIND_ACTION, -1, ACTION_DELETE_EXTERNAL, null, false, false));
                    out.add(new Item("刷新外部源",
                            externalState.status == STATE_LOADING ? "正在加载…" : "重新拉取播放列表",
                            KIND_ACTION, -1, ACTION_REFRESH_EXTERNAL, null, false, false));
                    out.add(new Item("测试外部源",
                            externalState.status == STATE_LOADING ? "测试中…" : "测试源连通性",
                            KIND_ACTION, -1, ACTION_TEST_EXTERNAL, null, false, false));
                    out.add(new Item("清理失效源",
                            "逐个测试并移除连不通的外部频道",
                            KIND_ACTION, -1, ACTION_CLEAN_INVALID_EXTERNAL, null, false, false));
                }
            } else {
                // sel[1] == 0 内置源管理
                out.add(new Item("测试内置源",
                        builtinState.status == STATE_LOADING ? "测试中…" : "测试源连通性",
                        KIND_ACTION, -1, ACTION_TEST_BUILTIN, null, false, false));
                out.add(new Item("刷新内置源",
                        builtinState.status == STATE_LOADING ? "正在加载…" : "重新拉取播放列表",
                        KIND_ACTION, -1, ACTION_REFRESH_BUILTIN, null, false, false));
                out.add(new Item("清理失效源",
                        "逐个测试并移除连不通的内置频道",
                        KIND_ACTION, -1, ACTION_CLEAN_INVALID_BUILTIN, null, false, false));
            }
            return out;
        }

        Item groupItem = selectedItem(1);
        String group = groupItem == null ? "" : groupItem.title;
        for (int i = 0; i < channels.size(); i++) {
            Channel ch = channels.get(i);
            if (!query.isEmpty()) {
                // 搜索作用于当前一级来源下的全部频道(跨分组),结果列呈现
                if (!channelInRootScope(ch) || !matchesQuery(ch)) continue;
            } else if (!channelInCurrentPath(ch, group)) continue;
            out.add(channelItem(ch, i));
        }
        if (out.isEmpty()) {
            String title;
            String sub = "";
            if (!query.isEmpty()) {
                title = "没有匹配「" + query + "」的频道";
            } else
            if (sel[0] == ROOT_EXTERNAL
                    && externalState.status == STATE_NOT_ADDED) {
                title = "请在设置里添加外部源";
            } else if (sel[0] == ROOT_FAVORITES) {
                title = "暂无收藏";
                sub = "长按 OK 收藏频道";
            } else if (sel[0] == ROOT_BUILTIN
                    && builtinState.status == STATE_LOADING) {
                title = "正在加载内置源…";
            } else if (sel[0] == ROOT_EXTERNAL
                    && externalState.status == STATE_LOADING) {
                title = "正在加载外部源…";
            } else if (sel[0] == ROOT_BUILTIN
                    && builtinState.status == STATE_FAILED) {
                title = "内置源加载失败";
                sub = builtinState.message;
            } else if (sel[0] == ROOT_EXTERNAL
                    && externalState.status == STATE_FAILED) {
                title = "外部源加载失败";
                sub = externalState.message;
            } else {
                title = "暂无频道";
            }
            out.add(new Item(title, sub, KIND_STATE));
        }
        return out;
    }

    private boolean channelInCurrentPath(Channel ch, String group) {
        switch (sel[0]) {
            case ROOT_WEB:
                return ch.isWeb() && ch.group.equals(group);
            case ROOT_BUILTIN:
                return ch.isBuiltin() && ch.group.equals(group);
            case ROOT_EXTERNAL:
                return ch.isUserExternal() && ch.group.equals(group);
            case ROOT_ALL:
                return ch.group.equals(group);
            case ROOT_FAVORITES:
                return favorites.contains(ch.pid)
                        && ch.sourceLabel().equals(group);
            default:
                return false;
        }
    }

    private boolean channelInRootScope(Channel ch) {
        switch (sel[0]) {
            case ROOT_WEB: return ch.isWeb();
            case ROOT_BUILTIN: return ch.isBuiltin();
            case ROOT_EXTERNAL: return ch.isUserExternal();
            case ROOT_FAVORITES: return favorites.contains(ch.pid);
            default: return true;
        }
    }

    private boolean matchesQuery(Channel ch) {
        if (ch.name.toLowerCase().contains(query)
                || ch.shortName().toLowerCase().contains(query)
                || ch.group.toLowerCase().contains(query)) return true;
        if (ch.isWeb() && provider != null) {
            String now = provider.nowPlaying(ch);
            return now != null && now.toLowerCase().contains(query);
        }
        return false;
    }

    private Item channelItem(Channel ch, int index) {
        boolean fav = favorites.contains(ch.pid);
        String display = ch.isWeb() ? ch.shortName() : ch.name;
        String title = ch.no + "  " + (fav ? "★ " : "☆ ") + display;
        StringBuilder sub = new StringBuilder();
        if (index == currentIndex) sub.append("正在播放 · ");
        if (sel[0] == ROOT_ALL || sel[0] == ROOT_FAVORITES) {
            sub.append(ch.sourceLabel()).append(" · ");
        }
        sub.append(ch.group);
        if (ch.isWeb()) {
            String now = provider == null ? "" : provider.nowPlaying(ch);
            if (now != null && !now.isEmpty()) sub.append(" · ").append(now);
            else if (!ch.subName().isEmpty()) sub.append(" · ").append(ch.subName());
        }
        return new Item(title, sub.toString(), KIND_CHANNEL, index, 0,
                null, false, index == currentIndex);
    }

    private List<Item> buildLevel4() {
        List<Item> out = new ArrayList<>();
        if (sel[0] == ROOT_SETTINGS) {
            if (sel[1] == 1) {
                out.add(new Item("当前版本", "优视直播电视版", KIND_STATUS));
                out.add(new Item("更新方式", "发现新版后弹窗选择下载线路",
                        KIND_STATUS));
                return out;
            }
            out.add(new Item("当前状态", externalStatusText(), KIND_STATUS));
            out.add(new Item("外部源地址",
                    externalState.status == STATE_NOT_ADDED
                            ? "未添加" : externalState.url,
                    KIND_STATUS));
            if (externalState.status == STATE_READY
                    || externalState.status == STATE_EMPTY
                    || externalState.count > 0) {
                out.add(new Item("频道数量", externalState.count + " 个频道",
                        KIND_STATUS));
            }
            if (!externalState.message.isEmpty()
                    && externalState.status == STATE_FAILED) {
                out.add(new Item("失败原因", externalState.message, KIND_STATUS));
            }
            return out;
        }

        Item chItem = selectedItem(2);
        if (chItem == null || chItem.kind != KIND_CHANNEL
                || chItem.channelIndex < 0
                || chItem.channelIndex >= channels.size()) {
            out.add(new Item("暂无回看", "先选择频道", KIND_STATE));
            return out;
        }
        Channel ch = channels.get(chItem.channelIndex);
        if (!ch.isWeb() || ch.cctvSlug == null) {
            // 回看走央视网时移，只有央视频道有对应源；卫视网页节目单无回放入口。
            out.add(new Item("该频道暂不支持回看",
                    ch.sourceLabel() + " · " + ch.name, KIND_STATE));
            return out;
        }

        List<EpgManager.Program> programs = provider == null
                ? Collections.<EpgManager.Program>emptyList()
                : provider.programsOf(ch);
        long now = System.currentTimeMillis() / 1000L;
        if (programs != null) {
            for (EpgManager.Program p : programs) {
                if (p.st > now) continue; // 只列已播和正在播
                boolean live = p.st > 0 && p.st <= now && (p.et == 0 || now < p.et);
                String title = (p.startText == null ? "" : p.startText)
                        + "  " + p.name;
                out.add(new Item(title, live ? "直播中 · OK 返回直播" : "OK 回看",
                        KIND_PROGRAM, chItem.channelIndex, 0, p, live, false));
            }
        }
        if (out.isEmpty()) {
            out.add(new Item("节目单加载中…", "稍后再打开回看列表", KIND_STATE));
        }
        return out;
    }

    private String externalStatusText() {
        switch (externalState.status) {
            case STATE_NOT_ADDED: return "未添加";
            case STATE_LOADING:
                return externalState.count > 0
                        ? "正在刷新（现有 " + externalState.count + " 个频道）"
                        : "正在加载…";
            case STATE_READY: return "已加载 " + externalState.count + " 个频道";
            case STATE_FAILED:
                return externalState.count > 0
                        ? "刷新失败（保留 " + externalState.count + " 个频道）"
                        : "加载失败";
            case STATE_EMPTY: return "暂无频道";
            default: return "";
        }
    }

    private String stateSubtitle(SourceState state, boolean builtin) {
        switch (state.status) {
            case STATE_NOT_ADDED:
                return builtin ? "未加载" : "未添加";
            case STATE_LOADING:
                if (!state.message.isEmpty()) return state.message;
                return state.count > 0 ? "刷新中 · " + state.count + " 个频道"
                        : "加载中…";
            case STATE_READY:
                return state.count + " 个频道";
            case STATE_FAILED:
                return state.count > 0 ? "刷新失败 · " + state.count + " 个频道"
                        : "加载失败";
            case STATE_EMPTY:
                return "暂无频道";
            default:
                return "";
        }
    }

    // ===================== 选择定位 =====================

    private int chooseGroupForCurrentOrFirst() {
        Channel ch = currentChannel();
        if (ch != null) {
            String wanted = null;
            if (sel[0] == ROOT_WEB && ch.isWeb()) wanted = ch.group;
            else if (sel[0] == ROOT_BUILTIN && ch.isBuiltin()) wanted = ch.group;
            else if (sel[0] == ROOT_EXTERNAL && ch.isUserExternal()) wanted = ch.group;
            else if (sel[0] == ROOT_ALL) wanted = ch.group;
            else if (sel[0] == ROOT_FAVORITES && favorites.contains(ch.pid)) {
                wanted = ch.sourceLabel();
            }
            int idx = findTitle(lists[1], wanted);
            if (idx >= 0) return idx;
        }
        return lists[1].isEmpty() ? 0 : 0;
    }

    private int chooseChannelForCurrentOrFirst() {
        for (int i = 0; i < lists[2].size(); i++) {
            if (lists[2].get(i).channelIndex == currentIndex) return i;
        }
        return 0;
    }

    private int chooseLiveOrLast() {
        for (int i = 0; i < lists[3].size(); i++) {
            if (lists[3].get(i).live) return i;
        }
        return Math.max(0, lists[3].size() - 1);
    }

    private int findTitle(List<Item> list, String title) {
        if (title == null) return -1;
        for (int i = 0; i < list.size(); i++) {
            if (title.equals(list.get(i).title)) return i;
        }
        return -1;
    }

    private int findChannelOrAction(String pid, int action) {
        for (int i = 0; i < lists[2].size(); i++) {
            Item item = lists[2].get(i);
            if (action != 0 && item.action == action) return i;
            if (pid != null && item.channelIndex >= 0
                    && item.channelIndex < channels.size()
                    && pid.equals(channels.get(item.channelIndex).pid)) return i;
        }
        return -1;
    }

    private int findProgram(String key) {
        if (key == null) return -1;
        for (int i = 0; i < lists[3].size(); i++) {
            if (key.equals(lists[3].get(i).programKey())) return i;
        }
        return -1;
    }

    private Item selectedItem(int level) {
        if (level < 0 || level >= 4 || lists[level].isEmpty()) return null;
        int idx = clampIndex(sel[level], lists[level].size());
        sel[level] = idx;
        return lists[level].get(idx);
    }

    private Channel currentChannel() {
        if (channels.isEmpty()) return null;
        return channels.get(clampCurrent(currentIndex));
    }

    private int clampCurrent(int index) {
        if (channels.isEmpty()) return 0;
        return Math.max(0, Math.min(channels.size() - 1, index));
    }

    private static int clampIndex(int index, int size) {
        if (size <= 0) return 0;
        return Math.max(0, Math.min(size - 1, index));
    }

    private int countSource(int source) {
        int n = 0;
        for (Channel ch : channels) if (ch.source == source) n++;
        return n;
    }

    private int countWebGroup(String group) {
        int n = 0;
        for (Channel ch : channels) {
            if (ch.isWeb() && group.equals(ch.group)) n++;
        }
        return n;
    }

    private Map<String, Integer> groupCounts(int source) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Channel ch : channels) {
            if (ch.source != source) continue;
            Integer n = counts.get(ch.group);
            counts.put(ch.group, n == null ? 1 : n + 1);
        }
        return counts;
    }

    private List<Channel> favoriteChannels() {
        List<Channel> out = new ArrayList<>();
        for (Channel ch : channels) {
            if (favorites.contains(ch.pid)) out.add(ch);
        }
        return out;
    }

    private void addGroup(List<Item> out, String title, int count) {
        out.add(new Item(title, count + " 个频道", KIND_NORMAL));
    }

    private void updateHeadersAndFooter() {
        headers[0].setText("一级菜单");
        headers[1].setText(sel[0] == ROOT_SETTINGS ? "设置"
                : sel[0] == ROOT_FAVORITES ? "来源" : "分组");
        headers[2].setText(sel[0] == ROOT_SETTINGS ? "操作"
                : !query.isEmpty() ? "搜索结果" : "频道");
        headers[3].setText(sel[0] == ROOT_SETTINGS ? "状态" : "回看");

        String status = "";
        if (sel[0] == ROOT_BUILTIN) {
            status = "内置源：" + stateSubtitle(builtinState, true);
            if (builtinState.status == STATE_FAILED
                    && !builtinState.message.isEmpty()) {
                status += "（" + builtinState.message + "）";
            }
        } else if (sel[0] == ROOT_EXTERNAL) {
            status = externalState.status == STATE_NOT_ADDED
                    ? "请在设置里添加外部源"
                    : "外部源：" + stateSubtitle(externalState, false);
            if (externalState.status == STATE_FAILED
                    && !externalState.message.isEmpty()) {
                status += "（" + externalState.message + "）";
            }
        } else if (sel[0] == ROOT_SETTINGS) {
            status = sel[1] == 1 ? "应用更新：手动检查或等待自动提示"
                    : "外部源：" + externalStatusText();
        }
        footer.setText((status.isEmpty() ? "" : status + "   ·   ")
                + (!query.isEmpty()
                        ? "搜索「" + query + "」共 " + countSearchResults()
                                + " 个频道   ·   "
                        : "")
                + "↑↓ 选择（到顶再按↑搜索）   ← 返回   →/OK 展开或确认   长按 OK 收藏");
    }

    private int countSearchResults() {
        int n = 0;
        for (Item it : lists[2]) if (it.kind == KIND_CHANNEL) n++;
        return n;
    }

    private void redraw() {
        positionSearch();
        for (int i = 0; i < 4; i++) {
            headers[i].setBackgroundColor(i == focusLevel ? 0xFF1A6FE8 : 0xFF1B2230);
            columns[i].ensureVisible();
            columns[i].invalidate();
        }
        footer.invalidate();
    }

    // ===================== 虚拟化列 =====================

    private final class VirtualColumn extends View {
        private final int level;
        private int offset = 0;
        private float scrollAccum = 0f;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final GestureDetector detector;

        VirtualColumn(Context ctx, final int level) {
            super(ctx);
            this.level = level;
            setClickable(true);
            setLongClickable(true);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(Math.max(1f, 2.5f * k));
            titlePaint.setTextSize(34 * k);
            subPaint.setTextSize(23 * k);
            detector = new GestureDetector(ctx,
                    new GestureDetector.SimpleOnGestureListener() {
                        @Override public boolean onDown(MotionEvent e) {
                            return true;
                        }

                        @Override public boolean onSingleTapUp(MotionEvent e) {
                            int idx = rowAt(e.getY());
                            if (idx >= 0) onColumnTap(level, idx);
                            return true;
                        }

                        @Override public void onLongPress(MotionEvent e) {
                            int idx = rowAt(e.getY());
                            if (idx >= 0) onColumnLongPress(level, idx);
                        }

                        @Override public boolean onScroll(MotionEvent e1,
                                                          MotionEvent e2,
                                                          float distanceX,
                                                          float distanceY) {
                            scrollAccum += distanceY;
                            float rh = rowHeight();
                            while (scrollAccum >= rh) {
                                offset++;
                                scrollAccum -= rh;
                            }
                            while (scrollAccum <= -rh) {
                                offset--;
                                scrollAccum += rh;
                            }
                            clampOffset();
                            invalidate();
                            return true;
                        }
                    });
        }

        private float rowHeight() {
            return Math.max(46f, 80f * k);
        }

        private int visibleRows() {
            return Math.max(1, (int) (getHeight() / rowHeight()));
        }

        void ensureVisible() {
            if (getHeight() <= 0) return;
            int selected = sel[level];
            int visible = visibleRows();
            if (selected < offset) offset = selected;
            else if (selected >= offset + visible) {
                offset = selected - visible + 1;
            }
            clampOffset();
        }

        private void clampOffset() {
            int max = Math.max(0, lists[level].size() - visibleRows());
            offset = Math.max(0, Math.min(max, offset));
        }

        private int rowAt(float y) {
            int idx = offset + (int) (y / rowHeight());
            return idx >= 0 && idx < lists[level].size() ? idx : -1;
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            ensureVisible();
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_UP
                    || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                scrollAccum = 0f;
            }
            return detector.onTouchEvent(event) || super.onTouchEvent(event);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            bgPaint.setColor(level % 2 == 0 ? 0xFF121722 : 0xFF0E121B);
            canvas.drawRect(0, 0, w, h, bgPaint);

            // 列分隔线
            barPaint.setColor(0xFF262E3E);
            canvas.drawRect(w - Math.max(1f, k), 0, w, h, barPaint);

            List<Item> list = lists[level];
            if (list.isEmpty()) return;
            // 不在绘制时 ensureVisible，否则触摸滚动会被选中行立刻拉回。
            clampOffset();

            float rh = rowHeight();
            int visible = visibleRows() + 1;
            int end = Math.min(list.size(), offset + visible);
            for (int i = offset; i < end; i++) {
                Item item = list.get(i);
                float top = (i - offset) * rh;
                boolean selected = i == sel[level];
                RectF rect = new RectF(8 * k, top + 4 * k,
                        w - 14 * k, top + rh - 4 * k);
                if (selected) {
                    rowPaint.setColor(level == focusLevel ? 0xFF1A6FE8
                            : level < focusLevel ? 0xFF27415F : 0xFF1D2738);
                    canvas.drawRoundRect(rect, 10 * k, 10 * k, rowPaint);
                    if (level == focusLevel) {
                        strokePaint.setColor(0xFF8FC2FF);
                        canvas.drawRoundRect(rect, 10 * k, 10 * k, strokePaint);
                    }
                }
                if (item.current) {
                    barPaint.setColor(0xFF35D07F);
                    canvas.drawRoundRect(new RectF(rect.left, rect.top + 8 * k,
                            rect.left + Math.max(3f, 5 * k), rect.bottom - 8 * k),
                            3 * k, 3 * k, barPaint);
                }

                float textX = rect.left + 18 * k;
                float textW = rect.width() - 52 * k;
                titlePaint.setTypeface(selected ? Typeface.DEFAULT_BOLD
                        : Typeface.DEFAULT);
                titlePaint.setColor(item.kind == KIND_STATE && !selected
                        ? 0xFF8A94A6 : 0xFFF2F5FA);
                String title = ellipsize(item.title, titlePaint, textW);
                float titleY = item.subtitle.isEmpty()
                        ? top + rh / 2f + 11 * k
                        : top + rh * 0.42f + 8 * k;
                canvas.drawText(title, textX, titleY, titlePaint);

                if (!item.subtitle.isEmpty()) {
                    subPaint.setColor(selected ? 0xFFD3DBE8 : 0xFF7E8899);
                    String sub = ellipsize(item.subtitle, subPaint, textW);
                    canvas.drawText(sub, textX, top + rh * 0.78f + 6 * k,
                            subPaint);
                }

                if ((level == 0 || level == 1) && item.kind == KIND_NORMAL) {
                    titlePaint.setColor(selected ? 0xFFFFFFFF : 0xFF5A6476);
                    canvas.drawText("›", rect.right - 28 * k,
                            top + rh / 2f + 11 * k, titlePaint);
                }
                if (item.live) {
                    barPaint.setColor(0xFFE5484D);
                    canvas.drawCircle(rect.right - 22 * k, top + rh / 2f,
                            Math.max(3f, 6 * k), barPaint);
                }
            }

            // 滚动条
            if (list.size() > visibleRows()) {
                float trackH = h - 16 * k;
                float thumbH = Math.max(36 * k,
                        trackH * visibleRows() / (float) list.size());
                float maxOffset = Math.max(1, list.size() - visibleRows());
                float thumbTop = 8 * k + (trackH - thumbH) * offset / maxOffset;
                barPaint.setColor(0xFF3A465C);
                canvas.drawRoundRect(new RectF(w - 8 * k, thumbTop,
                        w - 3 * k, thumbTop + thumbH), 3 * k, 3 * k, barPaint);
            }
        }

        private String ellipsize(String text, Paint paint, float maxWidth) {
            if (text == null) return "";
            if (paint.measureText(text) <= maxWidth) return text;
            String suffix = "…";
            int count = paint.breakText(text, true,
                    Math.max(0, maxWidth - paint.measureText(suffix)), null);
            if (count <= 0) return suffix;
            return text.substring(0, count) + suffix;
        }
    }
}
