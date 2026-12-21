package com.pojianhuaidao.hc.core.auth

import com.pojianhuaidao.hc.core.auth.hichain.CompactJson
import com.pojianhuaidao.hc.core.auth.hichain.parseJsonObject
import com.pojianhuaidao.hc.core.auth.hichain.exactString
import com.pojianhuaidao.hc.core.auth.hichain.strictInt
import com.pojianhuaidao.hc.core.common.MalformedMessageException
import com.pojianhuaidao.hc.core.common.identity.AuthServiceIdentity
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.security.SecureRandom

/**
 * 涓€鏉¤璇佽繛鎺ヤ笂鐨?HiCar 璁よ瘉浼氳瘽锛堝灞?`oper_type` 娑堟伅锛夈€?
 *
 * 鎵胯浇锛氭墜鏈哄湪鎺у埗閫氶亾涓婅姹備负涓氬姟 19锛堟爣绛?`hicarAuth`锛夋柊寮€涓€鏉¤繛鎺ワ紝杞︽満鐩戝惉骞跺洖绔彛锛屾墜鏈鸿繛杩涙潵锛?
 * 鏈夌嚎鏃舵槸涓€鏉?TCP锛屾棤绾挎椂鏄摑鐗欎笂鐨勪竴鏉?RFCOMM 瀛愰€氶亾锛屼笂闈㈢殑鏍煎紡瀹屽叏鐩稿悓銆?
 * 涔嬪悗杩欐潯杩炴帴涓婄殑瀛楄妭鍏ㄩ儴浜ょ粰鏈被锛圼feed]锛夛紝鏈被杩斿洖瑕佸啓鍥炲悓涓€鏉¤繛鎺ョ殑瀛楄妭锛圼HiCarAuthAction.Send]锛夈€?
 * 娑堟伅鏍煎紡锛?
 * - 鎵嬫満 鈫?杞︽満 `oper_type=1` 璁惧鎻℃墜锛歚data` 鏄?JSON 瀛楃涓诧紝鍐呭惈 `deviceId`銆乣has_pin`銆乣usb_connection` 绛夛紱
 * - 杞︽満 鈫?鎵嬫満 `oper_type=1` 搴旂瓟锛歚version, discover_type, oper_type, data` + `usb_connection`锛?
 *   鏈夌嚎棣栨閰嶅鍐嶅姞 `pin_code`锛? 浣嶆暟瀛楀瓧绗︿覆锛夛紝鏃犵嚎涓嶅甫锛堟墜鏈轰粠浜岀淮鐮佹垨鐢ㄦ埛杈撳叆鎷垮埌杩炴帴鐮侊級锛?
 *   `data` 鏄溅鏈轰俊鎭紙鍊煎叏鏄瓧绗︿覆锛夌殑 JSON 鏂囨湰锛?
 * - 鍙屽悜 `oper_type=3`锛歚data` 鏄竴鏉¤璇佸簱娑堟伅锛圚iChain JSON锛夌殑鏂囨湰锛屼氦缁?[AccessoryAuthenticator]銆?
 *
 * 鎻℃墜閲岀殑 `usb_connection` 蹇呴』鍜?[HiCarAuthConfig.usbConnection] 涓€鑷达紝鍚﹀垯鎸?
 * [AuthFailure.UnsupportedConnection] 澶辫触銆?
 *
 * 閲嶅彂鐨勮澶囨彙鎵嬶細鎵嬫満鍒氫粠鍏嶇爜鍥炶繛鏀硅蛋杈撶爜鏃讹紝浼氬湪绾?150 ms 鍐呮妸璁惧鎻℃墜杩炲彂涓ら亶銆佷腑闂存病鏈夎璇佹暟鎹紙2026-11 鐢ㄦ埛鏃ュ織锛夈€?
 * 璁よ瘉鏁版嵁寮€濮嬩氦鎹箣鍓嶅啀鏉ョ殑鎻℃墜锛屾寜鏂扮殑涓€娆￠噸鏂板簲绛旓紙鏂板缓璁よ瘉鍣紝杩炴帴鐮佹部鐢ㄧ涓€娆＄殑锛夛紝涓€鏉¤繛鎺ヤ笂鏈€澶?[MAX_HANDSHAKES] 娆★紱
 * 璁よ瘉鏁版嵁寮€濮嬩氦鎹箣鍚庡啀鏉ャ€佹鏁拌秴浜嗐€佹垨鑰呮崲浜?deviceId锛屼粛鎸夊崗璁敊璇粨鏉熴€?
 *
 * 鍙戝嚭鐨?JSON 鏄揣鍑戞牸寮忋€佹寜涓婇潰鐨勯敭椤哄簭锛岄潪 ASCII 瀛楃鍘熸牱杈撳嚭锛圲TF-8锛夈€?
 * 涓嶅仛 I/O銆佷笉寮€绾跨▼锛涢潪绾跨▼瀹夊叏銆備細璇濈粨鏉燂紙鎴愬姛銆佸け璐ユ垨鎶涘嚭寮傚父锛夊悗锛屽啀鍠傚叆鐨勬暟鎹竴寰嬪拷鐣ャ€?
 */
class HiCarAuthSession(
    private val config: HiCarAuthConfig,
    private val authenticators: AccessoryAuthenticatorFactory,
    /** 鍙敤鏉ュ湪閰嶇疆娌＄粰杩炴帴鐮佹椂鐢熸垚杩炴帴鐮併€?*/
    private val random: SecureRandom,
    /**
     * 0.3.31锛歋TS 璇佹槑绛惧悕鍙ｅ緞锛岃 [AccessoryAuthConfig.stsRawProof]銆?
     * 榛樿 false 淇濇寔鍘嗗彶鍙ｅ緞锛圕 鍚戦噺涓庢ā鎷熸墜鏈烘々閮芥寜瀹冧骇鍑猴級锛涚敓浜у叆鍙ｆ樉寮忎紶 true銆?
     */
    private val stsRawProof: Boolean = false,
    /**
     * 0.3.48锛氭墜鏈烘寜鏃ц褰曞厤鐮佸洖杩炪€佸嵈鍥炰簡 `errorCode=17`锛堝畠閭ｈ竟宸茬粡鎶婃湰鏈哄垹浜嗭級鏃讹紝鏄惁鑷剤閲嶉厤銆?
     *
     * 涓?true 鏃朵笉鍐嶅綋鍦哄垽姝伙細璁よ瘉灞傚凡鎶婅溅鏈轰晶閭ｆ潯鏃ц褰曚綔搴燂紝杩欓噷鎶婁細璇濇仮澶嶅埌銆屽垰鎻℃墜瀹屻€佽璇佸簱杩樻病寤恒€嶏紝
     * 绛夋墜鏈哄湪鍚屼竴鏉¤繛鎺ヤ笂閲嶅彂 `has_pin=true` 鐨勬彙鎵嬫敼璧拌緭鐮侊紙瑙佺被娉ㄩ噴閲岀殑閲嶅彂鎻℃墜锛夛紝鐢ㄦ埛灏辫兘閲嶆柊閰嶅銆?
     * 鍙湪鏃犵嚎璁よ瘉灞傚紑鍚紱鏈夌嚎淇濇寔鍘熺姸銆?
     */
    private val repairStalePairing: Boolean = false,
    /** 鐢辨彙鎵嬪唴瀹瑰喅瀹氬洖缁欐墜鏈虹殑杞︽満淇℃伅锛堜緥濡傝溅鍨嬨€佸搧鐗屻€佹闈㈣兘鍔涳級锛屽€奸兘鏄瓧绗︿覆銆?*/
    private val deviceInfo: (PhoneHandshake) -> Map<String, String>,
) {
    private val framer = AuthJsonFramer()
    private var authenticator: AccessoryAuthenticator? = null
    private var handshake: PhoneHandshake? = null
    private var mode: AuthMode? = null

    /** 鏈疆宸茬粡澶勭悊杩囪璇佸簱娑堟伅锛坄oper_type=3`锛夛細涔嬪悗鍐嶆潵璁惧鎻℃墜灏辨槸鍗忚閿欒銆?*/
    private var hiChainSeen = false

    /** 杩欐潯杩炴帴涓婃敹鍒扮殑璁惧鎻℃墜娆℃暟锛堝惈閲嶅彂锛夈€?*/
    private var handshakes = 0

    /**
     * 涓婃鎻℃墜鏄€屾墜鏈鸿姹傚厤鐮佸洖杩炪€佹湰鏈烘病鏈夊畠鐨勯厤瀵硅褰曘€嶏細搴旂瓟甯у凡缁忓洖杩囷紝绛夊畠鏀硅蛋杈撶爜銆?
     * 涓虹湡鏃惰璇佸簱娌″缓锛屾墜鏈烘帴鐫€鍙戣璇佹暟鎹寜鏈俊浠荤粨鏉燂紙瑙?[onHiChain]锛夈€?
     */
    private var untrustedReconnect = false

    /** 閰嶇疆娌＄粰杩炴帴鐮佹椂绗竴娆＄敓鎴愮殑杩炴帴鐮侊細閲嶅彂鎻℃墜鏃舵部鐢紝鍏嶅緱灞忓箷涓婃樉绀虹殑鐮佸彉浜嗐€?*/
    private var generatedPin: String? = null

    /**
     * 0.3.48锛氭湰娆¤繛鎺ヤ笂宸茬粡鍋氳繃鍑犳銆屾棫璁板綍浣滃簾 + 绛夋墜鏈烘敼璧拌緭鐮併€嶇殑鑷剤銆?
     *
     * 鎵嬫満鐪熸妸杞︽満鍒犱簡鐨勬儏鍐典笅锛屼綔搴熶竴娆″氨璇ラ噸閰嶆垚鍔燂紱杩炵潃涓ゆ杩樺洖 17锛岃鏄庝笉鏄褰曢棶棰橈紝
     * 鍐嶉噸缃彧浼氭妸杩炴帴鎷栨垚姝诲惊鐜紝鎵€浠ュ埌 [MAX_STALE_REPAIRS] 灏辨寜鍘熸潵鐨勫け璐ユ敹灏俱€?
     */
    private var staleRepairs = 0

    /**
     * 0.3.48锛氱幇鍦ㄦ澶勫湪銆屾棫璁板綍鍒氫綔搴熴€佽璇佸櫒宸叉媶銆佺瓑鎵嬫満閲嶅彂 `has_pin=true` 鎻℃墜銆嶇殑绐楀彛閲屻€?
     *
     * 绐楀彛鍐呰嫢鏈夎窡 0x8080 鍚屾壒鍒拌揪鐨勬畫浣欒璇佹暟鎹紝鎸変涪寮冨鐞嗭紝涓嶈兘璧般€屾湭淇′换缁撴潫銆嶆妸杩炴帴鍒ゆ銆?
     */
    private var repairAwaitingHandshake = false

    var isFinished: Boolean = false
        private set

    /**
     * 璁よ瘉鐪熺殑鎴愬姛浜嗭紙浜ゆ崲闃舵鍑轰簡鎴愬姛缁撴灉锛夈€?
     *
     * 鍜?[isFinished] 鍒嗗紑瀛橈細杩炴帴娌¤窇瀹屽氨琚叧鎺変篃浼氱疆 [isFinished]锛屼絾閭ｇ涓嶇畻鏁帮紝涓嶈兘鎷垮畠鍐欓厤瀵硅褰曘€?
     * 涔熶笉鑳界敤 [connectionClosed] 褰撯€滃け璐モ€濆垽鎹€斺€斿疄鏈轰笂鎵嬫満灏辨槸鍏堟妸璁よ瘉瀛愰€氶亾鍏虫帀銆佸啀鏉ュ晢閲忔暟鎹€氶亾锛?
     * 鍏抽€氶亾鏄甯告祦绋嬬殑涓€閮ㄥ垎銆?
     */
    private var succeeded: Boolean = false

    /** 璁よ瘉 TCP 鏄惁宸茬粡鍏虫帀锛氬叧浜嗗氨涓嶄細鍐嶆湁鏁版嵁锛屾櫄鍒扮殑 ACK 涔熶笉璁ゃ€?*/
    private var connectionClosed: Boolean = false

    /**
     * 鍠傚叆璁よ瘉 TCP 涓婃敹鍒扮殑瀛楄妭锛堝彲浠ユ槸浠绘剰鍒囧垎锛夈€?
     *
     * @return 鎸夐『搴忔墽琛岀殑鍔ㄤ綔銆?
     * @throws MalformedMessageException 瀵圭鏁版嵁涓嶅悎娉曪紙鍒嗗抚銆丣SON銆佸瓧娈电被鍨嬫垨娑堟伅椤哄簭涓嶅锛夈€備細璇濋殢鍗崇粨鏉熴€?
     */
    @Throws(MalformedMessageException::class)
    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): List<HiCarAuthAction> {
        if (connectionClosed) return emptyList()
        if (isFinished) {
            // 浼氳瘽宸茬粡鍑虹粨鏋滐紝浣嗘墜鏈鸿繕鍙兘琛ヤ竴鏉℃櫄鍒扮殑 ACK锛?x0012锛夛細杩欐槸閰嶅纭鐨勫揩璺緞锛堜富璺緞鏄?
            // 浼氳瘽璺戣繘鏁版嵁閫氶亾锛岃 [onDataChannelEntered]锛夛紝鍒涪銆?
            if (authenticator?.hasPendingPairing != true) return emptyList()
            return try {
                framer.feed(bytes, offset, length).flatMap { onLateAck(it) }
            } catch (e: MalformedMessageException) {
                emptyList()
            }
        }
        try {
            val actions = ArrayList<HiCarAuthAction>()
            for (message in framer.feed(bytes, offset, length)) {
                if (isFinished) {
                    // 浜ゆ崲闃舵灏卞嚭鎴愬姛缁撴灉浜嗭紝鎵嬫満闅忓悗杩樺彲鑳借ˉ涓€鏉?ACK锛?x0012锛夛細褰撻厤瀵圭‘璁ょ殑蹇矾寰勫鐞嗭紝
                    // 涓昏矾寰勬槸浼氳瘽璺戣繘鏁版嵁閫氶亾锛屽埆涓€?
                    if (authenticator?.hasPendingPairing == true) actions += onLateAck(message)
                    break
                }
                actions += onJsonMessage(message)
            }
            return actions
        } catch (e: MalformedMessageException) {
            isFinished = true
            throw e
        }
    }

    /**
     * 璁よ瘉 TCP 琚叧闂椂璋冪敤銆?
     *
     * 浼氳瘽杩樻病璺戝畬灏卞叧鎺夋寜澶辫触澶勭悊銆傝璇佸凡缁忚窇瀹岀殑鍏抽棴**涓嶇畻**閰嶅纭锛屼篃涓嶇畻澶辫触锛氭墜鏈烘妸璁よ瘉瀛愰€氶亾鍏虫帀鏃讹紝
     * 鍙兘杩樻病鎶婅溅鏈哄叕閽ュ瓨涓嬫潵锛堝疄娴嬭繖绉嶆儏鍐典笅涓€娆″厤鐮佸洖杩炰細琚墜鏈轰互 errorCode=17 鎷掓帀锛夈€?
     * 閰嶅璁板綍鍐欎笉鍐欏簱涓嶇湅杩欐潯瀛愰€氶亾鍏充笉鍏筹紝鑰岀湅浼氳瘽鏈夋病鏈夎窇杩涙暟鎹€氶亾锛岃 [onDataChannelEntered]锛?
     * 杩欓噷鍙妸銆岃繕鎸傜潃涓€鍙版病纭鐨勯厤瀵广€嶈鍑烘潵锛屾柟渚挎帓鏌ャ€?
     */
    fun onConnectionClosed(): List<HiCarAuthAction> {
        connectionClosed = true
        val auth = authenticator
        if (isFinished) {
            if (auth != null && !framer.hasPendingData && auth.hasPendingPairing) {
                return listOf(
                    HiCarAuthAction.Note(
                        "閰嶅璁板綍杩樻病鍐欙細鍐欏簱涔嬪悗杩樻病琚湡鏈虹‘璁よ繃锛屾湰娆′細璇濆凡缁撴潫銆? +
                            "璇峰湪鎵嬫満涓婂垹闄ゆ湰杞︽満鍚庨噸鏂版壂鐮佹垨杈撶爜锛岃蛋涓€娆″畬鏁撮厤瀵广€?,
                    ),
                )
            }
            return emptyList()
        }
        isFinished = true
        // 娌¤窇瀹岀殑浼氳瘽涓嶅啓搴擄細鎵嬫満閭ｈ竟寰堝彲鑳芥病瀛樹笅杞︽満鍏挜锛屽啓浜嗕笅娆″厤鐮佸洖杩炲氨浼氳鎵嬫満浠?errorCode=17 鎷掓帀銆?
        return listOf(HiCarAuthAction.Failed(AuthFailure.ConnectionClosed(framer.hasPendingData)))
    }

    /**
     * 浼氳瘽宸茬粡璺戣繘鏁版嵁閫氶亾锛堟墜鏈鸿鍙溅鏈虹粰鐨勬暟鎹€氶亾銆佸紑濮嬬粍缃戯級锛氬埌杩欎竴姝ヨ繖娆￠厤瀵规墠绠楁垚绔嬶紝鍐欏簱銆?
     *
     * 涓轰粈涔堜笉鍐嶆绛?AUTH_ACK锛?x0012锛夛細2026-12-09 鐨勫疄鏈烘棩蹇楅噷锛屾墜鏈烘妸璁よ瘉瀛愰€氶亾涓€鍏冲氨褰撹璇佸畬鎴愶紝
     * 鍏ㄨ繃绋嬩竴鏉?0x0012 閮芥病鍙戣繃锛圥IN 閰嶅閭ｆ缁熻鏀跺埌 0x0012 鏄?0 娆★級銆?.3.17 鍗℃鍦ㄨ繖涓潯浠朵笂锛?
     * 閰嶅璁板綍浠庝笉钀藉簱锛屼笅涓€娆″厤鐮佸洖杩炶鑷繁閭ｅ彞銆屾病鏈夐厤瀵硅繃鐨勬墜鏈恒€嶆嫤姝汇€傛敼鐢ㄦ暟鎹€氶亾杩欎釜鏇村己鐨勪俊鍙凤細
     * 鎵嬫満鎰挎剰璺熻溅鏈虹粍缃戯紝璇存槑瀹冨凡缁忔妸杞︽満鍏挜瀛樹笅鏉ヤ簡銆?
     *
     * 闃叉姢鐓ф棫锛氳璇佹病鎴愬姛锛圼succeeded] 涓哄亣锛屽惈娌¤窇瀹屽氨琚叧鎺夛級銆佹垨鑰呬細璇濇牴鏈病杩涙暟鎹€氶亾锛堟病浜鸿皟杩欎釜鏂规硶锛?
     * 鏃朵竴寰嬩笉鍐欏簱锛屽厤寰楀嚭鐜般€岃溅鏈鸿嚜璁ゅ凡閰嶅銆佹墜鏈烘病瀛樸€嶇殑涓嬩竴娆?Peer(17)銆傛敞鎰?*涓嶈兘**鍐嶆嬁
     * [connectionClosed] 褰撳墠缃潯浠讹細鎵嬫満鍏虫帀璁よ瘉瀛愰€氶亾涔嬪悗鎵嶈皥鏁版嵁閫氶亾锛岄偅鏍风瓑浜庡張鎶婅矾鍫垫銆?
     */
    fun onDataChannelEntered(): List<HiCarAuthAction> {
        val auth = authenticator ?: return emptyList()
        if (!succeeded) return emptyList()
        val actions = ArrayList<HiCarAuthAction>(1)
        if (auth.hasPendingPairing) {
            val confirmed = auth.confirmPairing()
            // 0.3.23锛氭妸鍥炶鍏挜 / 鍐欏簱缁撴灉鐨勪汉璇濈粏鑺備竴骞惰惤鍒版棩蹇楅噷锛屼究浜庤嚜璇?
            val detail = auth.pairingDetail
            actions += if (confirmed) {
                HiCarAuthAction.Note("閰嶅璁板綍宸插啓鍏? + (detail?.let { "锛?it锛? } ?: ""))
            } else {
                HiCarAuthAction.Note("閰嶅璁板綍娌″啓鍏? + (detail?.let { "锛?it锛? } ?: ""))
            }
        }
        // 杩欐鏄畬鏁存垚鍔熺殑锛堝厤鐮佸洖杩炰篃涓€鏍凤級锛氥€屽緟閲嶉厤銆嶆爣璁板埌杩欓噷鎵嶆竻锛岃 [AccessoryAuthenticator.noteFullyConnected]銆?
        auth.noteFullyConnected()
        return actions
    }

    /**
     * 0.3.24锛氶甯ц棰戠湡鐨勮В鍑烘潵浜嗭紙浼氳瘽灞?`ReceiverSession` 鏀跺埌绗竴甯ф椂浠庤繖閲岃浆杩涙潵锛夈€?
     *
     * 鐪熸満纭鏃堕棿锛坴erifiedAt锛夊彧鍦ㄨ繖涓€姝ュ啓锛?.3.23 鎶婂畠鍐欏湪浜?`onDataChannelEntered()` 鐨勫啓搴撴祦绋嬮噷锛?
     * 瀹炴満鏃ュ織閲?verifiedAt 姣?`PhoneConnected`銆乣VideoStarted` 杩樻棭锛岀瓑浜庛€岃褰曞垰鍐欏簱灏辫嚜璁ゅ凡琚湡鏈虹‘璁ゃ€嶏紝
     * 涓嬩竴娆″厤鐮佸洖杩炵収鏍疯鎵嬫満鎸?Peer(17) 鎷掓帀銆?
     *
     * @return 鏈鐪熸鍐欒繘鍘荤殑澧欓挓姣锛涙湰娆′細璇濆凡缁忓啓杩囥€佹垨钀藉簱澶辫触鏃惰繑鍥?null锛堣皟鐢ㄦ柟鎹钀芥棩蹇楋級銆?
     */
    @Synchronized
    fun onFirstVideoFrame(): Long? = authenticator?.noteFirstVideoFrame()

    /** 璁よ瘉涓氬姟娑堟伅锛坄oper_type=3`锛夐噷鐨勪竴鏉¤璇佸簱娑堟伅锛屾垚鍔熷悗鏅氬埌鐨勯偅鏉?ACK 璧拌繖閲屻€?*/
    private fun onLateAck(text: String): List<HiCarAuthAction> {
        val auth = authenticator ?: return emptyList()
        val data = try {
            val root = parseJsonObject(text, "璁よ瘉澶栧眰娑堟伅")
            if (root["oper_type"].strictInt() == OPER_HANDSHAKE) return emptyList()
            root.exactString("data") ?: return emptyList()
        } catch (e: MalformedMessageException) {
            return emptyList()
        }
        val actions = ArrayList<HiCarAuthAction>(2)
        val fed = try {
            auth.onMessage(data)
        } catch (e: MalformedMessageException) {
            emptyList()
        }
        for (action in fed) {
            if (action is AccessoryAction.Failed) {
                actions += HiCarAuthAction.Note("鎵嬫満鏅氬埌鐨?AUTH_ACK锛?x0012锛夋病鑳藉啓杩涢厤瀵硅褰曪細${action.failure}")
                actions += HiCarAuthAction.Failed(action.failure)
            }
        }
        if (actions.isEmpty() && !auth.hasPendingPairing) {
            actions += HiCarAuthAction.Note("鎵嬫満鍥?AUTH_ACK锛?x0012锛夛細鏈閰嶅纭锛岄厤瀵硅褰曞凡鍐欏叆")
        }
        return actions
    }

    /** 澶勭悊涓€鏉″畬鏁寸殑澶栧眰 JSON 娑堟伅銆?*/
    internal fun onJsonMessage(text: String): List<HiCarAuthAction> {
        val root = parseJsonObject(text, "璁よ瘉澶栧眰娑堟伅")
        val operType = root["oper_type"].strictInt() ?: throw MalformedMessageException("缂哄皯鏁存暟 oper_type")
        val data = root.exactString("data") ?: throw MalformedMessageException("缂哄皯瀛楃涓?data")
        val actions = ArrayList<HiCarAuthAction>(3)
        if (AuthCompatFlags.forensicLogging) {
            actions += HiCarAuthAction.Note("鏀舵姤鏂囧彇璇侊細" + describeEnvelope(root, data))
        }
        // 0.3.64锛圓/B 鍖咃級锛氬師鍘?HiCar 2.1 鐨?handleHiChainOperationType 鍏堢湅 connect_failed_reason锛?
        // 鍙甯﹁繖涓敭灏卞彇 int 涓婃姤 authenticationFailed(reason) 骞舵嫆鎺夐€氶亾鈥斺€斿畠鏄潈濞佹嫆缁濈爜銆?
        // 杩欓噷鍙仛鍙栬瘉璁板綍锛屼笉鏀瑰彉鏈満鏈杩炴帴鐨勮蛋鍚戯細鍏堢湅娓呮墜鏈哄洖鐨勫埌搴曟槸浠€涔堢爜锛屽啀鍐冲畾瑕佷笉瑕佺収鍋氥€?
        val peerReason = (root["connect_failed_reason"] as? JsonPrimitive)
            ?.takeUnless { it.isString }?.content?.toIntOrNull()
        if (peerReason != null) {
            actions += HiCarAuthAction.Note(
                "鎵嬫満鍥?connect_failed_reason=$peerReason锛堝師鍘傚彛寰勶細璇ラ敭鍗虫潈濞佹嫆缁濈爜锛宎uthenticationFailed 鍚?reject锛?,
            )
            return actions
        }
        actions += when (operType) {
            OPER_HANDSHAKE -> onHandshake(root, data)
            // 鍘熷巶 HiCar 2.1 鐨?hichain 閫氶亾銆?
            AuthCompatFlags.OPER_HICHAIN_ORIGINAL -> onHiChain(data)
            // 鍏煎 0.3.63 鍙婁互鍓嶇殑鑷畾涔夐€氶亾锛涘悓鍙疯繕鍏兼敹鍘熷巶鐨?dmsdp retry 鍒嗘敮銆?
            AuthCompatFlags.OPER_HICHAIN_LEGACY ->
                if (root["dmsdp_retry_result"] != null) onDmsdpRetry(root) else onHiChain(data)
            else -> throw MalformedMessageException("涓嶆敮鎸佺殑 oper_type: $operType")
        }
        return actions
    }

    /** 鍘熷巶 HiCar 2.1锛歚oper_type=3` 涓斿甫 `dmsdp_retry_result` 鐨勬槸 dmsdp 閲嶈瘯缁撴灉锛屼笉灞炰簬璁よ瘉搴撱€?*/
    private fun onDmsdpRetry(root: JsonObject): List<HiCarAuthAction> {
        val raw = root["dmsdp_retry_result"]
        val verdict = (raw as? JsonPrimitive)?.content ?: raw?.toString() ?: "鏃?
        return listOf(
            HiCarAuthAction.Note("鏀跺埌 dmsdp 閲嶈瘯缁撴灉锛坉msdp_retry_result=$verdict锛夛細鏈潯涓嶄氦缁欒璇佸簱"),
        )
    }

    /** B 鍖呭彇璇侊細澶栧眰淇″皝褰㈡€佷笌 data 鍘熸枃锛堟埅鏂級銆傚彧鍚叕寮€瀛楁涓庡瘑鏂囷紝涓嶅惈杩炴帴鐮佷笌闀挎湡绉侀挜銆?*/
    private fun describeEnvelope(root: JsonObject, data: String): String {
        val keys = root.keys.sorted().joinToString("/")
        val head = if (data.length <= FORENSIC_DATA_CHARS) {
            data
        } else {
            data.take(FORENSIC_DATA_CHARS) + "鈥︼紙鍏?${data.length} 瀛楃锛?
        }
        return "oper_type=${root["oper_type"]}锛岄敭=$keys锛宒ata=$head"
    }

    private fun onHandshake(root: JsonObject, data: String): List<HiCarAuthAction> {
        val body = parseJsonObject(data, "璁惧鎻℃墜")
        val hasPin = body.booleanField("has_pin")
        val usbConnection = body.booleanField("usb_connection")
        val version = root.exactString("version")
        // 璇婃柇鍙杩欏嚑涓爣蹇楋紝涓嶈 deviceId銆?
        val flags = "has_pin=$hasPin锛寀sb_connection=$usbConnection锛寁ersion=${version ?: "鏃?}"
        val previous = handshake
        if (previous != null && (hiChainSeen || handshakes >= MAX_HANDSHAKES)) {
            val why = if (hiChainSeen) "璁よ瘉鏁版嵁宸茬粡寮€濮嬩氦鎹? else "杩欐潯杩炴帴涓婂凡缁忔彙鎵?$handshakes 娆?
            throw MalformedMessageException("鏈疆璁よ瘉鍑虹幇閲嶅鐨勮澶囨彙鎵嬶紙涓婃 has_pin=${previous.hasPin}锛涜繖娆?$flags锛?why锛?)
        }
        val deviceId = body.exactString("deviceId")
            ?.takeIf { it.length in 1..AccessoryAuthConfig.MAX_AUTH_ID_BYTES && it.all { c -> c in ' '..'~' } }
            ?: throw MalformedMessageException("deviceId 蹇呴』鏄?1锝?4 涓彲鎵撳嵃 ASCII 瀛楃")
        if (previous != null && deviceId != previous.deviceId) {
            throw MalformedMessageException("閲嶅彂鐨勮澶囨彙鎵嬫崲浜?deviceId锛堜笂娆?has_pin=${previous.hasPin}锛涜繖娆?$flags锛?)
        }
        handshakes++
        val repeat = previous?.let {
            HiCarAuthAction.Note("鎵嬫満鍦ㄨ璇佹暟鎹氦鎹箣鍓嶉噸鍙戜簡璁惧鎻℃墜锛堢 $handshakes 娆★紱涓婃 has_pin=${it.hasPin}锛夛紝鎸夎繖娆＄殑鎻℃墜閲嶆柊搴旂瓟")
        }
        authenticator = null
        mode = null
        untrustedReconnect = false
        // 0.3.48锛氭墜鏈洪噸鍙戞彙鎵嬪氨鍒颁簡锛岄噸閰嶇獥鍙ｇ粨鏉燂紝涔嬪悗鐨勮璇佹暟鎹寜鏂板缓鐨勮璇佸櫒姝ｅ父澶勭悊銆?
        repairAwaitingHandshake = false
        val phone = PhoneHandshake(deviceId, hasPin, usbConnection, version, body)
        handshake = phone
        if (usbConnection != config.usbConnection) {
            // 鏈夌嚎浼氳瘽鏀跺埌鏃犵嚎鎻℃墜锛屾垨鍙嶈繃鏉ワ細涓よ竟瀵硅繛鎺ユ柟寮忕殑鐞嗚В涓嶄竴鑷淬€?
            isFinished = true
            return listOfNotNull(repeat, HiCarAuthAction.Note("鎵嬫満鎻℃墜锛?flags"), HiCarAuthAction.Failed(AuthFailure.UnsupportedConnection))
        }
        val pin = if (hasPin) config.pin ?: (generatedPin ?: PinCodes.random(random).also { generatedPin = it }) else null
        val auth = authenticators.create(
            AccessoryAuthConfig(
                service = config.service,
                selfAuthId = config.selfAuthId,
                peerAuthId = deviceId,
                pin = pin,
                authIdPrefix = config.authIdPrefix,
                stsRawProof = stsRawProof,
            ),
        )
        // 0.3.68锛氭湰娆¤璇佸疄闄呬娇鐢ㄧ殑杩炴帴鐮佹寚绾广€傜晫闈笂浜嚭鍘荤殑鐮侊紙ShowPinCode锛変笌杩欓噷鑻ユ槸鍚屼竴涓诧紝
        // 鎸囩汗搴斿畬鍏ㄧ浉鍚岋紱涓嶅悓灏辫鏄庛€岀敤鎴疯緭鍏ョ殑鐮併€嶅拰銆岃璇佺畻瀵嗛挜鐢ㄧ殑 PIN銆嶄笉鏄悓涓€涓€?
        // 鍙 SHA-256 鍓?6 瀛楄妭锛屼笉钀芥槑鏂囥€?
        val pinPrint = pin?.let {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(it.toByteArray(Charsets.UTF_8))
            digest.take(6).joinToString("") { b -> "%02x".format(b) } + "锛?{it.length}浣嶏級"
        } ?: "鏃狅紙鍏嶇爜鍥炶繛锛?
        val note = HiCarAuthAction.Note(
            "鎵嬫満鎻℃墜锛?flags锛涙湰鏈烘湁杩欏彴鎵嬫満鐨勫彲鐢ㄩ厤瀵硅褰?${auth.peerTrusted}" +
                "锛涙湰娆¤繛鎺ョ爜鎸囩汗=$pinPrint" +
                (if (auth.peerReconnectPending) "锛涜繖鍙版墜鏈哄湪寰呴噸閰? else "") +
                (auth.pairingDetail?.let { "锛?it" } ?: ""),
        )
        if (!hasPin && !auth.peerTrusted) {
            // 鎵嬫満瑕佹眰鍏嶇爜鍥炶繛锛屼絾鏈満娌℃湁瀹冪殑淇′换璁板綍銆?
            // 鏃犵嚎棣栨閰嶅鏃舵墜鏈哄父甯稿厛鎸夊厤鐮佸洖杩炴帰涓€娆★紝鐢ㄦ埛杈撳畬杩炴帴鐮佸悗浼氬湪鍚屼竴鏉¤繛鎺ヤ笂閲嶅彂
            // 甯?has_pin 鐨勬彙鎵嬶紙瑙佺被娉ㄩ噴锛夛紝鎵€浠ヨ繖閲屼笉褰撳満鍒ゆ锛岀暀鍑鸿緭鐮佺殑鏃堕棿锛?
            // 鏈夌嚎娌℃湁杩欎釜鍦烘櫙锛屼粛鎸夋湭淇′换鐩存帴澶辫触銆?
            if (config.usbConnection) {
                isFinished = true
                return listOfNotNull(repeat, note, HiCarAuthAction.Failed(AuthFailure.NotTrusted))
            }
            // 鏃犵嚎鏃朵笉鑳介潤榛橈細鎵嬫満鏀朵笉鍒版彙鎵嬪簲绛斾細鍦ㄥ嚑绉掑唴鑷繁鍏虫帀鎺у埗閫氶亾锛?026-11-29 鏃ュ織锛氫笁娆¤繛鎺?
            // 閮芥槸棣栧寘 has_pin=false銆佹湰鏈烘棤閰嶅璁板綍銆佽溅鏈轰竴涓瓧鑺傛病鍥烇紝绾?5 绉掑悗鎵嬫満鏂紑锛夈€?
            // 鎵€浠ュ厛鎶婃彙鎵嬪簲绛斿抚鍥炲嚭鍘伙紝璁╂墜鏈烘帹杩涳紱璁よ瘉搴撲粛涓嶅缓锛堟湰鏈烘病鏈夊畠鐨勯厤瀵硅褰曪級锛?
            // 鎵嬫満鑻ユ帴鐫€鎸夊厤鐮佸洖杩炲彂璁よ瘉鏁版嵁锛屾寜鏈俊浠荤粨鏉燂紝鐣岄潰鎹鎻愮ず鍒犳棫璁板綍閲嶆壂鐮併€?
            untrustedReconnect = true
            // 0.3.23锛氬彧鏈夊啓搴撴椂闂淬€佹病琚湡鏈虹‘璁よ繃鐨勮褰曪紙verifiedAt 涓虹┖锛変篃钀藉湪杩欎竴鏀噷锛屾寜鏈厤瀵瑰鐞嗭紝
            // 鏃ュ織瑕佽娓呮槸銆屽啓浜嗗簱浣嗘病琚湡鏈虹‘璁ゃ€嶈繕鏄€屽畬鍏ㄦ病鏈夎褰曘€嶏紝杩欎袱绉嶆儏鍐典笅涓€姝ユ煡鐨勫湴鏂逛笉涓€鏍枫€?
            val why = when {
                auth.peerReconnectPending -> "杩欏彴鎵嬫満鍦ㄥ緟閲嶉厤锛堜笂娆″厤鐮佸洖杩炶瀹冩嫆浜嗭紝涓よ竟瀵嗛挜宸插涓嶄笂锛夛細" +
                    "鍏堝洖鎻℃墜搴旂瓟甯э紝鍐嶇瓑瀹冨湪鍚屼竴鏉¤繛鎺ヤ笂鏀硅蛋杈撶爜锛涙墜鏈轰笂瑕佸厛鍒犳帀鏈溅鏈?
                auth.pairingDetail != null -> "鏈満杩欏彴鎵嬫満鍙湁鍐欏簱璁板綍銆佹病琚湡鏈虹‘璁よ繃锛?{auth.pairingDetail}锛夛細" +
                    "鍏堝洖鎻℃墜搴旂瓟甯э紝鍐嶇瓑瀹冨湪鍚屼竴鏉¤繛鎺ヤ笂鏀硅蛋杈撶爜锛涙墜鏈轰笂瑕佸厛鍒犳帀鏈溅鏈?
                else -> "鏈満娌℃湁杩欏彴鎵嬫満鐨勯厤瀵硅褰曪細鍏堝洖鎻℃墜搴旂瓟甯э紝鍐嶇瓑瀹冨湪鍚屼竴鏉¤繛鎺ヤ笂鏀硅蛋杈撶爜"
            }
            return listOfNotNull(
                repeat,
                note,
                HiCarAuthAction.Note(why),
                HiCarAuthAction.Send(handshakeResponse(phone, pin)),
                HiCarAuthAction.AwaitPinPairing(PIN_RETRY_MILLIS, untrustedReconnect = true),
            )
        }
        authenticator = auth
        val authMode = if (hasPin) AuthMode.PIN_PAIRING else AuthMode.TRUSTED_RECONNECT
        mode = authMode
        return listOfNotNull(
            repeat,
            note,
            HiCarAuthAction.Send(handshakeResponse(phone, pin)),
            HiCarAuthAction.HandshakeAnswered(deviceId, authMode, pin),
        )
    }

    /**
     * 璁惧鎻℃墜搴旂瓟锛氳溅鏈轰俊鎭?+ `usb_connection`锛涙湁绾块娆￠厤瀵瑰啀鍔?`pin_code`锛堟棤绾挎椂鎵嬫満宸茬粡浠庝簩缁寸爜
     * 鎴栫敤鎴疯緭鍏ユ嬁鍒拌繛鎺ョ爜锛岃溅鏈轰笉涓嬪彂锛夈€?
     *
     * 鏈満娌℃湁杩欏彴鎵嬫満鐨勯厤瀵硅褰曘€佸張鏀跺埌鍏嶇爜鍥炶繛鎻℃墜鏃朵篃鍙戣繖涓€甯э紙涓嶅甫 `pin_code`锛夛紝
     * 璁╂墜鏈轰笉鑷充簬鍋滃湪銆岃溅鏈烘病搴旂瓟銆嶄笂瓒呮椂鏂紑銆?
     */
    private fun handshakeResponse(handshake: PhoneHandshake, pin: String?): ByteArray {
        val info = CompactJson.writeStringMap(deviceInfo(handshake))
        val response = StringBuilder(envelopeHead(OPER_HANDSHAKE, info))
            .append(",\"usb_connection\":").append(config.usbConnection)
        if (pin != null && config.usbConnection) response.append(",\"pin_code\":").append(CompactJson.quote(pin))
        response.append('}')
        return response.toString().toByteArray(Charsets.UTF_8)
    }

    private fun onHiChain(data: String): List<HiCarAuthAction> {
        val auth = authenticator
        if (auth == null) {
            // 0.3.48锛氫綔搴熸棫璁板綍鍚庣殑閲嶉厤绐楀彛閲岋紝鎵嬫満鍙兘杩樻湁鍑犲抚璺?0x8080 鍚屾壒鐨勬畫浣欒璇佹暟鎹病澶勭悊瀹屻€?
            // 杩欐椂璁よ瘉鍣ㄥ凡缁忔媶鎺夈€佹鍦ㄧ瓑瀹冮噸鍙?has_pin=true 鐨勬彙鎵嬶紝涓嶈兘鍥犱负杩欏嚑甯у氨鎶婃暣鏉¤繛鎺ュ垽姝汇€?
            if (repairAwaitingHandshake) {
                return listOf(HiCarAuthAction.Note("閲嶉厤绐楀彛鍐呮敹鍒版畫浣欒璇佹暟鎹紝涓㈠純锛堢瓑鎵嬫満閲嶅彂杈撶爜鎻℃墜锛?))
            }
            // 搴旂瓟甯у凡缁忓湪銆屾棤淇′换鐨勫厤鐮佸洖杩炴彙鎵嬨€嶅悗鍙戣繃浜嗭紝鎵嬫満鎸夋棫璁板綍缁х画鍙戣璇佹暟鎹€?
            // 鏈満娌℃湁瀹冪殑閰嶅璁板綍锛岃璇佸簱涔熸病寤猴紙寤轰簡涔熻繃涓嶄簡锛夛紝杩欓噷鎸夋湭淇′换鏄庣‘缁撴潫锛?
            // 鐣岄潰鎹鎻愮ず銆屽湪鎵嬫満涓婂垹闄よ繖鍙拌溅鏈猴紝鍐嶉噸鏂版壂鐮侀厤瀵广€嶃€?
            if (untrustedReconnect) {
                isFinished = true
                return listOf(
                    HiCarAuthAction.Note("鎵嬫満鎸夋棫璁板綍鍏嶇爜鍥炶繛骞跺彂鏉ヨ璇佹暟鎹紝鏈満娌℃湁瀹冪殑閰嶅璁板綍锛氭寜鏈俊浠荤粨鏉?),
                    HiCarAuthAction.Failed(AuthFailure.NotTrusted),
                )
            }
            throw MalformedMessageException("璁惧鎻℃墜涔嬪墠鏀跺埌璁よ瘉鏁版嵁")
        }
        hiChainSeen = true
        val received = messageCode(data)
        val replies = ArrayList<String>(1)
        val stsNotes = ArrayList<String>(1)
        val actions = ArrayList<HiCarAuthAction>()
        for (action in auth.onMessage(data)) {
            when (action) {
                is AccessoryAction.Send -> {
                    // 璁よ瘉搴撴秷鎭厛瑙勬暣鎴愮揣鍑?JSON 鍐嶆斁杩?data銆?
                    val parsed = parseJsonObject(action.message, "璁よ瘉搴撴秷鎭?)
                    val sentCode = parsed["message"].strictInt()
                    replies += codeText(sentCode)
                    // 0.3.30锛歋TS 搴旂瓟锛?x8011锛夋妸鍚勫瓧娈甸暱搴︿笌鍓?8 瀛楄妭鎸囩汗鍐欒繘璇婃柇銆?
                    // 鎵嬫満鍥?17锛圴ERIFY_PROOF_FAILED锛夋椂锛屽彧鏈夎繖浜涘€艰兘鍜屾墜鏈轰晶璁板綍瀵圭収銆?
                    if (sentCode == STS_START_RESPONSE) {
                        stsNotes += "STS 搴旂瓟瀛楁锛? + runCatching { stsDigest(parsed) }.getOrElse { "鎽樿澶辫触" }
                    }
                    // 0.3.68锛歅AKE 搴旂瓟锛?x8001锛夌殑瀛楁鏋勬垚銆傛墜鏈烘敹鍒板畠涔嬪悗涓€澹颁笉鍝嶅氨鏂紑鏃讹紝
                    // 鍙湁杩欏嚑涓€艰兘鍜屾墜鏈轰晶鏃ュ織瀵圭収锛堢増鏈彿銆佹寫鎴?鐩愰暱搴︺€乪pk 闀垮害锛夈€?
                    if (sentCode == PAKE_RESPONSE) {
                        stsNotes += "PAKE 搴旂瓟瀛楁锛? + runCatching { pakeDigest(parsed) }.getOrElse { "鎽樿澶辫触" }
                    }
                    val inner = CompactJson.write(parsed)
                    val outOperType = AuthCompatFlags.hiChainOperType
                    actions += HiCarAuthAction.Send((envelopeHead(outOperType, inner) + "}").toByteArray(Charsets.UTF_8))
                    if (AuthCompatFlags.forensicLogging) {
                        val head = if (inner.length <= FORENSIC_DATA_CHARS) {
                            inner
                        } else {
                            inner.take(FORENSIC_DATA_CHARS) + "鈥︼紙鍏?${inner.length} 瀛楃锛?
                        }
                        actions += HiCarAuthAction.Note("鍙戞姤鏂囧彇璇侊細oper_type=$outOperType锛宒ata=$head")
                    }
                }
                is AccessoryAction.Progress -> Unit
                is AccessoryAction.Succeeded -> {
                    isFinished = true
                    succeeded = true
                    actions += HiCarAuthAction.Succeeded(action.sessionKey, handshake!!.deviceId, mode!!, handshake!!.version)
                }
                is AccessoryAction.Failed -> {
                    val failure = action.failure
                    // 0.3.48锛氭墜鏈烘寜鏃ц褰曞厤鐮佸洖杩炪€佹槑纭洖浜?Peer(17)锛坋rrorCode=17锛屽畠閭ｈ竟宸茬粡鎶婃湰鏈哄垹浜嗭級
                    // 鏃朵笉鍐嶅綋鍦哄垽姝汇€傚師鍘?HiCar 鐨勫樊鍒氨鍦ㄨ繖閲岋細鎵嬫満鍒犳帀杞︽満鍚庯紝杞︽満渚ч偅鏉℃棫璁板綍涓嶅啀鎷﹁矾锛?
                    // 鎵嬫満绔嬪埢鑳介噸鏂版嬁鍒伴獙璇佺爜閰嶅銆傝繖閲岀収鍋氣€斺€旇璇佸眰宸叉妸鏈満杩欐潯鏃ц褰曚綔搴燂紝鎶婁細璇濇仮澶嶅埌
                    // 銆屽垰鎻℃墜瀹屻€佽璇佸簱杩樻病寤恒€嶏紝绛夋墜鏈哄湪鍚屼竴鏉¤繛鎺ヤ笂閲嶅彂 has_pin=true 鐨勬彙鎵嬫敼璧拌緭鐮?
                    // 锛堣绫绘敞閲婇噷鐨勯噸鍙戞彙鎵嬶級锛岀敤鎴峰垹鎺夎溅鏈哄悗鐓ф牱鑳介噸鏂拌繛涓婏紝鑰屼笉鏄仠鍦?0x8080 姝诲惊鐜€?
                    if (repairStalePairing && mode == AuthMode.TRUSTED_RECONNECT &&
                        failure.isPeerProofRejected && staleRepairs < MAX_STALE_REPAIRS
                    ) {
                        staleRepairs++
                        // 璁よ瘉搴撴暣涓涪鎺夛細鎵嬫満鎺ヤ笅鏉ラ偅涓ら亶鎻℃墜瑕佹寜鏂颁竴娆￠噸鏂板簲绛旓紝璁よ瘉鍣ㄤ笌鎻℃墜璁℃暟閮藉緱褰掗浂锛?
                        // 鍚﹀垯浼氳銆岄噸澶嶆彙鎵嬨€嶆姢鏍忔嫤浣忋€傛彙鎵嬫湰韬紙deviceId / version锛夌暀鐫€锛屽洖缁欐墜鏈虹殑杞︽満淇℃伅涓嶅彉銆?
                        authenticator = null
                        mode = null
                        hiChainSeen = false
                        handshakes = 0
                        untrustedReconnect = true
                        repairAwaitingHandshake = true
                        val peer = failure as AuthFailure.Peer
                        actions += HiCarAuthAction.Note(
                            "鍏嶇爜鍥炶繛琚墜鏈烘嫆缁濓紙errorCode=${peer.errorCode}锛夛細杞︽満渚ф棫璁板綍宸蹭綔搴? +
                                "锛堜綔搴熺粨鏋?${peer.recordRemoved ?: false}锛夛紝淇濈暀杩炴帴绛夋墜鏈烘敼璧拌緭鐮侀噸鏂伴厤瀵? +
                                "锛堢 $staleRepairs 娆★紝涓婇檺 $MAX_STALE_REPAIRS锛?,
                        )
                        // 涓庛€屾墜鏈烘寜鏃ц褰曞厤鐮佸洖杩炪€佹湰鏈烘病璁板綍銆嶅悓涓€涓瓑寰呰涔夛細缁欐墜鏈轰竴涓敼璧拌緭鐮佺殑绐楀彛锛?
                        // 绐楀彛鍐呮病绛夊埌灏辨寜鏈俊浠绘敹灏撅紙鐣岄潰鎻愮ず閲嶆柊鎵爜/杈撶爜锛夈€?
                        actions += HiCarAuthAction.AwaitPinPairing(
                            PIN_RETRY_MILLIS,
                            untrustedReconnect = true,
                            stalePairingRepaired = true,
                        )
                    } else {
                        isFinished = true
                        if (failure is AuthFailure.Peer && mode == AuthMode.TRUSTED_RECONNECT) {
                            actions += HiCarAuthAction.Note(
                                "鍏嶇爜鍥炶繛琚墜鏈烘嫆缁濓紙errorCode=${failure.errorCode}锛夛細鏈満杩欏彴鐨勮褰曚繚鐣欏苟鏍囪涓哄緟閲嶉厤锛? +
                                    "鐪熸満纭鏃堕棿=" + (failure.verifiedAt ?: "鏃?) +
                                    "锛屼俊浠诲簱璁板綍鏁?" + (failure.recordCount ?: -1),
                            )
                        }
                        actions += HiCarAuthAction.Failed(failure)
                    }
                }
            }
        }
        val answer = if (replies.isEmpty()) "涓嶅洖" else "鍥?${replies.joinToString("銆?)}"
        if (received == codeText(STS_START_REQUEST)) {
            stsNotes.add(
                0,
                "STS 璇锋眰瀛楁锛? + runCatching { stsDigest(parseJsonObject(data, "璁よ瘉搴撴秷鎭?)) }.getOrElse { "鎽樿澶辫触" },
            )
        }
        // 0.3.68锛歅AKE 璇锋眰锛?x0001锛夌殑瀛楁銆俹perationCode 鍐冲畾杞︽満璧?BIND锛堣緭鐮侀厤瀵癸級杩樻槸
        // AUTHENTICATE锛堝厤鐮侊級锛寁ersion 鍐冲畾鐗堟湰鍗忓晢鏄惁閫氳繃鈥斺€旇繖涓ら」浠ュ墠娌℃湁钀芥棩蹇椼€?
        if (received == codeText(PAKE_REQUEST)) {
            stsNotes.add(
                0,
                "PAKE 璇锋眰瀛楁锛? + runCatching { pakeDigest(parseJsonObject(data, "璁よ瘉搴撴秷鎭?)) }.getOrElse { "鎽樿澶辫触" },
            )
        }
        for (note in stsNotes) actions += HiCarAuthAction.Note(note)
        actions.add(0, HiCarAuthAction.Note("璁よ瘉搴撴秷鎭細鏀跺埌 $received锛?answer"))
        return actions
    }

    /** STS 璁よ瘉寮€濮嬫秷鎭殑涓や釜鏂瑰悜锛堣瘖鏂敤锛夈€?*/
    private val STS_START_REQUEST = 0x0011
    private val STS_START_RESPONSE = 0x8011

    /** PAKE锛堣緭鐮侀厤瀵?璁よ瘉锛夌殑涓€闂竴绛旓紙璇婃柇鐢級銆?*/
    private val PAKE_REQUEST = 0x0001
    private val PAKE_RESPONSE = 0x8001

    /**
     * STS 鎶ユ枃鎽樿锛堣瘖鏂敤锛夛細0.3.35 璧疯惤**鍏ㄩ噺**鍗佸叚杩涘埗锛屼笉鍐嶅彧钀藉墠 8 瀛楄妭鎸囩汗銆?
     *
     * 鎵嬫満鍏嶇爜鍥炶繛鍥?17锛坄VERIFY_PROOF_FAILED`锛夋椂锛岃兘鍖哄垎鐨勭嚎绱㈠彧鏈夈€屽畠瑙ｅ瘑鍑虹殑鍘熸枃
     * 涓庢垜鏂圭鍚嶅師鏂囨槸鍚﹀悓涓€涓层€嶄互鍙娿€屽畠鎸?authId 鍙栧埌鐨勬槸涓嶆槸杩欐妸鍏挜銆嶃€傚墠 8 瀛楄妭鎸囩汗
     * 鍙兘璇存槑瀛楁鍙樹簡锛屾棤娉曠绾垮绠楋紱鍏ㄩ噺钀界洏鍚庢墠鑳藉湪鐢佃剳涓婄敤 X25519/HKDF/GCM/Ed25519
     * 閫愭閲嶇畻銆傝繖閲屽嚭鐜扮殑閮芥槸鍏紑闅忔満鏁般€佷复鏃跺叕閽ヤ笌 AES-GCM 瀵嗘枃锛屼笉鍚暱鏈熺閽ヤ笌 PIN銆?
     */
    private fun stsDigest(json: JsonObject): String {
        val payload = json["payload"] as? JsonObject ?: return "鏃?payload"
        val parts = ArrayList<String>(8)
        fun raw(name: String) {
            val value = payload[name] ?: return
            parts += "$name=${value.toString()}"
        }

        fun blob(name: String) {
            val value = payload[name] ?: return
            val hex = value.toString().trim('"')
            if (hex.isEmpty() || hex.length % 2 != 0 || !hex.all { it.isHexDigit() }) {
                parts += "$name=闈瀐ex(${hex.length}瀛楃)"
                return
            }
            parts += "$name(${hex.length / 2}B)=$hex"
        }

        raw("operationCode")
        raw("keyLength")
        raw("peerUserType")
        raw("version")
        blob("peerAuthId")
        blob("epk")
        blob("challenge")
        blob("salt")
        blob("authData")
        return if (parts.isEmpty()) "鏃犲彲璇嗗埆瀛楁" else parts.joinToString("锛?)
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /**
     * PAKE 鎶ユ枃鎽樿锛堣瘖鏂敤锛?.3.68锛夛細鍙惤鐗堟湰銆佽繍绠楃爜涓庝笁涓瓧娈电殑瀛楄妭闀垮害鍜屽墠 8 瀛楄妭銆?
     *
     * 鎵嬫満鍦ㄦ敹鍒?0x8001 涔嬪悗涓嶅彂 0x0002 灏辩洿鎺ユ柇寮€鏃讹紝鑳藉尯鍒嗙殑鍙湁銆岀増鏈崗鍟嗐€嶄笌
     * 銆屾寫鎴?鐩?涓存椂鍏挜闀垮害鏄惁鍚堣銆嶃€傚叏閲忓崄鍏繘鍒惰蛋鍙栬瘉鏃ュ織寮€鍏筹紝涓嶅湪杩欓噷鍫嗐€?
     */
    private fun pakeDigest(json: JsonObject): String {
        val payload = json["payload"] as? JsonObject ?: return "鏃?payload"
        val parts = ArrayList<String>(8)
        payload["operationCode"]?.let { parts += "operationCode=$it" }
        payload["version"]?.let { parts += "version=$it" }
        for (name in PAKE_BLOB_FIELDS) {
            val value = payload[name] ?: continue
            val hex = value.toString().trim('"')
            if (hex.isEmpty() || hex.length % 2 != 0 || !hex.all { it.isHexDigit() }) {
                parts += "$name=闈瀐ex(${hex.length}瀛楃)"
                continue
            }
            parts += "$name(${hex.length / 2}B)=${hex.take(16)}鈥?
        }
        return if (parts.isEmpty()) "鏃犲彲璇嗗埆瀛楁" else parts.joinToString("锛?)
    }

    private val PAKE_BLOB_FIELDS = listOf("challenge", "salt", "epk")

    /** 璁よ瘉搴撴秷鎭殑娑堟伅鐮侊紙璇婃柇鐢級锛涜В鏋愪笉浜嗕笉鍦ㄨ繖閲屾姤閿欙紝浜ょ粰璁よ瘉鍣ㄦ寜鍘熸牱澶勭悊銆?*/
    private fun messageCode(text: String): String = try {
        codeText(parseJsonObject(text, "璁よ瘉搴撴秷鎭?)["message"].strictInt())
    } catch (e: MalformedMessageException) {
        "鏃犳硶瑙ｆ瀽鐨勬秷鎭?
    }

    private fun codeText(code: Int?): String =
        if (code == null) "鏃犳秷鎭爜" else "0x" + code.toString(16).uppercase().padStart(4, '0')

    /** `{"version":鈥?"discover_type":1,"oper_type":鈥?"data":"鈥?`锛堜笉鍚粨灏剧殑 `}`锛夈€?*/
    private fun envelopeHead(operType: Int, data: String): String =
        "{\"version\":${CompactJson.quote(config.envelopeVersion)},\"discover_type\":$DISCOVER_TYPE," +
            "\"oper_type\":$operType,\"data\":${CompactJson.quote(data)}"

    private fun JsonObject.booleanField(name: String): Boolean {
        val primitive = this[name] as? JsonPrimitive
        if (primitive == null || primitive.isString) throw MalformedMessageException("$name 蹇呴』鏄竷灏斿€?)
        return primitive.booleanOrNull ?: throw MalformedMessageException("$name 蹇呴』鏄竷灏斿€?)
    }

    private companion object {
        const val OPER_HANDSHAKE = 1

        /**
         * 0.3.63 鍙婁互鍓嶆湰鏈轰娇鐢ㄧ殑璁よ瘉搴?`oper_type`銆?
         *
         * 0.3.64锛圓/B 鍖咃級璧峰彂閫佷晶鏀圭敤 [AuthCompatFlags.hiChainOperType]锛氬師鍘?HiCar 2.1 鐨?`oper_type=3`
         * 鏄?dmsdp retry 閫氶亾锛宧ichain 鍦?`oper_type=2` 涓娿€傛帴鏀朵晶浠嶅吋瀹?3锛岃€佸浐浠朵笌鑷繁鐨勭敤渚嬮兘涓嶅彈褰卞搷銆?
         */
        const val OPER_HICHAIN = 3

        /** 杞︽満搴旂瓟閲?discover_type 鐨勫彇鍊笺€?*/
        const val DISCOVER_TYPE = 1

        /** 涓€鏉¤璇佽繛鎺ヤ笂鏈€澶氭帴鍙楃殑璁惧鎻℃墜娆℃暟锛堝惈閲嶅彂锛夈€?*/
        const val MAX_HANDSHAKES = 3

        /** 鏃犵嚎棣栨閰嶅鏃讹紝绛夋墜鏈轰粠鍏嶇爜鍥炶繛鏀硅蛋杈撶爜鐨勬椂闀匡紙鐢ㄦ埛瑕佸湪杩欎釜鏃堕棿閲屾妸杩炴帴鐮佽緭杩涙墜鏈猴級銆?*/
        const val PIN_RETRY_MILLIS = 60_000L

        /**
         * 0.3.48锛氫竴鏉¤繛鎺ヤ笂鏈€澶氬仛鍑犳銆屾棫璁板綍浣滃簾銆佺瓑鎵嬫満鏀硅蛋杈撶爜銆嶇殑鑷剤銆?
         *
         * 杞︽満渚ц褰曚綔搴熶竴娆″氨璇ラ噸閰嶆垚鍔燂紱杩炵潃鍥?17 璇存槑涓嶆槸璁板綍闂锛堜緥濡傛墜鏈轰晶瀛樼殑鍏挜瀵瑰簲鍙︿竴鎶婃湰鏈鸿韩浠斤級锛?
         * 鍐嶉噸缃彧浼氭妸杩欐潯杩炴帴鎷栨垚姝诲惊鐜紝鍒颁笂闄愬氨鎸夊師鏉ョ殑澶辫触鏀跺熬锛岃鐢ㄦ埛璧伴噸鏂版壂鐮併€?
         */
        const val MAX_STALE_REPAIRS = 2

        /** B 鍖呭彇璇佹棩蹇楅噷鍗曟潯 data 鍘熸枃鐨勬埅鏂暱搴︼紙瀛楃锛夈€?*/
        const val FORENSIC_DATA_CHARS = 2000
    }
}

/** [HiCarAuthSession] 鐨勯厤缃€?*/
class HiCarAuthConfig(
    /** 璁よ瘉鏈嶅姟韬唤锛屾潵鑷韩浠借祫浜э紙[com.pojianhuaidao.hc.core.common.identity.IdentityAssets.authService]锛夈€?*/
    val service: AuthServiceIdentity,
    /** 杞︽満璁よ瘉韬唤锛圓SCII 鍘熸枃锛?锝?4 瀛楄妭锛夛紝鐢辫繛鎺ュ眰鎸夊崗璁粰鍑恒€?*/
    val selfAuthId: String,
    /** 杞︽満搴旂瓟澶栧眰 `version` 瀛楁鐨勫彇鍊笺€傚崗璁父閲忥紝涓嶅湪鏈ā鍧楀啓姝伙紝鐢辫皟鐢ㄦ柟鎻愪緵銆?*/
    val envelopeVersion: String,
    /**
     * 棣栨閰嶅鐢ㄧ殑 6 浣嶈繛鎺ョ爜锛涗负 null 鏃朵細璇濆湪闇€瑕佹椂鑷繁闅忔満鐢熸垚锛堝彧闄愭湁绾匡細杞︽満鍦ㄦ彙鎵嬪簲绛旈噷鎶婂畠鍙戠粰鎵嬫満锛夈€?
     * 鏃犵嚎鏃跺繀椤荤粰鍑猴細灏辨槸浜岀淮鐮侀噷銆佸睆骞曚笂鏄剧ず鐨勯偅涓€涓€?
     */
    val pin: String? = null,
    /**
     * 杩欐潯璁よ瘉杩炴帴鏄笉鏄湁绾匡紙鍐欒繘鎻℃墜搴旂瓟鐨?`usb_connection`锛夈€傞粯璁ゆ湁绾匡紱鏃犵嚎锛堣摑鐗?RFCOMM 瀛愰€氶亾锛変紶 false锛?
     * 搴旂瓟閲?`usb_connection` 涓?false銆佷笉甯?`pin_code`锛屾墜鏈虹殑鎻℃墜涔熷繀椤诲０鏄?`usb_connection=false`銆?
     */
    val usbConnection: Boolean = true,
    /**
     * 0.3.26锛歛uthId 鐨勮澶囨淳鐢熷墠缂€锛?6 浣嶅崄鍏繘鍒讹紝鍙?`DeviceId.hex(杞﹀瀷, 钃濈墮鍦板潃)` 鍓?56 浣嶏級銆?
     *
     * 闈?null 鏃惰溅鏈?*瀹為檯浣跨敤鐨?*璁よ瘉韬唤涓嶅啀鏄?[selfAuthId]锛岃€屾槸銆屽墠缂€ + 宸茶惤鐩橀暱鏈熻韩浠藉叕閽ユ寚绾广€嶏紙鍏?64 浣嶏級锛?
     * 鐢?[TrustStore.ensureLocalIdentity] 鍦ㄨ璇佸櫒鍒濆鍖栨椂纭畾骞跺厛钀界洏锛沎selfAuthId] 姝ゆ椂鍙綔涓?
     * `DeviceId` 鐨勫厹搴曟潵婧愪笌鏃ュ織鍙傜収銆俷ull 琛ㄧず娌跨敤 0.3.25 鑰佽鍒欙紙鏈満韬唤灏辨槸 [selfAuthId]锛夈€?
     */
    val authIdPrefix: String? = null,
) {
    init {
        AccessoryAuthConfig.requireAuthId(selfAuthId, "selfAuthId")
        require(envelopeVersion.isNotEmpty()) { "envelopeVersion 涓嶈兘涓虹┖" }
        if (authIdPrefix != null) require(LocalAuthId.isValidPrefix(authIdPrefix)) {
            "authIdPrefix 蹇呴』鏄?${LocalAuthId.DEVICE_PREFIX_LENGTH} 浣嶅崄鍏繘鍒讹紝瀹為檯銆?authIdPrefix銆?
        }
        if (pin != null) require(PinCodes.isValid(pin)) { "杩炴帴鐮佸繀椤绘槸 6 浣?ASCII 鏁板瓧" }
        require(usbConnection || pin != null) { "鏃犵嚎璁よ瘉蹇呴』缁欏嚭褰撳墠杩炴帴鐮侊紙浜岀淮鐮佸拰灞忓箷涓婃樉绀虹殑閭ｄ竴涓級" }
    }

    override fun toString(): String = "HiCarAuthConfig(pin=${if (pin == null) "鑷姩鐢熸垚" else "宸叉寚瀹?})"
}

/** 鎵嬫満鐨勮澶囨彙鎵嬶紙`oper_type=1`锛夈€俒data] 鏄彙鎵?`data` 鐨勫畬鏁村唴瀹癸紝渚涗笂灞傝鍙栧叾浠栧瓧娈碉紙渚嬪妗岄潰鑳藉姏銆佸睆骞曞昂瀵革級銆?*/
class PhoneHandshake(
    val deviceId: String,
    val hasPin: Boolean,
    val usbConnection: Boolean,
    /** 澶栧眰鐨?`version` 瀛楁锛堟病鏈夊垯涓?null锛夈€?*/
    val version: String?,
    val data: JsonObject,
) {
    override fun toString(): String = "PhoneHandshake(hasPin=$hasPin, usb=$usbConnection)"
}

enum class AuthMode {
    /** 棣栨杩炴帴锛? 浣嶈繛鎺ョ爜 + 闀挎湡韬唤浜ゆ崲銆?*/
    PIN_PAIRING,

    /** 鍐嶆杩炴帴锛氱敤宸蹭繚瀛樼殑淇′换鍏崇郴鍏嶇爜璁よ瘉銆?*/
    TRUSTED_RECONNECT,
}

/** [HiCarAuthSession] 杩斿洖鐨勫姩浣滐紝鎸夐『搴忔墽琛屻€?*/
sealed class HiCarAuthAction {
    /** 鍐欏洖璁よ瘉 TCP 鐨勫瓧鑺傦紙涓€鏉″畬鏁寸殑澶栧眰 JSON锛孶TF-8锛屼笉鍔犲垎闅旂锛夈€傛彙鎵嬪簲绛旈噷鍚繛鎺ョ爜锛屼笉瑕佸啓鏃ュ織銆?*/
    class Send(val bytes: ByteArray) : HiCarAuthAction() {
        override fun toString(): String = "Send(${bytes.size} 瀛楄妭)"
    }

    /** 宸插洖搴旇澶囨彙鎵嬨€俒pinCode] 鍙湪棣栨閰嶅鏃舵湁鍊硷紝鐣岄潰鍙互鏄剧ず銆?*/
    class HandshakeAnswered(val peerAuthId: String, val mode: AuthMode, val pinCode: String?) : HiCarAuthAction() {
        override fun toString(): String = "HandshakeAnswered(mode=$mode)"
    }

    /** 璁よ瘉鎴愬姛銆俒sessionKey] 鏄?16 瀛楄妭浼氳瘽瀵嗛挜锛堢敤浜庝箣鍚庡悇灞傜殑甯у姞瀵嗭級锛屼笉瑕佸啓鏃ュ織锛岀敤瀹屾竻闆躲€?*/
    /** [phoneVersion] 鏄墜鏈鸿澶囨彙鎵嬮噷鐨?`version`锛堟墜鏈轰笂 HiCar 鐨勭増鏈紝娌℃湁鍒欎负 null锛夈€?*/
    class Succeeded(
        val sessionKey: ByteArray,
        val peerAuthId: String,
        val mode: AuthMode,
        val phoneVersion: String? = null,
    ) : HiCarAuthAction() {
        override fun toString(): String = "Succeeded(mode=$mode, sessionKey=${sessionKey.size} 瀛楄妭)"
    }

    /**
     * 鏃犵嚎棣栨閰嶅鏃舵墜鏈哄厛鎸夊厤鐮佸洖杩炲彂浜嗕竴娆℃彙鎵嬶紝鏈満娌℃湁瀹冪殑閰嶅璁板綍锛氬厛涓嶅垽澶辫触锛?
     * 绛夊畠鍦ㄨ繖鏉¤繛鎺ヤ笂鏀硅蛋杈撶爜锛堣绫绘敞閲婇噷鐨勯噸鍙戞彙鎵嬶級銆俒millis] 鏄粰涓婂眰鐨勭瓑寰呬笂闄愶紝
     * 绛変笉鍒板氨鐢变笂灞傛寜 [AuthFailure.NotTrusted] 鏀跺熬銆?
     *
     * [untrustedReconnect] 涓?true 琛ㄧず搴旂瓟甯у凡缁忓洖杩囷紙鎵嬫満鎸夋棫璁板綍鍏嶇爜鍥炶繛銆佹湰鏈烘病鏈夊畠鐨勮褰曪級锛?
     * 涓婂眰鍙嵁姝ゆ妸銆屾墜鏈洪殢鍚庡叧浜嗛€氶亾銆嶄篃褰掑埌鏈俊浠伙紝鐣岄潰鎻愮ず鍒犳棫璁板綍閲嶆壂鐮併€?
     *
     * [stalePairingRepaired] 涓?true 琛ㄧず杩欐绛夊緟鏄€屾墜鏈烘寜鏃ц褰曞厤鐮佸洖杩炶鑷繁浠?errorCode=17 鎷掓帀銆佽溅鏈轰晶鏃ц褰?
     * 宸插綋鍦轰綔搴熴€嶄箣鍚庣殑閲嶉厤绐楀彛锛?.3.48锛夛細鎵嬫満鎺ヤ笅鏉ラ噸鍙戠殑 `has_pin=true` 鎻℃墜鏄?*鍚屼竴娆¤嚜鎰堟祦绋?*鐨勪竴閮ㄥ垎锛?
     * 涓婂眰瑕佹寜鏅€氳緭鐮侀厤瀵规帴鐫€璧帮紝涓嶈兘褰撱€屼富鍔ㄥ洖杩炲嵈瑕佽緭鐮併€嶇粨鏉熸帀銆?
     */
    class AwaitPinPairing(
        val millis: Long,
        val untrustedReconnect: Boolean = false,
        val stalePairingRepaired: Boolean = false,
    ) : HiCarAuthAction() {
        override fun toString(): String =
            "AwaitPinPairing(${millis}ms, untrustedReconnect=$untrustedReconnect, " +
                "stalePairingRepaired=$stalePairingRepaired)"
    }

    class Failed(val failure: AuthFailure) : HiCarAuthAction() {
        override fun toString(): String = "Failed($failure)"
    }

    /** 鍙敤浜庤瘖鏂殑璇存槑锛堟彙鎵嬫爣蹇椼€佽璇佸簱娑堟伅鐮侊紱涓嶅惈 deviceId銆佽繛鎺ョ爜銆佸瘑閽ワ級锛屽彲浠ョ洿鎺ュ啓鏃ュ織銆?*/
    class Note(val text: String) : HiCarAuthAction() {
        override fun toString(): String = "Note($text)"
    }
}

/** 6 浣嶈繛鎺ョ爜銆?*/
object PinCodes {
    const val LENGTH = 6

    fun isValid(pin: String): Boolean = pin.length == LENGTH && pin.all { it in '0'..'9' }

    /** 鍧囧寑闅忔満鐨?6 浣嶆暟瀛楋紙淇濈暀鍓嶅闆讹級銆?*/
    fun random(random: SecureRandom): String = random.nextInt(1_000_000).toString().padStart(LENGTH, '0')
}
