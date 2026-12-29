# 0.4.1 起启用 R8。策略：只裁剪、不混淆。
#
# 为什么只裁剪不混淆：本工程要在车机上排查协议与认证问题，日志和崩溃堆栈里
# 一直是可读的类名（HiCarAuthSession、DmsdpSession 等）。开混淆会把这份
# 可读性换掉，收益却只是压缩 dex 的一部分，不划算。
-dontobfuscate

# 行号、异常表、注解保留：堆栈能定位到行，异常消息里的类名不丢。
-keepattributes SourceFile,LineNumberTable,Signature,Exceptions,InnerClasses,EnclosingMethod,*Annotation*

# 入口组件：清单里声明的 Activity / Service / Receiver 由 AGP 自动保留。
# 这里额外兜住开机链路与主界面（系统按类名拉起，不能被裁）。
-keepnames class com.pojianhuaidao.hc.MainActivity { *; }
-keepnames class com.pojianhuaidao.hc.startup.** { *; }

# 认证与协议层：只保类名、不保成员。允许 R8 裁掉真正没用的代码，
# 同时保证日志里打出来的类名照旧可读。
-keepnames class com.pojianhuaidao.hc.core.** { *; }

# BouncyCastle：整个依赖只用到 X25519 与 Ed25519 两个算法类
# （core/auth/crypto/AuthCrypto.kt），其余（含 pqc/picnic 那 1.2 MB 数据）全部裁掉。
# 这两个包内部是静态实现互相调用，按名保留更保险。
-keep class org.bouncycastle.math.ec.rfc7748.** { *; }
-keep class org.bouncycastle.math.ec.rfc8032.** { *; }

# kotlinx.serialization：本工程只用 JSON 树 API（JsonObject / JsonPrimitive /
# buildJsonObject），没有 @Serializable 数据类、也没接编译器插件，
# 因此不需要序列化器保留规则；这里只兜底 JSON 运行时本身。
-keep class kotlinx.serialization.json.** { *; }
