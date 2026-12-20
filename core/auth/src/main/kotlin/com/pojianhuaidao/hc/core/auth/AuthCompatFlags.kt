package com.pojianhuaidao.hc.core.auth

/**
 * 协议面兼容开关（0.3.64 起）。
 *
 * 背景：原厂 `HUAWEI HiCar_2.1.apk` 的 `ReceiveThread` 按外层 JSON 的 `oper_type` 分发——
 * `oper_type=2` 进 hichain（[com.pojianhuaidao.hc.core.auth.hichain]），`oper_type=3` 进 dmsdp retry
 * （读 `dmsdp_retry_result`）。本项目自 0.3.x 起把认证库报文放在 `oper_type=3` 上，与本机对手机的分发约定
 * 不一致，现场现象（本机回 STS 应答后手机立刻回 `connect_failed_reason=17`、`sessionKey=-1B`）
 * 符合「认证报文被手机当成 dmsdp retry 丢弃」的形态。
 *
 * 这两个值由 app 侧在 `Application.onCreate` 用 BuildConfig 注入，供 A/B 两包同时对照实测：
 * - A 包：`hiChainOperType = 2`（只改分发号，验证上述假设）
 * - B 包：`hiChainOperType = 2` + `forensicLogging = true`（再叠加收发原文与失败码取证）
 *
 * 默认值保持 0.3.63 的老行为（3、不开取证），单元测试与未注入时的行为不变。
 */
object AuthCompatFlags {

    /** 本机发认证库报文时使用的外层 `oper_type`。原厂 hichain 通道为 2，本项目 0.3.63 及以前为 3。 */
    @Volatile
    var hiChainOperType: Int = OPER_HICHAIN_LEGACY

    /** 是否落收发原文与失败码取证日志（B 包）。只落公开随机数与密文，不含长期私钥与连接码。 */
    @Volatile
    var forensicLogging: Boolean = false

    /** 本项目 0.3.63 及以前使用的认证库 `oper_type`。 */
    const val OPER_HICHAIN_LEGACY = 3

    /** 原厂 HiCar 2.1 的 hichain 通道 `oper_type`。 */
    const val OPER_HICHAIN_ORIGINAL = 2

    internal fun describe(): String =
        "hiChainOperType=$hiChainOperType，取证日志=" + (if (forensicLogging) "开" else "关")
}
