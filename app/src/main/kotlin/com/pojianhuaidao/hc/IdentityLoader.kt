package com.pojianhuaidao.hc

import android.content.Context
import com.pojianhuaidao.hc.core.common.identity.IdentityAssets
import com.pojianhuaidao.hc.identity.IdentityJson
import com.pojianhuaidao.hc.identity.IdentityResolution
import com.pojianhuaidao.hc.identity.StoredText
import java.io.FileNotFoundException
import java.io.IOException

/**
 * 读车机的连接参数：安装包里的 `hicar-identity.json`（不进仓库，构建时打进安装包，见 app/build.gradle.kts）。
 * 缺少或不能用（例如有人把文件改坏了）时报出来，见 [IdentityResolution]。
 */
object IdentityLoader {

    sealed interface Result {
        class Loaded(val assets: IdentityAssets) : Result
        object Missing : Result

        /** [reason] 不含密钥内容。 */
        class Invalid(val reason: String) : Result
    }

    fun load(context: Context): Result = IdentityResolution.resolve(readBundled(context))

    private fun readBundled(context: Context): StoredText = try {
        context.assets.open(IdentityAssets.ASSET_FILE_NAME).use { StoredText.Present(IdentityJson.decodeUtf8(IdentityJson.readLimited(it))) }
    } catch (e: FileNotFoundException) {
        StoredText.Absent
    } catch (e: IOException) {
        StoredText.Unreadable(e.message ?: e.javaClass.simpleName)
    }
}
