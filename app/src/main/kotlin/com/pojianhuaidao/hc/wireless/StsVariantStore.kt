package com.pojianhuaidao.hc.wireless

import android.content.Context
import com.pojianhuaidao.hc.core.auth.hichain.StsProofVariants

/**
 * 0.3.61：STS 证明签名口径变体的落盘。
 *
 * 手机以 `0x8080 / errorCode=17` 拒掉本机证明后，[advance] 把口径推到下一套并写盘——下次免码回连
 * （含重开车机、重开应用）就按新口径签。任何一套口径让手机会话跑起来后，[reset] 把它归零锁定为
 * 现场口径，之后固定使用，不会因为偶发失败又漂走。
 *
 * 存的值只影响本机签名，不涉及长期私钥与连接码，用普通 SharedPreferences 即可。
 */
internal object StsVariantStore {

    private const val PREFS = "hc_sts_variant"

    private const val KEY_VARIANT = "variant"

    /** 读回上次用的变体；没存过或存了个越界值就回到 0（0.3.60 现场口径）。 */
    fun restore(context: Context) {
        val saved = prefs(context).getInt(KEY_VARIANT, 0)
        val variant = if (saved in 0 until StsProofVariants.COUNT) saved else 0
        StsProofVariants.current = variant
        if (variant != saved) prefs(context).edit().putInt(KEY_VARIANT, variant).apply()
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

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
