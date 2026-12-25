import java.io.File

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Activate Firebase Cloud Messaging automatically once app/google-services.json is added.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

fun parseEnvFile(file: File, target: MutableMap<String, String>) {
    if (!file.exists()) return
    file.readLines().forEach { rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEach
        val idx = line.indexOf('=')
        if (idx <= 0) return@forEach
        val key = line.substring(0, idx).trim()
        var value = line.substring(idx + 1).trim()
        if ((value.startsWith("\"") && value.endsWith("\"")) ||
            (value.startsWith("'") && value.endsWith("'"))
        ) {
            if (value.length >= 2) value = value.substring(1, value.length - 1)
        }
        target[key] = value
    }
}

fun escapeBuildConfigString(value: String): String {
    return value.replace("\\", "\\\\").replace("\"", "\\\"")
}

val envConfig = mutableMapOf<String, String>()
// Priority: local.properties < .env < OS environment variables
parseEnvFile(rootProject.file("local.properties"), envConfig)
parseEnvFile(rootProject.file(".env"), envConfig)
listOf("API_BASE_URL", "APP_PAYLOAD_KEY_HEX", "APP_KEY_ID", "DEFAULT_DEVICE_ID").forEach { key ->
    System.getenv(key)?.takeIf { it.isNotBlank() }?.let { envConfig[key] = it.trim() }
}

val apiBaseUrl = (envConfig["API_BASE_URL"] ?: "").trimEnd('/')
val appPayloadKeyHex = (envConfig["APP_PAYLOAD_KEY_HEX"] ?: "").trim().lowercase()
val appKeyId = (envConfig["APP_KEY_ID"] ?: "a1").trim()
val defaultDeviceId = (envConfig["DEFAULT_DEVICE_ID"] ?: "pc-01").trim()

android {
    namespace = "com.kovence.powercontrol"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.kovence.powercontrol"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "API_BASE_URL", "\"${escapeBuildConfigString(apiBaseUrl)}\"")
        buildConfigField("String", "APP_PAYLOAD_KEY_HEX", "\"${escapeBuildConfigString(appPayloadKeyHex)}\"")
        buildConfigField("String", "APP_KEY_ID", "\"${escapeBuildConfigString(appKeyId)}\"")
        buildConfigField("String", "DEFAULT_DEVICE_ID", "\"${escapeBuildConfigString(defaultDeviceId)}\"")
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
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.firebase.messaging)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
