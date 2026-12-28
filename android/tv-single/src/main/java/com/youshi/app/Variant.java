package com.youshi.app;

/**
 * 构建变体开关（电视版四级菜单源码树）。
 *
 * <p>电视版：{@link #TV} = true，去 Node、无 native 库、通用包，
 * 内置加密预置直播源；应用更新严格只选电视版安装包。
 * 本地源服务器版源码树中同名类 {@code TV = false}。两版同包名、同版本，
 * 二选一覆盖安装。
 */
public final class Variant {

    /** 是否电视版（去 Node 四级菜单包）。 */
    public static final boolean TV = true;

    private Variant() {}
}
