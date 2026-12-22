# openHC debug / release APK 体积对比报告

- 项目：`D:\project\openHC`（versionName 0.2.6，versionCode 206，compileSdk 36）
- 构建环境：`JAVA_HOME=D:\project\rea-main\tools\jdk17`、`ANDROID_HOME=D:\project\rea-main\tools\android-sdk`，国内镜像 init 脚本
- 构建命令：`gradlew.bat :app:assembleDebug` / `gradlew.bat :app:assembleRelease`（均 `--console=plain -I init_mirror.gradle`）
- release 结果：`BUILD SUCCESSFUL in 2m 57s`，产出 `app-release-unsigned.apk`（无 release 签名配置，故未签名）
- 构建配置现状：`isMinifyEnabled = false`（未开代码压缩）、未开资源压缩开关，资源重命名由 `optimizeReleaseResources` 生效

## 1. 总体积

| 指标 | debug | release（unsigned） | 差值 |
|---|---|---|---|
| APK 文件体积 | 15,345,087 B（14.63 MiB） | 11,301,424 B（10.78 MiB） | −4,043,663 B（−26.4%） |
| 未压缩总大小 | 34.72 MB | 27.14 MB | −7.58 MB |
| 压缩后总大小 | 14.58 MB | 10.73 MB | −3.85 MB |
| zip 条目数 | 136 | 125 | −11 |
| SHA256 | 16AFE11A…2636BA | 8FC847C3…73EF53 | — |
| 签名 | 调试密钥（META-INF/CERT.SF、CERT.RSA） | **未签名**（仅 OSGI MANIFEST，无 CERT.*） | — |

## 2. 分类构成（压缩后 / 未压缩）

| 分类 | debug 未压缩 | debug 压缩 | release 未压缩 | release 压缩 |
|---|---|---|---|---|
| dex | 32.72 MB | 12.74 MB | 25.17 MB | 8.91 MB |
| resources.arsc | 0.58 MB | 0.58 MB | 0.57 MB | 0.57 MB |
| res/ | 0.03 MB | 0.01 MB | 0.03 MB | 0.01 MB |
| assets/ | 0.00 MB | 0.00 MB | 0.01 MB | 0.01 MB |
| lib/ | 0.04 MB | 0.04 MB | 0.04 MB | 0.04 MB |
| META-INF/ | 0.06 MB | 0.02 MB | 0.03 MB | 0.01 MB |
| 根目录其他（AndroidManifest.xml 等） | 1.30 MB | 1.19 MB | 1.30 MB | 1.19 MB |

结论：**体积几乎全部由 dex 决定**（压缩后 dex 占 debug 的 87%、release 的 83%）。

## 3. dex 差异（主要来源）

| 指标 | debug | release |
|---|---|---|
| dex 文件数量 | **13**（classes.dex ~ classes13.dex） | **4**（classes.dex ~ classes4.dex） |
| dex 未压缩合计 | 32.72 MB | 25.17 MB |
| dex 压缩后合计 | 12.74 MB | 8.91 MB |
| 唯一类描述符数 | 22,048 | 20,686 |
| 平均每类字节 | **1,556 B** | **1,276 B** |

两个维度同时变大：

1. **类数量多 1,422 个**（debug 独有，见第 4 节）；
2. **每个类平均大 22%**：debug 构建保留行号表、局部变量表、源文件等调试信息，release 打包时 d8 会剥离这些信息。

debug 各 dex：classes.dex 17.26 MB、classes12.dex 11.16 MB、classes13.dex 1.50 MB、classes2.dex 1.53 MB，其余 ≤0.4 MB。
release 各 dex：classes.dex 13.33 MB、classes3.dex 9.98 MB、classes4.dex 1.86 MB、classes2.dex 2.7 KB。

## 4. debug 独有依赖（1,422 个类，按包）

| 包 | debug 独有类数 | 说明 |
|---|---|---|
| androidx/compose（合计） | 1,197 | 主要为 ui-tooling 及联动代码 |
| io/github（应用自身等） | 93 | debug 变体特有代码/BuildConfig 分支 |
| org/bouncycastle | 48 | — |
| androidx/core | 19 | — |
| kotlinx/serialization / kotlinx/coroutines | 12 / 12 | — |
| 其他 | 其余零散 | — |

Compose 相关精确命中对比（descriptor 出现次数）：

| 关键类/包 | debug | release |
|---|---|---|
| `androidx/compose/ui/tooling` | 361 | 20（仅 `ui-tooling-preview` 的注解/预览桩） |
| `ComposeViewAdapter`（ui-tooling 的调试入口） | 41 | **0** |

对应 `app/build.gradle.kts`：

- `L109: implementation(libs.androidx.compose.ui.tooling.preview)` —— 两个变体都在；
- `L110: debugImplementation(libs.androidx.compose.ui.tooling)` —— **仅 debug 变体**，这就是 debug 包多出来的 Compose 类的主体。

debug 独有 zip 条目（55 项）未压缩合计 13.48 MB、压缩 5.39 MB，其中 `classes12.dex`(11.17 MB)、`classes13.dex`(1.57 MB)、`classes11.dex`(0.42 MB) 及 5 个零散 dex 占绝大部分，其余为 `META-INF/CERT.SF`(15.6 KB)、`META-INF/CERT.RSA`(1.2 KB)、`META-INF/MANIFEST.MF`(15.5 KB) 与少量非混淆资源文件。

## 5. 资源与清单差异

- res/ 条目名：debug 为原文件名（`res/layout-v21/notification_template_custom_big.xml` 等），release 被 `optimizeReleaseResources` 重命名为短名（`res/xN.xml`、`res/pu.png` 等），条目名几乎不占体积，`resources.arsc` 仅少 9 KB（608,568 → 599,572 B）。
- `AndroidManifest.xml`：13,048 → 12,304 B（debug 多 `debuggable`、profileable 等属性）。
- release 多出 `assets/dexopt/baseline.prof`(7,314 B) 与 `baseline.profm`(389 B)，另有 `kotlin-tooling-metadata.json`。
- 两包 `assets/` 都没有 `openhc-identity.json`——本次构建未设置 `OPENHC_IDENTITY_DIR` / `local.properties` 的 `openhc.identity.dir`，所以安装后首页会提示缺连接参数。这属于构建配置问题，不是体积差异来源（该文件通常仅几 KB）。

## 6. 与作者官方包（约 10.85 MB）的对照

- 若「10.85 MB」按二进制 MiB 计：≈ 11.38 MB（11,377,000 B 量级），本地 release 为 11.30 MB（11,301,424 B），**低约 0.7%，基本等同**。
- 若按十进制 MB 计（10,850,000 B ≈ 10.35 MiB）：本地 release 比官方大 **约 4%**。

无论按哪种口径，**14.6 MB 与 10.85 MB 的差距基本可以全部由 debug 特性解释**：debug 包多出的 `compose-ui-tooling` 等 debugImplementation 依赖 + 全量调试信息（每类 +22%）+ 调试签名与 debug 清单属性，累计正好是 4.0 MB（压缩后 3.85 MB）。

剩余几个百分点的可能来源（需拿到官方包实测确认）：

1. 依赖版本差异（Compose BOM / activity-compose 等版本不同，类数量不同）；
2. 官方包签名方式（v3/v4 签名块体积）与是否额外开启 `isShrinkResources` / `isMinifyEnabled`；
3. 官方包若自带 `openhc-identity.json` 或别的 assets，会被本地包反超（本地没有该文件）。

## 7. 复现脚本

- 构建：`temp\build_openhc_release.ps1`（后台跑 gradlew 并写日志 `temp\build_log_release.txt`）
- 分析：`temp\apk_diff.py`（分类体积/条目差异）、`temp\apk_dex_per.py`（按 dex 与包的类分布）、`temp\apk_compose_sub.py`（Compose 子包与每类平均字节）