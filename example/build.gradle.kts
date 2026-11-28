// Demo Shop: a store app whose own sensitive actions are approved inside the app with the
// Touchque Mobile SDK. It talks to the shop backend in backend/server.mjs, which holds the Touchque
// API key (README.md).
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Where the sample connects. Set them with -P, or in ~/.gradle/gradle.properties:
//   ./gradlew :example:installDebug -PdemoShopBackendUrl=http://10.0.2.2:4600     (the emulator, backend on this computer)
//   ./gradlew :example:installDebug -PdemoShopBackendUrl=https://shop.example.com (a backend with https)
// touchqueApiUrl defaults to Touchque's API. A release build accepts only https:// addresses; a debug build
// also plain http:// to this computer (10.0.2.2, localhost, 127.0.0.1).
val touchqueApiUrl = providers.gradleProperty("touchqueApiUrl").getOrElse("https://api.touchque.com")
val demoShopBackendUrl = providers.gradleProperty("demoShopBackendUrl").getOrElse("")

android {
    namespace = "com.example.demoshop"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.demoshop"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "TOUCHQUE_URL", "\"$touchqueApiUrl\"")
        buildConfigField("String", "DEMO_BACKEND", "\"$demoShopBackendUrl\"")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":touchque"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.android)
}
