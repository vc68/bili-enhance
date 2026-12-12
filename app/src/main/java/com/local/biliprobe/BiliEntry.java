package com.local.biliprobe;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 哔哩哔哩增强模块（LSPosed）
 *
 * 适用版本：哔哩哔哩 Android 7.4.0 (versionCode 7040300)
 *
 * 功能一：拦截 PCDN
 *   B 站原生层会把官方 Host 的连接替换到 PCDN 节点（libijkplayer.so 中
 *   有 "use pcdn, origin url %s"），URL 层看不出来，只能在原生选项层关闭。
 *
 * 功能二：延长预缓冲
 *   tv.danmaku.videoplayer.core.media.ijk.d.y() 返回硬编码水位数组
 *   "3000,5000,7000,10000,15000,45000,60000"，末位 60000 即 60 秒上限。
 *   原生只解析 7 个槽位，必须替换第 7 位而不是追加。
 *
 * 运行时调试（可选，不影响默认行为）：
 *   adb shell su -c 'setprop debug.bili.watermarks 3000,5000,7000,10000,15000,45000,600000'
 *   adb shell su -c 'setprop debug.bili.pcdn 0'     关闭 PCDN 拦截
 *   adb shell su -c 'setprop debug.bili.log 1'      开启缓冲采样日志
 *   adb shell su -c 'am force-stop tv.danmaku.bili' 使改动生效
 */
public class BiliEntry implements IXposedHookLoadPackage {

    private static final String TAG = "[BiliEnhance] ";
    private static final String TARGET = "tv.danmaku.bili";

    /** 水位数组（毫秒）。原生默认末位 60000，这里放大到 600000（10 分钟） */
    private static final String DEFAULT_MARKS =
            "3000,5000,7000,10000,15000,45000,600000";
    /** 最大缓冲字节。原生会钳制到约 150MB，此处设大值仅作上限声明 */
    private static final long MAX_BUFFER_BYTES = 512L * 1024 * 1024;
    /** 缓存时长上限（毫秒），默认 60 秒，这里放开 */
    private static final long MAX_CACHE_TIME = 1_800_000L;

    private static final List<Object> PLAYERS =
            Collections.synchronizedList(new ArrayList<Object>());
    private static volatile boolean samplerStarted = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET.equals(lpparam.packageName)) return;

        try {
            Class<?> player = XposedHelpers.findClass(
                    "tv.danmaku.ijk.media.player.IjkMediaPlayer", lpparam.classLoader);
            final int cat = optCategory(player);

            XposedBridge.hookAllConstructors(player, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    PLAYERS.add(p.thisObject);
                    apply(p.thisObject, cat);
                    startSampler();
                }
            });

            // reset() 会清掉选项，设数据源前补灌一次
            XposedBridge.hookAllMethods(player, "setDataSource", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    apply(p.thisObject, cat);
                }
            });
            log("播放器钩子已安装 (" + lpparam.processName + ")");
        } catch (Throwable t) {
            log("播放器钩子失败: " + t);
        }

        hookPlayUrl(lpparam);
    }

    // ==================== 核心：注入播放器选项 ====================

    private static int optCategory(Class<?> c) {
        for (String f : new String[]{"IJK_OPT_CATEGORY_PLAYER", "OPT_CATEGORY_PLAYER"}) {
            try {
                return XposedHelpers.getStaticIntField(c, f);
            } catch (Throwable ignored) {
            }
        }
        return 4;
    }

    private static void apply(Object player, int cat) {
        if (player == null) return;

        // --- 预缓冲：时长上限 ---
        long maxCache = propLong("debug.bili.maxcache", MAX_CACHE_TIME);
        setOpt(player, cat, "max-cache-time", String.valueOf(maxCache));

        // --- 预缓冲：字节上限 ---
        long maxBytes = propLong("debug.bili.maxbytes", MAX_BUFFER_BYTES);
        setOpt(player, cat, "max-buffer-size", String.valueOf(maxBytes));

        // --- 拦截 PCDN：关闭原生层的主机替换 ---
        if (propLong("debug.bili.pcdn", 1L) == 1L) {
            setOpt(player, cat, "p2p_only_pcdn_enable", "0");
            setOpt(player, cat, "p2p_only_pcdn_by_url", "0");
            setOpt(player, cat, "p2p_mcdn_replace_enable", "0");
        }
    }

    private static void setOpt(Object player, int cat, String key, String value) {
        try {
            XposedHelpers.callMethod(player, "setOption", cat, key, value);
        } catch (Throwable t) {
            log("setOption(" + key + ") 失败: " + t);
        }
    }

    // ==================== 水位数组改写 ====================

    private void hookPlayUrl(XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> c = XposedHelpers.findClass(
                    "tv.danmaku.videoplayer.core.media.ijk.d", lp.classLoader);
            XposedHelpers.findAndHookMethod(c, "y", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    String marks = propStr("debug.bili.watermarks", DEFAULT_MARKS);
                    if (marks == null || marks.trim().isEmpty()) marks = DEFAULT_MARKS;
                    p.setResult(marks);
                }
            });
            log("水位数组钩子已安装");
        } catch (Throwable t) {
            log("水位数组钩子失败: " + t);
        }
    }

    // ==================== 可选：缓冲采样（默认关闭）====================

    private static void startSampler() {
        if (samplerStarted) return;
        if (propLong("debug.bili.log", 0L) != 1L) return;
        samplerStarted = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    Object p = null;
                    synchronized (PLAYERS) {
                        if (!PLAYERS.isEmpty()) p = PLAYERS.get(PLAYERS.size() - 1);
                    }
                    if (p == null) continue;
                    try {
                        Object ms = XposedHelpers.callMethod(p, "getBufferingVideoCachedDuration");
                        Object bytes = XposedHelpers.callMethod(p, "getBufferingVideoCachedBytes");
                        log("cached=" + ms + "ms bytes=" + bytes);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "BiliEnhanceSampler");
        t.setDaemon(true);
        t.start();
    }

    // ==================== 工具 ====================

    private static long propLong(String key, long def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = XposedHelpers.callStaticMethod(sp, "get", key, String.valueOf(def));
            return Long.parseLong(String.valueOf(v).trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static String propStr(String key, String def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = XposedHelpers.callStaticMethod(sp, "get", key, def);
            String s = String.valueOf(v).trim();
            return s.isEmpty() ? def : s;
        } catch (Throwable t) {
            return def;
        }
    }

    private static void log(String msg) {
        XposedBridge.log(TAG + msg);
    }
}
