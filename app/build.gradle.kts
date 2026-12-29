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

android {
    namespace = "com.pojianhuaidao.hc"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.pojianhuaidao.hc"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // versionCode = 主版本 × 10000 + 次版本 × 100 + 补丁号。
        versionCode = 377
        versionName = "0.4.1"
        // 0.3.71：STS 证明签名口径。正式包 -1 = 不固定（车上自己按 12 套穷举）；
        // 固定口径测试包的 flavor 会把它覆盖成具体某一套（见文件末尾 stsVariants 段）。
        buildConfigField("int", "STS_VARIANT", "-1")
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
            // 0.4.1：开代码裁剪（R8）+ 资源收缩。规则见 proguard-rules.pro：
            // 只裁剪不混淆（-dontobfuscate），类名与行号保留，崩溃堆栈照旧可读。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android.txt"),
                "proguard-rules.pro",
            )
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

    // 0.3.71：固定口径测试包。传 -PstsVariants=true 才生成 12 个 flavor，每个 flavor 只钉一套
    // STS 证明签名口径（顺序同 StsProofVariants.ORDER），装上就是那一套、被 17 拒也不推进。
    // 不传参数时一个 flavor 都没有：正式构建的任务名、输出路径、versionCode/versionName 全不变。
    // versionCode 故意不覆盖——12 个测试包与正式包同为 371，可互相覆盖安装，也不用为了回退先卸载。
    if (providers.gradleProperty("stsVariants").orNull?.toBoolean() == true) {
        flavorDimensions += "sts"
        productFlavors {
            listOf(0, 1, 2, 3, 8, 9, 4, 5, 6, 7, 12, 13).forEach { variant ->
                create("v$variant") {
                    dimension = "sts"
                    versionNameSuffix = "-v$variant"
                    buildConfigField("int", "STS_VARIANT", variant.toString())
                }
            }
        }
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
