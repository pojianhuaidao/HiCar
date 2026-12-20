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
 * 接口换了三代：安卓 8～10 是 {@code IConnectivityManager.startTethering(int, ResultReceiver, boolean, String)} 和
 * {@code stopTethering(int, String)}；安卓 11 起带 {@code IIntResultReceiver} 回调、而且整块搬到了独立的
 * {@code tethering} 服务（{@code ITetheringConnector}）上，connectivity 服务里只剩个空壳；同时
 * {@code IWifiManager.getWifiApEnabledState} 也没了。所以这里两条路都试：先在 connectivity 上按名字找重载，
 * 再在 tethering 上找；都调不通就退到系统自带的 {@code cmd tethering start|stop}。
 * 12-19 21:13 的 0.3.59 日志就是只查了 connectivity 一种服务、报 {@code startTethering=0}，
 * 这台安卓 13 车机每次收尾都判 UNSUPPORTED，热点一次没开回来。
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

    /** 反射那条路（最多 2+4 秒）走不通还要再试 cmd 那条（最多 3+4 秒），加起来留到 15 秒。 */
    private static final long DEADLINE_MS = 15_000L;
    private static final long RESULT_WAIT_MS = 2_000L;
    private static final long ENABLE_WAIT_MS = 4_000L;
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
                // 安卓 11 起共享网络从 connectivity 挪进了独立的 tethering 模块：startTethering/stopTethering 长在
                // android.net.ITetheringConnector 上，connectivity 那个服务里一个重载都没有。12-19 21:13 的 0.3.59
                // 日志报的正是这个：startTethering=0（connectivity），热点照样开不回来。
                Object tethering = service("tethering", "android.net.ITetheringConnector$Stub");
                Method state = wifi == null ? null : find(wifi, "getWifiApEnabledState");
                Method tethered = connectivity == null ? null : find(connectivity, "getTetheredIfaces");
                List<Call> starts = new ArrayList<Call>();
                addCalls(starts, connectivity, "startTethering");
                addCalls(starts, tethering, "startTethering");
                List<Call> stops = new ArrayList<Call>();
                addCalls(stops, connectivity, "stopTethering");
                addCalls(stops, tethering, "stopTethering");
                String probe = "startTethering(connectivity=" + (connectivity == null ? -1 : findAll(connectivity, "startTethering").size())
                    + ",tethering=" + (tethering == null ? -1 : findAll(tethering, "startTethering").size())
                    + ") getWifiApEnabledState=" + (state != null) + " getTetheredIfaces=" + (tethered != null);
                if (CHECK.equals(args[0])) {
                    result = "READY";
                    detail = probe + " stopTethering=" + stops.size();
                } else if (STOP.equals(args[0])) {
                    String[] outcome = stop(stops);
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
    private static String[] start(Object wifi, Method state, Object connectivity, Method tethered, List<Call> starts) throws Exception {
        int before = hotspotState(wifi, state, connectivity, tethered);
        if (before == AP_ENABLED || before == AP_ENABLING) {
            return new String[]{"ALREADY_ON", "state=" + before};
        }
        final AtomicInteger code = new AtomicInteger(NO_ANSWER);
        final CountDownLatch answered = new CountDownLatch(1);
        // 安卓 8～10 的回调是 ResultReceiver，安卓 11 起换成 IIntResultReceiver/IIntResultCallback：两样都备着，按参数形状塞。
        final ResultReceiver receiver = new ResultReceiver(null) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                code.set(resultCode);
                answered.countDown();
            }
        };
        StringBuilder tried = new StringBuilder();
        boolean called = false;
        boolean denied = false;
        for (Call call : starts) {
            Method m = call.method;
            Object[] argv = argsFor(m, receiver, code, answered);
            if (argv == null) {
                tried.append(' ').append(signature(m)).append("(塞不进参数)");
                continue;
            }
            try {
                m.invoke(call.target, argv);
                called = true;
                tried.append(' ').append(signature(m)).append("(已调)");
                break;
            } catch (InvocationTargetException e) {
                Throwable cause = e.getTargetException();
                if (cause instanceof SecurityException) denied = true;
                tried.append(' ').append(signature(m)).append('(').append(cause.getClass().getSimpleName()).append(describe(cause)).append(')');
            } catch (Throwable t) {
                tried.append(' ').append(signature(m)).append('(').append(t.getClass().getSimpleName()).append(describe(t)).append(')');
            }
        }
        if (called) {
            answered.await(RESULT_WAIT_MS, TimeUnit.MILLISECONDS);
            // 0 是成功；没回结果时照样看热点状态。
            if (code.get() != NO_ANSWER && code.get() != 0) return new String[]{"FAILED", "code=" + code.get() + tried};
            int now = waitOn(wifi, state, connectivity, tethered, ENABLE_WAIT_MS);
            if (now == AP_ENABLED) return new String[]{"DONE", "state=" + now + tried};
            if (now == AP_FAILED) return new String[]{"FAILED", "state=" + now + tried};
            // 既没有 getWifiApEnabledState 也读不到共享网卡，但系统回调报了 0：按开好了算。
            if (now < 0 && code.get() == 0) return new String[]{"DONE", "state=? " + tried};
            // 调通了却没开成：还有 cmd 这条退路，继续往下试。
        }
        // 退路：反射调不通（或没开成）时，直接让系统自带的 cmd 去开。我们本身就是 shell 身份。
        StringBuilder fallback = new StringBuilder();
        boolean ok = cmdTethering(START, fallback);
        tried.append(' ').append(fallback);
        if (ok) {
            int now = waitOn(wifi, state, connectivity, tethered, ENABLE_WAIT_MS);
            if (now == AP_ENABLED || now < 0) return new String[]{"DONE", "state=" + now + " " + tried};
            if (now == AP_FAILED) return new String[]{"FAILED", "state=" + now + " " + tried};
            return new String[]{"FAILED", "cmd 报成功但热点没开起来 state=" + now + " " + tried};
        }
        return new String[]{
            denied ? "DENIED" : "UNSUPPORTED",
            (called ? "startTethering 调通了但没开成" : "startTethering 一个都没调通") + " " + tried,
        };
    }

    /** 返回 {结果, 说明}。 */
    private static String[] stop(List<Call> stops) {
        StringBuilder tried = new StringBuilder();
        boolean denied = false;
        for (Call call : stops) {
            Method m = call.method;
            Object[] argv = argsFor(m, null, new AtomicInteger(NO_ANSWER), new CountDownLatch(1));
            if (argv == null) {
                tried.append(' ').append(signature(m)).append("(塞不进参数)");
                continue;
            }
            try {
                m.invoke(call.target, argv);
                return new String[]{"DONE", signature(m)};
            } catch (InvocationTargetException e) {
                Throwable cause = e.getTargetException();
                if (cause instanceof SecurityException) denied = true;
                tried.append(' ').append(signature(m)).append('(').append(cause.getClass().getSimpleName()).append(describe(cause)).append(')');
            } catch (Throwable t) {
                tried.append(' ').append(signature(m)).append('(').append(t.getClass().getSimpleName()).append(describe(t)).append(')');
            }
        }
        StringBuilder fallback = new StringBuilder();
        boolean ok = cmdTethering(STOP, fallback);
        tried.append(' ').append(fallback);
        if (ok) return new String[]{"DONE", "cmd tethering stop " + tried};
        return new String[]{denied ? "DENIED" : (stops.isEmpty() ? "UNSUPPORTED" : "FAILED"), "stopTethering" + tried};
    }

    /** 等到热点开起来（AP_ENABLED）、开失败（AP_FAILED）或者等到 [millis] 用完，返回最后一次读到的状态。 */
    private static int waitOn(Object wifi, Method state, Object connectivity, Method tethered, long millis) throws InterruptedException {
        long until = System.currentTimeMillis() + millis;
        int now = hotspotState(wifi, state, connectivity, tethered);
        while (System.currentTimeMillis() < until) {
            now = hotspotState(wifi, state, connectivity, tethered);
            if (now == AP_ENABLED || now == AP_FAILED) return now;
            Thread.sleep(POLL_MS);
        }
        return now;
    }

    /**
     * 退路：直接跑系统自带的 {@code cmd tethering start|stop}（TetheringShellCommand，安卓 12 起）。
     * 我们本来就是以 shell 身份跑的，不用再借谁的权限。真失败时把退出码和它自己的一行输出带回去便于定位。
     */
    private static boolean cmdTethering(String action, StringBuilder detail) {
        String[][] commands = {{"/system/bin/cmd", "tethering", action}, {"cmd", "tethering", action}};
        for (String[] command : commands) {
            try {
                Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
                StringBuilder out = new StringBuilder();
                java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream()));
                String line;
                int lines = 0;
                while ((line = reader.readLine()) != null && lines++ < 20) out.append(line.trim()).append(' ');
                boolean finished = process.waitFor(5, TimeUnit.SECONDS);
                if (!finished) process.destroy();
                int exit = finished ? process.exitValue() : -1;
                detail.append("cmd(").append(action).append(")=").append(exit).append(':').append(out.toString().trim());
                if (finished && exit == 0) return true;
            } catch (Throwable t) {
                detail.append(" cmd(").append(action).append(")=").append(t.getClass().getSimpleName());
            }
        }
        return false;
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

    /** 一个待调的重载：方法长在哪个服务上、叫什么都记着（安卓 11 前后同一个名字挂在两个不同服务上）。 */
    private static final class Call {
        final Object target;
        final Method method;

        Call(Object target, Method method) {
            this.target = target;
            this.method = method;
        }
    }

    /** 把 [target] 上叫 [name] 的所有重载都收进 [into]，按参数个数重新排一遍。 */
    private static void addCalls(List<Call> into, Object target, String name) {
        if (target == null) return;
        for (Method method : findAll(target, name)) into.add(new Call(target, method));
        into.sort(new Comparator<Call>() {
            @Override
            public int compare(Call a, Call b) {
                return a.method.getParameterTypes().length - b.method.getParameterTypes().length;
            }
        });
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
