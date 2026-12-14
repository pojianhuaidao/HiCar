---
AIGC:
    Label: "1"
    ContentProducer: 001191440300708461136T1XGW3
    ProduceID: 67425aee6b41b6be2f991b4754092804_c1a0c669e8e711f1961f525400f8a581
    ReservedCode1: jlKEw9IYZ4UMQtvyTvHP+aCfaBqIcl2XgV6RTzrLuva8NKrcueRAD53yTqc4GT4qIcdVeT6vOSh2u6JPhT8ZIWDg+fJKnBaV9uGk/MQ5H/cj9WuIyUXCI2P5jd4jmDBNZBBB/5jEjpWk0hDjvatBT2trgl0lSVcDhacEkfZipAtKLQDApuzWBdEkq4Y=
    ContentPropagator: 001191440300708461136T1XGW3
    PropagateID: 67425aee6b41b6be2f991b4754092804_c1a0c669e8e711f1961f525400f8a581
    ReservedCode2: jlKEw9IYZ4UMQtvyTvHP+aCfaBqIcl2XgV6RTzrLuva8NKrcueRAD53yTqc4GT4qIcdVeT6vOSh2u6JPhT8ZIWDg+fJKnBaV9uGk/MQ5H/cj9WuIyUXCI2P5jd4jmDBNZBBB/5jEjpWk0hDjvatBT2trgl0lSVcDhacEkfZipAtKLQDApuzWBdEkq4Y=
---

# openHC release 变体构建、签名与体积构成报告

- 代码基线：`D:\project\openHC` main 分支 `8413733`（蓝牙地址全自动获取、移除车机蓝牙改名与热点写入）
- 构建时间：2026-11-25
- 构建环境：Windows 11 + JDK 17.0.2 + Android SDK（compileSdk 按 libs.versions.toml），`OPENHC_IDENTITY_DIR` 注入连接参数，`OPENHC_SIGNING` 指定调试密钥签发正式包

## 1. 交付安装包

| 项目 | 值 |
|---|---|
| 文件 | `openHC-0.2.6-release-8413733-with-identity.apk` |
| 体积 | 11,321,589 B（10.80 MiB / 11.32 MB） |
| SHA-256 | `05626681460CD81C59E445242CD2347FDBA4A07A3B8438B0814EC131F4BA6508` |
| 版本 | versionName 0.2.6 / versionCode 206 |
| 连接参数 | `assets/openhc-identity.json` 存在（420 B） |
| 签名 | `~/.android/debug.keystore`（CN=Android Debug，SHA-256 24ed7da1…3a93），v1 true / v2 true / v3 false |
| 校验 | `zipalign -c -p 4` 通过；`apksigner verify` 通过，可直接 `adb install` |

构建命令：

```powershell
$env:JAVA_HOME="<jdk17>"
$env:OPENHC_IDENTITY_DIR="<只含 openhc-identity.json 的目录>"
$env:OPENHC_SIGNING="<signing.properties：storeFile/storePassword/keyAlias/keyPassword>"
.\gradlew.bat :app:assembleRelease --console=plain
```

说明：仓库自带 `signingConfigs.release` 由 `OPENHC_SIGNING` 环境变量驱动，因此本次无需 build-tools 二次签名，`assembleRelease` 直接产出已签名的 `app-release.apk`。

## 2. release 与 debug 体积对比

| 指标 | release | debug | 差值 |
|---|---|---|---|
| APK 体积 | 11,321,589 B / 10.80 MiB | 15,344,916 B / 14.63 MiB | −4,023,327 B（debug 大 35.5%，release 小 26.2%） |
| zip 条目数 | 129 | 137 | −8 |
| 解压后总大小 | 27.16 MiB | 34.71 MiB | −7.55 MiB |
| dex 数量 | 4 | 13 | −9 |
| dex 压缩合计 | 9,334,705 B | 13,355,584 B | −4,020,879 B |
| 非 dex 部分（资源/清单/签名块） | 1,925,523 B | 1,927,584 B | −2,061 B（可忽略） |
| 唯一类描述符数 | 20,676 | 22,037 | +1,421（debug 多） |

**结论：体积差的 99.9%（4.02 MB / 4.03 MB）全部来自 dex 字节码**，资源与清单差异可忽略。

## 3. 差异构成明细

1. **debug 独有 1,421 个类**，按二级包聚合：
   - `androidx/compose/*` 1,197 个 —— 主要是 `debugImplementation(libs.androidx.compose.ui.tooling)` 引入的预览运行时代码（`ui/tooling/` 命中 393 次、`ui/tooling/preview/` 42 次、`ComposeViewAdapter` 116 次；release 侧对应为 22 / 22 / 0）。
   - `io/github/*` 92 个 —— 自家代码的 `@Preview` 合成类与 Compose 预览包装类。
   - `org/bouncycastle` 48、`androidx/core` 19、`kotlinx/*` 24、其余零散。
2. **dex 拆分方式不同**：debug 生成 13 个 dex（legacy multidex，且存在 2,075 个类跨 dex 重复），release 合并为 4 个 dex（重复类 1,358 个），重复消除与常量池复用进一步压缩了体积。
3. **资源处理不同**：release 走 `optimizeReleaseResources`，资源文件名被短名化（如 `res/df.xml`），并额外带入 `assets/dexopt/baseline.prof`(7.3 KB)+`baseline.profm`、`kotlin-tooling-metadata.json`；debug 保留原始资源名与 notification 图标等未裁剪资源（137 条目）。两者相抵后资源层差异仅数 KB。
4. `isMinifyEnabled = false`，release 未开 R8 混淆/裁剪，因此两类包的类集合主体一致，差异集中在 debug 专属依赖与 dex 布局，而非代码裁剪。

## 4. 刷机包适配代码改动对体积的实际影响

用父提交 `9a8b476`（官方 0.2.6 基线）在独立 worktree 中以完全相同配置构建 release 作对照，实测：

| 指标 | 9a8b476（基线） | 8413733（适配后） | 变化 |
|---|---|---|---|
| release APK | 11,322,202 B | 11,321,589 B | **−613 B（−0.01%）** |
| dex 压缩合计 | 9,340,330 B | 9,334,705 B | −5,625 B |
| dex 数量 | 4 | 4 | 0 |
| 自有类（com/pojianhuaidao/hc/*） | 1,682 | 1,673 | −9 |

源码层面：15 个文件改动、225 行插入、298 行删除（净 −73 行），无新增第三方依赖、无新增资源文件、无 manifest 组件变更、无 minify/shrink 配置变更。类级别表现为：删除的主要是 `BluetoothSettingsSectionKt` 的手填地址输入区（6 个 lambda/Composable 合成类）与 `LePairingNames$restoreWhenBluetoothOn$receiver$1`；`BluetoothAddressPolicy` 等新逻辑编译进已有 dex，未新增独立类。

**结论：本次刷机包适配（蓝牙地址自动读取 + 移除改名/热点逻辑）对安装包体积的影响为 −0.6 KB，可忽略不计，不是体积变化的成因。** 体积回归正常的决定性因素是选择 release 变体（去掉 Compose UI Tooling 预览依赖、dex 合并、资源短名化），与代码改动无关。

## 5. 结论与建议

- 当前可直接安装的正式包为 11.32 MB（10.80 MiB），相较 debug 包 14.63 MiB 下降约 26%，体积已回落到与官方 0.2.6 同级水平。
- 该包使用 Android Debug 证书签名，安装时若与官方包签名冲突，需先卸载官方版本再安装。
- 若要进一步压缩体积，可开启 `isMinifyEnabled` + `shrinkResources`（需补全保留规则），预期还能再降 15%–25%，但会影响协议层反射/序列化路径，建议单独立项验证。
*（内容由AI生成，仅供参考）*
