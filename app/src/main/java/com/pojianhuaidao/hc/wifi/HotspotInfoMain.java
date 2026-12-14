package com.pojianhuaidao.hc.wifi;

import android.net.wifi.WifiConfiguration;
import android.os.IBinder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 车机热点信息的命令行入口。由 HiCar 经车机本机的网络 ADB、以 shell 身份运行：
 * {@code CLASSPATH=<HiCar 安装包> app_process /system/bin com.pojianhuaidao.hc.wifi.HotspotInfoMain read}。
 *
 * <p>为什么非要走 shell：安卓 11 起普通应用读系统热点配置要 {@code NETWORK_SETTINGS} 签名权限（直接抛 SecurityException），
 * 读网卡 MAC 也一律给 {@code 02:00:00:00:00:00}（{@code /sys/class/net} 下各网卡的 {@code address} 对应用域 permission denied）。
 * shell 身份两样都能读到，而车机本机的网络 ADB 默认开着（init 里 {@code setprop service.adb.tcp.port 5555}），
 * 所以不需要 root。
 *
 * <p>只读，不改车机的任何设置。按可靠程度依次取：
 * <ol>
 *   <li>{@code IWifiManager.getSoftApConfiguration()}——系统当前保存的热点配置（安卓 11 起）；</li>
 *   <li>{@code IWifiManager.getWifiApConfiguration()}——老的 {@code WifiConfiguration} 写法（安卓 10 及以下）；</li>
 *   <li>热点配置文件（{@code /data/misc/apexdata/com.android.wifi/WifiConfigStoreSoftAp.xml}、{@code softap.conf}）；</li>
 *   <li>热点网卡的硬件地址：{@code /sys/class/net/<网卡>/address}，读不到再退到 {@code ip link}。</li>
 * </ol>
 *
 * <p>输出一行：{@code HICAR_HOTSPOT_INFO|结果|k=v|k=v...}。结果为 {@code OK}（至少读到一样）、{@code NONE}（什么都没读到）、
 * {@code DENIED}（不是 shell 身份）、{@code FAILED}（出错）。名称和密码按 UTF-8 Base64 写（{@code ssid64} / {@code pwd64}），
 * 免得名称里的空格、竖线、换行把这一行撑坏。12 秒内没完成就自行退出，不留有权限的进程。
 */
public final class HotspotInfoMain {
    public static final String HEADER = "HICAR_HOTSPOT_INFO";
    public static final String READ = "read";

    private static final long DEADLINE_MS = 15_000L;
    private static final int SHELL_UID = 2000;
    private static final int ROOT_UID = 0;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 系统保存热点配置的几个位置（安卓 11 起走了 apex，老系统还在 /data/misc/wifi）。 */
    private static final String[] CONFIG_FILES = {
        "/data/misc/apexdata/com.android.wifi/WifiConfigStoreSoftAp.xml",
        "/data/misc/wifi/WifiConfigStoreSoftAp.xml",
        "/data/misc/apexdata/com.android.wifi/softap.conf",
        "/data/misc/wifi/softap.conf",
        "/data/vendor/wifi/softap.conf",
    };

    /**
     * 读系统软热点实时状态的命令：只要跟热点实例有关的那几行。
     *
     * `dumpsys wifi` 全量输出有几百 KB，整段读回来既慢又没必要；这里只筛出当前 `SoftApInfo`（真正的频率与 BSSID）
     * 和 `mSoftApTetheredEvents`（最近一次事件的客户端数、频率）。
     */
    private static final String LIVE_COMMAND =
        "dumpsys wifi 2>&1 | grep -iE 'SoftApInfo|mSoftApTetheredEvents|channel_frequency|num_connected_clients'";

    /** `SoftApInfo{bandwidth= 4, frequency= 5180,bssid=7e:...}`：花括号里那段。 */
    private static final Pattern LIVE_BLOCK = Pattern.compile("SoftApInfo\\{([^}]*)\\}");

    /** `mSoftApTetheredEvents` 里的一条事件（整行）。 */
    private static final Pattern LIVE_EVENT = Pattern.compile("event_type=\\d+[^\\n]*");

    /** 最像热点的网卡名前缀（排前面先试）。 */
    private static final String[] AP_PREFIXES = {"ap", "softap", "swlan", "uap", "wlan", "wl", "wifi"};

    /** 肯定不是热点的网卡名前缀。 */
    private static final String[] NOT_AP_PREFIXES = {
        "lo", "p2p", "tun", "ppp", "rmnet", "ccmni", "rndis", "usb", "ncm", "dummy", "eth", "sit", "ifb", "veth", "bond",
    };

    private HotspotInfoMain() {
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
        }, "hicar-hotspot-info-deadline");
        deadline.setDaemon(true);
        deadline.start();

        String result = "FAILED";
        StringBuilder detail = new StringBuilder();
        try {
            int uid = android.os.Process.myUid();
            if (uid != SHELL_UID && uid != ROOT_UID) {
                result = "DENIED";
            } else if (args.length != 1 || !READ.equals(args[0])) {
                result = "FAILED";
            } else {
                String[] read = read();
                result = read[0];
                detail.append(read[1]);
            }
        } catch (Throwable t) {
            result = "FAILED";
            detail.append("error=").append(t.getClass().getSimpleName());
        }
        System.out.println(HEADER + "|" + result + (detail.length() == 0 ? "|-" : "|" + detail));
        System.exit(0);
    }

    /** 返回 {结果, k=v|k=v 明细}。 */
    private static String[] read() {
        String ssid = null;
        String passphrase = null;
        String bssid = null;
        String iface = null;
        String band = "-";
        String bandMask = "-";
        int channel = 0;
        String source = "-";
        Integer securityType = null;

        Object wifi = null;
        try {
            wifi = service("wifi", "android.net.wifi.IWifiManager$Stub");
        } catch (Throwable ignored) {
            // 没有 WiFi 服务：还能从配置文件和网卡读。
        }

        // 1、2. 系统热点配置。
        if (wifi != null) {
            try {
                Object config = call(wifi, "getSoftApConfiguration");
                if (config != null) {
                    ssid = text(call(config, "getSsid"));
                    passphrase = text(call(config, "getPassphrase"));
                    bssid = usableMac(text(call(config, "getBssid"))) ? text(call(config, "getBssid")) : null;
                    Object rawBand = call(config, "getBand");
                    band = bandText(rawBand);
                    if (rawBand instanceof Integer) bandMask = String.valueOf(rawBand);
                    channel = channelOf(config);
                    securityType = securityOf(config);
                    if (ssid != null) source = "softap_config";
                }
            } catch (Throwable ignored) {
                // 老系统没有这个接口。
            }
            if (ssid == null) {
                try {
                    Object legacy = call(wifi, "getWifiApConfiguration");
                    if (legacy instanceof WifiConfiguration) {
                        WifiConfiguration config = (WifiConfiguration) legacy;
                        ssid = stripQuotes(config.SSID);
                        passphrase = stripQuotes(config.preSharedKey);
                        if (usableMac(config.BSSID)) bssid = config.BSSID;
                        band = bandLegacy(config);
                        channel = channelLegacy(config);
                        if (securityType == null) securityType = securityLegacy(config);
                        if (ssid != null) source = "legacy_config";
                    }
                } catch (Throwable ignored) {
                    // 安卓 11 起这个接口也还在，读不到就算了。
                }
            }
            try {
                String name = text(call(wifi, "getSoftApInterfaceName"));
                if (name != null && !name.isEmpty()) iface = name;
            } catch (Throwable ignored) {
                // 取不到就靠下面按名字猜。
            }
        }

        // 3. 热点配置文件。
        if (ssid == null) {
            String[] fromFile = readConfigFile();
            if (fromFile != null) {
                ssid = fromFile[0];
                if (passphrase == null) passphrase = fromFile[1];
                if (bssid == null && usableMac(fromFile[2])) bssid = fromFile[2];
                source = "config_file";
            }
        }

        // 4. 热点网卡的硬件地址（BSSID 只能靠它）。
        if (!usableMac(bssid)) {
            String mac = hardwareAddress(iface);
            if (mac != null) {
                bssid = mac;
                if ("-".equals(source)) source = "net_mac";
            }
        }

        // 5. 系统软热点的实时状态：热点真正开在哪个频率、哪个 BSSID、连了几个客户端（dumpsys wifi）。
        // 配置里的信道和实际开的信道可以不一样（实测配置 3 信道、实际 5180 MHz），所以这一段是频率的唯一真值来源。
        String[] live = liveFacts();

        if (ssid == null && bssid == null && iface == null && "0".equals(live[0]) && "-".equals(live[1])) {
            return new String[]{"NONE", "-"};
        }

        StringBuilder detail = new StringBuilder();
        detail.append("src=").append(source);
        if (ssid != null) detail.append("|ssid64=").append(base64(ssid));
        if (passphrase != null && !passphrase.isEmpty()) detail.append("|pwd64=").append(base64(passphrase));
        if (bssid != null) detail.append("|bssid=").append(bssid);
        if (iface != null) detail.append("|iface=").append(iface);
        detail.append("|band=").append(band);
        detail.append("|bandMask=").append(bandMask);
        detail.append("|ch=").append(channel);
        if (securityType != null) detail.append("|sec=").append(securityType);
        String[] stations = stationFact(iface);
        detail.append("|sta=").append(stations[0]);
        detail.append("|staSrc=").append(stations[1]);
        detail.append("|liveFreq=").append(live[0]);
        detail.append("|liveBssid=").append(live[1]);
        detail.append("|liveClients=").append(live[2]);
        detail.append("|liveSrc=").append(live[3]);
        return new String[]{"OK", detail.toString()};
    }

    // ---------------------------------------------------------------- 系统热点配置文件

    /** 从热点配置文件里读 {名称, 密码, BSSID}；都读不到返回 null。 */
    private static String[] readConfigFile() {
        for (String path : CONFIG_FILES) {
            String text = readFile(path);
            if (text == null || text.isEmpty()) continue;
            String ssid = firstMatch(text, new String[]{"<string name=\"SSID\">", "<string name=\"ssid\">", "ssid="});
            String passphrase = firstMatch(
                text,
                new String[]{
                    "<string name=\"Passphrase\">", "<string name=\"PreSharedKey\">", "<string name=\"PresharedKey\">",
                    "passphrase=", "wpa_passphrase=", "psk=",
                }
            );
            String bssid = stripQuotes(firstMatch(text, new String[]{"<string name=\"Bssid\">", "bssid="}));
            if (ssid != null) return new String[]{stripQuotes(ssid), stripQuotes(passphrase), bssid};
        }
        return null;
    }

    /** 在配置文件文本里按给定标记取值（xml 的 `>值<`、或 `key=value` 一行）。 */
    private static String firstMatch(String text, String[] markers) {
        for (String marker : markers) {
            int at = text.indexOf(marker);
            if (at < 0) continue;
            int start = at + marker.length();
            int end;
            if (marker.endsWith("=")) {
                end = text.indexOf('\n', start);
                if (end < 0) end = text.length();
            } else {
                end = text.indexOf('<', start);
                if (end < 0) end = text.length();
            }
            String value = text.substring(start, Math.min(end, text.length())).trim();
            if (!value.isEmpty()) return value;
        }
        return null;
    }

    // ---------------------------------------------------------------- 网卡硬件地址

    /** 热点网卡的 MAC：先试给出来的网卡名，再按名字猜。读不到返回 null。 */
    private static String hardwareAddress(String iface) {
        if (iface != null) {
            String mac = sysfsMac(iface);
            if (usableMac(mac)) return norm(mac);
        }
        for (String name : candidateInterfaces()) {
            String mac = sysfsMac(name);
            if (usableMac(mac)) return norm(mac);
        }
        // sysfs 被 SELinux 挡住时，ip link 的输出里还有。
        return ipLinkMac(iface);
    }

    /** /sys/class/net 下的网卡名，最像热点的排前面。 */
    private static List<String> candidateInterfaces() {
        List<String> names = new ArrayList<String>();
        File[] entries = new File("/sys/class/net").listFiles();
        if (entries == null) return names;
        for (int round = -1; round < AP_PREFIXES.length; round++) {
            String prefix = round < 0 ? null : AP_PREFIXES[round];
            for (File entry : entries) {
                String name = entry.getName();
                if (names.contains(name)) continue;
                String lower = name.toLowerCase();
                boolean excluded = false;
                for (String bad : NOT_AP_PREFIXES) {
                    if (lower.startsWith(bad)) {
                        excluded = true;
                        break;
                    }
                }
                if (excluded) continue;
                // round = -1 那轮只收 ap/softap/swlan 这类名字，其它靠后面的前缀轮次。
                boolean match = prefix == null
                    ? lower.startsWith("ap") || lower.startsWith("softap") || lower.startsWith("swlan")
                    : lower.startsWith(prefix);
                if (match) names.add(name);
            }
        }
        return names;
    }

    private static String sysfsMac(String iface) {
        String text = readFile("/sys/class/net/" + iface + "/address");
        return text == null ? null : text.trim();
    }

    /** `ip link` 里的 `link/ether aa:bb:cc:dd:ee:ff`。 */
    private static String ipLinkMac(String iface) {
        String output = exec("/system/bin/ip", "link", "show");
        if (output == null) return null;
        String current = null;
        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            int colon = trimmed.indexOf(':');
            if (colon > 0 && trimmed.matches("^\\d+:\\s.*")) {
                // 「2: wlan0: <BROADCAST,MULTICAST,UP> ...」
                String head = trimmed.substring(colon + 1).trim();
                int nameEnd = head.indexOf(':');
                current = nameEnd > 0 ? head.substring(0, nameEnd).trim() : head.split("\\s+")[0];
                // 带 @ 的写成 wlan0@ap0，取 @ 前面那段。
                int at = current.indexOf('@');
                if (at > 0) current = current.substring(0, at);
                continue;
            }
            int ether = trimmed.indexOf("link/ether ");
            if (ether < 0) continue;
            String mac = trimmed.substring(ether + "link/ether ".length()).trim().split("\\s+")[0];
            if (!usableMac(mac)) continue;
            if (iface != null && iface.equals(current)) return norm(mac);
            if (iface == null) return norm(mac);
        }
        return null;
    }

    // ---------------------------------------------------------------- 加密方式与关联站点

    /**
     * 新式热点配置的加密方式编号：0 开放、1 WPA2、2 WPA2/WPA3 混合、3 只 WPA3、4/5 增强型开放。读不到给 null。
     *
     * 为什么非要读它：连接串里只能带一个 WPA2 口令，车机热点若是「只开了 WPA3」，手机按 WPA2 去关联会一直失败，
     * 表现出来就是「热点开着、手机一直没上来」。不读它就只剩下猜。
     */
    private static Integer securityOf(Object config) {
        try {
            Object value = call(config, "getSecurityType");
            if (value instanceof Integer) return (Integer) value;
        } catch (Throwable ignored) {
            // 安卓 13 以前没有这个接口。
        }
        return null;
    }

    /** 老接口的加密方式：看 allowedKeyManagement（0 = WPA/WPA2 PSK，8 = SAE）。 */
    private static Integer securityLegacy(WifiConfiguration config) {
        try {
            java.util.BitSet bits = config.allowedKeyManagement;
            if (bits == null || bits.isEmpty()) return 0;
            boolean psk = bits.get(0);
            boolean sae = bits.get(8);
            if (sae && !psk) return 3;
            if (sae) return 2;
            return 1;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 热点网卡上的关联站点（{MAC 列表, 读法}）。手机真连上热点就会有条目，这是「手机到底有没有上来」的直接证据，
     * 比应用侧读 /proc/net/arp 可靠（手机连热点常用随机 MAC，不对上蓝牙报的地址）。
     *
     * 先试 {@code iw dev <网卡> station dump}（安卓系统一般自带 iw），没有再退到 debugfs 的 stations 目录。
     * 三次都读不到就是 {@code "-"}，调用方如实报「读不到」，不做推断。
     */
    private static String[] stationFact(String iface) {
        if (iface == null || iface.isEmpty()) return new String[]{"-", "-"};
        String output = exec("/system/bin/sh", "-c", "iw dev " + iface + " station dump 2>&1");
        boolean iwMissing = output == null
            || output.contains("not found")
            || output.contains("inaccessible or not found")
            || output.contains("No such file");
        if (!iwMissing) {
            List<String> macs = stationMacs(output);
            return new String[]{macs.isEmpty() ? "-" : join(macs), "iw"};
        }
        String listed = exec("/system/bin/sh", "-c", "ls /sys/kernel/debug/ieee80211/*/netdev:" + iface + "/stations 2>/dev/null");
        if (listed != null && !listed.trim().isEmpty()) {
            List<String> macs = new ArrayList<String>();
            for (String name : listed.trim().split("\\s+")) {
                if (usableMac(name)) macs.add(norm(name));
            }
            return new String[]{macs.isEmpty() ? "-" : join(macs), "debugfs"};
        }
        return new String[]{"-", "-"};
    }

    /** 从 `iw ... station dump` 的输出里取 `Station aa:bb:cc:dd:ee:ff (on wlan0)` 这行的 MAC。 */
    private static List<String> stationMacs(String output) {
        List<String> macs = new ArrayList<String>();
        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("Station")) continue;
            String[] parts = trimmed.split("\\s+");
            if (parts.length < 2) continue;
            String mac = norm(parts[1]);
            if (usableMac(mac) && !macs.contains(mac)) macs.add(mac);
        }
        return macs;
    }

    /** 逗号连接，最多 8 个（日志里够看，不把一行撑太长）。 */
    private static String join(List<String> macs) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < macs.size() && i < 8; i++) {
            if (i > 0) text.append(',');
            text.append(macs.get(i));
        }
        if (macs.size() > 8) text.append(",+").append(macs.size() - 8);
        return text.toString();
    }

    /**
     * 热点网卡上内核看到的邻居：`ip neigh show dev <网卡>`，一条设备写成一个 `IP(打码 MAC,状态)`。
     *
     * 为什么要有这一段：这台车机没有 `iw`，`hostapd` 日志和 `dnsmasq.leases` 应用域读不到，`iw station dump`
     * 与 debugfs 都拿不到关联站点，于是「手机到底有没有连上热点」长期没有直接证据。`ip neigh` 以 shell 身份运行
     * （本机网络 ADB），能给出内核眼里这张网卡上的全部邻居及状态：REACHABLE 是刚通过询问，STALE 是旧的但有效，
     * FAILED / INCOMPLETE 是发过探测没人应。手机连上热点并走完 DHCP，这里必然留下一条。
     *
     * MAC 只留后 4 位：日志要能给车主看，又不能把整串地址留着。读不到返回 "-"（如实说读不到，不当成没有设备）。
     */
    private static String neighFact(String iface) {
        if (iface == null || iface.isEmpty()) return "-";
        String output = exec("/system/bin/sh", "-c", "ip neigh show dev " + iface + " 2>&1");
        if (output == null) return "-";
        String text = output.trim();
        if (text.isEmpty() || text.contains("not found") || text.contains("Permission denied")) return "-";
        StringBuilder entries = new StringBuilder();
        int count = 0;
        for (String line : text.split("\n")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 4 || !"dev".equals(parts[1])) continue;
            String ip = parts[0];
            String mac = "-";
            String state = "-";
            for (int i = 2; i < parts.length; i++) {
                if ("lladdr".equals(parts[i]) && i + 1 < parts.length) {
                    mac = maskMac(parts[i + 1]);
                } else if (isNeighState(parts[i])) {
                    state = parts[i];
                }
            }
            if (count > 0) entries.append(',');
            entries.append(ip).append('(').append(mac).append(',').append(state).append(')');
            if (++count >= 6) break;
        }
        return count == 0 ? "-" : entries.toString();
    }

    /** `ip neigh` 的状态词；只认这几个，别的（如 `dev`、`lladdr`）不当状态。 */
    private static boolean isNeighState(String word) {
        return "REACHABLE".equals(word) || "STALE".equals(word) || "DELAY".equals(word) || "PROBE".equals(word)
            || "FAILED".equals(word) || "INCOMPLETE".equals(word) || "PERMANENT".equals(word) || "NOARP".equals(word);
    }

    /** MAC 打码：只留后 4 位，日志里既认得出是不是同一台设备，又不留整串地址。 */
    private static String maskMac(String mac) {
        if (mac == null) return "-";
        String text = norm(mac);
        if (!text.matches("[0-9a-f]{2}([:-][0-9a-f]{2}){5}")) return text.isEmpty() ? "-" : text;
        return "**:**:**:**" + text.substring(12);
    }

    // ---------------------------------------------------------------- 系统软热点实时状态

    /**
     * 系统软热点的实时状态，返回 {实际频率 MHz, 实际 BSSID, 客户端数, 读法}；读不到给 {"0", "-", "-1", "-"}。
     *
     * 为什么非要这一段：系统热点配置（`getSoftApConfiguration`）里的信道只是「配置里写的那个」，车机开热点时
     * 会自己挑别的频段（2026-12 实车：配置信道 3 / 2422 MHz，实际开在 5180 MHz 36 信道）。按配置信道下发的
     * 连接串手机照着找网就是找不到——这就是「热点开着、手机一直不上来」的真正原因。`dumpsys wifi` 里的
     * `SoftApInfo` 才是系统自己报的实际值。
     *
     * 客户端数取 `mSoftApTetheredEvents` 里时间戳最大的那条：它就是最近一次热点状态变化后的连接数，
     * 比按蓝牙 MAC 去 ARP 里找靠谱（手机连热点常用随机 MAC，与蓝牙地址对不上）。
     */
    private static String[] liveFacts() {
        String output = exec("/system/bin/sh", "-c", LIVE_COMMAND);
        if (output == null || output.trim().isEmpty()) return new String[]{"0", "-", "-1", "-"};
        int frequency = 0;
        String bssid = "-";
        // 当前活跃的 SoftApManager 排在 dumpsys 最前面，停掉的那些 map 是空的：取第一个带合法频率的即可。
        Matcher blocks = LIVE_BLOCK.matcher(output);
        while (blocks.find()) {
            String body = blocks.group(1);
            int value = intOf(body, "frequency");
            if (!isChannelFrequency(value)) continue;
            frequency = value;
            String mac = macOf(body, "bssid");
            if (usableMac(mac)) bssid = norm(mac);
            break;
        }
        int clients = -1;
        int eventFrequency = 0;
        long newest = -1L;
        Matcher events = LIVE_EVENT.matcher(output);
        while (events.find()) {
            String body = events.group();
            long stamp = longOf(body, "time_stamp_millis");
            if (stamp < newest) continue;
            newest = stamp;
            int count = intOf(body, "num_connected_clients");
            if (count >= 0) clients = count;
            int value = intOf(body, "channel_frequency");
            if (isChannelFrequency(value)) eventFrequency = value;
        }
        if (frequency == 0) frequency = eventFrequency;
        boolean any = frequency > 0 || !"-".equals(bssid) || clients >= 0;
        return new String[]{String.valueOf(frequency), bssid, String.valueOf(clients), any ? "dumpsys" : "-"};
    }

    private static int intOf(String text, String key) {
        Matcher matcher = Pattern.compile(key + "\\s*=\\s*(-?\\d+)").matcher(text);
        if (!matcher.find()) return -1;
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static long longOf(String text, String key) {
        Matcher matcher = Pattern.compile(key + "\\s*=\\s*(-?\\d+)").matcher(text);
        if (!matcher.find()) return -1L;
        try {
            return Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static String macOf(String text, String key) {
        Matcher matcher = Pattern.compile(key + "\\s*=\\s*([0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5})").matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** 是不是一个真实信道频率（2.4 GHz 的 14 个信道 + 5 GHz 段）。 */
    private static boolean isChannelFrequency(int value) {
        return (value >= 2412 && value <= 2484) || (value >= 4900 && value <= 5925);
    }

    // ---------------------------------------------------------------- 工具

    private static String readFile(String path) {
        FileInputStream in = null;
        try {
            File file = new File(path);
            if (!file.isFile() || !file.canRead()) return null;
            in = new FileInputStream(file);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            int total = 0;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
                total += count;
                if (total > 256 * 1024) break;
            }
            return new String(out.toByteArray(), UTF8);
        } catch (Throwable t) {
            return null;
        } finally {
            closeQuietly(in);
        }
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

    private static void closeQuietly(InputStream in) {
        if (in == null) return;
        try {
            in.close();
        } catch (Throwable ignored) {
            // 忽略。
        }
    }

    /** 像不像一块网卡的 MAC：6 组十六进制、不是占位值/全 0/全 F、不是组播。 */
    private static boolean usableMac(String mac) {
        if (mac == null) return false;
        String text = mac.trim().toLowerCase();
        if (!text.matches("[0-9a-f]{2}([:-][0-9a-f]{2}){5}")) return false;
        String normalized = text.replace('-', ':');
        if ("02:00:00:00:00:00".equals(normalized)
            || "00:00:00:00:00:00".equals(normalized)
            || "ff:ff:ff:ff:ff:ff".equals(normalized)) {
            return false;
        }
        try {
            if ((Integer.parseInt(normalized.substring(0, 2), 16) & 1) == 1) return false;
        } catch (NumberFormatException e) {
            return false;
        }
        return true;
    }

    private static String norm(String mac) {
        return mac.trim().toLowerCase().replace('-', ':');
    }

    /** `SoftApConfiguration` 的频段常量是按位的：1 = 2.4 GHz，2 = 5 GHz，4 = 6 GHz，8 = 60 GHz。 */
    private static String bandText(Object value) {
        if (!(value instanceof Integer)) return "-";
        // getBand() 给的是按位的频段表（WifiScanner.WIFI_BAND_*）：1 = 2.4 GHz、2 = 5 GHz、4 = 6 GHz、8 = 60 GHz。
        // 实测车机把实际开在 5 GHz 的热点报成 6（2 | 4 = 5 GHz 与 6 GHz 两个位一起给）：车机这套互联协议只用 2.4 / 5 GHz，
        // 所以有 5 GHz 位就按 5 GHz 认，其次 2.4 GHz；6 GHz、60 GHz 只在上面两位都没有时才认。
        int mask = (Integer) value;
        if ((mask & 2) != 0) return "5";
        if ((mask & 1) != 0) return "2";
        if ((mask & 4) != 0) return "6";
        if ((mask & 8) != 0) return "60";
        return "-";
    }

    /**
     * 新式热点配置里的信道：0 表示由系统挑（或者读不到）。
     *
     * 频段那个字段不可靠（实测车机把 5 GHz 报成 6），信道才说得清实际落在哪一段：149 就是 5 GHz 的 5745 MHz。
     */
    private static int channelOf(Object config) {
        try {
            Object channel = call(config, "getChannel");
            if (channel instanceof Integer && (Integer) channel > 0) return (Integer) channel;
        } catch (Throwable ignored) {
            // 安卓 11 以前没有这个接口。
        }
        try {
            Object channels = call(config, "getChannels");
            if (channels instanceof android.util.SparseIntArray) {
                android.util.SparseIntArray array = (android.util.SparseIntArray) channels;
                if (array.size() > 0 && array.keyAt(0) > 0) return array.keyAt(0);
            }
        } catch (Throwable ignored) {
            // 安卓 13 起才有 getChannels()。
        }
        return 0;
    }

    /** 老接口把频段放在隐藏字段 `apBand` 里（0 = 2.4 GHz，1 = 5 GHz）。 */
    private static String bandLegacy(WifiConfiguration config) {
        try {
            java.lang.reflect.Field field = config.getClass().getField("apBand");
            return field.getInt(config) == 1 ? "5" : "2";
        } catch (Throwable t) {
            return "-";
        }
    }

    /** 老接口的信道放在隐藏字段 `apChannel` 里（0 = 由系统挑）。 */
    private static int channelLegacy(WifiConfiguration config) {
        try {
            java.lang.reflect.Field field = config.getClass().getField("apChannel");
            int channel = field.getInt(config);
            return channel > 0 ? channel : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static Object service(String name, String stub) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        if (!(binder instanceof IBinder)) return null;
        return Class.forName(stub).getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    /** 按名字找无参方法并调用（参数形状按名字找，不依赖接口编号）。 */
    private static Object call(Object target, String name) throws Exception {
        for (Method method : target.getClass().getMethods()) {
            if (name.equals(method.getName()) && method.getParameterTypes().length == 0) {
                return method.invoke(target);
            }
        }
        return null;
    }

    private static String text(Object value) {
        if (!(value instanceof String)) return null;
        String text = stripQuotes((String) value);
        return text == null || text.isEmpty() || "<unknown ssid>".equals(text) ? null : text;
    }

    private static String stripQuotes(String value) {
        if (value == null) return null;
        String text = value.trim();
        if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            text = text.substring(1, text.length() - 1);
        }
        return text;
    }

    private static String base64(String text) {
        return android.util.Base64.encodeToString(text.getBytes(UTF8), android.util.Base64.NO_WRAP);
    }
}
