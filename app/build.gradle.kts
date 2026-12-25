import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val envProps = Properties().apply {
    val envFile = rootProject.file(".env")
    if (envFile.exists()) {
        envFile.readLines(Charsets.UTF_8).forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isNotEmpty() && !line.startsWith("#") && line.contains("=")) {
                val idx = line.indexOf('=')
                val key = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim().trim('"', '\'')
                setProperty(key, value)
            }
        }
    }
}

fun escapeForBuildConfig(value: String): String {
    return value.replace("\\", "\\\\").replace("\"", "\\\"")
}

android {
    namespace = "com.eightbp.automation"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.eightbp.automation"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        val botToken = escapeForBuildConfig(envProps.getProperty("TELEGRAM_BOT_TOKEN", ""))
        val chatId = escapeForBuildConfig(envProps.getProperty("TELEGRAM_CHAT_ID", ""))
        buildConfigField("String", "TELEGRAM_BOT_TOKEN", "\"$botToken\"")
        buildConfigField("String", "TELEGRAM_CHAT_ID", "\"$chatId\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // Coroutines cho xử lý bất đồng bộ, LAN socket và timeout
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // OpenCV chính thức trên Android (Maven Central)
    implementation("org.opencv:opencv:4.10.0")
}
