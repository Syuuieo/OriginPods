import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val releaseProperties = Properties()
rootProject.file("keystore.properties").takeIf { it.isFile }?.reader(Charsets.UTF_8)?.use { releaseProperties.load(it) }

fun releaseSigningValue(key: String, vararg environmentVariables: String): String? =
    environmentVariables.firstNotNullOfOrNull { providers.environmentVariable(it).orNull }
        ?: releaseProperties.getProperty(key)

val releaseStore = releaseSigningValue("storeFile", "ORIGINPODS_KEYSTORE")
val releaseStorePassword = releaseSigningValue("storePassword", "ORIGINPODS_STORE_PASSWORD", "ORIGINPODS_STORE_PASS")
val releaseKeyAlias = releaseSigningValue("keyAlias", "ORIGINPODS_KEY_ALIAS")
val releaseKeyPassword = releaseSigningValue("keyPassword", "ORIGINPODS_KEY_PASSWORD", "ORIGINPODS_KEY_PASS")
val signingValues = listOf(releaseStore, releaseStorePassword, releaseKeyAlias, releaseKeyPassword)
val signingConfigured = signingValues.all { !it.isNullOrBlank() }
check(signingConfigured || signingValues.all { it.isNullOrBlank() }) {
    "Complete all four OriginPods release signing settings."
}

android {
    namespace = "com.originpods.app"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.originpods.app"
        minSdk = 33
        targetSdk = 36
        versionCode = 301
        versionName = "0.3.1"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    androidResources {
        localeFilters += listOf("zh", "zh-rCN", "en")
    }

    if (signingConfigured) {
        signingConfigs.create("release") {
            storeFile = rootProject.file(requireNotNull(releaseStore))
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            isMinifyEnabled = false
        }
        release {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging.resources.excludes += listOf(
        "/META-INF/{AL2.0,LGPL2.1}",
        "/META-INF/*.version",
        "/META-INF/*.kotlin_module",
        "/META-INF/androidx/**",
        "/META-INF/versions/**",
        "/META-INF/version-control-info.textproto",
        "/kotlin/**",
        "/**/*.kotlin_builtins",
        "/DebugProbesKt.bin",
        "/kotlin-tooling-metadata.json",
    )
}

dependencies {
    implementation(project(":integration"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.coui)
    implementation(libs.coui.icons)
    implementation(libs.kotlinx.coroutines.android)
    compileOnly(libs.libxposed.api)
    implementation(libs.libxposed.service)
    testImplementation(libs.junit)
}
