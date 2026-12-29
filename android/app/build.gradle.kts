import java.io.InputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val rootDir2 = rootProject.projectDir.parentFile            // 仓库根 Suixing-Next
// 签名材料不入库：本地放 local/signing/keystore.properties，CI 由 GitHub Secrets 注入为同名文件
val ksProps = Properties()
run {
    val f = File(rootDir2, "local/signing/keystore.properties")
    if (f.exists()) {
        val ins: InputStream = f.inputStream()
        try {
            ksProps.load(ins)
        } finally {
            ins.close()
        }
    }
}
fun signingValue(key: String, envName: String): String {
    val v: String? = ksProps.getProperty(key)
    if (v != null && v.isNotBlank()) return v
    val e: String? = System.getenv(envName)
    if (e != null && e.isNotBlank()) return e
    return ""
}
val keystorePath = signingValue("storeFile", "SX_KEYSTORE").ifBlank { "local/signing/carctrl.jks" }
val keystoreFile = File(rootDir2, keystorePath)

android {
    namespace = "com.suixing.carctrl"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "27.3.13750724"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    defaultConfig {
        applicationId = "com.suixing.carctrl"
        minSdk = 26
        targetSdk = 37
        versionCode = 357
        versionName = "1.0.0"

        // 调试期可注入的设备标识（32 位十六进制），用于与车厂 App 的标识做同源对照。
        // 留空则一律按本机 ANDROID_ID 现算。值放 local/signing/keystore.properties（不入库）
        // 的 deviceId.override 键，或环境变量 SX_DEVICE_ID。
        buildConfigField(
            "String",
            "DEVICE_ID_OVERRIDE",
            "\"${signingValue("deviceId.override", "SX_DEVICE_ID")}\""
        )

        // 意见反馈的匿名中转地址（为空则走浏览器预填提交）。值放
        // local/signing/keystore.properties 的 feedback.endpoint 键，或环境变量 SX_FEEDBACK_ENDPOINT
        buildConfigField(
            "String",
            "FEEDBACK_ENDPOINT",
            "\"${signingValue("feedback.endpoint", "SX_FEEDBACK_ENDPOINT")}\""
        )
        // 没有中转时直连仓库接口所需的仓库与凭据（仅 Issues 写权限，随构建注入，不入库）
        buildConfigField(
            "String",
            "FEEDBACK_REPO",
            "\"${signingValue("feedback.repo", "SX_FEEDBACK_REPO").ifBlank { "Sunchilly/Suixing-Next" }}\""
        )
        buildConfigField(
            "String",
            "FEEDBACK_TOKEN",
            "\"${signingValue("feedback.token", "SX_FEEDBACK_TOKEN")}\""
        )

        // 只发 arm64：钥匙原生库仅有 arm64 版本，混入其它 ABI 会装不上
        ndk { abiFilters += listOf("arm64-v8a") }

        externalNativeBuild {
            cmake {
                abiFilters += listOf("arm64-v8a")
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }

    // assets 来自 web/ 与 local，原生 so 来自 local/native/libs
    sourceSets {
        getByName("main") {
            java.srcDirs("src/main/java", "src/main/kotlin")
            jniLibs.srcDirs("src/main/libs")
            assets.srcDirs("src/main/assets")
        }
    }

    signingConfigs {
        create("carctrl") {
            storeFile = keystoreFile
            storePassword = signingValue("storePassword", "SX_STORE_PASSWORD")
            keyAlias = signingValue("keyAlias", "SX_KEY_ALIAS").ifBlank { "carctrl" }
            keyPassword = signingValue("keyPassword", "SX_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            // 开启 R8 压缩与资源收缩：业务侧只保留组件、JNI 与钥匙工具类（见 proguard-rules.pro），
            // 其余未引用代码与资源在打包阶段去掉，安装包随之变小，功能不变。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("carctrl")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        // 钥匙原生库需要解压到 lib 目录加载，等价于旧版 manifest 的 extractNativeLibs=true
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf("META-INF/*", "META-INF/**")
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.02.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4")

    // 协议层是最容易悄悄错位的地方，先补最小回归
    testImplementation("junit:junit:4.13.2")
}

