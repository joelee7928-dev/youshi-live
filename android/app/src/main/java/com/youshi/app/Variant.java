package com.youshi.app;

/**
 * 构建变体开关。
 *
 * <p>本地源服务器版（默认）：{@link #TV} = false，带内置 Node 直播源服务
 * （libnode.so + assets/iptv.zip）。
 *
 * <p>电视版四级菜单包在 android/tv-menu 源码树中，同名类
 * {@code TV = true}，去 Node、内置加密预置直播源。
 * 两版同包名、同版本，二选一覆盖安装；应用更新按此开关严格选包。
 */
public final class Variant {

    /** 是否电视版（去 Node 瘦身包）。 */
    public static final boolean TV = false;

    private Variant() {}
}
