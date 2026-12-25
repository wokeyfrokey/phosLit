import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun escapeBuildConfigString(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")

val gitSha = System.getenv("GIT_SHA")
    ?.trim()
    ?.take(7)
    ?.ifEmpty { null }
    ?: "local"

val ciVersionCode = System.getenv("CI_VERSION_CODE")
    ?.trim()
    ?.toIntOrNull()
    ?: 1

val githubOwner = System.getenv("GITHUB_OWNER")?.trim().orEmpty()
val githubRepo = System.getenv("GITHUB_REPO")?.trim()?.ifEmpty { null } ?: "phosLit"
val githubPat = System.getenv("UPDATER_GITHUB_PAT")?.trim().orEmpty()

val keystorePath = System.getenv("KEYSTORE_PATH")?.trim().orEmpty()
val keystorePassword = System.getenv("KEYSTORE_PASSWORD").orEmpty()
val keyAliasValue = System.getenv("KEY_ALIAS").orEmpty()
val keyPasswordValue = System.getenv("KEY_PASSWORD").orEmpty()
val hasReleaseKeystore = keystorePath.isNotEmpty() && File(keystorePath).isFile

android {
    namespace = "com.phoslit.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.phoslit.app"
        minSdk = 31
        targetSdk = 35
        versionCode = ciVersionCode
        versionName = "2.0-$gitSha"

        buildConfigField("String", "GIT_SHA", "\"${escapeBuildConfigString(gitSha)}\"")
        buildConfigField("String", "GITHUB_OWNER", "\"${escapeBuildConfigString(githubOwner)}\"")
        buildConfigField("String", "GITHUB_REPO", "\"${escapeBuildConfigString(githubRepo)}\"")
        buildConfigField("String", "GITHUB_PAT", "\"${escapeBuildConfigString(githubPat)}\"")
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = File(keystorePath)
                storePassword = keystorePassword
                keyAlias = keyAliasValue
                keyPassword = keyPasswordValue
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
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
    testImplementation("junit:junit:4.13.2")
    // Real org.json on the JVM so the .phoslit round-trip audit is meaningful
    // (the stub in android.jar would return defaults for every getter).
    testImplementation("org.json:json:20240303")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
