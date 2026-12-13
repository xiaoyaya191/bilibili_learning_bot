plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.bililearn.proot"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.bililearn.proot"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "3.1.7-proot.1"

        // 源码包版本戳。pack-src.sh 打包时会写一个同名 .sha256 文件，
        // 构建时读进来塞进 BuildConfig，应用启动时据此判断要不要重解源码。
        // 这样只改 Python 代码的更新就不用重解 300MB 的 rootfs。
        val srcHashFile = file("src/main/assets-common/bililearn-src.sha256")
        val srcHash = if (srcHashFile.exists()) {
            srcHashFile.readText().trim().take(16).ifEmpty { "none" }
        } else "none"
        buildConfigField("String", "SRC_VERSION", "\"$srcHash\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // 真机 arm64，安卓模拟器 x86_64。每个 flavor 只编自己的 ABI。
            abiFilters += listOf("arm64-v8a")
        }
    }

    // 两套 rootfs 各 300MB+，合在一起 APK 会到 600MB。
    // 按机器架构拆成两个 APK，每个只带自己那份 rootfs。
    flavorDimensions += "arch"
    productFlavors {
        create("arm64") {
            dimension = "arch"
            ndk { abiFilters.clear(); abiFilters += "arm64-v8a" }
            versionNameSuffix = "-arm64"
        }
        create("x64") {
            dimension = "arch"
            ndk { abiFilters.clear(); abiFilters += "x86_64" }
            versionNameSuffix = "-x64"
        }
    }

    // proot 的 loader 必须能真正被 execve，这需要安装时把 .so
    // 解压到 nativeLibraryDir（/data/app/<pkg>/lib/<abi>/）。
    // AGP 8 默认不再解压，必须显式打开 legacy packaging。
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    // assets 里 rootfs 已经是 gzip 包，让 aapt 原样存储。
    // 扩展名故意用 .bin：aapt 看到 .tar.gz 会当成 tar 二次解压，撑爆内存。
    androidResources {
        noCompress += listOf("bin", "gz", "zst")
    }

    sourceSets {
        getByName("main") {
            assets.srcDirs("src/main/assets-common")
        }
        getByName("arm64") {
            // 由 tools/place-assets.sh 放 rootfs-arm64.bin
            assets.srcDirs("src/arm64/assets")
        }
        getByName("x64") {
            assets.srcDirs("src/x64/assets")
        }
    }

    // 签名配置必须在 buildTypes 之前声明，否则 findByName 拿到 null，
    // 产物会变成 *-unsigned.apk。
    signingConfigs {
        create("release") {
            val ksPath = System.getenv("BILILEARN_KEYSTORE") ?: "${rootDir}/keystore/bililearn-release.jks"
            val ksFile = file(ksPath)
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = System.getenv("BILILEARN_KEYSTORE_PASSWORD") ?: "bililearn"
                keyAlias = System.getenv("BILILEARN_KEY_ALIAS") ?: "bililearn"
                keyPassword = System.getenv("BILILEARN_KEY_PASSWORD") ?: "bililearn"
            } else {
                logger.warn("BiliLearn: 没有找到 keystore（$ksPath），release 包将未签名")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        // 代码里要读 BuildConfig.DEBUG 决定是否开 WebView 远程调试
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
