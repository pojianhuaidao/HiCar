package com.pojianhuaidao.hc.wifi;

import android.os.IBinder;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把车机系统热点按「原配置」重开一次的命令行入口。由 HiCar 经车机本机的网络 ADB、以 shell 身份运行：
 * {@code CLASSPATH=<HiCar 安装包> app_process /system/bin com.pojianhuaidao.hc.wifi.SoftApRebuildMain rebuild}。
 *
 * <p>为什么要重开：手机加入之前，车机必须保证「下发给手机的 SSID / 口令 / 加密方式」与「系统此刻真正广播的」
 * 是同一份。2026-12 实车日志里，手机拿到连接串后约 20 秒关掉蓝牙、始终没连上热点，而热点配置可能是很早以前
 * 由车主设的（加密方式、隐藏标记、频段都不可见）。用系统自己保存的 {@code SoftApConfiguration} 重开一次，
 * 既不换名字也不换口令，同时把「配置与广播不一致」这一类变量整段排掉。
 *
 * <p>做法：{@code IWifiManager.stopSoftAp()} → 等热点真的关掉 → {@code IWifiManager.startSoftAp(原配置)}
 * → 等 {@code dumpsys wifi} 里重新出现 {@code SoftApInfo}。整个过程不写任何配置：改的只是「开/关」这一次。
 *
 * <p>输出一行：{@code HICAR_SOFTAP_REBUILD|结果|k=v|k=v...}，结果 {@code OK}、{@code DENIED}（不是 shell 身份）、
 * {@code NO_CONFIG}（读不到系统热点配置，不重开）、{@code UNSUPPORTED}（系统没有这两个接口）、{@code FAILED}。
 * 名称与口令一律不输出（只写「有没有」和加密类型编号）。
 */
public final class SoftApRebuildMain {
    public static final String HEADER = "HICAR_SOFTAP_REBUILD";
    public static final String REBUILD = "rebuild";

    /** 重开本身要等系统关热点、再等它开起来，比只读慢，给 30 秒。 */
    private static final long DEADLINE_MS = 30_000L;
    private static final int SHELL_UID = 2000;
    private static final int ROOT_UID = 0;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 等热点关掉的期限。 */
    private static final long STOP_WAIT_MS = 6_000L;
    /** 等热点重新开起来的期限。 */
    private static final long START_WAIT_MS = 12_000L;
    private static final long POLL_MS = 300L;

    private static final String LIVE_COMMAND =
        "dumpsys wifi 2>&1 | grep -iE 'SoftApInfo|mSoftApTetheredEvents'";

    private static final Pattern LIVE_BLOCK = Pattern.compile("SoftApInfo\\{([^}]*)\\}");

    private SoftApRebuildMain() {
    }

    public static void main(String[] args) {
        Thread deadline = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(DEADLINE_MS);
                } catch (InterruptedException ignored) {
                    return;
                }
                System.exit(2);
            }
        }, "hicar-softap-rebuild-deadline");
        deadline.setDaemon(true);
        deadline.start();

        String result = "FAILED";
        StringBuilder detail = new StringBuilder();
        try {
            int uid = android.os.Process.myUid();
            if (uid != SHELL_UID && uid != ROOT_UID) {
                result = "DENIED";
            } else if (args.length != 1 || !REBUILD.equals(args[0])) {
                result = "FAILED";
            } else {
                String[] rebuilt = rebuild();
                result = rebuilt[0];
                detail.append(rebuilt[1]);
            }
        } catch (Throwable t) {
            result = "FAILED";
            detail.append("error=").append(t.getClass().getSimpleName());
        }
        System.out.println(HEADER + "|" + result + (detail.length() == 0 ? "|-" : "|" + detail));
        System.exit(0);
    }

    /** 返回 {结果, k=v|k=v 明细}。 */
    private static String[] rebuild() {
        StringBuilder detail = new StringBuilder();
        Object wifi;
        try {
            wifi = service("wifi", "android.net.wifi.IWifiManager$Stub");
        } catch (Throwable t) {
            return new String[]{"UNSUPPORTED", "error=no_service"};
        }
        if (wifi == null) return new String[]{"UNSUPPORTED", "error=no_service"};

        Object config;
        try {
            config = call(wifi, "getSoftApConfiguration");
        } catch (Throwable t) {
            config = null;
        }
        if (config == null) return new String[]{"NO_CONFIG", "error=no_config"};

        // 只报「配置里有没有名字/口令」和加密类型编号，名称与口令本身绝不输出。
        detail.append("ssid=").append(call(config, "getSsid") == null ? "no" : "yes");
        Object passphrase = call(config, "getPassphrase");
        detail.append("|pwd=").append(isBlank(passphrase) ? "no" : "yes");
        Object security = call(config, "getSecurityType");
        if (security instanceof Integer) detail.append("|sec=").append(security);

        // 0.3.55：先看这个系统到底有没有「按配置把热点开回来」的接口，没有就一步都别动。
        // 旧版是先 stopSoftAp、发现 startSoftAp(config) 不存在再报 start_unsupported——
        // 结果热点被关掉以后再也没开回来（12-18 日志：sec=1|stopMs=6108|error=start_unsupported）。
        Method start = findStartMethod(wifi, config);
        if (start == null) {
            return new String[]{"UNSUPPORTED", detail.append("|precheck=no_start_with_config|error=start_unsupported_precheck").toString()};
        }

        long began = System.currentTimeMillis();

        // 1. 关掉现在的热点。
        try {
            call(wifi, "stopSoftAp");
        } catch (Throwable t) {
            return new String[]{"FAILED", detail.append("|error=stop_").append(t.getClass().getSimpleName()).toString()};
        }
        boolean stopped = waitAp(false, STOP_WAIT_MS);
        detail.append("|stopMs=").append(System.currentTimeMillis() - began);

        // 2. 用同一份配置再开。
        long startAt = System.currentTimeMillis();
        boolean invoked = false;
        try {
            start.invoke(wifi, config);
            invoked = true;
        } catch (Throwable t) {
            detail.append("|startError=").append(t.getClass().getSimpleName());
        }
        boolean started = invoked && waitAp(true, START_WAIT_MS);
        detail.append("|startMs=").append(System.currentTimeMillis() - startAt)
            .append("|stopped=").append(stopped ? "yes" : "no")
            .append("|started=").append(started ? "yes" : "no");
        if (started) return new String[]{"OK", detail.toString()};

        // 3. 兜底：接口那边开不起来，就用系统自带的 `cmd wifi start-softap` 按同一份配置再开一次。
        // 热点已经被关掉了，能开回来比「报告开不起来」有用——车主的热点不能就这么没了。
        boolean fallbackTried = startByCmd(config);
        detail.append("|fallback=").append(fallbackTried ? "cmd" : "none");
        if (fallbackTried) {
            waitAp(true, START_WAIT_MS);
            boolean upAgain = apUp();
            detail.append("|upAfterFallback=").append(upAgain ? "yes" : "no");
            if (upAgain) return new String[]{"OK", detail.toString()};
        }
        return new String[]{"FAILED", detail.append("|error=ap_not_up").toString()};
    }

    /** 按参数类型找到与配置同型的那一个 `startSoftAp(...)`（安卓 11 起收 SoftApConfiguration，老系统收 WifiConfiguration）。 */
    private static Method findStartMethod(Object wifi, Object config) {
        for (Method method : wifi.getClass().getMethods()) {
            if (!"startSoftAp".equals(method.getName())) continue;
            Class<?>[] types = method.getParameterTypes();
            if (types.length != 1) continue;
            if (!types[0].getName().equals(config.getClass().getName())) continue;
            return method;
        }
        return null;
    }

    /**
     * 兜底开热点：`cmd wifi start-softap <名称> <open|wpa2> [口令]`。
     * 名称与口令取自系统自己那份配置，不改任何一项，也不打进日志（日志里只有「开了/没开」）。
     */
    private static boolean startByCmd(Object config) {
        try {
            Object ssid = call(config, "getSsid");
            if (isBlank(ssid)) return false;
            Object passphrase = call(config, "getPassphrase");
            Object security = call(config, "getSecurityType");
            int type = security instanceof Integer ? (Integer) security : 1;
            String output;
            if (type == 0 || isBlank(passphrase)) {
                output = exec("/system/bin/cmd", "wifi", "start-softap", ssid.toString(), "open");
            } else {
                output = exec("/system/bin/cmd", "wifi", "start-softap", ssid.toString(), "wpa2", passphrase.toString());
            }
            if (output == null) return false;
            String text = output.toLowerCase();
            return !text.contains("exception") && !text.contains("unknown") && !text.contains("usage");
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 等热点状态变成 [up]：靠 {@code dumpsys wifi} 里有没有 {@code SoftApInfo} 判断，应用域也能读到这一行，
     * 不依赖 registerSoftApCallback（shell 身份下注册回调没有 Looper，容易白等）。
     */
    private static boolean waitAp(boolean up, long limitMs) {
        long end = System.currentTimeMillis() + limitMs;
        while (System.currentTimeMillis() < end) {
            boolean seen = apUp();
            if (seen == up) return true;
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return false;
    }

    private static boolean apUp() {
        String text = exec("/system/bin/sh", "-c", LIVE_COMMAND);
        if (text == null) return false;
        Matcher matcher = LIVE_BLOCK.matcher(text);
        while (matcher.find()) {
            String block = matcher.group(1);
            if (block != null && block.contains("frequency=")) return true;
        }
        return false;
    }

    private static Object service(String name, String stub) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        if (!(binder instanceof IBinder)) return null;
        return Class.forName(stub).getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    /** 按名字找无参方法并调用（参数形状按名字找，不依赖接口编号）。 */
    private static Object call(Object target, String name) {
        for (Method method : target.getClass().getMethods()) {
            if (name.equals(method.getName()) && method.getParameterTypes().length == 0) {
                try {
                    return method.invoke(target);
                } catch (Throwable ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static boolean isBlank(Object value) {
        return !(value instanceof String) || ((String) value).trim().isEmpty();
    }

    private static String exec(String... command) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            InputStream in = process.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
                if (out.size() > 256 * 1024) break;
            }
            process.waitFor();
            return new String(out.toByteArray(), UTF8);
        } catch (Throwable t) {
            return null;
        } finally {
            if (process != null) process.destroy();
        }
    }
}
