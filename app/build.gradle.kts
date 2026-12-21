import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

// 项目内自带目录：secrets/（.gitignore 里挡住不进仓库，但复制整个项目文件夹时会一起带走）。
// 有了它，任何一台电脑 clone/复制后不改任何配置也能出与 CI 完全同签名的包。详见 docs/portable-build.md
val portableSecrets = rootProject.file("secrets")

// 发布签名：环境变量 HICAR_SIGNING > local.properties 的 hicar.signing > secrets/release/release-signing.properties。
// 配置文件里 storeFile 允许写相对路径（相对配置文件所在目录），整个目录搬走后依然有效。
val signingPropertiesFile: File? = (
    providers.environmentVariable("HICAR_SIGNING").orNull
        ?: localProperties.getProperty("hicar.signing")
        ?: portableSecrets.resolve("release/release-signing.properties")
            .takeIf { it.isFile }?.absolutePath
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.takeIf { it.isFile }

val signingProperties: Properties? = signingPropertiesFile?.let { propsFile ->
    Properties().apply { propsFile.inputStream().use { load(it) } }
}

// 连接参数（hicar-identity.json，格式见 docs/identity.example.json）：不进仓库，构建时从本机目录打进 assets。
// 环境变量 HICAR_IDENTITY_DIR > local.properties 的 hicar.identity.dir > secrets/identity；都没有就不打包，装上后首页提示缺少。
val identityFileName = "hicar-identity.json"
val identityDir: File? = (
    providers.environmentVariable("HICAR_IDENTITY_DIR").orNull
        ?: localProperties.getProperty("hicar.identity.dir")
        ?: portableSecrets.resolve("identity")
            .takeIf { it.isDirectory }?.absolutePath
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.also { dir ->
        val names = dir.listFiles()?.map { it.name }?.sorted()
        require(names == listOf(identityFileName)) {
            "连接参数目录 $dir 里必须只有 $identityFileName（实际：$names），防止把别的私有文件打进安装包"
        }
    }

// 0.3.64：A/B 双包。-Phicar.plan=A（默认）只改认证库外层 oper_type；-Phicar.plan=B 再叠加收发取证日志。
// 两包 applicationId 与签名完全相同，可直接互相覆盖安装。
val buildPlan = (providers.gradleProperty("hicar.plan").orNull ?: "A").uppercase().also {
    require(it == "A" || it == "B") { "hicar.plan 只能是 A 或 B，实际「$it」" }
}

android {
    namespace = "com.pojianhuaidao.hc"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.pojianhuaidao.hc"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // versionCode = 主版本 × 10000 + 次版本 × 100 + 补丁号。
        versionCode = 366
        versionName = "0.3.66-$buildPlan"
        // A 包：认证库外层 oper_type 对齐原厂 HiCar 2.1 的 hichain 通道（2；原厂 3 是 dmsdp retry）。
        // B 包：同一口径再加收发原文与 connect_failed_reason / dmsdp_retry_result 取证。
        buildConfigField("int", "HICHAIN_OPER_TYPE", "2")
        buildConfigField("boolean", "FORENSIC_LOGGING", (buildPlan == "B").toString())
    }

    sourceSets {
        getByName("main") {
            identityDir?.let { assets.srcDir(it) }
        }
    }

    signingConfigs {
        // 固定调试签名：CI 用 secret 里的 keystore 落到 runner 上，路径由 HICAR_DEBUG_KEYSTORE 给出；
        // 本机默认用 secrets/debug/debug.keystore，保证本机与 CI 的 debug 签名也是同一个。
        val fixedDebugKeystore = (
            providers.environmentVariable("HICAR_DEBUG_KEYSTORE").orNull
                ?: localProperties.getProperty("hicar.debug.keystore")
                ?: portableSecrets.resolve("debug/debug.keystore")
                    .takeIf { it.isFile }?.absolutePath
            )?.takeIf { it.isNotBlank() }?.let { file(it) }
        fixedDebugKeystore?.takeIf { it.isFile }?.let { keystore ->
            create("fixedDebug") {
                storeFile = keystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        signingProperties?.let { props ->
            // storeFile 支持相对路径（相对签名配置文件所在目录），整目录搬运后不用改任何东西。
            val propsFile = signingPropertiesFile
            val storePath = props.getProperty("storeFile")
            val storeFile = if (File(storePath).isAbsolute || propsFile == null) {
                File(storePath)
            } else {
                propsFile.parentFile.resolve(storePath)
            }
            create("release") {
                this.storeFile = storeFile
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // 有固定密钥就用它，没有就退回 AGP 自动生成的 debug 签名（本机开发不受影响）。
            signingConfig = signingConfigs.findByName("fixedDebug") ?: signingConfigs.findByName("debug")
        }
        release {
            // 代码压缩等协议层稳定后再开；开之前要先补齐保留规则。
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            // BouncyCastle（core:auth 用）和 jspecify 都带了这份 OSGi 清单，打包时重名；安卓用不到 OSGi 清单。
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation(project(":core:common"))
    // 会话编排：把四个协议层串成一次有线连接，执行器用 java.net，安卓上直接用。
    implementation(project(":core:session"))
    implementation(project(":platform"))
    // 连接状态用 StateFlow 交给界面。
    implementation(libs.kotlinx.coroutines.core)
    // 无线连接页显示配对二维码（Apache-2.0）。
    implementation(libs.zxing.core)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}

