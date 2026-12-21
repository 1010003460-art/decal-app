import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 版本号由根目录 version.properties 统一维护（test/publish_update.py 每次发布自增 VERSION_CODE）。
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val appVersionCode = versionProps.getProperty("VERSION_CODE", "1").trim().toInt()
val appVersionName = versionProps.getProperty("VERSION_NAME", "1.0").trim()

// 检查更新默认服务器地址：发布脚本把当前电脑局域网地址写进 dist/update_base.txt（dist 不入库）。
val updateBaseUrl: String = run {
    val f = rootProject.file("dist/update_base.txt")
    if (f.exists()) f.readText().trim().trimEnd('/') + "/" else "http://127.0.0.1:8765/"
}

android {
    namespace = "com.wancai.decal"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.wancai.decal"
        minSdk = 29
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "UPDATE_BASE_URL", "\"${updateBaseUrl.replace("\"", "\\\"")}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":shared"))
    implementation("androidx.activity:activity:1.8.1")
    implementation("androidx.core:core-ktx:1.13.1")
    // 深度模型推理（Depth Anything V2 Small，Apache-2.0）
    implementation("com.google.ai.edge.litert:litert:1.4.2")
    // 前景分割遮挡（DeepLab-V3，Apache-2.0）。1.5.0 要 litert 2.4.2（Kotlin 2.4 元数据），这里用 0.10.x
    implementation("com.google.mediapipe:tasks-vision:0.10.35")
}
