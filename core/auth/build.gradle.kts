plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.animalsniffer)
}

dependencies {
    api(project(":core:common"))
    // 只用 BouncyCastle 的轻量级 API（X25519、Ed25519），不注册 JCA Provider：
    // 安卓 6.0 自带的 JDK 没有这两种曲线。
    implementation(libs.bouncycastle.prov)
}

// 0.3.72：报文里的 authId 形态由 AuthCompatFlags.authIdWireBinary 控制。
// 真机默认走二进制 32 字节；单元测试锁回 0.3.71 的 64 字节 ASCII 文本，保证 C 参考实现向量逐字节不变。
tasks.withType<Test>().configureEach {
    systemProperty("hicar.authIdWire", "false")
}
