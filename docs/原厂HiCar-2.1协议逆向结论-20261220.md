---
AIGC:
    Label: "1"
    ContentProducer: 001191440300708461136T1XGW3
    ProduceID: 67425aee6b41b6be2f991b4754092804_8eacadb9fc7211f19b6352540072b1e8
    ReservedCode1: Wy5VsRd42OsDG6gJ3mEANaUZMQQAdQEyKY8wk6KUk/5wNxINNF1NcWMRaHjP9rRzPpw4luLDAP/oHESLYXKpDjaZlIMvFohzjuYwOLj1DMn4SMsh3cw6XGoKFWpL6XmXCFTQ01CVQTbJxrJ4Yc2dRTG6Fn2xTBfRG9o/jP/0s/qfWwojnvyTur7zY/A=
    ContentPropagator: 001191440300708461136T1XGW3
    PropagateID: 67425aee6b41b6be2f991b4754092804_8eacadb9fc7211f19b6352540072b1e8
    ReservedCode2: Wy5VsRd42OsDG6gJ3mEANaUZMQQAdQEyKY8wk6KUk/5wNxINNF1NcWMRaHjP9rRzPpw4luLDAP/oHESLYXKpDjaZlIMvFohzjuYwOLj1DMn4SMsh3cw6XGoKFWpL6XmXCFTQ01CVQTbJxrJ4Yc2dRTG6Fn2xTBfRG9o/jP/0s/qfWwojnvyTur7zY/A=
---

# 原厂 HUAWEI HiCar 2.1 APK 逆向结论（免码回连 errorCode=17 定因）

- 日期：2026-12-20
- 样本：`F:\HUAWEI HiCar_2.1.apk`（6.9 MB，用户确认「原车的」）
- 方法：APK 无 .so，纯 DEX；jadx 1.5.7 在本机对该包加载异常（JDK 17/27 均超时、无输出），改用自研 DEX 解析器 + Dalvik 指令解码直接还原控制流
- 工具产物：`temp/dexparse.py`、`temp/dexcode.py`、`temp/dump_flow.txt`、`temp/dump_const.txt`、`temp/dump_send.txt`

---

## 一、原厂认证总体结构

| 项 | 结论 |
| --- | --- |
| 包内 native 库 | **无**（lib 数量 0），Java 层只做协议与调度 |
| 认证核心 | `System.loadLibrary("ConnectAuthNative")` —— 真身是车机系统里的 `libConnectAuthNative.so` |
| 依赖库 | `HiChainAuthControl.<clinit>` 声明 `DEPENDENCY_LIB_ARRAY = [HwKeystoreSDK, HwDeviceAuthSDK, securec, crypto]` |
| 关键类 | `HiChainAuthControl`、`ConnectAuthNative`、`NearbyConnectControl$ReceiveThread`、`DevicePairAdapter`、`DeviceStorageAdapter`、`HiCarAuthenticationImpl` |

`ConnectAuthNative` 声明的 native 方法：`nativeSetup`、`nativeGetInstance(int)`、`nativeTransmitDeviceId(String)`、
`nativeTransmitHiChainParams(String,String,String)`、`nativeHandleReceivedData(byte[])`、`nativeIsTrustPeer(String)`、
`nativeDeleteTrustPeer(String)`、`nativeListTrustPeers(String)`、`nativeHksEncrypt/Decrypt`、`nativeClearPin`、`nativeDestroy`。

初始化链：`HiChainAuthControl.<init>() -> initConnectAuthLibrary() -> loadLibrary("ConnectAuthNative") + nativeSetup()`
-> `initNativeMethods()`：先 `nativeTransmitDeviceId(CarInfo.getDeviceId())`，再 `nativeGetInstance(randomSessionId)`。

---

## 二、决定性发现：免码回连走 JSON + oper_type 通道，不存在 STS 明文握手

`NearbyConnectControl$ReceiveThread.run()`：`InputStream.read` -> `CommonUtil.byteMerger` 按长度拼接 -> `bytesToString`
-> `new JSONObject` -> `handleReceiveData(JSONObject)`。

`handleReceiveData` 读取 `version`、`oper_type`(int)，按 oper_type 分发：

| oper_type | 处理 |
| --- | --- |
| 2 | `handleHiChainOperationType(json)` -> hichain 认证 |
| 3 | `handleDmsdpRetryOperationType(json)` -> 读 `dmsdp_retry_result`，`103`/`3` 语义，回调 `notifyDmsdpRetryResult` |

`handleHiChainOperationType` 实际动作：

1. 先 `isConnectFailedWithReason(json)`：若 JSON 含 **`connect_failed_reason`** 字段，取该 int 直接
   `AuthCallbackMethods.authenticationFailed(reason)` 并 `channelCreateRequest.reject()`，本次连接丢弃。
2. 取 `data` 字段，`DeviceStorageAdapter.getLinkDeviceInfo().hasPin()` 决定是否先用 PIN 分支。
3. `HiChainAuthControl.getInstance().receiveData(bytes, 车机deviceId, 手机deviceId[, pin/session])`
   -> `nativeTransmitHiChainParams(a,b,c)` + `nativeHandleReceivedData(bytes)`。

**全链路没有任何 authId 参数、没有 STS-START/STS 应答明文报文、没有签名字段。**

## 三、完整协议字典（原厂 v2.1）

发送侧 `getSendData(int, String)` 组装键：
`discover_type`、`oper_type`、`data`、`is_manual_reconnect`、`plain_pin_code`、`pin_code`

接收侧 `getDeviceInfoByJsonData` / `handleReceiveData` 识别键：
`version`、`oper_type`、`data`、`trace_id`、`connect_failed_reason`、`dmsdp_retry_result`、
`deviceId`、`devicename`、`deviceWidth`、`deviceHeight`、`deviceParams`、`has_pin`、
`auto_connect_state`、`next`、`_launcher`、`custom_ability`

握手包由 `getHandShakeData()` = `getSendData(operType, CarInfo.transCarInfoToStr())` -> `toString()` -> bytes。

## 四、authId 的真实位置（推翻上一轮怀疑）

- Java 层信任查询是 `nativeIsTrustPeer(authId)` / `nativeListTrustPeers(...)`，**authId 由 native 内部从 deviceId 与身份库派生**，APK 内无任何 authId 生成算法。
- 免码回连时传入 native 的只有两个 deviceId（车机 / 手机），没有 authId。
- `AUTH_ID`、`BUNDLE_AUTH_ID`、`HKS_KEYSTORE`、`SESSION_KEY`、`SESSION_KEY_IV` 只作为 Keystore / 持久化键存在。
- **结论：自定义 authId 派生规则、6 套 STS 签名口径轮换，都不在原厂协议面上，注定无效。**

## 五、errorCode=17 定因

现场特征：本机回应 STS-START 后手机**立即**返回 17，6 套口径全部同结果，`peerTrusted=true`、`sessionKey=-1B`（说明 STS 根本没协商成功）。

对应原厂实现：手机 HiCar 2.x 端只在 **oper_type=2 的 JSON** 里识别 hichain 载荷；收到无法解析的内容时，
以 `connect_failed_reason=17` 明确拒绝并 `reject()` 通道。

**17 = 协议通道/报文形态不匹配的拒绝码，不是本机签名计算错误。**
继续调 STS 签名、authId、salt/HKDF 均不改结果。

## 六、下一步（二选一）

### A. 改协议层对齐（可立即动手）

在 openHC 车机侧把免码回连改成原厂 JSON 通道：

1. 首发 `{discover_type, oper_type, data, is_manual_reconnect, plain_pin_code, pin_code}` 握手包，
   `data` 用 `CarInfo.transCarInfoToStr()` 等价物（deviceId/devicename/deviceWidth/deviceHeight/deviceParams…）。
2. 收到 `oper_type=2` 后把 `data` 交给本机 hichain 实现，结果同样以 `oper_type=2` 的 JSON 回送。
3. **新增 `connect_failed_reason` 解析**：任何一步收到该字段，就当权威失败码上报并停止自造错误语义。
4. 保留 `oper_type=3` 的 `dmsdp_retry_result` 分支与 `has_pin` 分支判断。

### B. 取真身做二进制级对齐（证据最硬）

从车机拉 `/system/lib64/libConnectAuthNative.so`、`libHwDeviceAuthSDK.so`，反汇编 `nativeTransmitHiChainParams`
与 `nativeHandleReceivedData`，拿到 `data` 字段内 hichain 报文的二进制头格式（成功/失败码位置即 17 的产生点）。

> 注：单纯再出 APK 换参数不会推进；A 是协议面对齐，B 是二进制面取证，建议先 A 再 B 验证。
*（内容由AI生成，仅供参考）*
