# 换电脑构建与同签名出包

目标：把这个项目文件夹复制到任意一台电脑，不用改任何配置，就能构建出**和 CI、和原来那台电脑签名完全相同**的包；同时 CI 每次构建都自动出 Release。

## 一、同签名靠什么保证

签名材料放在项目内 `secrets/` 目录，随文件夹一起复制：

```
secrets/
├── release/
│   ├── hicar-release.jks            正式签名密钥（PKCS12，别名 hicar）
│   └── release-signing.properties   密码配置，storeFile 写相对路径
├── debug/
│   └── debug.keystore              固定调试签名（别名 androiddebugkey，密码 android）
└── identity/
    └── hicar-identity.json         连接参数，构建时打进 APK 的 assets/
```

`secrets/` 被 `.gitignore` 挡住，**不进 git**，但**必须随项目文件夹复制**。这是刻意设计：密钥不该进仓库，但跨机器构建又必须用同一个密钥。

`app/build.gradle.kts` 按这个顺序取签名，取到第一个为止：

| 用途 | 优先级 |
| --- | --- |
| 正式签名 | 环境变量 `HICAR_SIGNING` → `local.properties` 的 `hicar.signing` → `secrets/release/release-signing.properties` |
| 连接参数 | 环境变量 `HICAR_IDENTITY_DIR` → `local.properties` 的 `hicar.identity.dir` → `secrets/identity` |
| 调试签名 | 环境变量 `HICAR_DEBUG_KEYSTORE` → `local.properties` 的 `hicar.debug.keystore` → `secrets/debug/debug.keystore` |

签名配置里的 `storeFile` 支持相对路径（相对 properties 文件所在目录），所以整个目录搬到别的盘符、别的用户名下都不用改。

期望指纹记录在 `docs/signing-fingerprint.txt`（指纹是公钥信息，可以公开）：

| 变体 | 别名 | 证书 SHA-256 |
| --- | --- | --- |
| release | hicar | `54:F2:06:C4:8C:71:59:51:FD:F3:AC:8A:18:5E:13:46:84:FA:73:30:82:26:FD:E6:31:77:7A:42:BF:21:2E:08` |
| debug | androiddebugkey | `06:41:7D:F6:FE:0E:A7:C8:5B:CA:DE:7F:13:E5:86:E4:2E:74:69:22:BA:BD:74:6C:47:D4:1A:77:80:C6:CB:21` |

## 二、复制到新电脑

不要直接整盘复制 `build/` 和 `.gradle/`（几十万个小文件，且没什么用）：

```powershell
# 在旧电脑上执行：带 secrets，排除构建缓存和产物
robocopy D:\project\HiCar E:\project\HiCar /E /XD .git .gradle build .kotlin output /XF *.log
```

要连历史提交一起带走，就别排除 `.git`（排除后新电脑要重新 clone，再手动补 `secrets/`）。

## 三、新电脑上三步

1. 装 JDK 17 和 Android SDK（命令行工具 + `platform-tools`、`build-tools`、`platforms;android-36`）。
2. 自检并写 `local.properties`：

   ```sh
   python tools/portable_setup.py
   ```

   它会打印 `secrets/` 三项是否齐全、SDK 与 keytool 在哪、两个密钥的指纹是否与 `docs/signing-fingerprint.txt` 一致；只在缺 `sdk.dir` 时补这一行，不动 `local.properties` 里其他键。全部打 `[OK]` 才算就绪。
3. 构建：

   ```sh
   ./gradlew assembleRelease
   ```

   产物在 `app/build/outputs/apk/release/app-release.apk`。

## 四、怎么确认「同签名」

三种等价办法，任选：

```sh
# 1) 脚本核对（CI 里也跑这一条，不一致直接让构建失败）
python3 tools/check_signing.py app/build/outputs/apk/release/app-release.apk --variant release

# 2) Gradle 自己报告
./gradlew :app:signingReport

# 3) 直接看 APK 证书
keytool -printcert -jarfile app/build/outputs/apk/release/app-release.apk
```

出现「签名不一致」只有两种原因：`secrets/` 没复制全，或者复制到了别处生成的密钥。别用新密钥凑合——换签名意味着车机上必须卸载重装。

## 五、CI：每次构建都自动出 Release

`.github/workflows/android.yml` 的行为：

| 触发 | 行为 |
| --- | --- |
| push 到 main | 出正式签名包，自动发一个版本化 Release（tag `build-<run 号>-<版本>`），并刷新滚动 Release `latest-build` |
| 手动运行 workflow | 同上 |
| 打 tag | 发正式 Release，资产名带 tag 和短 commit |
| 其他分支 push / PR | 只出 Actions 工件，不发 Release |

版本化 Release 保留最近 5 个，更旧的自动删掉（tag 一起删），避免列表无限膨胀。

每个 Release 资产：

- `HiCar-<版本>-release-<短commit>.apk`
- `BUILD_INFO.txt`（版本、变体、提交、run、APK 大小、连接参数长度与哈希）
- `SIGNING.txt`（本次包的证书指纹）

CI 需要的仓库 secret：

| secret | 用途 |
| --- | --- |
| `HICAR_KEYSTORE_BASE64` | 正式 keystore 的 Base64 |
| `HICAR_STORE_PASSWORD` / `HICAR_KEY_ALIAS` / `HICAR_KEY_PASSWORD` | 正式签名密码与别名 |
| `DEBUG_KEYSTORE_BASE64` | 固定调试 keystore 的 Base64 |
| `HICAR_IDENTITY_JSON` | 连接参数内容 |

构建过程会比对 APK 指纹与 `docs/signing-fingerprint.txt`，不一致直接失败——所以 secret 和 `secrets/` 必须来自同一套密钥，改了一边就要同步另一边。

更换密钥后的同步动作：

```sh
# 正式密钥（PowerShell 里用 python 传字节，别用管道，避免带入换行/空白导致 base64 解码失败）
python -c "import base64,pathlib,subprocess;d=base64.b64encode(pathlib.Path(r'secrets/release/hicar-release.jks').read_bytes());subprocess.run(['gh','secret','set','HICAR_KEYSTORE_BASE64','-R','pojianhuaidao/openHC'],input=d,check=True)"
```

同步完同时更新 `docs/signing-fingerprint.txt`，否则 CI 会拦下来。

## 六、安全边界

- 不要把 `secrets/` 提交进仓库：`.gitignore` 已挡，`tools/check_public_tree.py` 在 CI 里还会再扫一遍并拒绝。
- 不要 `git add -f secrets/`；也不要把它放进公开的分支或 Release 资产。
- 项目文件夹外发给别人前，先删 `secrets/`，或者只发 git clone 出来的部分。
- 密钥一旦外流，只能换新密钥并接受「所有车机需卸载重装」的代价。
