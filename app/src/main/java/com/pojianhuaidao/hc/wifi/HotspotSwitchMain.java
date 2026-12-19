package com.pojianhuaidao.hc.wifi;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ResultReceiver;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 车机系统热点开关的命令行入口。由 HiCar 经车机本机的网络 ADB、以 shell 身份运行：
 * {@code CLASSPATH=<HiCar 安装包> app_process /system/bin com.pojianhuaidao.hc.wifi.HotspotSwitchMain start|stop|check}。
 * 普通应用开不了系统热点；shell 身份有共享网络要查的权限。
 *
 * <p>开热点走系统的「WiFi 共享网络」（tethering 类型 0），用的是车机设置里保存的热点名称、密码和频段，不改热点设置。
 * 接口：安卓 8～10 是 {@code IConnectivityManager.startTethering(int, ResultReceiver, boolean, String)} 和
 * {@code stopTethering(int, String)}；安卓 11 起换成带 {@code IIntResultCallback} 的形状，热点状态接口
 * {@code IWifiManager.getWifiApEnabledState} 也没了。这里不认死签名：按名字取全部重载、按参数形状塞占位值
 * （类型 0、false、包名、回调、60 秒），状态读不到就改看共享网卡。12-19 之前认死老签名，这台安卓 13 车机
 * 每次收尾都报 UNSUPPORTED，热点一次没开回来。
 *
 * <p>start：热点已经开着（或正在开）就不动它，报 ALREADY_ON；否则请求打开，等到系统报热点已开、共享网卡也出来了才报 DONE
 * （网卡地址那时已经配好，调用方马上就能认出热点网卡）。stop：请求关掉（没开着时系统什么都不做）。check 只找接口、不改动。
 * 不读、不打印热点名称和密码。
 *
 * <p>输出一行：{@code HICAR_HOTSPOT_SWITCH|结果|说明}。结果：DONE、ALREADY_ON、READY（check：接口都在）、
 * UNSUPPORTED（这台系统没有这些接口）、DENIED（系统拒绝了调用方）、FAILED（其他错误、没开成）。
 * 说明里带上试过哪些重载、各自报了什么错，方便照日志定位。
 * 12 秒内没完成就自行退出，不留有权限的进程。
 */
public final class HotspotSwitchMain {
    public static final String HEADER = "HICAR_HOTSPOT_SWITCH";
    public static final String START = "start";
    public static final String STOP = "stop";
    public static final String CHECK = "check";

    private static final long DEADLINE_MS = 12_000L;
    private static final long RESULT_WAIT_MS = 3_000L;
    private static final long ENABLE_WAIT_MS = 6_000L;
    private static final long POLL_MS = 200L;
    private static final int SHELL_UID = 2000;
    private static final int ROOT_UID = 0;
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final int TETHERING_WIFI = 0;
    /** 系统热点状态：10 正在关、11 关着、12 正在开、13 开着、14 出错。 */
    private static final int AP_ENABLING = 12;
    private static final int AP_ENABLED = 13;
    private static final int AP_FAILED = 14;
    private static final int AP_DISABLED = 11;
    private static final int NO_ANSWER = Integer.MIN_VALUE;

    private HotspotSwitchMain() {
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
        }, "hicar-hotspot-switch-deadline");
        deadline.setDaemon(true);
        deadline.start();

        String result;
        String detail = "-";
        try {
            int uid = android.os.Process.myUid();
            if (uid != SHELL_UID && uid != ROOT_UID) {
                result = "DENIED";
            } else if (args.length != 1 || !(START.equals(args[0]) || STOP.equals(args[0]) || CHECK.equals(args[0]))) {
                result = "FAILED";
            } else {
                Object wifi = service("wifi", "android.net.wifi.IWifiManager$Stub");
                Object connectivity = service("connectivity", "android.net.IConnectivityManager$Stub");
                // 安卓 10 起 IWifiManager 里去掉了 getWifiApEnabledState，安卓 11 起共享网络还挪进了单独模块、
                // startTethering/stopTethering 的参数形状也换过几茬。以前四个方法缺一个就报 UNSUPPORTED ——
                // 这台安卓 13 车机从 12-13 起每次收尾都是 UNSUPPORTED，热点一次都没开回来（12-19 19:45、19:46 两次）。
                // 现在只把「共享网络的启动接口」当必须项，热点状态改用共享网卡当证据，其余按名字找任一重载。
                Method state = wifi == null ? null : find(wifi, "getWifiApEnabledState");
                Method tethered = connectivity == null ? null : find(connectivity, "getTetheredIfaces");
                List<Method> starts = connectivity == null ? new ArrayList<Method>() : findAll(connectivity, "startTethering");
                List<Method> stops = connectivity == null ? new ArrayList<Method>() : findAll(connectivity, "stopTethering");
                if (starts.isEmpty() || (state == null && tethered == null)) {
                    result = "UNSUPPORTED";
                    detail = "缺接口 startTethering=" + starts.size() + " getWifiApEnabledState=" + (state != null)
                        + " getTetheredIfaces=" + (tethered != null);
                } else if (CHECK.equals(args[0])) {
                    result = "READY";
                    detail = "startTethering=" + starts.size() + " stopTethering=" + stops.size();
                } else if (STOP.equals(args[0])) {
                    String[] outcome = stop(connectivity, stops);
                    result = outcome[0];
                    detail = outcome[1];
                } else {
                    String[] outcome = start(wifi, state, connectivity, tethered, starts);
                    result = outcome[0];
                    detail = outcome[1];
                }
            }
        } catch (InvocationTargetException e) {
            result = e.getTargetException() instanceof SecurityException ? "DENIED" : "FAILED";
        } catch (Throwable t) {
            result = "FAILED";
        }
        System.out.println(HEADER + "|" + result + "|" + detail);
        System.exit(0);
    }

    /** 返回 {结果, 说明}。 */
    private static String[] start(Object wifi, Method state, Object connectivity, Method tethered, List<Method> starts) throws Exception {
        int before = hotspotState(wifi, state, connectivity, tethered);
        if (before == AP_ENABLED || before == AP_ENABLING) {
            return new String[]{"ALREADY_ON", "state=" + before};
        }
        final AtomicInteger code = new AtomicInteger(NO_ANSWER);
        final CountDownLatch answered = new CountDownLatch(1);
        // 安卓 8～10 的回调是 ResultReceiver，安卓 11 起换成 IIntResultCallback：两样都备着，按参数形状塞。
        final ResultReceiver receiver = new ResultReceiver(null) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                code.set(resultCode);
                answered.countDown();
            }
        };
        String tried = "";
        boolean called = false;
        boolean denied = false;
        for (Method m : starts) {
            Object[] argv = argsFor(m, receiver, code, answered);
            if (argv == null) {
                tried += " " + signature(m) + "(塞不进参数)";
                continue;
            }
            try {
                m.invoke(connectivity, argv);
                called = true;
                tried += " " + signature(m) + "(已调)";
                break;
            } catch (InvocationTargetException e) {
                Throwable cause = e.getTargetException();
                if (cause instanceof SecurityException) denied = true;
                tried += " " + signature(m) + "(" + cause.getClass().getSimpleName() + describe(cause) + ")";
            } catch (Throwable t) {
                tried += " " + signature(m) + "(" + t.getClass().getSimpleName() + describe(t) + ")";
            }
        }
        if (!called) {
            return new String[]{denied ? "DENIED" : "UNSUPPORTED", "startTethering 一个都没调通" + tried};
        }
        answered.await(RESULT_WAIT_MS, TimeUnit.MILLISECONDS);
        // 0 是成功；没回结果时照样看热点状态。
        if (code.get() != NO_ANSWER && code.get() != 0) return new String[]{"FAILED", "code=" + code.get() + tried};
        long until = System.currentTimeMillis() + ENABLE_WAIT_MS;
        int now = before;
        while (System.currentTimeMillis() < until) {
            now = hotspotState(wifi, state, connectivity, tethered);
            if (now == AP_FAILED) return new String[]{"FAILED", "state=" + now + tried};
            if (now == AP_ENABLED) return new String[]{"DONE", "state=" + now + tried};
            Thread.sleep(POLL_MS);
        }
        // 既没有 getWifiApEnabledState 也读不到共享网卡，但系统回调报了 0：按开好了算。
        if (now < 0 && code.get() == 0) return new String[]{"DONE", "state=? " + tried};
        return new String[]{"FAILED", "timeout state=" + now + tried};
    }

    /** 返回 {结果, 说明}。 */
    private static String[] stop(Object connectivity, List<Method> stops) {
        String tried = "";
        boolean denied = false;
        for (Method m : stops) {
            Object[] argv = argsFor(m, null, new AtomicInteger(NO_ANSWER), new CountDownLatch(1));
            if (argv == null) {
                tried += " " + signature(m) + "(塞不进参数)";
                continue;
            }
            try {
                m.invoke(connectivity, argv);
                return new String[]{"DONE", signature(m)};
            } catch (InvocationTargetException e) {
                Throwable cause = e.getTargetException();
                if (cause instanceof SecurityException) denied = true;
                tried += " " + signature(m) + "(" + cause.getClass().getSimpleName() + describe(cause) + ")";
            } catch (Throwable t) {
                tried += " " + signature(m) + "(" + t.getClass().getSimpleName() + describe(t) + ")";
            }
        }
        return new String[]{denied ? "DENIED" : (stops.isEmpty() ? "UNSUPPORTED" : "FAILED"), "stopTethering" + tried};
    }

    /**
     * 热点状态：有 {@code getWifiApEnabledState} 就问它；安卓 11+ 没有这个方法，改看共享网卡在不在
     * （{@code getTetheredIfaces} 里有 wlan 网卡就是开着）。两样都读不到返回 [NO_ANSWER]。
     */
    private static int hotspotState(Object wifi, Method state, Object connectivity, Method tethered) {
        if (state != null) {
            try {
                Object value = state.invoke(wifi);
                if (value instanceof Integer) return (Integer) value;
            } catch (Throwable ignored) {
                // 高版本上会被拒绝：退回看共享网卡。
            }
        }
        if (tethered != null) {
            try {
                String[] ifaces = (String[]) tethered.invoke(connectivity);
                if (ifaces != null) {
                    for (String iface : ifaces) {
                        if (iface != null && iface.startsWith("wlan")) return AP_ENABLED;
                    }
                    return AP_DISABLED;
                }
            } catch (Throwable ignored) {
                // 读不到就算了
            }
        }
        return NO_ANSWER;
    }

    /** 按参数形状给每个参数塞占位值：类型填 0、开关填 false、包名、60 秒、回调；认不出的参数返回 null（这个重载跳过）。 */
    private static Object[] argsFor(Method method, ResultReceiver receiver, AtomicInteger code, CountDownLatch answered) {
        Class<?>[] types = method.getParameterTypes();
        Object[] argv = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Class<?> type = types[i];
            if (type == int.class || type == Integer.class) {
                argv[i] = TETHERING_WIFI;
            } else if (type == boolean.class || type == Boolean.class) {
                argv[i] = Boolean.FALSE;
            } else if (type == long.class || type == Long.class) {
                argv[i] = 60_000L;
            } else if (type == String.class) {
                argv[i] = SHELL_PACKAGE;
            } else if (type == ResultReceiver.class) {
                argv[i] = receiver;
            } else if (type == IBinder.class) {
                argv[i] = new Binder();
            } else if (type.isInterface()) {
                argv[i] = callback(type, code, answered);
            } else {
                return null;
            }
        }
        return argv;
    }

    /** 安卓 11+ 的回调接口（IIntResultCallback 之类）用代理接：第一个 int 参数当结果码。 */
    private static Object callback(final Class<?> type, final AtomicInteger code, final CountDownLatch answered) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] argv) {
                if (argv != null) {
                    for (Object arg : argv) {
                        if (arg instanceof Integer) {
                            code.set((Integer) arg);
                            answered.countDown();
                            break;
                        }
                    }
                }
                return defaultValue(method.getReturnType());
            }
        });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return null;
    }

    /** 同一个名字的所有重载，参数少的先试（老签名简单，新签名带回调、超时）。 */
    private static List<Method> findAll(Object target, String name) {
        List<Method> found = new ArrayList<Method>();
        for (Method method : target.getClass().getMethods()) {
            if (name.equals(method.getName())) found.add(method);
        }
        found.sort(new Comparator<Method>() {
            @Override
            public int compare(Method a, Method b) {
                return a.getParameterTypes().length - b.getParameterTypes().length;
            }
        });
        return found;
    }

    private static String signature(Method method) {
        StringBuilder sb = new StringBuilder(method.getName()).append('(');
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(types[i].getSimpleName());
        }
        return sb.append(')').toString();
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isEmpty() ? "" : ":" + message;
    }

    private static Object service(String name, String stub) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        if (!(binder instanceof IBinder)) return null;
        return Class.forName(stub).getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static Method find(Object target, String name, Class<?>... types) {
        for (Method m : target.getClass().getMethods()) {
            if (name.equals(m.getName()) && java.util.Arrays.equals(m.getParameterTypes(), types)) return m;
        }
        return null;
    }
}
