plugins {
    id("com.android.application")
}

android {
    namespace = "com.local.biliprobe"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.local.biliprobe"
        minSdk = 26
        targetSdk = 34
        versionCode = 100
        versionName = "1.0.0"
    }

    // 统一用仓库自带 keystore/debug.keystore 签名（本地与 GitHub Actions 构建签名一致，可覆盖安装）。
    // 勿换密钥、勿改 applicationId：否则已安装用户无法覆盖安装（INSTALL_FAILED_UPDATE_INCOMPATIBLE）。
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
}
