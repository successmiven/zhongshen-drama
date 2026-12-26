plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.zhongshen.hongguotv"
    compileSdk = 36

    defaultConfig {
        // 独立包名：Android 4.4 兼容版可与主线共存，不会被主线自动更新覆盖。
        applicationId = "com.zhongshen.hongguotv.android44"
        minSdk = 19
        targetSdk = 36
        multiDexEnabled = true
        versionCode = 41
        versionName = "0.1.40-android4.4"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    // Android 4.4.2（API 19）兼容线：固定使用仍声明支持 API19 的末代依赖，不能跟随主线升级。
    implementation("androidx.multidex:multidex:2.0.1")
    implementation("androidx.core:core-ktx:1.10.1")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.media3:media3-datasource:1.4.1")
    // Coil 2.x 最低 API21；旧系统换 Glide（4.16.0 支持 API14，带内存/磁盘缓存）。
    implementation("com.github.bumptech.glide:glide:4.16.0")
    testImplementation("junit:junit:4.13.2")
}






