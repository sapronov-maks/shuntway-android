import java.util.Properties

plugins {
    id("com.android.application")
}

// Ключ подписи — локально в keystore/, пароли — в keystore.properties (в git не попадают).
val signProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Версия: файл выпуска Shuntway-<версия>-<архитектура>.apk; versionCode — как Updater.versionKey (1.2.3 → 1002003).
val appVersion = "0.10.7"
val appVersionCode = appVersion.split('.').map { it.toInt() }.let { p -> (p + listOf(0, 0, 0)).let { it[0] * 1_000_000 + it[1] * 1_000 + it[2] } }

// Без AndroidX и прочих библиотек: интерфейс на встроенных элементах Android — меньше памяти (SPEC).
android {
    namespace = "io.github.sapronov_maks.shuntway"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "io.github.sapronov_maks.shuntway"
        // 33 — Android 13: исключение маршрутов VPN (локальная сеть мимо VPN). Телефон — Android 17.
        minSdk = 33
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersion
        buildConfigField("String", "XRAY_VERSION", "\"Xray 26.12.22 (lib 26.12.22)\"")

        // Архитектуры (телефон — arm64, эмулятор — x86_64) — в splits ниже.
        externalNativeBuild {
            ndkBuild {
                // Только библиотека (в Android.mk hev есть ещё отдельная программа — не нужна).
                targets += "hev-socks5-tunnel"
                // REV_ID — версия hev (native/README.md), иначе build.mk спрашивает git нашего репозитория.
                arguments += listOf("APP_SUPPORT_FLEXIBLE_PAGE_SIZES=true", "APP_CFLAGS=-O2", "REV_ID=5d7cbaa")
            }
        }
    }

    externalNativeBuild {
        ndkBuild {
            path = file("../native/hev-socks5-tunnel/Android.mk")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            if (signProps.isNotEmpty()) {
                storeFile = rootProject.file(signProps.getProperty("storeFile"))
                storePassword = signProps.getProperty("storePassword")
                keyAlias = signProps.getProperty("keyAlias")
                keyPassword = signProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }

    // Отдельный APK на архитектуру: телефону — arm64 (без лишних 35 МБ Xray для x86_64), эмулятору — x86_64.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = false
        }
    }

    // Гео-базы из библиотеки Xray не нужны: правила сайтов — в пересылке на C.
    androidResources {
        ignoreAssetsPatterns += listOf("geoip.dat", "geosite.dat", "geoip-only-cn-private.dat")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Xray для VLESS и т.п.: 2dust/AndroidLibXrayLite v26.12.22 (Xray-core 26.12.22), файл в app/libs.
    implementation(files("libs/libv2ray.aar"))
}
