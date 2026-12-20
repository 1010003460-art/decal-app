plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wancai.decal"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.wancai.decal"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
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
