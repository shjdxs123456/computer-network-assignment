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
    // 注意：锁定 13.1.0 而非最新版——官方从 13.1.1 起把 newProcess 改成 private，
    // 而我们执行 shell 命令正是靠它；13.1.0 里 newProcess 还是 public。minSdk 24
    // 不受 13.1.0 的 desugaring 要求影响，也没有用到 13.1.1 才修复的 removeListener。
    implementation("dev.rikka.shizuku:api:13.1.0")
    implementation("dev.rikka.shizuku:provider:13.1.0")
}