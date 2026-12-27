package com.pojianhuaidao.hc.core.auth

import com.pojianhuaidao.hc.core.auth.hichain.StsProofVariants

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

    /**
     * 0.3.72：认证报文里的 `authId` 是否按**线上形态（二进制 32 字节）**下发。
     *
     * 背景（手机侧 hilog 定因）：手机 hichain 内部把 authId 当 32 字节二进制建索引，
     * `AuthMetaGetPeerMetaNodeIdByPeerAuthId# not found by authId` / `get meta node info fail`
     * 就是拿这 32 字节去查本机下发的 authId 时查不到——0.3.71 及以前本机把 64 位十六进制文本
     * 当 64 字节 ASCII 原样塞进报文（`hex()` 之后变成 128 个字符），手机永远对不上。
     *
     * `true`：报文按 32 字节二进制下发（真机口径，默认）。
     * `false`：保持 0.3.71 的 64 字节 ASCII 文本（C 参考实现向量口径，仅供单元测试回归）。
     *
     * 单测通过 `core/auth/build.gradle.kts` 的 test 任务注入 `hicar.authIdWire=false` 保持 C 向量逐字节不变。
     */
    @Volatile
    var authIdWireBinary: Boolean =
        System.getProperty("hicar.authIdWire", "true").toBoolean()

    /** 本项目 0.3.63 及以前使用的认证库 `oper_type`。 */
    const val OPER_HICHAIN_LEGACY = 3

    /** 原厂 HiCar 2.1 的 hichain 通道 `oper_type`。 */
    const val OPER_HICHAIN_ORIGINAL = 2

    internal fun describe(): String =
        "hiChainOperType=$hiChainOperType，取证日志=" + (if (forensicLogging) "开" else "关") +
            "，authId形态=" + (if (authIdWireBinary) "binary32" else "ascii64") +
            "，STS口径穷举=" + (if (StsProofVariants.sweepEnabled) "开" else "关")
}
