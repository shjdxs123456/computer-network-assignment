plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.btswitch"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.btswitch"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)

    // Shizuku：免 root 拿到 shell 权限，用来跑系统命令读播放状态、发暂停。
    // api=SDK 本体（提供 newProcess 等），provider=服务桥（和已装的 Shizuku App 通信）。
    // 版本 13.1.5 已核对 Maven Central 是最新版。
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}