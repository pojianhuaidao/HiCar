package com.pojianhuaidao.hc.wireless

import android.content.Context
import com.pojianhuaidao.hc.core.auth.hichain.StsProofVariants

/**
 * 0.3.61：STS 证明签名口径变体的落盘。
 *
 * 手机以 `0x8080 / errorCode=17` 拒掉本机证明后，[advance] 把口径推到下一套并写盘——下次免码回连
 * （含重开车机、重开应用）就按新口径签。任何一套口径让手机会话跑起来后，[lock] 把它固定为现场口径，
 * 之后固定使用，不会因为偶发失败又漂走。
 *
 * 存的值只影响本机签名，不涉及长期私钥与连接码，用普通 SharedPreferences 即可。
 *
 * 0.3.65 加「穷举进度」：`sweep_done` 决定这一轮口径（0.3.67 起 12 套）还要不要继续试，
 * [syncKeepRecord] 据此在每次连接开始前设 [StsProofVariants.keepPairingRecordOnReject]——
 * 穷举没走完就保住本机配对记录（否则 17 作废记录后下一趟直接 NotTrusted，变体永远推不动）。
 */
internal object StsVariantStore {

    private const val PREFS = "hc_sts_variant"

    private const val KEY_VARIANT = "variant"

    /** 这一轮口径是否已经收口（某套跑通，或整轮全部被拒；套数见 [StsProofVariants.SWEEP]）。 */
    private const val KEY_SWEEP_DONE = "sweep_done"

    /** 这一轮已经试掉几套（跨进程重启累计，落盘）。 */
    private const val KEY_SWEEP_REJECTS = "sweep_rejects"

    /** 读回上次用的变体；没存过或存了个越界值就回到 0（0.3.60 现场口径）。 */
    fun restore(context: Context) {
        val saved = prefs(context).getInt(KEY_VARIANT, 0)
        val variant = if (StsProofVariants.isKnown(saved)) saved else 0
        StsProofVariants.current = variant
        if (variant != saved) prefs(context).edit().putInt(KEY_VARIANT, variant).apply()
        syncKeepRecord(context)
    }

    /** 推进到下一套口径并写盘，返回新变体号。 */
    fun advance(context: Context): Int {
        val next = StsProofVariants.next(StsProofVariants.current)
        StsProofVariants.current = next
        prefs(context).edit().putInt(KEY_VARIANT, next).apply()
        return next
    }

    /** 清回 0（0.3.60 现场口径），用在复位与「某一套已经跑通、以后固定用它」的场合。 */
    fun reset(context: Context) {
        StsProofVariants.current = 0
        prefs(context).edit().putInt(KEY_VARIANT, 0).apply()
    }

    /** 这一轮穷举是否已收口。 */
    fun sweepDone(context: Context): Boolean = prefs(context).getBoolean(KEY_SWEEP_DONE, false)

    /** 这一轮已经试掉几套。 */
    fun sweepRejects(context: Context): Int = prefs(context).getInt(KEY_SWEEP_REJECTS, 0)

    /**
     * 记一次「某套口径被 17 拒」，返回本轮的累计套数。
     *
     * 落盘是为了重开车机 / 重开应用后接着数：否则每次重启都从「第 1 套」重来，
     * 永远走不满一轮。
     */
    fun noteSweepReject(context: Context): Int {
        val next = sweepRejects(context) + 1
        prefs(context).edit()
            .putInt(KEY_SWEEP_REJECTS, next)
            .putBoolean(KEY_SWEEP_DONE, next >= StsProofVariants.SWEEP)
            .apply()
        syncKeepRecord(context)
        return next
    }

    /**
     * 本轮收口：整轮口径全被拒，或某一套已经跑通。
     *
     * 收口后 [StsProofVariants.keepPairingRecordOnReject] 回到 false，本机恢复 0.3.22 起的
     * 「17 后作废记录」，不再为穷举让路。
     */
    fun finishSweep(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_SWEEP_DONE, true)
            .putInt(KEY_SWEEP_REJECTS, 0)
            .apply()
        syncKeepRecord(context)
    }

    /**
     * 开新一轮穷举（车主重新配对成功之后调用）：手机侧配对状态已经刷新，
     * 之前那些 17 不能算在这一轮头上。变体号不动，接着上次停下的那一套往下试。
     */
    fun restartSweep(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_SWEEP_DONE, false)
            .putInt(KEY_SWEEP_REJECTS, 0)
            .apply()
        syncKeepRecord(context)
    }

    /**
     * 把「穷举是否走完」同步给认证层：没走完就保住本机配对记录。
     *
     * 必须在**连接开始之前**同步——17 是手机回的，认证层在处理 17 的那一刻就决定删不删记录，
     * 等控制器收尾分支再设已经晚了一趟。
     */
    fun syncKeepRecord(context: Context) {
        StsProofVariants.keepPairingRecordOnReject = !sweepDone(context)
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
