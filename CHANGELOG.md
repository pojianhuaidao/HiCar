> 版本号说明：0.3.62 / 0.3.63 / 0.3.64 已由 12-20 的另一条工作线占用（`8407b7f`、`d3c1b89`、`3a91587`、`004adef`，未并入 `main`，`output/` 里也有同名旧 APK：`HiCar-0.3.62-release-8407b7f.apk`、`HiCar-0.3.63-release-3a91587.apk`）。本线接着 0.3.61 往下修，占 0.3.65，避免现场混包。

## 0.4.1（依赖瘦身：删 zxing、开 R8 裁剪）

0.4.0 包 11.11 MB，拆开看 dex 占 9.00 MB（81.4%），其中本工程自己的类只有 1744 个（8.9%），其余全是第三方：Compose 约 8667 类、BouncyCastle 约 4262 类、zxing 291 类。横向对比原厂 HiCar 2.1（6.85 MB，dex 4.72 MB）：原厂用 androidx.appcompat/constraintlayout 传统 View 体系，**不含** Compose、BouncyCastle、zxing、coroutines、serialization。据此按「实际使用面」裁掉两处真多余的部分。

- 删除（zxing）：0.4.0 删掉无线界面后，ui/QrCode.kt（QrCodes.encode / QrCodeImage）已无任何调用方，只有测试在用；连同 QrCodesTest、libs.versions.toml 的 zxing 版本与 zxing-core 库条目、pp/build.gradle.kts 的依赖声明一并删除。二维码内容生成（core/nearby/PairingQrCode）是纯字符串拼装，不依赖 zxing，未受影响。
- 启用（release 代码裁剪）：isMinifyEnabled = true + isShrinkResources = true，规则文件新增 pp/proguard-rules.pro。策略是**只裁剪、不混淆**：-dontobfuscate 保留类名与方法名，-keepattributes 保留行号与异常表，车机现场抓到的崩溃堆栈与日志类名照旧可读。默认规则用 proguard-android.txt（不做额外优化），进一步降低对认证与协议时序的影响。
- 保留规则（proguard-rules.pro）：入口只兜 MainActivity 与 startup/** 的类名；core/** 只保类名不保成员（允许裁未用代码、日志类名不丢）；BouncyCastle 只 -keep 实际用到的 org.bouncycastle.math.ec.rfc7748.**（X25519）与 fc8032.**（Ed25519），其余含 pqc/picnic 那 1.2 MB 数据文件全部裁掉；kotlinx.serialization.json.** 兜底保留。本工程没有 @Serializable 数据类、也没接序列化编译器插件，因此不需要序列化器保留规则。
- 预期体积：BouncyCastle 裁剪与 zxing 移除合计约 3 MB 以上，目标从 11 MB 降到 7~8 MB 区间（以 CI 实际产物为准）。
- 风险与验证：R8 会介入 core/auth 认证链路的可达性分析（代码未改）。装车后必须验证：首次 PIN 配对能出连接码并配对成功、插线投屏正常、拔线重插可再连、设置页与诊断页正常。若出现认证异常，回退手段是把 isMinifyEnabled 改回 alse 重出包，源码无需回滚。
- 版本：ersionCode = 377，ersionName = "0.4.1"。
## 0.4.0（纯 USB 有线：app 层无线代码整体删除）

按车主口径收敛为「官方 HiCar 无线版的补充件，只做 USB 数据线」：无线扫码、蓝牙回连、车机热点那一整套从 app 层物理删除，只留 USB 有线 + 有线认证（PIN 配对必留），不再抢无线的蓝牙与 WiFi 资源。

- 删除（无线调度与平台外壳，app 层）：`wireless/` 下的 WirelessController、WirelessService、WirelessStartFlow、WirelessState、WirelessNetworkPlan、WirelessPermissions、WirelessPlatformExecutor、ReconnectBeacon、ReconnectBeaconMachine、ReconnectPolicy、LePairing、LePairingSession、SleepSignals、StsVariantStore、WifiRestore、BluetoothConnectionReceiver；`wifi/` 下的 AdbHelper、AdbHelperAndroid、AdbShellAndroid、CarHotspotAuto(Android)、ScanPause(Android)、ShellHotspotProbe、ShellSoftApRebuild、ShellWifiSwitch 与四个反射入口 Main。
- 删除（界面）：WirelessScreen、WirelessSettingsSection、WirelessTexts、WirelessNetworkViews、CarHotspotAutoSettingsSection、CarHotspotRebuildSettingsSection、LePairingSettingsSection、ScanPauseSettingsSection、ReconnectReminderDialog、ConnectedDevicesSection（「已配对手机」页随无线数据源一起下线）、BluetoothSettingsSection。
- 删除（设置与诊断）：WirelessPreferences、WirelessNetworkPreferences、ReconnectReminder、CarHotspotAutoReader、HotspotSnapshot、AppExit（退出时重开车机热点）；诊断报告去掉「只用数据线连接 / 无线方式 / 车机热点配置 / 网络现场快照 / 自建热点 / 自动连接手机 / 用无线连成功过的手机 / 无线缺的权限」与热点指纹、热点逐路读取那一段。
- 删除（清单声明）：主清单的 `.wireless.WirelessService`、`.wireless.BluetoothConnectionReceiver`；debug 清单的 `.demo.ReconnectNowActivity`（仅调试的主动回连入口，连同实现文件一起删）。
- 简化（首页）：「关闭有线」开关与无线那一栏删除，卡片只显示有线状态；空闲态沿用「等待插线」+ 插线提示；页脚固定「仅 USB 数据线」；未插线时的琥珀提示条只留有线自己的结束原因。
- 简化（连接主界面）：去掉无线让出（`yieldToWired`）、启动自动扫码（`startDefaultScan`）、熄火判断（`SleepSignals`）、两种连接互斥判断；开机分支只剩「等插线 / 等系统插线拉起」；退出应用不再等无线收手、不再重开车机热点，只停连接、结束后台进程。
- 保留（一行未动）：`platform/usb`、`platform/net`、`core/auth` 有线认证（PIN 配对与 STS 全流程、报文形态与 0.3.75 逐字节一致）、`core/dmsdp`、`core/hisight`、`core/session` 的 ReceiverSession、`app/connection` 有线状态机与 UsbAutoConnect、开机自启与「开机后台等插线」静默链路。
- 本版未动（后续再清）：`core/nearby` 的 BLE 广播与 GATT、`core/session` 的 WirelessReceiverSession/WirelessRunnerBridge、`platform/wifi`、`platform/bluetooth`——这几块要先逐文件确认有线控制通道有没有引用，车机当前失联不能回归，先不冒险删。
- 版本：`versionCode = 376`，`versionName = "0.4.0"`。

上车口径：装本包 → 设置里确认「开机自动打开」「开机后台等插线」都是开的 → 插数据线即连（首次仍要 PIN 配对、同意 VPN 授权与通知权限）→ 拔线即停。首页不再有扫码 / 二维码 / 关闭有线开关。

## 0.3.75（应答回带对端服务身份；修 peerUserType 字符串解析）

12-28 12:17 诊断日志（`hicar-diagnostics-20261228-121742.txt`，0.3.74 包，7467 行）把 0.3.74 的三处留证读成了结论：12:17:09 `PIN_PAIRING` 配对落库成功、真机首帧视频；12:17:37 断开重连 `TRUSTED_RECONNECT` → 12:17:38 `0x8080 / errorCode=17`，与 07:28 那趟完全同形，第三趟仍是「重配救不回 authId 关联」。

- 判读（三条留证）：`配对报文原文(0x1/0x2/0x3)` 显示手机在 PAKE/交换阶段**既不带 `key_alias` 也不带 `serviceType`**，`0x0001` 只有 `version/support256mod/operationCode`；`STS 开始请求原文`（437 字符）显示手机**带了**服务身份——`pkgName=com.huawei.hicar`、`serviceType=53465854455354`（十六进制文本，即 `SFXTEST`）、`peerUserType="1"`、`keyLength="16"`、`peerAuthId` 128 字符；`STS-START 对端请求字段` 里 `peerUserType` 一直打印成 `-`。
- 定因分流：`serviceType` 有值而手机仍报 `generate_service_id Service type length is: 0`，按既定分流落「service_id 生成与本地分区键解耦」这一支——缺的是给手机的 service type，不是签名口径。
- 修复（`peerUserType` 解析）：真机发的是字符串 `"peerUserType":"1"`（与 `keyLength` 同款），`HiChainParse.authStartRequest` 原实现只走 `intValue`，字符串一律返回 null，诊断里永远是 `-`。改为「字符串优先、数字兜底」，与 `keyLength` 写法对齐。
- 重开（服务身份镜像，默认开）：`HiChainBuild.authStartResponse` 增加 `mirrorPkgName / mirrorServiceType` 两个可选参数，`KeyAgreement.startResponse` 按开关把对端带来的 `pkgName`、`serviceType` 追加在 7 个原字段之后；原 7 个字段的取值与顺序不动，配对阶段 `0x0001/0x0002/0x0003` 报文不受影响。取值先过 `safeToken`（只收字母数字与 `._-`、长度 ≤64），带引号/空格一律丢弃，避免把对端内容拼坏 JSON。
- 纠正（撤回依据不成立）：0.3.74 撤回镜像的依据是「原厂车机应答只回 7 个字段」，来源为 `core/auth/src/test/resources/.../accessory-vectors.json`——该文件 `service` 段是 `{"packageName":"org.example.auth","serviceType":"EXAMPLE"}`，`repo/` 下另有一份同源副本，实为上游社区项目 OpenHC 的测试样例，不是原厂抓包或原厂实现，不足以否证真机行为。
- 开关：`AuthCompatFlags.mirrorPeerService`（`-Dhicar.mirrorPeerService=false` 可回退到 0.3.74 的 7 字段形态），`describe()` 增加「服务身份镜像=开/关」，STS 诊断行写出实际下发的字段集。
- 测试：`HiChainMessagesTest` 补字符串形态 `peerUserType` 解析、镜像追加（原 7 字段不动、`pkgName` 在前）、非法字符不过滤进报文三种情形；C 向量与整条会话字节流比对（`CVectorsTest`、`HiCarAuthSessionTest`）在用例前锁回 7 字段、用例后恢复真机默认值，向量仍逐字节不变。
- 版本：`versionCode = 375`，`versionName = "0.3.75"`。

上车口径：装本包 → 手机删掉车机记录 → 重新 PIN 配对（等首帧视频跑通）→ 断开等自动免码回连。看 `STS-START 对端请求字段 … 应答字段=…（另镜像 pkgName=…、serviceType=…）` 这行确认镜像已下发；若仍 17，同时抓手机侧 `hilog -e HiChain` 看 `generate_service_id Service type length is:` 是否还报 0——不再报 0 说明这一层已收紧，下一步转 meta node 写入（`addMultiMembersExt … ret:8195`）。

## 0.3.74（配对阶段原文留证；STS 请求字段落日志，镜像方案被向量反证撤回）

12-28 07:30 诊断日志（`hicar-diagnostics-20261228-073001.txt`，0.3.73 现场，6489 行）把 0.3.73 的待办跑完了：07:29:22 手机删记录后重新 PIN 配对，`[2] Authenticated(PIN_PAIRING)` → 建直连组 5745MHz → `VideoStarted(2400x896@60)`，投屏跑通；07:29:55 断开重连，`[3] AuthStarted(TRUSTED_RECONNECT)` → `收到 0x8080，不回` → `免码回连被手机拒绝（errorCode=17）`。也就是说**重配之后免码回连仍然 17**，0.3.73 的「不作废、不重拨、不推进」行为符合预期，结论落在「重配救不回 authId 关联」这一层。

- 撤回（镜像服务身份）：本轮先按 12-27 hilog 的 `generate_service_id Service type length is: 0` 试着把手机开始请求里的 `pkgName` / `serviceType` 镜像回 `0x8011` 应答，被 C 参考向量反证——向量里手机开始请求带 `pkgName/serviceType`，而原厂车机应答只回 `authData/challenge/epk/salt/version/peerAuthId/peerUserType` 七个字段，镜像会让报文偏离原厂形态；何况那句 length 0 是手机自己取不到 service type，回读车机镜像改不了它。改动已撤回，`authStartResponse` 保持 0.3.73 的报文形态。
- 新增（STS 请求字段落日志）：`StsStartRequest` 增加 `pkgName / serviceType / peerUserType / peerAuthIdText` 四个只读字段，`HiChainParse.authStartRequest` 解析时保留（手机不带就是 null，不影响原有字段解析与拒收口径）；`KeyAgreement.startResponse` 落一行「STS-START 对端请求字段 …」。下一轮不必再靠推断「手机到底带没带服务身份」。
- 新增（STS 开始请求原文）：`authStartRequest` 把手机这条请求整条原文按 2000 字符截断落诊断，未知字段不再被解析器丢掉。
- 新增（配对阶段原文）：`KotlinAccessoryAuthenticator.deserialize` 对 `0x0001 PAKE`、`0x0002 PAKE 确认`、`0x0003 交换` 三类请求各落一行原文（同样截 2000 字符）。手机侧 `addMultiMembersExt [HICHAIN] fail ... ret:8195`、`get meta node info fail` 要看的就是这一步它带了什么，此前一直没有留证。
- 测试（单测随改）：`HiChainMessagesTest` 用例改为 `authStartRequestKeepsServiceIdentityForDiagnostics`——验证四个字段能被解析保留、手机不带时一律 null、应答仍逐字等于原厂七字段形态。
- 版本：`versionCode = 374`，`versionName = "0.3.74"`。

上车口径：装本包 → 手机删掉车机记录 → 重新 PIN 配对待投屏跑通 → 断开让车机自动免码回连（预期仍 17）→ 设置 → 诊断 → 导出日志。要看三处新证据：`配对报文原文(0x1/0x2/0x3…)`、`STS 开始请求原文(…字符)=`、`STS-START 对端请求字段 pkgName=… serviceType=…`。这三条决定下一层是「手机侧 serviceId / meta node 建不起来」还是「本机下发的服务身份形态不对」。

## 0.3.73（关掉 STS 口径穷举，口径钉在锚点，供手机重配验证）

- 关闭（默认关掉口径穷举）：`StsProofVariants.sweepEnabled` 默认 `false`（单测用 `-Dhicar.stsSweep=true` 打开）。12 套口径已由 0.3.71 十二个固定口径包逐个证伪，车上再自动重拨只会烧测试轮次，还会把「重配后 authId 是否同形」这条证据搅混。
- 新增（钉死语义）：`StsProofVariants.pinned = isFixed || !sweepEnabled`。钉死时口径不推进、17 不排自动重拨、本机配对记录不作废——重配验证可以连着免码回连几趟取证，不必每失败一次就回手机重扫。
- 修复（存量变体号）：`StsVariantStore.restore` 在穷举关闭时把车上残留的变体号清回锚点 `ANCHOR_VARIANT=0`（0.3.60 现场口径），并把 `sweep_done` 置真、套数清零，避免新包装上仍按上一轮的 #4/#7 签。
- 修复（17 分支）：`WirelessController` 的「钉死口径」收尾从 `isFixed` 放宽到 `pinned`，日志按「固定口径测试包 / 口径穷举已关闭」分别说明；`noteSweepReject`、`advance`、`restartSweep`、`sweepDone`、`syncKeepRecord` 全部加穷举关闭保护，套数与自动重拨不再被推起来。
- 诊断：`AuthCompatFlags.describe()` 增加「STS口径穷举=开/关」一项，起连日志即可确认本包不吃自动换口径。
- 上车口径：手机删掉车机记录 → 重新扫码/PIN 配对 → 断开重连，看免码回连是否仍回 `0x8080 / errorCode=17`；仍未过则本趟结论直接落在「重配也救不回 authId 关联」这一层。

## 0.3.72（报文 authId 改 32 字节二进制，证明原文 id 同形；修 17 分支误删记录）
修复（本机下发的 authId 形态错）：手机侧 authId 一律 64 位十六进制文本，而交换阶段（0x0003 EXCHANGE）解析出来的是 32 字节二进制。0.3.71 及以前把 64 位十六进制按 64 字节 ASCII 原样塞进报文（`hex()` 之后 128 个字符），手机 hichain 按 32 字节二进制建索引查对端记录，于是 `AuthMetaGetPeerMetaNodeIdByPeerAuthId# not found by authId` / `get meta node info fail`，免码门禁永远不放行。新增 `hichain/AuthIdForms` 做形态换算：线上（协议/存储主键）一律换算成 32 字节二进制；长度不是 64、或含非十六进制字符的 authId 原样返回，不做猜测性转换。
新增（形态开关）：`AuthCompatFlags.authIdWire` 默认 `true` 走二进制口径，`false` 保持 0.3.71 的 ASCII 文本口径；单测由 `core/auth/build.gradle.kts` 的 test 任务注入 `hicar.authIdWire=false`，C 参考实现向量逐字节不变。
修复（证明原文与报文打架）：`StsProofVariants` 拼证明原文时 `id_peer` / `id_self` 改用与报文同形的 32 字节二进制，不再出现「报文一套形态、证明原文另一套形态」。
修复（本地库两把键）：`KotlinAccessoryAuthenticator` 的二进制键与旧 ASCII 键分开读写，旧键保留读兜底——配对按 32 字节落库、回连按 64 字节查导致查不到的问题一并收掉。
修复（17 拒绝分支运算符优先级）：`&&` 优先级高于 `||`，原写法等价于 `(drop && !keep && 删主键) || 删旧形态键`，只要旧形态键非空，哪怕 `dropStaleRecordOnReject=false` 也会去删记录，把「只标待重配」的语义打破。整体加括号，删旧形态键同样受开关约束。
测试（补回被误删的单测）：`stalePairingRepairIsOffByDefault` 恢复，首轮 CI 52087757055 因该记录缺失失败，第二轮 52088451183 通过，Release `build-179-0.3.72`。
上车口径：装本包直接点开始连接，看报文 `EXCHANGE` 里的 authId 是否为 32 字节、证明原文 id 是否同形；手机侧不再打 `not found by authId` 且不进 17、收到 STS-END 进投屏即成立。仍 17 则转 `key_alias` / `peerUserType` / `service_id` 方向。

## 0.3.71（12 套 STS 口径拆成 12 个固定口径测试包）

0.3.70 把「17 后推进 + 被动重拨」修顺了，但一趟串跑 12 套仍然慢：被动轮数上限、17 冷却、记录作废、补配对入口，任何一环收口都会让这一趟提前结束，现场常常只验到一两套。这次按车主的要求改成**一包一套**：一个 APK 只钉死一套 STS 证明签名口径，装一个测一个，被 17 拒就是这一套的结论，不再推进、不再收口。

- 新增（固定口径旁路）：`StsProofVariants` 加 `forced`（默认 -1）与 `isFixed`，`current` 改成带 getter 的属性——`forced >= 0` 时读到的永远是那一套。`StsVariantStore.restore` 此时不读不写盘（车上存量变体号顶不掉测试包），`advance` 不推进，`syncKeepRecord` 让 `keepPairingRecordOnReject` 恒为真，换包不重新 PIN 配对。
- 新增（17 分支结论化）：`WirelessController` 在固定口径下不进穷举分支——不开补配对入口、不进 `Peer(17)` 冷却、不重拨，只打「本包结论＝这一套口径不成立，请装下一个测试包」并在首页提示口径编号。
- 新增（构建侧 flavor）：`app/build.gradle.kts` 默认 `buildConfigField("int","STS_VARIANT","-1")`；传 `-PstsVariants=true` 才按 `StsProofVariants.ORDER` 生成 12 个 flavor（`v0/v1/v2/v3/v8/v9/v4/v5/v6/v7/v12/v13`），各自覆盖 `STS_VARIANT` 与 `versionNameSuffix`。不传参数时无 flavor，正式构建的任务名、输出路径、版本号全不变。
- 新增（CI 旁路 job）：`.github/workflows/android.yml` 加 `sts-variants` job，仅 `workflow_dispatch` 触发，`./gradlew assembleRelease -PstsVariants=true` 一次出 12 个包，逐个 `check_signing.py` 校验正式签名后上传 artifact，并发布 `sts-variants-<run>` 预发布 Release（不打 `make_latest`，不动正式 latest）。
- 测试包不覆盖 `versionCode`：12 个包与同一提交的正式包同为 371，可互相覆盖安装，装错不用先卸载；靠 `versionName`（`0.3.71-v8`）与首页版本行区分。

上车口径：装 `v0` → 车上点开始连接 → 手机免码回连 → 17 就换下一个包，全程不需要删手机记录、不需要重新扫码。某一套跑通会打「STS 证明签名口径 `#N(...)` 被手机认可」。12 个包全 17 则说明 17 不在签名原文口径上，下一层转 `key_alias` / `peerUserType` / `service_id` / 手机侧 hilog。详见 `docs/0.3.71-20261227.md`。

## 0.3.70（收尾不再白撞车机热点；12 套口径不再被 4 轮上限截断）

12-27 13:25 诊断日志（`hicar-diagnostics-20261227-132520.txt`，0.3.69 现场，1377 行）先排掉一个误判：投屏链路本身正常——13:24:48 PIN 配对成功 → 13:24:53 建直连组 `DIRECT-S2-HiCar` / 5745MHz → 13:24:57 手机连上 192.168.49.2 → 13:25:00 `VideoStarted(2400x896@60)`，解码器 `c2.unisoc.avc.decoder`、丢帧 0。13:25:07 手机发来 `{"isUserDisconnect":0}`、13:25:08 `Ended(投屏结束（PEER_TEARDOWN）)` 是车主在手机上主动结束投屏，不是故障，不作追查线索。真正该修的是下面两处。

- 修复（收尾不再无条件补开车机热点）：`restoreCarHotspot` 里 0.3.57 起写死的 `val disturbed = true` 撤掉，回到「这次真动过热点才补开」（`hotspotMayBeOff || 直连组 && 自动开热点`）。0.3.57 写死的代价是每轮连接收尾都去补开一次：现场 4 轮连接打了 4 次「车机热点没能开回来（UNSUPPORTED／ADB_OFF）」。这轮热点从头到尾由系统 tethering 持有（`dumpsys` 里 `TetheredHotspot` uid=1073 pid=1806 `com.android.networkstack.tethering`，全日志没有一次 `stopSoftAp`/`startSoftAp`），本应用既没停过也没开过，收尾补开只是白撞一次连不上的本机 ADB。没动过热点的收尾只记一行「这次没动车机热点，收尾不碰它」。
- 修复（确认开不了就不撞第二次）：`Attempt` 新增 `hotspotOpenRejected`，`hotspotSwitch` 的 `open()` 一旦返回失败（ADB 连不上 / 系统没有接口 / 没授权）就置位，`restoreCarHotspot` 据此跳过补开——同一套打不开的理由，隔一分钟再试一遍也还是打不开。
- 修复（12 套口径不再被被动轮数上限截断）：`STS_SWEEP_PASSIVE_LIMIT = 4` 原本每趟被动重拨都无条件 `stsSweepPassiveRounds++`，而这个上限的本意只是「手机压根没连上来的空转轮数」。现场因此只试到 `#0`、`#1` 两套就被收口去摆二维码，12 套永远走不完。现在收到 17（= 手机确实自连、套数真推进）就把计数清零，只有真正等不到手机时才累计到 4 轮收口。

上车口径不变：PIN 配对 → 拆链 → 开广播等手机自连、按 12 套口径逐套试。日志关键字：17 后应连续出现 `#0 → #1 → #2 → #3 → #8 → #9 → …`；收尾不再出现「车机热点没能开回来」。

## 0.3.68（口径穷举改走被动通道，17 后不再自锁免码门禁）

12-23 20:40 诊断日志（`hicar-diagnostics-20261223-204057.txt`，0.3.67 现场，25357 行）证明 0.3.65 以来那条「17 后自动换下一套口径」的路在**拨号方式和门禁标记**两处各断一次，12 套口径实际上只走到第 2 套（`#3`、`#8`）就再也推不动：

- 断点一（拨号方向错了）：17 之后 `scheduleStsSweepReconnect` 走的是 `beginReconnect` → `Kind.RECONNECT`，即**车机主动拨手机**。现场第 4 次、第 9 次两次主动拨，手机都只连上控制通道 1~2 秒就自己关掉（日志「主动回连没成（手机关了蓝牙控制通道）」），认证子通道根本没建立，STS-START 一次都没发出去——变体号虽然推进了，但没有任何一套被真正验过。反过来，只要车机开着广播等，手机 1~2 秒内必定自己连上来并走 `TRUSTED_RECONNECT`（第 7 次、第 10 次现场即如此）。
- 断点二（门禁被自己关掉）：17 时 `KotlinAccessoryAuthenticator` 在穷举期确实没删记录，但**仍然 `markReconnectPending`**，把记录标成「待重配」。而「待重配」正是免码门禁的开关：下一趟手机自连上来时本机按未信任处理（`isReconnectPending → peerTrusted=false`），握手完就收尾，日志停在第 10 次的「手机按旧记录免码回连被拒（NotTrusted）」，连 STS-START 都不发。

修复：

- 修复（穷举改走被动通道）：`scheduleStsSweepReconnect` 不再调 `beginReconnect`，改为 `begin(Kind.AUTO, bluetoothTrigger = "STS 口径穷举")`——清掉 0x180F 补配对入口与排队退避后重新开广播，等手机自己连回来。日志改为「口径穷举：重新开广播，等手机自己连回来」。
- 修复（穷举期不标待重配）：`KotlinAccessoryAuthenticator` 在 `StsProofVariants.keepPairingRecordOnReject` 为真时不再调用 `trustStore.markReconnectPending`，`pending = false`，记录原样保留、免码门禁保持开着。日志改为「口径穷举中：本机配对记录原样保留、不标待重配」。12 套走完（`finishSweep`）后恢复 0.3.22 起的「17 后作废记录 + 进冷却」旧口径。
- 语义澄清：12 套已经是「哈希口径(2) × id 编码(2) × 拼接顺序(3：self-first / 公钥成对 / peer-first)」的完整组合，`#8/#9/#12/#13` 就是 peer-first 那一族，无需再补差集。

上车口径不变：PIN 配对 → 拆链 → 免码自动跑 12 套。这次应当能连续看到 `#8 → #9 → #4 → …` 一串 STS-START；某套后出现 `STS-END` + 直连组 + `VideoNegotiated` + `PROJECTING` 即锁定该口径。若 12 套全 17，说明 17 确实不在签名原文上，下一层转 `key_alias` / `peerUserType` / `service_id` / 手机侧 hilog——届时本机身份与服务端注册表是否一致会成为首要嫌疑。

## 0.3.67（补上「对端在前」这一族口径 + 穷举不再被蓝牙名卡住）

12-23 17:56 诊断日志（`hicar-diagnostics-20261223-175608.txt`，0.3.66 现场，22348 行）把 0.3.66 的穷举断点定死了：17:47:11 新进程 `AuthStarted(PIN_PAIRING)` 配对落库成功（PAKE 16B 指纹 `e5b7ae9b23ab7785`），17:47:14 `Authenticated(PIN_PAIRING)` 并投屏跑通；17:47:38 免码回连 `AuthStarted(TRUSTED_RECONNECT)`，STS-START 口径 `#2(raw,id=ascii,self-epk-pair)` → 手机 `0x8080/errorCode=17` → 本机按 0.3.66 设计保住记录、标待重配、3 秒后自动按 `#3(raw,id=bin,self-epk-pair)` 重拨 → **重拨在拨号前就放弃了**：「读不到这台手机的蓝牙名，不拨（STS 口径穷举重拨）」（第 21348 行）。整轮穷举因此永远停在第 1/12 套。

- 修复（蓝牙名读不到不再阻断重拨）：`WirelessController.beginReconnect` 新增 `requirePhoneName`（默认 `true`，其它入口行为不变）。读到名字时顺手记进 `WirelessPreferences.rememberPhoneName`；读不到时先用上次记下的名字接着拨，口径穷举的重拨传 `requirePhoneName = false`，连缓存都没有就用地址顶替当业务标签——拨号只用地址，名字只是请手机开认证子通道时带的标签，日志会写明「用上次记下的…接着拨」或「用地址顶替」。
- 修复（补上被漏掉的一族签名口径）：官方 hichain 的证明原文由同一个函数在两端拼装，**peer 在前、self 在后**；本机做服务端时 peer 就是手机，真正的原文应是 `epk_phone + id_phone + epk_car + id_car`。0.3.61 的 8 套（`self-first` / 公钥成对）全按「本机在前」，恰好一套都没覆盖这一族。新增 `FLAG_PEER_FIRST`（#8 ASCII raw、#9 bin raw、#12 ASCII sha256、#13 bin sha256），穷举顺序改为 `ORDER = 0,1,2,3,8,9,4,5,6,7,12,13`——现场存量 `#3` 的下一格就是最可能的 `#8`。
- 修复（验签与本机签名对称）：`KeyAgreement.endResponse` 原来硬编码「对端在前」且哈希只看 `rawProof`，与签名侧不同步（变体 #4..#7 时本机签 SHA-256、验签却拿原文比）。现与 `startResponse` 同一变体、把「自己」换成对端调 `buildProof`，哈希口径跟随变体；STS-END 日志改打 `describe(variant)`。
- 常量语义拆分：`StsProofVariants.COUNT` 改为**编号上界**（14），穷举套数看新增的 `SWEEP`（12），读盘校验改用 `isKnown()`——不再拿编号上界当循环上界（10/11 是含「公钥成对」位但被 peer-first 覆盖的空号）。
- 判定口径：上车后点一次「开始连接」走 PIN 配对，拆链后让它自己跑穷举。日志关键字 `STS-START 签名口径=#8(raw,id=ascii,peer-first)`；若某套之后不再出现 `0x8080/errorCode=17` 而是 `STS-END` + 投屏，则该套被认可并自动固定为现场口径。整轮 12 套全被拒则说明 17 不在签名原文上，下一层查 `key_alias`、`peerUserType`、`service_id` 与手机侧 hilog。

## 0.3.66（穷举真正能跑完：PIN 配对成功不再当成「口径跑通」收口）

12-23 12:20 诊断日志（`hicar-diagnostics-20261223-122039.txt`，0.3.65 现场，20260 行）证明 0.3.65 的穷举仍然只跑到 `1/8`。时间线：12:18:04 车主点「开始连接」→ 12:18:09 `AuthStarted(PIN_PAIRING)`（手机握手 `has_pin=true`，本机无可用配对记录）→ 12:18:11 `Authenticated(PIN_PAIRING)`，PAKE 16B 密钥（指纹 `61f0409db32c2c99`）→ 12:18:19 投屏跑通后拆链 → 12:18:39 `AuthStarted(TRUSTED_RECONNECT)`，STS-START 口径 `#1(raw,id=bin,self-first)` → 手机 `0x8080/errorCode=17` → **本机当场把这条刚建好的记录作废，剩余记录数=0** → 12:18:39.794「第 1/8 套口径被手机拒」→ 12:18:42 自动重拨 → 12:18:53 手机再按旧记录来，本机已经没有记录，判 `Ended(认证失败（NotTrusted）)`，穷举断在第 1 套。根因：0.3.65 把「认证跑通」一律当成「当前 STS 口径被手机认可」而 `finishSweep`，`keepPairingRecordOnReject` 跟着回 false；可 PIN 配对走的是 PAKE，压根没验过 STS 签名。首配成功反而把穷举的免作废保护关掉了。

- 修复（口径只在免码回连跑通时才锁定）：`WirelessController` 的 `SessionEvent.Authenticated` 分支改为按 `event.mode` 分流——`TRUSTED_RECONNECT` 跑通才 `finishSweep` 并打「被手机认可：固定为现场口径」；`PIN_PAIRING` 等其它模式调 `restartSweep`，日志写「配对跑通（…）：口径穷举重新开一轮——配对走 PAKE，不代表哪套 STS 证明签名口径被手机认可」。配对成功恰好说明手机侧记录刚刷新，之前的 17 不该算在这一轮头上。
- 修复（诊断自相矛盾）：`HiCarAuthSession` 的 17 收尾诊断原来固定写「本机这台的记录保留并标记为待重配」，实际认证层在穷举收口后是当真删记录，同一处现场同时出现「剩余记录数=0」和「记录保留」。现按 `AuthFailure.Peer.recordRemoved` 分两种说法：真删了写「车机侧这条记录已当场作废，去手机上删掉这台车机后重新扫码/输码配对」，保留才写「记录保留并标记为待重配」；`信任库记录数` 改称「拒绝前信任库记录数」，避免和删除后的实际条数混淆。
- 判定口径：修好后一次「首配成功 → 拆链 → 免码回连」应当连续打出「第 1/8」「第 2/8」……「第 8/8」，每趟之间不再出现 `NotTrusted`；某套之后不再有 `0x8080/errorCode=17` 且走到 STS-END 进投屏 → 该档就是手机认的；8 套全拒 → 17 与签名原文拼法无关，下一层转 `key_alias`（service_id + peer_id 生成规则）、`peerUserType`、`service_id` 常量与手机侧 hilog（重点 `hichain/deviceauth/verify`）。
- 未动：8 套签名拼法本身、STS-END 验对端口径、`peerUserType = 0`、PAKE、本机身份与长期公钥、签名配置、投屏与播放链路、无线方式（仍写死 WiFi 直连组）、热点参数、`repairStalePairing = false`。

## 0.3.65（口径穷举自己跑完：17 不再当场作废配对记录，8 套一口气试到底）

12-23 07:36 诊断日志（`hicar-diagnostics-20261223-073600.txt`，0.3.61 现场，39369 行）把 0.3.61 的穷举为什么跑不动钉死了。时间线：07:32:08 `AuthStarted(PIN_PAIRING)` → 07:32:11 PIN 配对落库 → 07:32:19 首帧视频（真机确认写入）→ 07:32:37 `AuthStarted(TRUSTED_RECONNECT)` → 07:32:38 STS 口径 `#0(raw,id=ascii,self-first)` → 手机 `0x8080/errorCode=17` → **本机当场把配对记录作废，剩余 0 台**，进 60 秒冷却并换到 `#1`。车主 07:32:54 点「开始连接」清掉冷却，07:33:06 手机仍按旧记录免码回连，本机却因为没有记录判 `Ended(认证失败（NotTrusted）)`，07:33:17 再起第 4 次连接。12-22 22:18 那份日志是同一形状。结论：17 后作废记录这个动作，把「换下一套口径再试」的前提取掉了——下一趟连 STS-START 都走不到就收尾，8 套口径永远停在第一套，每往下试一套都得人工重新 PIN 配对一次。

- 变更（认证层不再作废）：`StsProofVariants` 新增 `keepPairingRecordOnReject`。为 true 时 `KotlinAccessoryAuthenticator` 收到 17 不删本机配对记录，只 `markReconnectPending`，诊断行改成「口径穷举中：本机配对记录保留（errorCode=17），只标待重配」；为 false 时保持 0.3.22 起的原厂行为（当场作废）。
- 变更（穷举进度落盘）：`StsVariantStore` 增 `sweep_done` / `sweep_rejects`，配套 `sweepDone` / `sweepRejects` / `noteSweepReject` / `finishSweep` / `restartSweep` / `syncKeepRecord`。进度跨重开车机、重开应用累计，不会每次都从第 1 套重来。
- 变更（连接前同步）：`WirelessController.begin()` 一开始就 `StsVariantStore.syncKeepRecord(app)`。17 是手机回的，认证层在处理 17 那一刻就决定删不删记录，等失败收尾分支再设开关已经晚了一趟。
- 变更（自动穷举，不再要人守）：17 收尾分支改为——这一轮还没试完 8 套时，`pairingRejectedAt` 清零（不进冷却）、`pairingRejectStreak` 归零、不开 0x180F 补配对入口、直接 `handler.postDelayed` 3 秒后以 `byUser = true` 自动重拨，日志写「第 N/8 套口径被手机拒（17）：本机配对记录保留、不作风废，3000 毫秒后自动按 #K 重拨」。第 8 套也被拒才收口：`finishSweep` 恢复旧行为、进 10 分钟冷却、重播补配对入口，日志点名「17 不在签名口径上，下一层转 key_alias / peerUserType / 手机侧 hilog」。
- 变更（跑通即锁定）：认证跑通时若本轮穷举未收口，`finishSweep` 并把当前口径固定为现场口径，日志写「STS 证明签名口径 #K 被手机认可：固定为现场口径，本轮口径穷举结束」。变体号本身不归零，下次失败仍从这一档起算。
- 未动：PAKE、STS 证明的 8 套拼法本身（`StsProofVariants.buildProof` 与变体编码）、STS-END 验对端口径、`peerUserType = 0`、本机身份与长期公钥、签名配置、投屏与播放链路、无线方式（仍写死 WiFi 直连组）、热点参数、`repairStalePairing = false`（无线段仍未恢复 0.3.48 的「17 后保留连接等手机改走输码」，那条路 12-18 已证明是死路）。
- 判定口径：某套口径之后不再出现 `0x8080/errorCode=17`、拿到 STS-END 进投屏 → 该档就是手机认的，日志会留「被手机认可：固定为现场口径」；8 套全部 17 → 与签名原文拼法无关，转 `key_alias` 生成规则（service_id + peer_id）、`peerUserType`、`service_id` 常量，以及手机侧 hilog（重点 `hichain/deviceauth/verify`）。
- 已知边界：自动重拨依赖车机能开热点、界面在前台，车主退出应用或车机休眠时按既有规则不发邀请，日志会停在「第 N/8 套」。另外「退化」这一版只解决穷举能不能跑完，不保证某一套一定被手机认可——是否通过仍以真机日志里的「被手机认可」与 STS-END 为准，不以此版的离线自签自验作为结论。

## 0.3.61（STS 证明签名口径做成 8 套变体穷举：被 17 拒一次换一格）

0.3.60 上车实测把范围收窄到底：PIN 配对成功、投屏正常；拆链后手机按旧记录免码回连，本机 STS-START 应答正常下发，手机立刻回 `0x8080/errorCode=17`（`VERIFY_PROOF_FAILED`）。车机日志同时证明本机 authId 与公钥、手机 authId 与上次成功会话完全一致——身份没漂。再看手机侧：删记录重配多次仍 17，而同一台手机能免码回连车上的原版 HiCar。于是问题只剩一个落点：**手机验本机 STS 证明时，签名原文的拼法不一致**。

抓 OpenHarmony `security_device_auth` 的 `frameworks/deviceauth_lite/source/key_agreement/sts_client.c`，客户端 `generate_sign_message` 是 `peer_pk || peer_id || self_pk || self_id`，各字段按实际 `length` 拼接、authId 拼**原始字节**、公钥 32B 二进制。而 0.3.60 现场用的是 `selfEpk + selfId(64B ASCII hex) + peerEpk + peerId(64B ASCII hex) = 192B`：顺序相反，id 还用 ASCII。lite 版源码不能百分百代表手机侧完整 hichain 实现，所以这一版不再赌单点改法。

- 变更（变体编码）：`StsProofVariants` 重写为三位比特编码，`COUNT = 8`——id 编码（ASCII64 / raw32）× 拼接顺序（self-first / 公钥成对）× 是否预哈希（原文 / SHA-256）。变体 0 就是 0.3.60 的现场口径（不推进时行为完全一致，不退化），`HISTORY = 4` 对应 0.3.30 及以前的 SHA-256 历史口径，只用于 `rawProof = false` 的测试向量与离线复算。
- 变更（接入签名）：`KeyAgreement.StsServer.startResponse` 改为按变体拼证明，`STS-START` 诊断行带变体描述（如 `#3(raw,id=bin,self-epk-pair)`），日志里能直接看出本次用的哪一套。
- 变更（17 自动换口径）：新增 `StsVariantStore`（SharedPreferences `hc_sts_variant`）。手机以 `Peer(17)` 拒掉证明时推进到下一变体并落盘，`WirelessController` 构造时读回——重开车机、重开应用后接着用同一口径，不会每次都从变体 0 重来；8 套走完一轮回到 0，轮次可从变体号与连拒次数看出。
- 变更（验证路径）：每次被 17 拒后手动点一次「开始连接」会清冷却并立刻重拨手机，一轮十几秒，8 套几分钟能走完，不必等 10 分钟冷却。
- 判定口径：某一档之后不再出现 `0x8080/errorCode=17`、收到 STS-END 进投屏 → 该口径就是手机认的，复盘后把 `StsVariantStore` 初始值改成该号固定下来；8 套全被拒 → 17 与签名原文拼法无关，下一层转 `key_alias`（service_id + peer_id 生成规则）、`peerUserType`、`service_id` 常量，以及手机侧 hilog（重点 `hichain/deviceauth/verify`）。
- 未动：PAKE、STS-END 验对端口径、`peerUserType = 0`、本机身份与公钥、签名配置、投屏编码与播放链路、无线方式（仍写死 WiFi 直连组）、热点参数。
- 已知边界：本机"离线自签自验 5/5 通过"只能证明签名实现自洽，不能证明手机按同一拼法验签——这是 0.3.60 之前最大的误判来源，本版就是为了把它用实测钉死。

## 0.3.60（17 之后不再只挂着等：冷却分级、补配对入口整期重播、到期主动收口）

12-22 两份真机日志（`hicar-diagnostics-20261222-121833.txt`、`hicar-diagnostics-20261222-181815.txt`）都复现同一件事：PIN 配对成功后，下一次免码回连被手机以 `0x8080/errorCode=17` 拒掉；此后车机只做两件事——把旧记录作废、开一个 0x180F 补配对入口，然后 10 分钟内什么都不做。车主当场删记录重配，还得等那 10 分钟走完才会有人再拨。

- 变更（冷却分级）：`WirelessController` 新增 `pairingRejectStreak`。首次被 17 拒退 `PAIRING_REJECT_COOLDOWN_FIRST_MS`（60 秒），第 2 次起才退 `PAIRING_REJECT_COOLDOWN_MS`（10 分钟）；`pairingRejectCooldownLeft()` 统一按连拒次数取时长，UI 与自动重连判定都走这一处。
- 变更（补配对入口整期覆盖）：新增 `startPairingEntranceReplay()` / `stopPairingEntranceReplay()`，17 之后每 `LE_PAIRING_REPLAY_MS`（20 秒）检查一次——冷却还在、入口已被关（界面离开超过 hold、或上一轮收掉）就按 `stalePairing = true` 重新开一遍 0x180F 带名广播。车主晚几分钟才掏手机，也还能扫到这台车机。
- 变更（重播克制）：连接正在进行、入口本来就开着、车机休眠、已退出应用四种情况不重开；休眠只暂停不停表，亮屏后冷却未过会接着重播；退出应用直接停表。
- 变更（到期主动收口）：冷却走完的那一刻，若既没休眠也没退出、手上没有进行中的连接，就主动按上一次的手机地址拨一次（`beginReconnect(…, "17 冷却到期收口", preemptWired = true)`）。手机侧记录已修好就能直接免码连上；仍被拒就计进下一档 10 分钟——不再是"冷却完就彻底不动"。
- 变更（通了就清零）：认证跑通处补 `clearPairingReject("认证已跑通")`，连拒计数归零、重播停表，下一趟失败重新从 1 分钟起算。
- 变更（日志）：`进 17 冷却 … 毫秒（第 N 次被拒）`、`17 冷却期重播补配对入口（第 N 次，冷却还剩 … 毫秒）`、`17 冷却期补配对入口还开着，本次不重播`、`17 冷却到期：主动收口再拨一次（若仍被拒进第 2 档冷却）`、`解除 17 冷却（…）：恢复自动连接手机（本趟累计被拒 N 次，计数归零）`。
- 未动：认证协议与 STS 证明口径、本机身份与公钥、签名配置、投屏编码与播放链路、无线方式（仍写死 WiFi 直连组）、热点名称/口令/频段。
- 已知边界：手机侧仍把本车机当作旧记录时，17 一定会再来一次（协议层验不过就在手机那边，改参数压不下去）；这一版只保证"拒了之后车机自己收口，别把车主晾在冷却里"。

## 0.3.59（车机端「已配对手机」独立成页：能看清单、能删单台）

12-22 车主问"连过一次后车机里怎么找不到这台手机"，查下来记录确实在信任库里（`peer-meta.tsv` + `pairing-meta.txt`），但设置页只把它塞在「启动与连接」最上面一组，标题还叫「已连接设备」，既不显台数也不显配对时间，更没有独立的入口。

- 变更（入口）：设置目录新增第一类「已配对手机」（图标用手机），默认就落在这一类；「启动与连接」里原先那组设备列表去掉，不再两处重复。
- 变更（清单）：分组标题带台数（`已配对手机（N 台）`）；每行显示名称（没有就用地址，再没有就「未命名手机」）、最后连接时间与地址、配对写入时刻及真机确认状态（`已通过真机确认` / `还没成功连过画面`），待重配的手机仍照原样标红提示。
- 变更（删除）：每行右侧「删除」先弹确认，文案写明"这台手机下次上车要重新扫码配对，车机身份和其它手机不受影响"；删除走 `WirelessController.forgetDevice`，只清信任库记录、待重配标记与旁路元数据，不动本机 identities。
- 修复（列表不刷新）：此前设备列表只按 `rememberedPeers`（可信且不在待重配的台数）重算，删掉一台「待重配」的手机时台数不变、列表不动；现在 `MainActivity` 另挂删除成功后自增的修订号强制重读，并把 `forgetDevice` 的完成回调切回主线程再改 Compose 状态。
- 变更（说明）：页尾补「配对记录说明」——这里不是车机系统蓝牙的已配对设备（本应用走 WiFi 直连，不做蓝牙绑定）；手机上不删本车机条目时，回连仍会被手机以 `Peer(17)` 拒。
- 未动：认证协议、身份与公钥策略、投屏与播放链路、无线方式（写死 WiFi 直连 + 结束补开热点）都不变。

## 0.3.58（热点补开不再被判"不支持"，熄火停播把补配对入口一起收掉）

12-22 真机日志（`hicar-diagnostics-20261222-121833.txt`）三条问题：第 2 次回连被手机以 `0x8080/errorCode=17` 拒；投屏结束时热点报"没能开回来（UNSUPPORTED）"；熄火后仍有一段时间在发连接广播。

- 变更（热点补开）：`CarHotspotAuto` 增加 `softAp` 兜底通道，开关小程序返回 `UNSUPPORTED`/`DENIED` 时改用 `ShellSoftApRebuild` 按原 `SoftApConfiguration` 关一次再开一次（失败退 `cmd wifi start-softap`），SSID/口令不动；兜底成功按 `DONE` 接管 owner，连接结束照旧关掉。
- 变更（热点状态清理）：`CarHotspotAuto.restore()` 的成功判定改为 `hotspotOpenFailure() == null`，`ALREADY_ON`/`READY` 也清 `owner` 与 `journal.pending`，避免下次 `recover` 把车主的热点关掉。
- 变更（熄火停播）：`WirelessController.enterSleep()` 显式 `closeAutoLePairing()`，休眠（灭屏/熄火断电）立即收掉 17 之后开的 0x180F 补配对入口，不再靠 60 秒 hold 自然到期。
- 变更（黑屏兜底）：`scheduleIdleSleepWatch()` 不再因 `attempt == null` 提前返回，空闲等手机时黑屏到点照样停播。
- 变更（回连诊断）：`FileTrustStore.markPairingWritten/markPairingVerified` 改为在旧条目上 `copy`，不再抹掉 `PairingMeta.session`；`KotlinAccessoryAuthenticator.exchange()` 在交换应答后记录"本机 authId + 公钥指纹 / 手机 authId + 公钥指纹"，供 17 现场比对。
- 未动：认证协议、身份与公钥策略（本次 `authId` 与公钥指纹口径自查一致）、投屏编码与播放链路、蓝牙协议细节、热点名称口令频段。
- 日志：`车机热点没能开回来`、`改用系统自带的热点命令按原配置开回来了`、`车机休眠（…）` 后跟 `补配对入口已关闭`、`交换应答已下发（手机据此保存本机车机公钥）`。

## 0.3.57（无线方式写死 WiFi 直连组 + 连接自动开 WiFi、结束自动开热点）

0.3.56 之前一直在「车机热点优先复用、不通才切直连一次」上打补丁，车主仍要理解两条路的区别。
这一版按车主的要求直接写死一条生命周期：连接自动走 WiFi 直连组并打开车机 WiFi，连接结束自动把车机热点开回来。

- 变更（写死直连）：`WirelessPreferences.resolveRoute()` 恒返回 `WirelessRoute.Direct("写死走 WiFi 直连组")`，
  删掉热点复用、自动判定、`forceDirectOnce` 一次性兜底与 `WirelessRoute.None` 无路可走的判定。
- 变更（连接时自动开 WiFi）：直连建组前 `WifiDirectGroup.turnWifiOn()` 打开车机 WiFi 并等系统真值（0.3.53 已有，写死后成为必经路径）。
- 变更（结束后自动开热点）：`WirelessController.restoreCarHotspot()` 收尾无条件 `CarHotspotAuto.restore(id)`，
  不再看 `Attempt.hotspotMayBeOff`、也不再要求「本次既走直连又启动过车机热点」；开成功后立即交还车主，HiCar 不再负责关它。
- 变更（设置页收敛）：移除无线方式选择（自动判定 / 车机自带热点 / WiFi 直连组）与「退出时打开车机热点」开关，
  设置页不再体现热点与直连的区别。
- 连带（不再触发）：车机热点自动打开、连接前重开热点这两条只在热点路线上生效的逻辑，写死直连后不再进入。
- 日志：`无线方式判定：…写死走 WiFi 直连组`、`车机热点已打开并交还车主：这次不再由 HiCar 关掉` 仍可取证。
- 未动：投屏编码/播放链路、蓝牙协议细节、配对免码策略、热点名称/口令/频段。

## 0.3.56（热点被停掉后无条件补开 + 补开即交还车主）

0.3.55 的两条修法都没真正兜住现场：直连收尾还热点只在「自动打开车机热点」开着时才走（该设置默认关），
回连弹码那条只是不再原地等码。这一版按 12-18 日志补齐。

- 修复（热点被我们停掉、收尾没人补）：`stopSoftAp` 成功、`startSoftAp(config)` 失败的这次连接，`Attempt.hotspotMayBeOff` 置位；
  `WirelessController.restoreCarHotspot()` 收尾时只要「本次停过热点」或「本次既走直连又启动过车机热点」就补开，**不再看「自动打开车机热点」设置**。
  热点本来就没被我们动过（纯直连、热点原本关着）时一律不碰，避免连接结束反而给车主多开一个热点。
- 修复（补开的热点下次又被关）：补开走新增的 `CarHotspotAuto.restore()`——打开成功后立刻交还（清 owner 与待关记号），
  HiCar 不再负责关它。旧写法用 `open()`，会把热点记成「待关闭」，下次开始连接 `recover()` 按记号又关一次，等于换个时间再关一遍。
- 日志：`重开热点把热点停掉了：车机热点已开回来（DONE，名称/口令/频段没动）`／`车机热点已打开并交还车主：这次不再由 HiCar 关掉`／
  `…没能开回来（…／…），车主得自己在车机设置里打开`，失败一律可取证。

## 0.3.55（直连收尾还热点 + 启动不再自动广播 + 免码门禁回到真机确认）

现场日志：`hicar-diagnostics-20261218-122620.txt`（12:24:10～12:26:12，HiCar 0.3.54 release，车机 UNISOC uis7870sc_2h10_nosec）。

- 修复（下一步就关掉热点再也不开）：12:24:36 走热点路线时「按原配置重开热点」失败，`stopSoftAp` 已经把车主的热点停掉，`startSoftAp(config)` 在这台车机上直接 `start_unsupported`，热点就此消失；12:24:42 改为直连组重来、12:25:54 拆掉直连组之后也没有任何把它开回来的动作。`SoftApRebuildMain` 现在先探测系统 wifi 服务有没有同型 `startSoftAp(config)`，没有就直接返回 `start_unsupported_precheck`，不先关热点；有但开不起来时用 `cmd wifi start-softap <ssid> <open|wpa2> [口令]` 兜底再试一次。`WirelessController.restoreHotspotAfterDirect()`：直连组收尾时按「自动打开车机热点」把热点开回来，只开不改（名称、口令、频段一律沿用系统那份），开成/失败都留日志。
- 修复（还没点开始就收到广播）：0.3.54 及以前 `MainActivity.startDefaultScan()` 在界面一打开就 `wirelessStart.start(byUser = false)`，直接把 0x180F 广播发出去，手机端立刻弹连接提示。现在启动只摆好等待界面，不广播，等用户点「开始连接」。
- 修复（回连失败、车机弹配对码、手机输了还是失败）：`KotlinAccessoryAuthenticator` 的免码门禁撤回 0.3.54 的「写过库就算已配对」，回到「有真机确认时间（`pairingVerifiedAt`）才算」。0.3.54 的放宽让第 2 次 PIN 配对写完库、但会话没跑完（热点没通、手机侧长期公钥没落盘）的记录被当成可信，第 5 次回连按 `TRUSTED_RECONNECT` 发出去，手机验不过本机证明回 `0x8080/errorCode=17`。写库保留（`pairingWrittenAt` 还用于诊断和提示），只是不再冒充可信。
- 修复（配对码输完就失败）：`WirelessLayers` 关掉 `repairStalePairing`——17 之后不再保留连接等手机在同一轮改走输码。那条路上手机这轮的认证上下文已经作废，码输得进去、确认下来必然是 `NotTrusted`；旧记录该不该作废、补配对入口开不开由上层收尾决定（controller 的 17 分支照旧开 0x180F 广播）。
- 测试：`CVectorsTest.pinPairingLandsOnHandshakeSuccessSoReconnectSkipsCode` 改为 `pinPairingLandsButStaysUntrustedUntilRealDeviceConfirm`，覆盖「写库了但没真机确认 → 不免码」以及「补上首帧确认后才免码」，幂等断言保留。
- 未动：投屏编码/播放链路、热点读值来源、直连组建组流程、蓝牙协议细节。版本号升到 0.3.55。

## 0.3.54（PIN 配对当场落库免码回连 + 热点优先复用、不通当场改直连）
- 修复：真机反馈「第二次连又弹一次配对码、输完还连不上」。根因是第一轮 PIN 配对的记录没落库——`KotlinAccessoryAuthenticator` 原本要等数据通道进入 / 晚到 AUTH_ACK / 首帧视频才 `confirmPairing()`，这段路上任何一环断掉，配对就等于没做。新增 `confirmPinPairingEarly()`：认证走到 `END_SUCCESS` 且本次是 PIN 配对（`pin != null`）时，当场 `confirmPairing()` 写库。免码门禁 `peerTrusted` 从「`verifiedAt` 非空」放宽到「写库时间非空」，只写过库、还没来首帧视频的记录也算已配对，可直接免码回连；手机侧拒绝仍走 `markReconnectPending` 待重配。路由改动：删掉 0.3.51 的 `hotspotModeKnownBroken` 永久降级（不再影响判定），热点读得到就优先复用，只有上次存下的兜底值不算「热点开着」、那时才直接走直连；热点这条路卡在「手机始终没连车机端口」时按端口等待 30 秒判定（认证已跑通按 12 秒），本次连接内切直连组重来一次，这个一次性开关不落盘、不跨会话、界面刷新不会吃掉它；等车主输配对码单独给 60 秒宽限，超了同样按热点不通处理。测试同步（`d6036c0`）：`:core:auth:test` 8 条断言仍按旧口径写导致 CI 打叉，本次只改测试预期——`CVectorsTest.pairedStore()` 与 `pinPairingMatchesCByteForByte` 去掉手工 `confirmPairing()` 改核对已落库，`HiCarAuthSessionTest` 三条改为「关认证子通道 / 进数据通道 / 晚到 ACK 都不再负责落库」且晚到 ACK 被 `feed` 直接忽略，`RoundTripTest` 改为承认握手成功时已尝试写库一次、晚到 ACK 不再重试也不报 `SAVE_LTPK_FAILED`，新增 `pinPairingLandsOnHandshakeSuccessSoReconnectSkipsCode` 覆盖免码回连。未动：投屏编码/播放链路、热点读值来源与直连组建组流程、0.3.53 WiFi 自动打开、0.3.50 ADB 分因与蓝牙误报修复。版本号升到 0.3.54。

## 0.3.53（建直连组前车机 WiFi 关着由本机自动打开并全程留痕）
- 改进：0.3.52 已把「直连组不依赖车机 WiFi 开关」的判定门槛删掉，但车主遇到 WiFi 关着时仍要自己去开。新增 `ShellWifiSwitch`（tag `HiCar-WifiSwitch`）：建直连组前若读到的开关是关的，用 shell 身份自己打开；开关状态靠 `settings` 的 `wifi_on`、`cmd wifi status`、`wpa_supplicant` 在跑三路判断，打开过程与判读结果逐行写日志；输出含 `Permission denial` / `SecurityException` 时明确记「车机系统不让 shell 身份改 WiFi 开关」。`WifiDirectGroup.waitWifiOn` 配合等待开关真正生效；热点与 WiFi 都没开时按「这次不连」并说明原因。路由仍按 0.3.52 的判定链。

## 0.3.52（热点不通的记号真正落得下来 + 直连组不再被 WiFi 开关卡住）
- 修复（0.3.51 的自动改道在实车上一次都没触发）：现场日志 `hicar-diagnostics-20261217-074058.txt` 里
  07:38～07:40 共有 4 次连接，前 3 次走车机自带热点：前两次都发了连接串（端口 36873 / 45797）、
  然后手机把蓝牙控制通道关掉、端口始终没人来连，车主等不下去按了停止，结束原因是 `Ended(本机停止)`；
  第 3、4 次是车主自己切到直连组才投上屏。而 0.3.51 只在「结束原因正好是 `Failed(PHONE_JOIN)`」时才落记号，
  用户手动停止这条路永远落不上，于是 AUTO 每次都还是先撞一遍不通的热点。
  - `WirelessController.Attempt` 新增两个标记：`infoSent`（`WirelessEvent.ConnectionInfoSent`，连接串已发）、
    `phoneJoined`（`SessionEvent.PhoneConnected`，手机真连上了车机端口）。
  - `noteRouteOutcome()` 改按「手机到底有没有连上端口」判定：走车机热点 + 本次没投屏成功 + 手机没连上过端口，
    只要连接串已经发出（失败、超时、车主手动停止都一样）就记下「热点不通」；`Failed(PHONE_JOIN)` 仍按原样记，
    手机连上过端口之后才断的不记（那是别的原因）。
- 修复（判定「要建直连组就得先开车机 WiFi」，实车证明是错的）：12-17 07:40:13 那次判定时 `WiFi=关`，
  直连组照样建起来了（组主网卡 `p2p-wlan0-0`、5745 MHz，日志「车机 WiFi 没连，依次试5745、5180…」），
  随后 `VideoStarted` 投屏成功。直连组走 P2P 网卡，不依赖 WiFi 开关。
  - `WirelessPreferences.resolveRoute()` 在 `AUTO` + 有「热点不通」记号时不再检查 `WifiStatus.wifiEnabled`，
    直接返回 `WirelessRoute.Direct`；0.3.51 那条「车机 WiFi 关着就返回 None、要求先开 WiFi」的拦截去掉，
    车主不会再遇到「点一下连接什么都不发生」。
- 新增取证（投屏成功后又断的，日志看不出断了多久、怎么断的）：`afterAttempt()` 在本次投屏成功过时写一行
  「投屏结束：从点连接到收尾共 N 秒，结束原因 …，本机停止=…」。12-17 07:40:27 投屏开始、07:40:34 收到
  `DMSDP UnhandledDeviceData(module=1, type=518, {"isUserDisconnect":0})`、07:40:35 `PEER_TEARDOWN`，
  现有日志分不清是手机侧主动断开还是链路问题，先留证，没确认原因不做改动。
- 未动：投屏编码与播放链路、PIN 配对握手报文、热点/直连组的建立流程、0.3.50 的 ADB 分因与蓝牙误报修复，一行未改。
- 版本号升到 0.3.52（352）。

## 0.3.51（热点模式走不通就自动改走直连组）
- 修复（无线方式自动判定每次都先撞同一条不通的路）：
  - 现场日志（`hicar-diagnostics-20261216-203956.txt`）里，晚间的连接全部走车机自带热点：认证过了、连接串发了、
    端口在听、手机也确实进了热点（系统报 1 个客户端），但手机始终不连车机的数据端口，卡在
    `WAITING_PHONE_JOIN` 直到蓝牙通道被手机关掉、用户手动停止；同一天中午改走直连组（`DIRECT-us-HiCar`）
    则一路到 `VideoNegotiated` / `VideoStarted`。也就是说这台车机的热点这条路长期不通，而 `AUTO` 见到热点就选它。
  - `WirelessPreferences` 新增持久化记号 `hotspot_join_failure_at`：只在「走车机热点 + 结束在
    `WirelessStep.PHONE_JOIN`」时写入（`recordHotspotJoinFailure()`），热点模式真投屏成功时清除
    （`clearHotspotJoinFailure()`）。
  - `resolveRoute()` 在 `AUTO` 下若已有该记号，直接跳过热点走 `WirelessRoute.Direct`，日志说明
    「上次热点模式卡在手机没连车机端口，这次自动改走直连组」；手动选 `HOTSPOT` 不受影响，仍按用户意愿走热点。
  - 车机 WiFi 关着时（热点开着时常见）无法建直连组，此时不再硬连，返回 `None` 并提示
    「改走直连组要先把车机的 WiFi 打开（热点开着也能开 WiFi）」。
  - `WirelessController` 在会话结束事件里调 `noteRouteOutcome()` 落记号，在 `VideoStarted` 时若本次走的是车机热点
    则撤掉记号，日志写明「热点模式投屏成功：撤掉「热点不通」记号」。
- 未动：投屏编码与播放链路、PIN 配对握手报文格式、热点/直连组的建立流程、0.3.48 的配对记录自愈逻辑，一行未改。
- 版本号升到 0.3.51（351）。

## 0.3.50（远程调试指引 + ADB 失败分因 + 蓝牙关闭误报）
- 修复（车机一关蓝牙，日志就报「蓝牙控制通道失败」，其实只是服务下线）：
  - `RfcommServer.accept()` 的 `IOException` 分支不再一律 `onListenFailed("等连接时出错…")`。车机把蓝牙关掉时，
    卡在 `accept()` 的线程必抛异常（常见文案 `read ret: -1` / `socket might closed`），0.3.49 只修了读循环，
    这条监听路径仍会把「正常下线」报成通道故障，界面上变成一次假的连接失败。
  - 新增 `isBluetoothOff()`（读 `BluetoothAdapter.STATE_ON`，读不到按没关处理）：蓝牙已关时走
    `onListenFailed("蓝牙已关闭，不再等连接")`；命中 `isPeerClosedError()` 时按 `onClosed()` 收尾；只有真异常才走
    `onListenFailed(...)`。0.3.49 的 `readLoop` 修复继续有效，未改动。
- 修复（读不到热点时只说「没开或没授权」，车主不知道该动哪个开关）：
  - `AdbSwitchResult` 新增 `HANDSHAKE_REJECTED`：端口通、车机却拒了这把调试钥匙，与「端口不通」「还没点允许」分明。
  - 新增 `AdbSwitchResult.accessAdvice(brief)`：把每种失败翻成一句该动哪个开关的话（长版进日志/诊断，短版进界面）。
  - `LocalAdbShell` 增加 `lastFailure` 与 `fail(reason)`：端口连不上记 `ADB_OFF`、车机未授权记 `NOT_APPROVED`、
    只收 TLS 记 `TLS_ONLY`、握手被拒记 `HANDSHAKE_REJECTED`、命令异常记 `FAILED`。授权轮询超时时若期间拿到的是
    「握手被拒 / 只收 TLS」，保留这个更具体的原因，不再被统一盖成「没点允许」。
  - `ShellHotspotProbe` 增加 `lastReason` / `lastFailureReason()` / `failureHint()`，失败日志改为
    `读热点失败（原因）：建议`；`ShellHotspotSource` 增默认方法 `failureHint()`，`ShellHotspotHolder` 透出给上层。
- 修复（车机重启后远程调试被固件关掉，界面上看不出来）：
  - `WirelessPreferences` 判定「手动选了车机热点但读不到配置」时改用 `ShellHotspotHolder.failureHint()` 说话，
    不再一律「请先在车机上打开热点」；`hotspotProblemDetail()` 增加「网络ADB=」一项进诊断日志。
  - 文案同步：`settings_adb_adb_off` 改为「连不上车机本机 5555：车机重启后「远程调试」会被固件关掉，回开发者选项
    重新打开」；新增 `settings_adb_handshake_rejected`；`AppExit.describe()`、`CarHotspotAuto.hotspotOpenFailure()`、
    `CarHotspotAutoSettingsSection`、`ScanPauseSettingsSection` 补齐新分支文案。
- 未动：投屏编码与播放链路、PIN 配对握手报文格式、无线连接流程、0.3.48 的配对记录自愈逻辑，一行未改。
- 版本号升到 0.3.50（350）。

## 0.3.49（残留问题收口 + 诊断可取证）
- 修复（蓝牙控制通道被误判成故障，日志里那条 `read failed, socket might closed or timeout, read ret: -1`）：
  - 新增 `BluetoothReadErrors.kt`：`isPeerClosedError()` 统一识别「读返回 -1」的四类文案（`read return: -1`、`read ret: -1`、`socket might closed`、`bt socket closed`）。安卓 12 起同一件事的异常文案换了，旧判断只认第一种，于是把手机正常断开报成了通道读失败。
  - `RfcommServer` / `RfcommClient` 的读循环改用该判断：命中即按对端断开走 `onClosed()` 收尾，不再走 `onConnectionError`。
  - 真失败时改由 `describeReadFailure()` 出文案：异常类名 + 原文 + cause + `socket已连=是/否`，日志与导出的诊断文件里能直接看出是链路断了、还是本地已经把 socket 关了。
- 诊断（手动选了车机热点却读不到配置，现场只剩一句「读不到热点配置」）：
  - `WirelessPreferences` 新增 `hotspotProblemDetail()`：判定失败时把四路输入状态压成一行进日志——车机 WiFi 开关、手填名称/口令是否有、本进程自己开的热点、自动读取缓存来源（无 / 不可信 / 名称空 / 可用）、上次真读到的兜底值。
  - 该分支额外强制重读一次热点（`CarHotspotAutoReader.warmUp(force = true)`）：首次连接时缓存还没建好、或刚弹过调试授权的情况，不用再手动重试一次才连上。
  - 逐路原因（ADB shell / 系统属性 / 配置文件 / Settings / 系统接口各自结果）原本就打在「热点读取」行，这次把判定结论也钉进同一份诊断日志。
- 诊断（`NotTrusted` 到底是哪一侧记录对不上）：
  - `WirelessController` 在「配对记录对不上」分支加一行日志：`Peer(17)` = 手机拒了本机证明；`NotTrusted` = 本机没有这台手机的记录、手机侧还留着它。两种情况处理方向不同，日志里直接分开写。
- 仍未根治（如实标注，不假装修好）：
  - 「建网失败：车机 WiFi 关着」属车机侧热点与网络都没开，App 只能提示并留证，改不了车机状态。
  - 车机没开网络 ADB、系统属性与配置文件里确实没有热点口令时，除 `lastGood` 兜底外没有其它可读来源，只能留证后由车主手填一次。
- 未动：投屏编码与播放链路、PIN 配对握手报文格式、0.3.48 的配对记录自愈逻辑，一行未改。
- 版本号升到 0.3.49（349）。

## 0.3.48（配对记录自愈）

- 修复（手机删掉车机后仍然连不上、停在 `0x8080` / `errorCode=17`）：12-14 20:00:01 的日志里，本机在
  `0x8080` 之前状态是 `peerTrusted=true`、库内身份 1 条、`sessionKey=-1B`，手机按旧记录免码回连（`has_pin=false`）
  被拒后打的是 `Ended(认证失败（Peer(17, … 待重配=true …）))`，随后只挂一个「请先在手机上删除这台车机，再重新扫码」
  的提示并进 17 冷却 600 秒——车机侧那条旧记录**原样留着**，下次手机再来仍然先拿旧公钥试免码回连，再被拒，
  车机再标一次待重配，永远停在同一个地方。原厂 HiCar 不是这个行为：手机删了车机，车机侧旧记录当场作废，
  手机重新来时按未配对处理，直接发配对码（PIN）重新配对。
- 修复（车机侧旧记录作废 + 同一条连接上等手机改走输码）：
  - `KotlinAccessoryAuthenticator` 新增 `dropStaleRecordOnReject`（无线链路开、有线保持关）：手机回
    `0x8080 / errorCode=17` 时先调 `trustStore.removePeer(serviceId, peerId)` 把车机侧那条旧记录**当场删掉**，
    删成功则不再只标「待重配」（`markReconnectPending=false`），诊断里打
    「车机侧旧配对记录已作废（errorCode=17）：这台手机下次来按未配对处理，手机删掉车机后可重新扫码/输码配对；剩余记录数=…」；
    删失败才退回原来的「只标待重配」。
  - `HiCarAuthSession` 新增 `repairStalePairing`（默认 `false`）：17 到达且旧记录确已删除时，会话**不立即判死**，
    而是恢复到「刚握手完」的状态，在同一条连接上等手机重发 `has_pin=true` 的握手改走输码配对；窗口内残余认证数据丢弃，
    不走 `NotTrusted` 收尾。自愈上限 `MAX_STALE_REPAIRS = 2`：作废一次仍连续回 17 说明手机存的公钥对应的是另一把
    本机身份（不是记录陈旧），继续重置只会死循环，按原逻辑失败收尾，让用户走重新扫码。
  - `AwaitPinPairing` 增加 `stalePairingRepaired`：为 `true` 时（本次要输码是自愈后的重配）不复用原来的认证
    deadline 清理、不清连接寿命，并发 `SessionEvent.ShowPinCode(pinCode)`，界面直接给配对码，避免「等超时后停在
    0x8080 / NotTrusted」。
  - `AuthFailure.Peer` 增加 `recordRemoved`，`toString` 追加「旧记录已作废=是/否」，日志能直接看出这次是不是自愈路径。
- 未动：投屏编码与播放链路、无线连接流程（热点/直连组建立）、PIN 配对握手本身的报文格式，一行未改。
- 版本号升到 0.3.48（348）。

## 0.3.47（旧快捷方式兼容）

- 修复（覆盖升级后桌面/停靠栏的旧图标点不开、没反应也不闪退）：0.3.44 及更早版本的启动组件名是
  `io.github.gcbond.openhc.MainActivity`（包名切割前的老类名），0.3.45 起组件改到 `com.pojianhuaidao.hc.MainActivity`。
  车机桌面/停靠栏里记着旧组件名的图标，升级后按老组件名拉起时系统找不到目标，直接丢弃这次启动，既不提示也不闪退。
  `AndroidManifest.xml` 里补了两个旧组件名的 `activity-alias`：
  - `io.github.gcbond.openhc.MainActivity` → `com.pojianhuaidao.hc.MainActivity`（启用、导出、**不带 intent-filter**，
    所以不会多出第二个桌面图标、也不出现在应用列表，只响应旧的显式组件启动）；
  - `io.github.gcbond.openhc.UsbAttachAlias` → 同一个 MainActivity，保留旧的 USB 插入过滤器与设备过滤配置，
    启用状态维持旧包默认值（关）；真正生效的仍是 `.UsbAttachAlias`（设置「插线时不再弹窗」启停的那个）。
  旧图标、旧快捷方式无需手动重拖即可正常打开。
- 说明（覆盖安装的签名前提）：0.3.44 那个包是**调试签名**（`06:41:7D:F6:…:21`），0.3.43/0.3.45/0.3.46 与本版都是
  正式签名（`54:F2:06:C4:…:08`）。车机上还装着 0.3.44 调试签名包时，本版**不能直接覆盖**（签名不一致），
  要么先卸载再装（数据清空），要么临时用同一套调试签名的包覆盖。签名一致（0.3.43/0.3.45/0.3.46 → 0.3.47）时正常覆盖即可，
  数据与账号都保留，**不需要卸载**。
- 未动：认证握手（0x8080 免码回连、PIN 配对）、投屏编码与播放链路、无线连接流程一行未改；只加了两个兼容入口。
- 版本号升到 0.3.47（347）。

## 0.3.46（无线状态修复）

- 修复（连不上之后原厂 HiCar 也连不上、只能重启车机）：**车机 WiFi 被本应用开热点顶掉后，恢复逻辑一次都没跑到。**
  `syncHotspotStandby()` 里 `wanted` 恒为 `false`、`hotspotStandby` 初值也是 `false`，第一行 `if (wanted == hotspotStandby) return`
  直接返回，挂在它后面的 `wifiRestore.onConnectionOver(...)` 是死代码。现场 12-14 08:45 之后的症状就是这条：本应用连不上、
  车机 WiFi 停在关着，原厂 HiCar 连热点都开不起来。现在恢复改挂到 `maybeFinish()`——一次连接收尾的唯一出口（失败、超时、
  用户停止、服务被系统收回都汇聚到这里）。
- 修复（退出后恢复车机 WiFi 的设置关着也不还）：`WifiRestorePolicy.decide()` 原来第一分支 `!settingEnabled -> NONE(done=true)`、
  `WifiRestorer.onConnectionOver()` 也提前返回。设置只决定安卓 10 起要不要弹提示，WiFi 既然是我们顶掉的就必须还回去，
  否则原厂 HiCar 连不上。设置关着且到点仍关时改走一次恢复，不再只弹卡。
- 修复（直连组失败/丢失后残留占住 P2P）：`WifiDirectGroup.fail()`/`lose()` 原来只置 `ENDED`、摘回调、报事件，
  不拆已经建起来或正在建的组，残留组会一直占着 WiFi/P2P，后续（包括原厂 HiCar）建组失败。现在 `CREATING`/`WAITING_GROUP`/`READY`
  三种状态失败或丢失时都调用 `cleanupGroupAfterFailure()` 尽力 `removeGroup`，`ENDED` 之前的路径不漏。
- 修复（本地热点不再顶掉车机/原厂 HiCar 已开的热点）：`LocalHotspot.requestNow()` 申请前先看快照，网卡上已有热点网关
  （`wlan*`/`ap*` 且 IPv4 以 `.1`/`.254` 结尾）时直接拒绝，不再调 `startLocalOnlyHotspot`；自身热点刚关的 5 秒宽限期内仍允许重开。
- 修复（0.3.45 热点兜底被旧值锁死）：原厂 HiCar 连过车机就会换热点名和密码，0.3.45 的 `LAST_GOOD` 兜底在 7 天内反复拿旧值去连。
  现在 `LAST_GOOD` **只当一次**：首次使用起 60 秒内有效，超时即作废并清空，引导车主填车机设置里显示的热点名和密码；
  用它连失败后（`afterAttempt`）当场 `forgetLastGood`，不再拿失配值重试。
- 未动：认证握手（0x8080 免码回连、PIN 配对）、投屏与播放链路一行未改。
- 版本号升到 0.3.46（346）。

## 0.3.45（无线连接修复）

- 修复（车机热点读不到时连不上）：车机热点配置只要读到过一次就存一份到本机（应用私有目录），以后几路读取全被拒时
  用存下的真值兜底，诊断里的来源标成「本机存下的上次读到的车机热点」。现场 12-14 08:45 就是这个空档：车机重启后
  网络 ADB 授权失效，属性、配置文件、系统设置、系统热点接口同时读不到，热点明明开着，连接直接
  `StartFailed（手动选了车机热点，但读不到热点配置）`。兜底值 7 天过期，读得到真值时以真值优先并覆盖它。
- 修复（WiFi 直连组的失败提示）：车机 WiFi 关着建不了直连组时，把真实原因（车机自带热点占住网卡，WiFi 必然关着）
  写进提示，并给出「先关掉车机热点」/「无线方式改成车机自带热点」两条处置办法，不再只说「先在车机设置里打开 WiFi」。
- 变更（仓库改名同步）：GitHub 仓库已改名为 `pojianhuaidao/HiCar`，`UpdateChecker.REPO_PATH` 与 `origin` 同步更新，
  自更新检查恢复可用。
- 未动：认证握手（0x8080 免码回连、PIN 配对）、投屏与播放链路一行未改。

## 未发布（0.3.44）

- 变更（码率口径对齐车机固件）：三档清晰度全部改为显式声明码率，口径照车机固件 `/system/etc/hicar.properties`
  的 `DefaultBitrate=5000000` / `MaxBitrate=10000000` / `MinBitrate=500000`——
  标准 5 Mbps（原来是「不声明」）、高 10 Mbps（原 12）、最高 10 Mbps（原 15），协议上限常量 `MAX_BITRATE` 由 20 Mbps 收到 10 Mbps。
  原厂 HiCar 在这台车上按这套口径向手机声明，之前本机把上限放到 20 Mbps、高/最高声明 12/15 Mbps，
  同一台手机连原厂和连本机拿到的编码参数不一致，回连差异归因时多一个变量。**车型编号本版不动**，仍为 `000480/00`。
- 新增（码率与投屏参数取证）：诊断导出多一行「投屏参数（码率取证）」——清晰度档位、声明码率、本机允许范围、
  上报画布（分辨率/帧率/dpi/全屏），并在同一行并排给出车机固件口径，现场可直接对照。
  有线与无线两条连接日志里的「清晰度」行改为「投屏参数」，一次打出声明码率、上报画布与本次上报的车型编号/子型号。
  说明：固件 `MaxBitrate` 封顶 10 Mbps 后「最高」不再高于「高」，档位键保留只为兼容已存进设置里的文本。
- 版本号升到 0.3.44（344）。

## 未发布（0.3.43）

- 修复（撤销「17 之后换号」）：本机长期身份**只建一次、此后永不重建**。依据是原版 HUAWEI HiCar 2.1 的反编译结果——
  原版身份来自 `RootKeyGenerator` 的分片密钥文件（`external_component2/3` 经 `getOrGenerateKeyFromFile` + XOR），
  读出来就一直用，认证失败既不换号也不重建；原版 PIN 配对与免码回连共用 native 同一套证明构造
  （`HiChainAuthControl` → `ConnectAuthNative`），所以「PIN 能过、回连过不了」在原版逻辑上不会发生，归咎于身份是错的。
  反过来，本机换号会让手机端缓存的公钥立刻作废，17 只会更稳地复现；0.3.42 的「只换一次」还会造成一次性死锁——
  换过了就再也不换，手机手上那把旧公钥再也对不上。现在 `discardExisting` 恒为 false，身份新生只看首建。
- 修复（17 之后车机自己往上撞）：手机以 `0x8080 / errorCode=17` 拒过免码回连后，进 10 分钟**内存冷却**：
  蓝牙连上、界面回前台都不再自动拨这台手机，也不再按 1s/2s/4s/8s/16s 连着重开五轮（每一轮都是再让手机拒一次，
  界面反复闪失败）。补配对入口（0x180F 带名广播）照旧打开，等用户自己动手。用户点「开始连接」/「新增」/ 调试回连
  当场解除冷却；车机或应用重启后照旧允许自动连一次。冷却只对真正的 `Peer(17)` 生效，`NotTrusted`（本机没这台手机的
  记录）仍走原退避重开——那是「还没配上」，不是「被手机拒了」。
- 新增（成功会话材料固化）：认证成功即把这次的会话材料写进信任库（`pairing-meta.txt` 后 8 列）——成功时刻、走了
  `STS`/`PAKE`/`STS+PAKE`、密钥长度、密钥指纹、本机 authId 与公钥指纹、手机 authId，首帧视频建立后再补一笔投屏时刻。
  只存指纹与参数，**不存密钥本体**。原版认证成功后会持久化 `AUTH_ID`/`SESSION_KEY`/`SESSION_KEY_IV`/`BUNDLE_RSA_BYTES`，
  本机以前成功完就丢，17 时手上没有「上次成功长什么样」可比对。现在 `0x8080` 诊断里直接打出上次成功会话，
  并把「本机 authId / 本机公钥 / 手机 authId 是否与本次一致」并排比对，一次就能分清是手机不认公钥还是本机证明算错。
- 版本号升到 0.3.43（343）。

## 未发布（0.3.42）

- 修复（免码回连仍被 `Peer(17)` 拒）：0.3.41 的换号策略有两处让它自己失效，这次一起改掉。
  ① `FileTrustStore.commitPairing` 写完配对记录**不再清**「待重配」标记：写库只证明本机记下了这台手机，
  不证明手机记下了本机公钥。实测 20:43:07 写库 → 20:43:09 真机确认 → 20:43:18 断开 → 20:43:24 免码回连照样 17，
  标记在写库时就被清掉，下一次上车又按免码回连，手机手里没有本机公钥，还是 17。恢复点改回「数据通道建立 / 首帧视频」。
  ② 换号只做一次：库里身份条数大于 1 说明上一轮 17 后已经换过号，再换会让手机侧 authId 一直变，变成另一种死循环；
  此时不再换号，改走完整配对。
- 修复（诊断里「待重配」读错）：`0x8080` 进度行以前把内存里「本次待确认配对」写成「待重配」，
  日志里的「待重配=false」与信任库标记无关，容易把定因带偏。现在分开打印库内待重配标记、本次待确认配对、
  本次是否新生身份、库内身份条数。
- 修复（热点读取失败的提示是假的）：以前申请调试授权失败一律报「车主没点允许、或超时、或车机不认钥匙」。
  实测现场是发起后 3 毫秒就返回——车机 ADB 通道当场拒绝（端口没开 / 只接受无线调试 / 钥匙被拒），
  弹框根本没出现。现在按耗时分流：低于 1.5 秒判为通道没打通并直指真实原因，超过才判为没点授权；
  毫秒级失败**不再进 10 分钟冷却**（原来一冷却，整个上车过程都不可能再读到热点）。
- 更正（车机 GPS 上行）：按原版 HUAWEI HiCar 2.1 反编译结果复核——原版唯一的定位类 `com.syu.gps.LocationService`
  `onLocationChanged` 是空方法、只解析 `$GPGGA` 第 9 字段即丢、未在 AndroidManifest 注册、全量 smali 无任何类引用，
  是死代码；`DEVICE_SERVICE_TYPE_GPS = 0x10` 只有常量定义无实现，APK 内也没有承载它的 native so。
  「照原版把 GPS 喂给手机」在 APK 里没有可照搬的实现，诊断报告里的结论文案已改成带证据的版本。
- 版本号升到 0.3.42（342）。

## 未发布（0.3.41）

- 修复（获取车机热点信息时**根本不会弹「允许调试吗」**）：0.3.10「移除车机 ADB 授权申请」时把 `HiCarApp` 里
  `ShellHotspotHolder.source` 的装配整段删了，而 `SoftApConfigReader.adbShell` 第一行就是
  `ShellHotspotHolder.source ?: return null`，`ShellHotspotProbe` 只有定义、从没被实例化过 ——
  车机热点那条「申请调试授权 → 车机弹框 → 授权后跑 `HotspotInfoMain`」的路一次都没跑过。
  0.3.37 只加了「向车机申请调试授权」这句文案，没装实现，所以日志里出现文案后约 46 毫秒就回落成
  「1546 条属性里没有热点名称」，全日志 `127.0.0.1` / `5555` / `没等到授权` / `ADB 跑命令出错` 计 0 次。
  现在启动时装配 `ShellHotspotHolder.source = ShellHotspotProbe(this)`，**不预取**：开机与后台依旧不碰车机授权，
  只有车主亲手触发的路径（进无线设置页、点读取、点开始连接、导出诊断）才走 `readAskingApproval()` 弹一次授权框。
- 修复（免码回连 `Peer(17)` 死循环）：`FileTrustStore.commitPairing` 写完配对记录后**不清**「待重配」标记。
  一旦某台手机以 `errorCode=17` 拒过一次、标记落盘，之后即使重新扫码配对成功、记录与真机确认都重新写好，
  标记还在 → `init` 里 `peerTrusted` 永远为 false → 这台手机此后每次上车都被当未配对处理、永远要求扫码，
  免码回连再也回不来。现在配对成功即清掉该对端的标记（记录被删时同样清）。
- 修复（`Peer(17)` 认死一把旧钥匙）：手机是按 `authId` 去取它缓存的公钥验签的，它手上那把与本机库里这把对不上时
  （0.3.26 之前按设备前缀换过号的车机，手机缓存的仍是更早的 authId），本机再怎么算都不可能吻合。
  现在初始化时先读该手机的「待重配」状态，若为真则**换一条全新身份**（新种子、新 authId）并立刻清标记：
  手机把车机当没配过的设备走完整配对，配对成功后新的 authId 与公钥写进手机，免码回连从下一次起恢复；
  换号只换一次，不会每次上车都换。
- 版本号升到 0.3.41（341）。

## 未发布（0.3.40）

- 修复（手机里记的车机名变成了方案商型号串）：车机上并存两套蓝牙名字——**适配器名**（`BluetoothAdapter.getName()`，
  这台车是 `uis7870sc_2h10_nosec`）和**固件出厂名**（蓝牙控制器实际广播、手机扫描列表里看到的 `HUAWEI HiCar`）。
  0.3.38 把「适配器名优先」当统一口径，二维码 `devicename`、`CAR_BRAND`、101 设备信息、102 服务声明确实同源了，
  但手机端记下/显示的是型号串，与车主在手机上连的 `HUAWEI HiCar` 对不上。现在名字只在 `connection/CarName` 定一次，
  取法改为**出厂名 > 身份资产 deviceName > 适配器名**：先读系统属性里的出厂蓝牙名
  （`bluetooth.device.default_name`、`ro.bluetooth.name` 等，以及 OEM 自建的 `*bt*name*` 属性，值必须含 HiCar/HUAWEI 才算），
  再退回身份资产里的 `host.deviceName`（CI secret `HICAR_DEVICE_NAME` 那个，通常就是 `Huawei Hicar`），
  型号串只在两者都拿不到时兜底。四个出口仍共用同一个值，扫码与连上不会再出现两个名。
- 新增（诊断可核对名字来源）：导出诊断新增「车机名候选」一行，按 `属性名=值` 列出出厂名属性、身份资产名、适配器名和
  最终采用值及其来源；运行日志同步打印 `车机名：用「…」，来源=…；候选=…`，名字再对不上时不必再猜是哪一层在给名。
- 版本号升到 0.3.40（340）。

## 未发布（0.3.31）

- 修复（免码回连 `Peer(17)` 的签名原文口径）：`StsServer.startResponse` 生成 `0x8011` 的 proof 时，原先对
  `本端临时公钥 ‖ 本端 authId ‖ 对端临时公钥 ‖ 对端 authId` 先做一次 SHA-256 再交给 Ed25519 签（`endResponse`
  验手机签名时同样多套了一层）。而 hichain 的 STS 服务端（`generate_sts_response_sign`）是把上面这四个字段按结构体
  顺序直接做 ED25519 签名，Ed25519 内部本就对消息做 SHA-512，外面不再包一层 SHA-256。手机侧按原结构体拼串验签，
  与多套一层哈希的原文必然不等，于是解密成功、验签失败，回 `0x8080` / `errorCode=17`。现在 `StsServer` 增加
  `rawProof` 口径开关，`startResponse` 签名与 `endResponse` 验签两端一起切；生产两条接线（`Layers`、`WirelessLayers`）
  显式走官方口径（直接对原文签 / 验），C 向量与模拟手机桩保留历史口径继续逐字节回归，避免悄悄改掉基线。
- 新增（车机 GPS 采集，默认开启）：`location/CarLocationFeed` 用 `gps` provider 每秒取一次定位、同时挂 NMEA 与
  卫星状态监听，定位结果逐条写进运行日志，导出诊断新增独立「车机 GPS」段与头部事实项（权限、是否在采、定位次数、
  可见/参与定位卫星数、最近一次经纬度精度海拔速度方位、最近一条 NMEA）。
- 说明（坐标为什么不发给手机）：原版 APK 的车机→手机业务数据只有 `HiCarAdapter.sendCarData(dataType, byte[])`，
  `dataType` 被限定在 500..599，全包实际用到 18 个值（500 音量、501 日夜、502 品牌图标、503 导航顶栏、504 通话可用、
  506 手刹、509 call、511 shareData、514 requestAAData、515 mediaDataResp、523 虚拟 modem、528 requestAIData、
  529 requestApp、530 senceDataResp、531 messageMetaData、532 castFailed/authorized、543 videoKey、560 音频能力），
  里面没有位置类型；503 只是导航顶栏 JSON，不含经纬度。原版自身的 `com.syu.gps.LocationService` 也只是采完打日志、
  不往外发。因此本版只把 GPS 采在车机侧可查可用，不伪造一条协议里没有定义的坐标上报。
- 版本号升到 0.3.31（331）。

## 已发布（0.3.30）

- 修复（`Peer(17)` 之后本机把证据一起销毁了）：以前手机回 `0x8080` / `errorCode=17` 就调 `clearPairingVerified`，把这条记录的真机确认时间搬进 `voidedVerifiedAt` 后永久置空。结果是诊断头部只能报「已作废」，看不出这台到底确认过多长时间，手机侧修好后也没有恢复路径。现在只 `markReconnectPending`：免码门禁照样关（`peerTrusted = 有记录 && 不在待重配`），盘上记录照样压住，但确认时间保留。
- 增强（STS 报文取证）：免码回连的 `0x0011` 请求与 `0x8011` 应答现在各记一行诊断，落 `operationCode`、`keyLength`、`peerUserType`、`version`，以及 `peerAuthId`、`epk`、`challenge`、`salt`、`authData` 的**字节数与前 8 字节指纹**（不落明文密钥）。手机回 17（`VERIFY_PROOF_FAILED`）时要区分「它解密出的原文与我方签名原文不是同一串」还是「它按 authId 取到的不是这把公钥」，只能靠这两组实际字节对照。

## 未发布（0.3.28）

- 修复（熄火后还在广播：日志里 `外部供电断了` 之后广播一直开到 21:20:24）：原来「车机睡着」只看屏幕灭不灭，注释里写着「整车供电、`isCharging` 常年报 false，不敢用它判熄火」。但 12-11 这份日志（21:19:33 `屏幕亮、外部供电断了`）说明这台车机的供电位是**会翻转**的：熄火时先断供电、屏幕还亮着，于是应用一直自认为在用，继续每 120 秒重开广播向手机发邀请。现在供电信号按「先见过一次有电才算可信」处理（`WirelessPreferences.powerSignalUsable`，见过就落盘）：信号可信之后，`powered == false` 直接算熄火，立刻停播、断连接、停重试；从没见过「有电」的车机行为完全不变，不会把开机误判成锁车（`SleepState.powerTrusted`）。
- 修复（进程被拉起来时又自动开广播）：`WirelessController.start()` 拆出 `byUser`。界面一启动的自动扫码（`MainActivity.startDefaultScan` → `WirelessStartFlow.start(byUser = false)`）不再把用户的「退出应用」禁令撤掉；上次点过退出、或车机还在休眠时，自动扫码直接不邀请手机，日志写明原因，只有用户亲手点「开始连接」/「新增」/调试回连才撤销。另外进程启动时若车机已经不在用（熄火断电 / 灭屏），直接进休眠，并且这种状态下不自动扫码（`defaultScanStarted` 不置位，正常上电后照旧自动扫码）。
- 修复（手机端车机名永远不是原来的名字：诊断里根本查不到这一项）：以前日志只导出蓝牙适配器名（`uis7870sc_2h10_nosec`），而手机端记住这台车用的是 HiCar 服务声明里的 `deviceName`，两者本来就不是一回事，出问题时无法自证。现在诊断导出新增「手机端显示的车机名」。同时 CI 支持可选 secret `HICAR_DEVICE_NAME`：配了就覆盖连接参数里的 `host.deviceName`（构建日志会打出最终值），想让它跟原厂一样显示「Huawei Hicar」不用改整份连接参数；不配则原样使用 secret 里的值。
- 测试：`SleepStateTest` 增加「供电信号可信时断电即熄火」「可信但这一拍读不到断电不误停」两条，原有「亮屏且信号不可信时不算熄火」用例保留。
- 版本号升到 0.3.28（328）。
- 注意（名字要彻底对齐，仍需要手机端重配一次）：`deviceName` 只在配对时被手机记下，改完名字后手机里那条旧记录还留着旧名，得在手机上删除这台车机再重新扫码/输码。这与 0.3.27 说的「待重配」是同一件事。

## 已发布（0.3.27）

- 修复（真机「连不上」的根因：本机 authId 随蓝牙地址取址路径漂移）：`deviceId` 由车型编号 + 蓝牙地址派生，而车机上蓝牙地址有多条取址路径、还可能读不到（本次日志 `denied getattr /mnt/vendor/btmac.txt`），连接侧走 SYSTEM_PROPERTY、诊断侧另一条路径，于是同一台车机的前缀在 `7816E6C7…` 与 `D34C307C…` 之间来回变。0.3.26 的 `ensureLocalIdentity()` 每次都按当前前缀重写 authId，手机侧缓存的却是上一次配对时的 authId，免码回连验签必然失败、回 `0x8080` / `errorCode=17`，车机随即把自己标成「待重配」只等扫码——用户看到的就是连不上。现在：已有身份只要 authId 已经是「某前缀 + 自身公钥指纹」的自洽形态，就**锚定**它一直沿用（新增 `LocalAuthId.isAnchored()`），公钥不变则 authId 永不变；只有 0.3.25 及以前遗留的、后缀不是本钥指纹的旧身份才会按当前前缀补齐一次。
- 修复（投屏「卡退出」的根因：视频 RTP 一处字节错位直接把整条会话判成协议错误）：`VideoDepacketizer` 读到非法包长（本次日志 `视频 RTP 包长 2262911856 不在 1..10MiB`，0x86DE… 正是 RTP 头本身）原来立即抛错结束会话。现在改为按字节滑动重新对齐，只丢错位那一段、把半截 PES 清掉，接上后续包继续投屏；连续滑动超过 `RESYNC_LIMIT`（4096 字节）仍对不上才判失败，不会无限吞数据。收尾检查也放宽：重同步没对齐时尾部残留的 1..3 字节垃圾不再判失败。
- 测试：`LocalAuthIdTest.authIdStaysAnchoredWhenDevicePrefixDrifts`（设备前缀变了、身份和 authId 不变）；`VideoDepacketizerTest.misalignedStreamResyncsInsteadOfKillingTheSession`（前插 4 字节垃圾仍能解出后续两帧）、`resyncGivesUpWhenNothingLooksLikeAPacketLength`（整段对不上包长仍然失败）。
- 版本号升到 0.3.27（327）。

## 已发布（0.3.26）

- 修复（免码回连被 `0x8080` / `errorCode=17` 拒的根因：本机 authId 与长期身份公钥不是一套）：审计确认 `0x8011` 报文字段、车机角色签名、`0x0023 ADD_AUTHINFO` 均无缺陷，问题在于 authId 只由「车型号 + 蓝牙 MAC」派生、跨重装清数据都不变，而长期身份密钥（LTPK）随信任库存亡、清数据后会重生——同一个 authId 先后对应两把公钥，手机按 authId 取回旧公钥验签必然失败。现在 authId 与身份公钥绑定：前 56 位仍是设备派生值（车型号 + 蓝牙 MAC，保证同机稳定），后 8 位取本机长期身份公钥 `SHA-256` 前 4 字节大写十六进制，总长仍是 64；公钥一变 authId 随之变，手机不会再用旧公钥来验新密钥。
- 调整（身份只有一个入口，避免「先算 authId 再生成密钥」的错位复发）：新增 `TrustStore.ensureLocalIdentity()` 作为本机身份唯一创建入口，规则是「库里已有按新规则派生且对得上公钥的身份 → 复用；只有一条老身份 → 沿用它原来的密钥种子、只换 authId 后落盘（换号不换钥，手机需重配一次）；什么都没有 → 生成新种子并**先落盘再返回**」。两处 `ReceiverConfig` / `WirelessReceiverConfig` 都改成把 56 位前缀交下去，认证器内部所有报文（`0x8011` 的 `peerAuthId`、PAKE/STS 的 `peerId`、免码门禁的查记录键）统一用落盘身份的 authId，不再用配置里那串原始 deviceId。
- 修复（STS 忽略手机声明的 `keyLength`）：`0x0011` 请求里的 `keyLength` 以前被直接丢掉，服务端恒定按 16 字节派生会话密钥，手机若声明 32/64 就会两边对不上。现在按请求取值（限定 16～64，区间外按缺失处理回退默认），`StsStartRequest` 带出该字段，`StsServer` 在 `endResponse` 按它派生 `serviceKey`；PAKE 与 STS 的会话密钥长度仍按协议固定 16，只有 HKDF 输出长度跟随请求。
- 调整（诊断能自证的都写出来）：诊断导出新增「认证身份（免码回连排查）」，列出库里每一条本机 authId、对应公钥指纹（`SHA-256` 前 4 字节 hex）、是否符合新规则，不输出私钥/公钥原文；`Peer` 失败文案追加「本机authId」「身份公钥指纹」「本次新生身份」，`0x8080` / `errorCode=17` 时能直接区分「手机还留着旧公钥」（本次是新生/换号身份，只能重配）和「报文算错」。
- 测试：新增 `LocalAuthIdTest`，钉住 authId 派生规则（56+8=64、指纹取 `SHA-256` 前 4 字节）、新身份先落盘再使用、老身份换号不换钥、无前缀时保持 0.3.25 行为、配对后重启免码回连时 `0x8011` 里的 `peerAuthId` 就是落盘身份派生的 authId、换设备前缀换号不换钥、STS 按请求 `keyLength`（16/32/64）双方会话密钥一致、区间外回退默认 16、以及 `errorCode=17` 诊断字段（本次新生 / 非新生两种）。`TestSupport` 的 `TestPhone` 支持指定 `keyLength`，`carConfig` 支持传 `authIdPrefix`。
- 版本号升到 0.3.26（326）。

## 已修复（0.3.25）

- 修复（0.3.24 里免码回连仍然失败，`verifiedAt` 依旧为空）：根因是无线链路把认证工作拆在了两个会话里——蓝牙阶段完成认证、拿到的是蓝牙阶段的 `AuthLayer`；进 WiFi 阶段时新建的内嵌 `ReceiverSession` 里 `auth` 只在有线业务 19 端口那条路上赋值，无线永远为 `null`，于是无线首帧走到 `onFirstVideoFrame()` 时没有认证层可写，日志里那句「首帧视频已建立，但没有认证层，本次不写真机确认时间」就是这么来的。现在 `WirelessLayers.wifiPhase()` 增加 `auth` 参数，`WirelessReceiverSession.startWifiPhase()` 把蓝牙阶段的认证层交下去，`WifiPhaseLayers.onFirstVideoFrame()` 转调该认证层，无线首帧终于能写出真机确认时间。
- 修复（首帧确认回落）：`ReceiverSession.feedVideo()` 优先用本会话认证层写确认时间，取不到时回落到 `layers.onFirstVideoFrame()`，日志区分「本会话认证层 / 蓝牙阶段认证层」，避免以后再出现静默不写库。
- 调整（可信台数补一个诊断口径）：`FileTrustStore.trustedPeerCount` 保持原语义（只看待重配），另外新增 `verifiedPeerCount`——真正过得了免码门禁的台数（有确认时间且不在待重配）。0.3.24 及更早的记录 `verifiedAt` 一律为空，若把界面台数改成按确认判定，老用户升级后会瞬间变成 0 台可信、首页退化成只摆二维码，所以界面判定不跟着改；连接日志里两个数并排打出来，方便直接看出「显示可用 vs 实际可免码」的差。
- 测试：新增 `wifiPhaseHandsTheBluetoothAuthSessionOver()`、`wifiPhaseForwardsFirstFrameToBluetoothAuth()`（蓝牙认证层确实被交到 WiFi 阶段且首帧确认被转写）、`verifiedCountOnlyCountsFirstFrameConfirmedPeers()`（未确认记录不计入「已过真机确认」，且不影响界面台数口径）；`FakeWirelessLayers` / `FakeAuth` / `FakeLayers` / `HybridLayers` 补齐认证层与首帧记录的桩，有线首帧用例的期望轨迹补 `auth.firstFrame`。

## 未发布（0.3.23）

- 修复（重启之后免码回连一律被 `0x8080` / `Peer(17)` 拒，只能每次重新输码）：`0x8080` 分析下来，问题不在「回滚」而在「一开始就不该按已信任去连」——本机把「记录写下过」当成了「手机认可过」。现在「可用配对记录」的门禁多一道真机确认判定：只有写入时间、还没有真机确认时间（`verifiedAt` 为空）的记录不再算可用，不再发起 `TRUSTED_RECONNECT`，直接按未配对走 `PIN_PAIRING` 或二维码 + 配对码，把「拿一条手机从没认可过的记录去敲免码回连」这条路先堵死；这类记录被跳过的原因会写进日志与诊断，不再静默降级。
- 修复（真机确认时间永远写不进去，门禁等于形同虚设）：`markPairingVerified` 原来挂在 `0x0012 AUTH_ACK` / `StsEnd` 上，但这条链路里 `0x0012` 从来没出现过，于是写库时间有了、确认时间一直为空。现在改挂到真实会发生的成功标志上——数据通道建立 / `PhoneConnected` / 首帧校验通过这一层（`noteFullyConnected`），握到那一步才记真机确认时间并清掉待重配；`0x0012` 若出现只当「手机回了写库确认」，不再冒充真机确认。
- 修复（补配对入口被自动重连 1 秒盖掉）：0x180F 带名广播刚起来，无线自动重连的退避重开就按 1 秒把连接又拉起来，入口等于白开。现在补配对入口有 60 秒独占期：打开入口时先撤掉排着的重开任务，退避重开在独占期内一律让步（排到独占期结束之后再试，执行时再校验一次），结束入口立刻释放独占。结束提示也写明「本机已把它标成待重配，并已开好补配对入口：请先在手机上删除这台车机，再重新扫码或输码配对，补配对期间不会自动重连」。
- 调整（两条发现通道到底一致不一致，日志里看不出来）：诊断导出新增「车型与广播载荷」，输出本机 `modelId` 与其字节、`subModelId` 与其字节、当前 BLE 广播载荷完整十六进制，并用 `readModelIds()` 把载荷反向解析一遍写在后面（回读不出或对不上当场看得见）；再新增「发现标识」，BLE 通道走真实广播载荷回读（tag `0x03` / `0x04`），经典通道则按真实逻辑生成一遍 carInfo 再抠出 tag `0x01` / `0x02` 的值，两条通道各自对外声称的车型编号、子编号并排列出，一致性可以自证，不用再靠手机侧日志倒推。
- 调整（写库回读与拒绝点信息还是不够）：`confirmPairing()` 回读公钥的三种结果（读不回 / 公钥不一致 / 公钥一致）都写进会话日志，失败时同时置待重配；`0x8080` 拒绝点的结束行追加「真机确认时间」与「信任库记录数」，`Peer` 失败文案也带这两项，下次再被拒能直接看出是没确认过、还是库里这条已经脏了。
- 版本号升到 0.3.23（323）。

## 已修复（0.3.22）

- 修复（免码回连一直被拒 `Peer(17)` / `errorCode=17`）：车机收到手机回的 `0x8080` 拒绝（`errorCode=17`，`VERIFY_PROOF_FAILED`，意思是手机按本机给的证明验不过）之后，不再当普通认证失败处理，而是把本机这条记录当场回滚成「待重配」：撤掉真机确认标记（`clearPairingVerified`）、置待重配（`markReconnectPending`）、清掉本次待写库的对端与已信任标记，下一轮不再拿这条被拒的旧记录去免码回连（0.3.17/0.3.20 只做到「不再自动化重试」，记录本身还留在可信里，重试几次还是同一条死路）。失败原因里同时带出拒绝那一刻的「记录写入时间」和「是否待重配」，和手机端 `KVStore Not found` 的密集时段能直接对时间。
- 修复（被拒之后只能干等用户去设置页）：命中「旧配对被拒」——本机没有这台手机的记录，或就是 `Peer(17)`——时自动把补配对入口打开，直接复用设置页那条链路（`LePairingSession` → `LePairingPeripheral`，`0x180F` 服务加 `setIncludeDeviceName(true)` 的带名广播），让手机重新发现本车机去扫码或输码；真正连上（`Authenticated`）就把自动开的入口关掉，用户自己点过设置页的话不重复开。手动重开仍按 1s/2s/4s/8s/16s 退避、最多 5 次。
- 修复（PIN 配对当次成功、下次回连还是被拒）：「配对记录写下了」和「手机真的认可了这条记录」以前是一件事件。现在写库（`confirmPairing()`，走的仍是会话跑到 `StsEnd` 那条时机）之后立刻用 `findPeer` 把刚写的记录读回来，逐字节比对公钥：读不回或对不上就判这次配对失败（`SAVE_LTPK_FAILED`）并置待重配，不再骗自己写成功了；读回一致才记写入时间（`markPairingWritten`），等手机那边真的回了 `AUTH_ACK`（`0x0012`）再记真机确认时间（`markPairingVerified`）。06:59 那次 PIN 配对后手机只留下蓝牙 bond、公钥根本没落盘，07:28 回连就是这个坑。写入时间与确认时间旁路存在 `noBackupFilesDir/trust/pairing-meta.txt`，删记录时一起清。
- 修复（手机报「car model id len not equal 8」、子编号在两条发现通道间跳变）：BLE 广播载荷（`BleAdvertisement.payload`）与经典发现的 `carInfo`（`NearbyIdentity`）里的车型编号，改成只从 `HostIdentity` 的同一处派生（`modelIdBytes` / `subModelIdByte` / `fullModelBytes`），不许谁再各自拆一次字符串；广播打包时断言车型编号 3 字节、子编号 1 字节，配置写错（位数不对、小写、少一位）会当场炸在日志里，而不是把坏编号发出去让手机报「长度不符」。新增 `BleAdvertisement.readModelIds()` 反向解析自己发出去的载荷，配错一位一眼看得出来。
- 调整（`0x8080` 这类问题还是靠猜）：「导出诊断日志」补几项能直接对时间的证据——单列车机型号（`Build.MODEL`，原来混在「厂商 / 品牌 / 型号」一行里）；车机蓝牙名称改成读 `adapter.name` 的实测值，并区分「安卓 12 以上没有 `BLUETOOTH_CONNECT`」「蓝牙关着」「名字是空字符串」「读名字抛异常」几种情况，不再只给一个看不出来源的 `null`；单列 `BLUETOOTH_CONNECT` 与 `BLUETOOTH_ADVERTISE` 的授予状态；新增「配对记录（0x8080 排查）」，列出每条记录的对端 id 前 16 位、库里的写入时间、手机确认时间、是否待重配。
- 版本号升到 0.3.22（322）。

## 已修复（0.3.21）

- 修复（7862/6315 连不上，这条是真漏洞）：安卓 10 起的建组用的是「按配置建组」接口，以前只兜了 SecurityException / IllegalArgumentException / IllegalStateException，别的运行时异常（UnsupportedOperationException、NullPointerException 这类在定制 ROM 上并不少见）会直接打穿建组工作线程——流程静默死掉，日志里连「换下一个频率」都没有，用户看到的就是点了开始连接一直连不上。现在和安卓 6～9 那条老链路一样兜住，记一笔、换下一个频率。
- 改进（7862/6315 排查）：安卓 8～12 上建直连组要求系统定位开关打开。以前开关关着时车机只是一路建组失败，不给原因；现在开始建组时先记一句提示，真一路都建不起来时把「系统定位开关关着」写进失败原因，用户看完就知道去哪改，不用导出日志才看得懂。
- 版本号升到 0.3.21（321）。

## 已修复（0.3.20）

- 修复（7862/6315 连不上）：建组等待从固定 5 秒改成按频率递增——第一个频率 8 秒，每换一个频率再加 4 秒，最多 20 秒。低端方案（UMS512 那批）建组明显比 7870 慢，固定 5 秒会把「快好了」的组当成没建成，拆掉换频率，于是每个频率都只等到 5 秒，一路拆到底也连不上；7870 在 5 秒内就成组，放宽不影响它。
- 修复（7862/6315 连不上）：组已经出现、只是网卡/地址/频率还没就绪时，拆组之前再给 6 秒宽限（每个频率一次），不再一到点就拆。
- 修复（7862/6315 连不上）：安卓 6～9 指定直连信道后等系统回话的上限从 3 秒放宽到 5 秒。低端方案上直连服务起来得慢，3 秒等不到回话会被当成「直连没开」直接判死；7870 上系统一秒内就回。
- 修复（回连一直被拒 Peer(17)）：被标成「待重配」的手机不再按已信任建认证库。这种设备上次免码回连就被它拒过，两边长期密钥已经对不上，留着记录只会每次都走到证明阶段再被 17 拒掉；现在把握手应答帧回出去、等它在同一条连接上改走输码，认证行为与设置页口径（待重配不算可信）终于一致了。
- 调整：握手日志与提示区分「本机没有记录」和「这台在待重配」，待重配时明确写「手机上要先删掉本车机再扫码」。
- 版本号升到 0.3.20（320）。

## 已修复（0.3.19）
- 修复：无线连接从不向手机声明麦克风，微信/电话里对方听到的是手机自己在采的车内远场，声音小、有呼呼风声、还时大时小。以前无线这条路构造连接参数时只带扬声器、没带麦克风，手机请求的服务掩码 `0x31f` 里明明有麦克风那一位，车机只回了 `display1` 和 `speaker1` 两个，于是上行始终走手机本机麦克风，车机麦克风全程没被用到（0.3.18 日志里连一条 `HiCar-Mic` 都没有，就是这个原因）。现在无线的 WiFi 阶段和有线走同一套规则：设置里麦克风开着且有录音权限就声明 `mic1`，手机要录音时再按协商参数开采集。
- 修复：上行音量偏小。采集到 PCM 后在交出前加 6dB 固定增益并做峰值限幅（限幅在 32000，留了余量），把响度抬起来。
- 修复：对方听到的「呼呼风声」。采集链路上加了一阶高通（截止 120Hz），滤掉车机内气流、空调、发动机那一段低频轰鸣，只保留人声主要频段。
- 修复：声音时大时小。上行刻意不启用平台的自动增益（AGC）：它随环境噪声来回改增益，正是忽大忽小的来源；这里用固定增益加限幅，响度稳定。回声消除与降噪仍然照旧开启。
- 调整：上行整形（高通 + 固定增益）只用采样率和纯算术，不读厂商音频参数、不改音源选择，6315（Android 10，7862 那批）与 7870（Android 13）跑同一段代码。所以 7862 平台上麦克风一被声明，走的就是这次的新链路；两者只有采样率与音源可用性差异，由既有的多采样率回退处理，不在代码里按机型分支，不会因为写死型号把哪一边弄回退。
- 调整：诊断日志新增两处证据。「声音设置」「麦克风设置」在无线连接启动时打印，能直接看出这次到底声不声明 `mic1`；`ServicesRequested` 的日志从「回应 2 个」改成列出具体服务 ID（如 `回应 2 个：display1、speaker1`）；导出文件头部加一行「麦克风（上行）」，写明开关、录音权限、这次会不会声明 `mic1` 以及挂不挂 2102 能力。以后再看「对方听不清」，先看这三处就能判断上行到底走的是车机还是手机。
- 版本号升到 0.3.19（319）。

## 已修复（0.3.18）
- 修复：0.3.17 起免码回连一直连不上。上一版把「写配对记录」收紧成只认手机回的 AUTH_ACK（0x0012），但实机上手机把认证子通道一关就当认证完成，全程一条 0x0012 都不发（PIN 配对那次统计收到 0 次）。配对记录因此从不落库，下一次手机按旧记录免码回连时被车机自己那句「没有配对过的手机」拦死。现在改回按「会话跑进数据通道」写库：手机认可车机给的数据通道、开始组网（有线是业务通道加密就绪）时写这次的可信配对记录，AUTH_ACK 如果真来了仍然认、当快路径。防护保留：认证子通道关了但会话没进数据通道的，一律不写库，跟以前一样按没配对处理。
- 修复：认证失败后车机在 50~100 毫秒内一轮接一轮重开连接。以前「手机按旧记录免码回连被拒」命中后直接 begin(MANUAL) 重开，没有间隔也没有次数上限，日志里就是一轮接一轮地空转。现在加最小间隔与次数上限退避：1s、2s、4s、8s、16s 依次拉长，最多 5 次，之后不再自己重开，把状态交回界面等用户点「开始」或在手机上删掉车机记录后重配；用户点「开始」、用户喊停、以及别的入口把连接开起来时都会作废挂着的延时重开，真的投上屏过一次就把计数从头算。
- 修复：免码回连鉴权过了、会话没跑起来时，设置页「待重配」标注闪一下就消失。FileTrustStore.noteConnected 原来无条件清掉待重配标记，而它在认证成功（StsEnd/AUTH_ACK）就会被调用，那时 P2P、投屏还可能失败，标一清界面上的提示就没了。现在 noteConnected 只刷新「最后连接时间」、不动标记；标记只由 clearReconnectPending 显式清，调用点是会话真正进入数据通道（或重新配对成功）。
- 调整：保留并完善「手机端删除车机记录后再重配」的引导与标注。待重配的设备继续列在设置页并标「需要重新配对」，认证结束文案继续说明「手机还记着这台车机的旧配对、两边记录对不上、本机已标成待重配，请先在手机上删掉这台车机再重新扫码或输码」，新增的「会话已进数据通道但没写进库」也照同一句话提示。已配对台数仍只数「可信且不在待重配」的设备。
- 版本号升到 0.3.18（318）。

## 已修复（0.3.17）

- 修复（已被 0.3.18 回退，见上：写库改回「会话进数据通道」）：配对记录写早了，车机自认已配对、手机却没存下车机公钥。以前车机把「手机关掉认证子通道」也当成配对确认，认证一成功、手机把子通道一关就写库；实测这时手机那边可能还没存下车机公钥，下一次免码回连就被手机以 `errorCode=17`（VERIFY_PROOF_FAILED）拒掉，之后每次上车都卡在这里。现在写库只认手机回的那条 `AUTH_ACK`（`0x0012`）：关认证子通道不再写库，只记一条日志说明「这次没等到 ACK、本机不写记录」；ACK 晚到（会话已经出了成功结果才补来）也照样认、照样写库，连接已经关掉之后来的 ACK 不再算。认证失败的会话一律不写库，下次按未信任给二维码 + 连接码重新配对。
- 修复：手机按旧记录免码回连被拒（`Peer(17)`）之后还在自动免密重试。以前只有 `NotTrusted` 会切到「只等扫码/输码」，手机拒了免码回连（`errorCode=17`）这一路不在收口里，连接结束后仍按自动连接继续试同一条免码路径，日志里就成了「一直连、一直被拒」。现在 `NotTrusted` 与 `Peer(17)` 统一归为「旧配对被拒」：一次都不再自动免密重试，直接切回可扫码 + 可输码，等用户重配。
- 修复：`Peer(17)` 时界面只说「认证失败」，没说为什么、该怎么办。现在有线与无线两处结束文案都对 `Peer(17)` 单独给话：手机还记着这台车机的旧配对、两边记录对不上，本机已把这台手机标成「待重配」，请先在手机上删掉这台车机再重新扫码或输码配对；其它认证失败仍按原来的「认证失败（原因）」显示。
- 版本号升到 0.3.17（317）。
- 修复：手机要连接码时，车机界面必须有码。以前「设置里配对」进来才强制显示连接码，自动重连/扫码进来的流程里手机一旦改要码（`AuthStarted(PIN_PAIRING)`），界面只把步骤切成「输码」，连接码却没跟着亮，扫码后停在「请在手机上输入连接码」而车机上根本看不到码。现在手机一要求输码就同时摆出二维码和连接码，并且这个「要码」状态记在界面状态里，配对方方式被复位成自动、认证通过刷新状态都不会把它抹掉，只有手机真正连上（`PhoneConnected`）或这次连接结束才撤。
- 修复：「检查更新」闪退与装不上。清单里一直没声明 `REQUEST_INSTALL_PACKAGES`，`canRequestPackageInstalls()` 恒为 false，走到安装就必然失败；现在补上权限，安装器打开 APK 前带上 `FLAG_GRANT_READ_URI_PERMISSION`、`NEW_TASK`，`content://` 与 `file://` 两条路径都能进系统安装器。更新相关的读写全部加兜底：装完回来（`onResume`）接着装、安装被取消或失败给可读提示、后台线程里的异常不再让进程直接死，`UpdatePreferences` 读偏好时键类型不一致或缺失一律回默认值，坏数据不再抛 `ClassCastException`。
- 修复：「已连接设备」的台数口径。以前首页与设置页都在数「记录里有多少台」，被标成待重配的手机也算在里面，于是手机要码、车机却认为「有记忆设备」只摆二维码。现在统一只数「可信且不在待重配」的台数（`trustedPeerCount`），台数为 0 时二维码和连接码都显示。待重配的设备仍然列在设置页里、标注「需要重新配对」并能删除。顺带修好删除本身：`forgetDevice` 把已经十六进制的对端 id 又编码了一次，导致设置页点「删除」永远返回失败，现在按同一套键比较，删得掉，记录和待重配标记一起清。
- 修复：待重配标记以前只放内存，重启就忘。现在落到信任库同目录的 `reconnect-pending.txt`（一行一个十六进制对端 id，原子写：临时文件 + 改名），开机加载；文件缺失、内容有乱行、读不了一律当空集处理，不影响认证和界面；重新配对成功（`noteConnected`）或删除设备时同步清掉对应行。这样手机拒过一次之后车机不会因为重启又按「已信任」免码去敲，反复撞 `Peer(17)`。
- 修复：有待重配设备时不再空转免密。自动回连（`AUTO`）发现记录里只剩待重配的设备时，直接按「手动新增」那一套走：摆二维码 + 连接码，提示在手机上删掉这台车机的旧记录后重新扫码；免码回连被手机拒（`NotTrusted`）之后切到手动，不再自动重试同一条免码路径，不会出现「一直连、一直被拒」的死循环。用户点「开始连接」或调试入口「回连」会撤掉这个收口。
- 新增：退出应用与车机休眠时停止邀请手机。宏普达车机熄火不等于关机，以前退出应用只是停掉当前这次连接，对外广播、蓝牙监听和定时重试还在跑，锁车以后手机上照样弹出「要连 HiCar」。现在退出走完整 `shutdown`：停广播与对外 advertise、停蓝牙连接触发、按设置处理热点（不自行开热点）、注销屏幕/供电广播接收器、停前台服务与定时重试，退出态落盘（`userExited`），后台任何入口（蓝牙连上、静默启动、插线变化）都不再拉起新连接，直到用户再点「开始连接」。休眠另由 `SleepSignals` 监听屏幕关闭与外部供电断开，命中即停播、结束当前连接、释放前台，亮屏或重新上电后按「启动与连接」里的开关决定是否恢复；无设备连上且黑屏超过设置时长（默认 10 分钟，可在设置里改，0 为关闭）也自动停播与重试。相关动作都写日志，便于诊断导出核对。
- 版本号升到 0.3.15（315）。
- 修复：手机再次上车免码回连被 `errorCode=17`（VERIFY_PROOF_FAILED）拒绝。以前车机收到手机的错误通知就把这台的配对记录删掉，手机那边其实还记着车机，于是每次上车都在「车机有记录/手机没记录」之间反复；现在不再删记录，改为把这台手机标成「待重配」，它下次带 `has_pin=false` 来就按未信任处理。配对完成的写库时机也从收到 EXCHANGE_REQUEST 改成等手机确认（手机回 ACK 或关掉认证子通道）之后再写，会话没确认就结束时一律不写库，避免车机自认已配对而手机没存下车机公钥。握手时遇到未信任的免码回连，界面直接显示二维码和连接码，并提示在手机上删掉这台车机的旧记录后重新扫码。
- 修复：配对记录写不进去时不再当作已配对。手机 ACK 或关掉认证子通道确认配对后写库，写失败会明确报错并在界面提示重配，不会出现「车机以为配对成功、手机没存下车机公钥」的半配对状态。
- 新增：设置→「启动与连接」（原「启动」）第一组「已连接设备」。手机连过一次就自动记下来，列表显示可读名称（没有就显示蓝牙地址）和最后连接时间，右侧「删除」；右上角「新增」直接回首页并强制显示二维码和连接码，配对完成后首页自动回到只显二维码。删除只清这台手机的配对记录和旁路元数据（名称、地址、最后连接时间），车机本机长期身份不动，其它已配对手机也不受影响。没有设备时给出说明文案。
- 调整：首页两种状态。存在已记忆设备时只显示二维码，不再显示连接码；点二维码下方「手机提示输码？点这里显示连接码」可以临时调出连接码，防止手机端没有记忆时界面无码可用。「新增」进来的配对流程（手动新增）始终二维码和连接码都显示；删掉最后一台设备后恢复两样都显示。
- 调整：方控媒体按钮会话不再跟着媒体焦点开关。按键通道就绪就常驻，连接结束才关；媒体焦点变化只用来记状态和决定音频路由，播报、别的媒体抢焦点不会再让方向盘上下一首、播放暂停失效。语音键短按发 `KEYCODE_VOICE_ASSIST`、长按放行原车语音的规则不变。
- 版本号升到 0.3.14（314）。
- 修复：媒体键不再依赖「媒体焦点」。以前只有车机把媒体焦点给我们时才开媒体按钮会话，播报或别的媒体一抢焦点，方向盘上下一首、播放暂停就全丢；现在连接建立、媒体按键通道就绪后会话一直挂着，只在连接结束时关，按键与会话合并成一次匹配判断。
- 新增：语音键短按/长按分流。短按（<600ms）抬起时经 HiCar 输入通道发一次 `KEYCODE_VOICE_ASSIST`（按下+抬起），用来唤起手机上的语音助手；长按（≥600ms）抬起时不拦截，照样让车机自己的语音接手。前提是手机端协商到源设备类型 7（可发任意键码），没协商到时短按也放行原车语音，不做半拦截。
- 调整：移除设置里的「方控调试」入口、页面和采集代码。`KeyDebugMonitor`、`KeyDebugLog`、`KeyDebugScreen` 及 17 条 `key_debug_*` 字符串全部删掉，`MainActivity` 不再覆写 `dispatchKeyEvent`。方向盘键值以后靠 `adb shell getevent -lt` 在车机上直接抓。
- 版本号升到 0.3.13（313）。
- 修复：首页无线连接的第二条蓝牙地址提示不再显示。读不到车机蓝牙地址时，以前首页提示区和无线页会各出条一条（后一条是自动连接那一路报的），内容重复；现在只留第一条「请在设置里填写车机蓝牙地址」，自动连接那一路不再重复报同一件事，首页对应的横幅也不再给「去设置」按钮。
- 修复：首页左下角「当前模式」跟随「关闭有线」即时联动。以前页脚读的是一份偏好快照，切换开关后不重组，模式文字要退出重进首页才更新；现在页脚直接读首页状态，关掉有线立刻显示「只用无线」，重开立刻回到「无线 + 有线」。
- 版本号升到 0.3.12（312）。
- 新增（默认关）：设置→启动→「退出时重新打开车机热点」。打开后退出 HiCar（首页「退出」、首页返回键、最近任务划掉）会先停掉正在进行的连接，再经车机本机的网络 ADB 按车机系统里存着的名称、口令、频段把车机热点打开：名称、口令、加密方式都不改，车机里存的热点配置也不动。车机没开网络 ADB 或没授权时只记日志，照样退出，不挡下车；重开是静默的，不申请授权、不弹「允许调试吗」。0.3.10 里退出重开是无条件执行的，本版改回开关，默认关，关着时退出只停连接、不动热点，改完立即生效。
- 调整：设置里原来的「连接前重开一次车机热点」换成上面这个开关，位置挪进「启动」组；键名沿用 `car_hotspot_rebuild`，含义从「连接前重开」改为「退出时重开」（连接前重开连接路径本来就不做了）。原来那一项的长说明和打开前的 ADB 确认弹框删掉，改成普通开关。
- 调整：无线方式下的说明文字不再写死「退出时会重开车机热点」，改成指向设置页「启动」组里的这个开关。
- 版本号升到 0.3.11（311）。
- 调整：无线连接不再向车机申请网络 ADB 授权。强制 WiFi 直连（5 GHz 直连组）链路本身不经过车机 shell，以前应用一启动就会经车机 ADB 读一次热点现场，
  车机上因此弹出「允许调试吗」的授权框，而这个开关默认打开、界面上又已无处可关。现在启动不再申请，也不再有这个开关。
  仍需 shell 身份的动作一律改成静默执行、失败只记日志：连接前重开热点、退出时按原配置重开车机热点、诊断里的「网络现场快照」；
  车机没开网络 ADB 或没授权时不弹框，诊断里照旧如实写「没取到」，连接本身不受影响。
- 版本号升到 0.3.10（310）。
- 新增：设置 → 诊断 →「方控调试」。开着记录一边按方向盘一边看：每个按键的 `KeyEvent`（键码、扫码、来源、连发次数、设备号）、
  syu（宏普达）平台应用发的按键相关广播（动作、发送方、全部附加字段）、以及按下那一刻车机的前台包名，每条都带毫秒时间戳。
  记录一键导出成文本，落到车机「下载 / OpenHC-keydebug / fangkong-时间.txt」（同时在应用私有目录备一份），电脑上 `adb pull` 直接取走。
  读前台包名要「使用情况访问权限」，页面里给了跳转授权的按钮；没授权只影响前台那一列，按键和广播照记。
- 版本号升到 0.3.9（309）。
- 调整：打开应用直接进扫码连接界面，不再显示「两种连法」的选择；没插线时自动开一次无线扫码，界面上用大字提示「请打开车机WiFi」。
  首页右侧集中放「关闭有线」、主题切换、「设置」、「退出」。
- 新增（默认关）：首页右侧「关闭有线」。关掉后整个应用不再检测、不再开始有线——插线不移交、插线拉起也不接管，只用无线；
  重开则恢复插线优先，手机正插着时就按插线开始连接。
- 调整：插着数据线（或走有线）时，无线那块二维码 / 配对码的位置改成大字「请用数据线连接手机」；没插线照旧显示二维码走无线。
- 调整：主题切换增加「自动」，跟随车机白天 / 黑夜即时切换，车机上切昼夜时界面跟着变；浅色、深色仍是固定不变。
- 调整：移除设置里的「连接方式」整组。原先那组里的功能按现在的用法写死——「插线时不再弹窗」强制打开（插线直接连），
  「只用数据线连接」恒为关（无线始终可用），插件里不再提供这些开关。
- 新增（默认关）：设置 → 连接方式 →「连接前重开一次车机热点」，与「自动打开车机热点」拆成两个独立开关，各管各的：前者只在连接到车机自带热点之前把已经开着的热点按原配置重开一次（名称、口令、加密都不改），后者仍只管热点没开时自动打开；两个开关分别读取，关掉一个不影响另一个。重开走车机本机的网络 ADB，失败只记日志，不中断这次连接。
- 版本号升到 0.3.5（305）。
- 修复：连接串里报给手机的频率，改取系统热点的实时频率（`dumpsys wifi` 的 `SoftApInfo` 频率，或最近一次热点事件的 `channel_frequency`），优先级排在热点配置信道之上，读不到才退回配置信道。实车反馈：热点配置写着第 3 信道（2422 MHz），系统实际开在 5180 MHz（第 36 信道），程序按配置下发，手机照着一个不存在的频率去连，永远连不上。
- 修复：热点复盘里补上系统报的客户端数（几个客户端 / 0 个 / 读不到），不再只靠蓝牙地址在 ARP 里找手机——手机连热点常用随机 MAC，拿蓝牙地址去找必然对不上，以前会把「手机已经连上」误判成「手机没连上热点」。
- 修复：诊断摘要里的 DHCP 租约数只认真正的租约行。以前按空格分段数，`ls: ...: Permission denied` 这类报错行也被算成 1 条，于是明明读不到租约，摘要却写「DHCP 租约 1 条」。
- 改进：诊断包的 `dumpsys` 采集补 `num_connected_clients` 与 `channel_frequency`，摘要多一句「系统报热点实际开在 X MHz，热点上 N 个客户端」，失败时一眼能看出是频率错配还是手机真没上来。
- 版本号升到 0.3.3（303）。
- 新增：诊断包多一段「网络现场快照」。借车机本机的网络 ADB 以 shell 身份只读跑一组命令——`ip` 的网卡/地址/路由/邻居、`iw` 的热点网卡运行模式（AP 还是 managed）与关联站点、`/data/misc/dhcp` 的 DHCP 租约、`cmd wifi status` 与 `dumpsys` 的热点状态、属性与 hostapd/wpa 日志——原始输出附进诊断文件；诊断开头的摘要里多一行结论（热点网卡、运行模式、关联站点数、租约数）。车机本机的网络 ADB 没开、或没授权这个应用调试时，这段如实写「没取到」，不做推断。只读：不启停热点、不改车机设置，含口令的 hostapd 配置只列目录不抄内容，MAC 照旧脱敏。
- 新增：无线连接过程中自动抓一次网络现场写进运行日志（连接串发给手机后等 6 秒抓，那时热点还开着，只取网卡/热点网卡/租约三段）。以前失败以后再导出诊断，热点已经关了，关联站点和 DHCP 租约都读不到，只能拿 ARP 里有没有手机 MAC 猜它连没连上。
- 版本号升到 0.3.2（302）。
- 新增（默认开）：设置 → 关于 →「每天自动检测更新」，每 24 小时查一次本仓库在 GitHub 上的最新发布，有比当前版本新的就发一条静音通知；应用启动时补排闹钟（重启会清掉闹钟），离上次检查已超过一天就当场查一次。只认本仓库的发布，不连别的服务器；检查失败不影响投屏。仓库已改为公开，客户端匿名即可读到发布与安装包（实测列表接口 200、APK 直链 200）。
- 新增：设置 → 关于 →「检查更新」，手动查一次。查到新版本时显示版本号、上次检查时间，可「下载并安装」（下到应用缓存、经 FileProvider 交给系统安装器；没允许「安装未知应用」时先跳到授权页）或「忽略这个版本」；检查失败直接显示原因（断网、超时、404 等）。关于页同时显示当前版本号和更新来源。
- 版本号升到 0.3.1（301）。
- 修正：更新检查的「最新发布」不只取非预发布的那一条，而是在滚动包 `latest-build` 与最近两个正式发布之间逐个读 `BUILD_INFO.txt` 比 versionCode，取最高的一条；资产名带 debug 的自用包不参与，避免把 `app-debug.apk` 当成更新包。
- 修正：发更新通知前按系统版本检查通知权限（Android 13 起未授权就不发），`notify` 外层兜 `SecurityException`，与工程内其他通知写法一致。
- 品牌切割：应用内所有 OpenHC 名称与标识改回 HiCar（应用名、界面文案、日志标签、线程名、诊断包文件名、通知渠道、VPN 会话名、WiFi Direct 组名、连接参数资源名 hicar-identity.json、CI 工件名），包名 io.github.gcbond.openhc 保持不变以支持覆盖安装。
- 本文件历史条目保持原样，不改写既有记录。
# 更新记录

## 0.3.0（2026-11-25）

- 新增（默认关）：设置 → 连接方式 →「自动打开车机热点」，只在「车机自带热点」时出现。手机连上来要加入车机热点时，热点没开着
  就经车机本机的网络 ADB 打开（用车机设置里保存的名称、密码和频段，不改热点设置），这次连接结束、出错、下次开始连接或打开应用时
  关掉；车主自己打开的热点不关。要车主先在车机的开发者选项里打开网络 ADB；打开开关前会先说明用途和风险，确认后车机弹框授权。
  安卓 10 的车机实测可用，安卓 8、9 没测过，安卓 11 起不支持。热点名和密码还是要填（读不到车机保存的密码）。
  车机弹框授权时要勾选「一律允许」；有的车机点了允许后原来那条连接不放行，改为另开连接确认
  （[#42](https://github.com/GGBondLab/OpenHC/issues/42)）。
- 新增（试验，默认关）：设置 → 连接方式 →「投屏时暂停车机搜 WiFi」，在「5 GHz 直连」和「车机自带热点」下出现；车机自带热点时
  只在车机自己的 WiFi 还开着、又没连网络（会一边开热点一边搜）时才暂停。车机 WiFi 没连网络时系统会
  定时扫描找网络，扫描时画面和声音可能顿一下；打开后，直连投屏期间经车机本机的网络 ADB 暂停系统自动找网络，连接结束、出错、
  下次开始连接或打开应用时恢复。要车主先在车机的开发者选项里打开网络 ADB；打开开关前会先说明用途和风险，确认后车机弹框授权。
  应用自己发起的扫描（语音助手、定位等）停不了；实车测试：车机里有系统应用约每 30 秒搜一次，这个开关也关不掉，效果有限。
  想要最顺，用「车机自带热点」（热点开着时系统不搜 WiFi）（[#42](https://github.com/GGBondLab/OpenHC/issues/42)）。
- 改进：首页不再分无线、有线两栏：点「开始连接」出二维码扫码；没连上时插线优先——OpenHC 开着时插上华为、荣耀手机
  （或打开 OpenHC 时手机已经插着）直接走有线，无线还在等扫码、车机还在拨手机时让给有线；无线已经连上时插线不管
  （多半是在充电），不会断开无线。在手机插着时点了「停止」，这次插入不再自动开始，首页有「连接插着的手机」按钮。
  开着「只用数据线连接」时不扫码，插上就连。
- 调整：「开机静默连接」还没在车上验证过，先从设置页收起；以前打开过的也按关处理（开机照常打开 OpenHC 界面）。
- 改进：车机蓝牙地址除了原来的系统属性，读不到时再读德赛西威一类车机用的属性，这类车机不用再手填地址
  （[#94](https://github.com/GGBondLab/OpenHC/issues/94)；没有这类车机实测）。
- 修复：选了「车机自带热点」时，首页那行说明写成了「车机开热点」。
- 修复：手机上删了这辆车以后点「开始连接」，车机拨通手机、手机当场拒绝，车机却一直等手机上的确认（最多 2 分钟），
  二维码也不给扫。现在手机当场拒绝时马上重新出二维码；手机开着热点、弹框问要不要关时照旧等你在手机上点「连接」
  （[#86](https://github.com/GGBondLab/OpenHC/issues/86)）。
- 改进：点「开始连接」等扫码时车机也发蓝牙广播：没配对过、或者删了这辆车的手机会弹「发现车机」提醒，点「连接」、输入车机
  屏幕上的连接码就能连，不一定要扫码。
- 改进：首页和设置页重新设计。页面顶上正中可以切换浅色、深色（太阳 / 月亮，默认深色）；首页「设置」放在左上角（靠近驾驶位，和设置页的「返回」同一位置），应用名称挪到右上角。等扫码时二维码在左、说明在右。设置页宽屏时左边是分类目录（画面、连接方式、启动、声音、方向盘按键、诊断），
  右边只显示一类；每项名称下面一句话说明这项干什么，更长的说明收在「?」里，说明文字都改短、改成大白话。
  「无线方式」改成三张选项卡，「5 GHz 直连」「车机自带热点」不再标试验；选了的方式自己的设置（热点名和密码、暂停扫描等）
  放在卡片下面一块面板里，尖角指着选中的卡片，换方式时平滑展开、收起。
- 改进：有连接正在进行（已经连上，或者已经开始、还在等手机）时改了要重新连接才生效的设置（清晰度、界面大小、声音等），
  回首页时弹框说明是哪几项、要停止后重新连接。设置页顶上改成「大部分设置下次连接时生效」，自动连接手机、插线时不再弹窗、
  退出后恢复车机 WiFi（改完立即生效）和开机启动两项（下次开机或点火生效）在各自说明里写清。

## 0.2.7（测试版，2026-11-24）

- 修复：HiCar 14 及更早的手机（鸿蒙 3.0、荣耀 MagicOS 等）导航播报时声音乱。这些手机不走 TCP 方式的声音连接，有的应答了却把声音
  塞进控制连接，几路声音不带路号，导航和音乐挤进同一个播放器；现在按认证时手机报的 HiCar 版本，14 及更早的第一次就用 UDP，
  导航和音乐分开放。其他手机应答了 TCP 却 5 秒没连数据端口、声音改从控制连接来时，当场改用 UDP 并按手机记下；
  记的时候带上 HiCar 版本，手机升级后重新试 TCP（荣耀、鸿蒙 3.0 手机在平板当车机时实测）。
- 修复：手机应答了 TCP 方式的声音请求、却一直不连数据端口，导致没声音：同一次连接里出现两次就改用 UDP（[#37](https://github.com/GGBondLab/OpenHC/issues/37)）。
- 修复：有的手机把几路声音的路号写在每个包的末尾，之前没认，几路挤进同一个播放器；现在按包末尾的路号分开，导航单独出声
  （[#32](https://github.com/GGBondLab/OpenHC/issues/32)）。同一路声音里包头标志位变化不再被当成两路。
- 修复：「5 GHz 直连」时 OpenHC 切到后台约 30 秒就断开。安卓 10 起读直连组信息要定位权限，后台读不到时之前误判成组没了。
- 修复：点「开始」后手机没反应，要等十来分钟。现在点「开始」时二维码照常显示，同时由车机去拨蓝牙连着的手机，几秒内连上。
- 修复：插线把 OpenHC 拉起来时，无线自动回连也会同时去拨手机，两种连接一起进行；现在手机插着线时无线不自动拨。
- 修复：上一次连接用过的热点被系统回收时，会把这一次刚开的热点一起关掉（[#32](https://github.com/GGBondLab/OpenHC/issues/32)）。
- 修复：监听已经接受过一条连接时，手机再连进来会一直卡着；现在马上关掉并记进诊断日志（[#64](https://github.com/GGBondLab/OpenHC/issues/64)）。
- 修复：断开时偶尔留下一个没关掉的视频解码器，之后可能建不起解码器（[#62](https://github.com/GGBondLab/OpenHC/issues/62)）。连接收尾时和其他线程的几处竞争。
- 改进：车机开热点失败时的提示说清是车机设置里的个人热点挡着，不需要车机有流量。
- 验证：比亚迪车机（安卓 10）+ 纯血鸿蒙手机实车：有线、无线（车机开热点、5 GHz 直连）。

## 0.2.6（测试版，2026-11-24）

- 修复：鸿蒙 4.x、荣耀手机连不上，或投屏出画面后一两秒就断开。这些手机在投屏协商里的写法和纯血鸿蒙不一样
  （多带几项参数、版本号写 1.2、视频格式里多一项刷新率、投屏期间还会发事件通知和暂停、恢复等命令），之前任何一处对不上就整个断开；
  现在只在手机选了 H.264 以外的视频编码时断开，其余都照常继续并写进诊断日志
  （[#4](https://github.com/GGBondLab/OpenHC/issues/4)、[#32](https://github.com/GGBondLab/OpenHC/issues/32)、[#37](https://github.com/GGBondLab/OpenHC/issues/37)、[#46](https://github.com/GGBondLab/OpenHC/issues/46)、[#48](https://github.com/GGBondLab/OpenHC/issues/48)、[#49](https://github.com/GGBondLab/OpenHC/issues/49)、[#50](https://github.com/GGBondLab/OpenHC/issues/50)）。
- 修复：鸿蒙 3.0 / 4.x 的手机声音每隔几秒停一下。这些手机不应答 TCP 方式的声音会话，声音一直从设备会话的控制连接兜底送来，
  每 3 秒重试一次；现在手机不应答 TCP 时自动改用 UDP 方式，声音走正常的数据连接，并按手机记下，下次连接直接用 UDP。
  纯血鸿蒙仍用 TCP。鸿蒙 3.0 手机实测（平板当车机）。
- 修复：控制连接上的声音：鸿蒙 4.2 一组分 6 片、组头 18 字节，之前只认 3 片一组，整段声音丢掉；同时放的几路（导航、音乐）
  按流号分开拼、按路号分开放，导航能进导航声道。鸿蒙 4.x 没有实测。
- 修复：手机往一路声音里混进提示音时 SSRC 里的用途会变，之前会多建一个播放器、两个交替断音（纯血鸿蒙也会遇到）。
- 修复：设备会话的控制连接上，二进制数据碰巧以大写字母开头、中间含空行时被当成文字消息解析，解析失败断开连接；
  文字消息格式不标准（少空行、只用 LF）时尽量解析，实在拆不开就跳过，不再断开。手机发的声音、麦克风 CLOSE 回 200。
- 改进：设置页蓝牙地址的提示分开写有线和无线的取用规则（[#44](https://github.com/GGBondLab/OpenHC/issues/44)）。

## 0.2.5（测试版，2026-11-23）

- 新增：鸿蒙 3.0 / 4.x（非纯血鸿蒙）的手机能无线投屏了：画面、触摸、声音都正常（鸿蒙 3.0 手机实测）。
  这些手机在投屏协商里的选法和纯血鸿蒙不一样（多选了没声明的音频、鼠标事件、扩展媒体能力、输入功能，保活消息格式也不同），
  之前每一步都被当成协议错误断开；现在照常接受，并把手机的选择写进诊断日志（[#10](https://github.com/GGBondLab/OpenHC/issues/10)、[#11](https://github.com/GGBondLab/OpenHC/issues/11)、[#32](https://github.com/GGBondLab/OpenHC/issues/32)、[#37](https://github.com/GGBondLab/OpenHC/issues/37)）。
  这些手机的声音不走音频数据连接，而是经设备会话的控制连接送来，现在能拼起来播放。手机还会每隔几秒重试建音频数据连接，偶尔会让声音停零点几秒到两秒。
- 新增：投屏界面上点「车机」图标，回到车机桌面；连接、声音、方向盘按键照常，从桌面点 OpenHC 回到投屏。
- 修复：手机重新配对时把设备握手连发两遍，之前被当成协议错误断开，表现为「第二次连不上、扫码输码也失败」（[#9](https://github.com/GGBondLab/OpenHC/issues/9)、[#21](https://github.com/GGBondLab/OpenHC/issues/21)、[#36](https://github.com/GGBondLab/OpenHC/issues/36)）。
  只在单元测试里验证过，车上没复现出这种情况。
- 验证：安卓 12 的设备当车机，「5 GHz 直连」用 IPv6 地址反推网卡地址，手机能连上（[#13](https://github.com/GGBondLab/OpenHC/issues/13)、[#38](https://github.com/GGBondLab/OpenHC/issues/38)；平板实测，还没在安卓 12 的车机上试）。
- 改进：诊断日志多记几样，方便对症：手机在投屏协商里的选择全文、格式不对的控制消息开头、没处理的设备消息内容（长串照样隐去）。
- 文档：README 提醒先给权限，有的车机自带的权限管家会悄悄拦下申请（[#31](https://github.com/GGBondLab/OpenHC/issues/31)）。

## 0.2.4（测试版，2026-11-23）

- 修复：有的手机（鸿蒙 4.2、MagicOS）做完加密选择后不发 OPTIONS、直接要能力，之前被当成协议错误、断开（报「能力请求早于加密与 OPTIONS 协商」）；
  现在照常应答（[#32](https://github.com/GGBondLab/OpenHC/issues/32)、[#37](https://github.com/GGBondLab/OpenHC/issues/37)）。只能保证过这一步，后面能不能出画面还没验证。
- 改进：无线连接时音乐和导航多攒 0.3 秒声音。车机扫描 WiFi 时投屏信道会停 0.1～0.3 秒，之前一停就断音，现在不断了（画面还会顿一下）；
  代价是无线时声音整体晚 0.3 秒。有线和电话不变（[#42](https://github.com/GGBondLab/OpenHC/issues/42)、[#43](https://github.com/GGBondLab/OpenHC/issues/43)）。已在比亚迪车机上验证。
- 试验：「5 GHz 直连」放开到安卓 6、7，和安卓 8、9 一样由 OpenHC 指定信道（[#31](https://github.com/GGBondLab/OpenHC/issues/31)、[#35](https://github.com/GGBondLab/OpenHC/issues/35)）。还没在安卓 6、7 的车上验证。
- 试验：安卓 11 起系统不给应用读网卡的真实地址，手机认不出车机的网络、不加入（[#13](https://github.com/GGBondLab/OpenHC/issues/13)、[#38](https://github.com/GGBondLab/OpenHC/issues/38)）；
  现在读不到时从网卡的 IPv6 地址反推。在比亚迪车机上模拟过（不读真实地址、只用反推的），手机能连上；还没在安卓 11、12 的车上验证。
- 试验：新增无线方式「车机自带热点」：先在车机设置里打开车机自带的热点（能选 5 GHz 就选 5 GHz），在 设置 → 连接方式 → 无线方式 里选它，
  填热点名、密码和频段。热点开着时车机系统不扫描 WiFi，投屏最流畅（比亚迪车机上验证过）；热点开着时车机自己连不了别的 WiFi，
  有的车机没人连时会自动关热点。

## 0.2.3（测试版，2026-11-23）

- 修复：有的手机发来的 AAC 声音，每一包前面多 12 字节，之前认不出、一直没声音；现在去掉这 12 字节再解码（[#21](https://github.com/GGBondLab/OpenHC/issues/21)）。还没在出问题的手机上验证。
- 修复：「PCM 不出声就自动改用 AAC」会误判：手机连上时会短暂要一下声音、马上放掉，连上后没放歌、过一会儿才断开，也被当成 PCM 不出声，
  这台手机从此改用 AAC，有线、无线都受影响（[#21](https://github.com/GGBondLab/OpenHC/issues/21)、[#28](https://github.com/GGBondLab/OpenHC/issues/28)）。
  现在只有手机要放歌时才判断。已经被改成 AAC 的手机升级后仍用 AAC；想换回 PCM，在设置 → 声音里点这台手机的「恢复 PCM」。
- 试验：「5 GHz 直连」扩展到安卓 8、9 的车机。这两个版本的车机读不到自己热点开在哪个信道，只能猜，猜错了手机扫码后转圈、连不上；
  直连的信道由 OpenHC 用系统的一个内部设置指定，不用猜（[#14](https://github.com/GGBondLab/OpenHC/issues/14)）。有的车机系统不支持这个设置，
  建不起来时首页会提示，改回「车机开热点」即可。还没在车上验证。

## 0.2.2（测试版，2026-11-23）

- 新增：设置 → 画面 → 界面大小（标准 / 85% / 75% / 65%）。大屏车机上手机界面显得太大（图标、文字偏大）时调小，只影响投屏画面，
  不改车机自己的界面，清晰度和流畅度不变（[#27](https://github.com/GGBondLab/OpenHC/issues/27)）。75% 和 65% 还没在车上试过。
- 改进：诊断日志改由 OpenHC 自己直接写文件，不再全靠读系统日志。有的车机系统不让应用读自己的日志（导出来只有几行「开始记录」），
  有的读一阵就断（[#21](https://github.com/GGBondLab/OpenHC/issues/21)、[#28](https://github.com/GGBondLab/OpenHC/issues/28)）。诊断日志开头多一项「界面大小」。
- 试验：手机报的 WiFi 能力里有认不出的字段时，不再把整条协商请求丢掉，只用认得出的部分，并把原文记进诊断日志。
  可能和荣耀手机无线连接卡在热点那一步有关（[#24](https://github.com/GGBondLab/OpenHC/issues/24)），还没验证。
  诊断日志里丢弃消息时写明是拆帧出错（哪个字段、帧内第几字节）还是哪一层、哪条命令的内容出错。

## 0.2.1（测试版，2026-11-22）

- 新增（试验）：设置 → 连接方式 → 无线方式，可选「5 GHz 直连」：车机建 WiFi 直连组让手机加入，优先 5 GHz（避开和蓝牙挤在 2.4 GHz 上），
  不开热点、车机原来连着的 WiFi 不用断开；要开着车机 WiFi，安卓 10 起。默认仍是车机开热点。
- 新增：设置 → 诊断 → 导出诊断日志。OpenHC 一直把自己的运行记录存在本地（最多约 4 MB），导出成一个文本文件，报告问题时附上，不用再接 ADB。
- 修复：鸿蒙 4.x 的手机连上时报「加密选择必须是单独一行」（有线、无线都会）：放宽了对手机加密方式消息格式的检查。
- 修复：安卓 13 起的车机，尝试从系统回报读本地热点实际的频率和 BSSID，不再靠推测（热点开在 5 GHz、BSSID 每次随机的车机上，手机原来找不到网；这个接口有的系统不给，读不到时照旧推测）；认热点地址时排除车机自己 WiFi 的地址。

## 0.2.0（2026-11-22）

- 无线：新增「自动连接手机」（设置 → 启动，默认开）。手机蓝牙连上车机、或打开 OpenHC（含开机自动打开）时，车机主动去连用无线连成功过的手机，不用扫码；手机热点关着时手机上不用点，开着时手机会问一次要不要关热点。OpenHC 在后台时要自己弹出来，需要悬浮窗权限。取代原来的「无线自动回连」开关，车机不再等手机回连、不再发蓝牙广播。
- 无线：升级后要先扫码连一次，之后上车才会自动连（只连用无线连成功过的手机，只插线用的车主不受影响）。
- 开机自动打开：没开「插线时不再弹窗」时先等插线，连成功过的手机蓝牙连上车机就改走无线；开机静默连接时无线在后台待命。
- 设置 → 启动：比亚迪车机上可以直接打开「选择禁止后台启动项」。不把 OpenHC 的开关关掉，开机自动打开和自动连接手机都不生效；每次更新安装后比亚迪会把它重新打开。
- 设置页：说明文字收进标题旁的「?」，点开才显示。
- 修复：无线网络拥塞时手机会整批丢帧，车机这边原来会直接断开，现在不再断开。
- 修复：连上后放音乐时偶尔几秒内就断开（提示「控制消息缺少头部结束的空行」）。
- 包含 0.1.1 测试版的改动：设置 → 声音可以分别指定导航声道和音乐声道。
- 只在一台比亚迪安卓 10 车机和一部纯血鸿蒙手机上测试过；其他车型、安卓系统的手机上的问题作者无法复现和修复，建议有能力的朋友自己调试。

## 0.1.1 测试版（2026-11-21）

预发布，还没在实车上验证；稳定使用请继续用 0.1.0。

- 设置 → 声音：可以分别指定导航声道和音乐声道（自动或 1～20 号，编号同 DiPlay），带试听（[#2](https://github.com/GGBondLab/OpenHC/issues/2)）。

## 0.1.0（2026-11-20）

第一个预览版。

- 有线：USB 数据线投屏；画面、多指触摸、声音（导航播报走车机的导航音量）、方向盘按键；第一次输连接码，之后免码回连。
- 无线：车机开热点，扫码首次连接；之后手机靠近车机会自动发现，免码回连；可选「手机蓝牙一连上车机就开始等手机」。
- 设置：帧率、清晰度、全屏显示、只用数据线连接、插线时不再弹授权框、开机自动打开、无线结束后恢复车机 WiFi。

已知限制见 [README](README.md#状态)。
