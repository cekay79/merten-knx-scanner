plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val previewOnly = providers.gradleProperty("knxPreview").orNull == "true"
if (!previewOnly) apply(plugin = "com.google.gms.google-services")

if (previewOnly) {
    androidComponents.beforeVariants { it.enable = it.buildType == "preview" }
}

android {
    namespace = "de.cekay.mertenknx"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.cekay.mertenknx"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0"

        buildConfigField("String", "GITHUB_REPO", "\"cekay79/merten-knx-scanner\"")
        buildConfigField("String", "OTA_RELEASE_TAG", "\"ota\"")
        buildConfigField("String", "FIRESTORE_DB_ID", "\"merten-knx-scanner-db\"")
        buildConfigField("String", "WEB_CLIENT_ID", "\"468234406239-8nncpv8e0v0afqnltmsg6ktlilabkb27.apps.googleusercontent.com\"")
    }

    val devKeystore = rootProject.file("keystore/cekay-dev.jks")
    signingConfigs {
        if (devKeystore.exists()) {
            create("cekayDev") {
                storeFile = devKeystore
                storePassword = System.getenv("CEKAY_KEYSTORE_PASSWORD") ?: "cekaydev2026"
                keyAlias = System.getenv("CEKAY_KEY_ALIAS") ?: "cekay-dev"
                keyPassword = System.getenv("CEKAY_KEY_PASSWORD") ?: "cekaydev2026"
            }
        }
    }

    buildTypes {
        debug {
            if (devKeystore.exists()) {
                signingConfig = signingConfigs.getByName("cekayDev")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (devKeystore.exists()) {
                signingConfig = signingConfigs.getByName("cekayDev")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        if (previewOnly) {
            create("preview") {
                initWith(getByName("release"))
                applicationIdSuffix = ".preview"
                versionNameSuffix = "-test"
                matchingFallbacks += "release"
                signingConfig = signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.auth)
    implementation(libs.firebase.firestore)
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services.auth)
    implementation(libs.googleid)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
