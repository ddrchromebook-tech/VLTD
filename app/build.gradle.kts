import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) {
        file.inputStream().use { load(it) }
    }
}

fun signingProp(envName: String, propName: String): String =
    System.getenv(envName)?.trim().takeUnless { it.isNullOrEmpty() }
        ?: keystoreProperties.getProperty(propName)?.trim().takeUnless { it.isNullOrEmpty() }
        ?: keystoreProperties.getProperty(envName)?.trim().orEmpty()

val releaseKeystorePath = signingProp("VLTD_KEYSTORE_PATH", "storeFile")
val releaseKeystorePass = signingProp("VLTD_KEYSTORE_PASS", "storePassword")
val releaseKeyAlias = signingProp("VLTD_KEY_ALIAS", "keyAlias")
val releaseKeyPass = signingProp("VLTD_KEY_PASS", "keyPassword")
val hasReleaseSigning = releaseKeystorePath.isNotEmpty() &&
    rootProject.file(releaseKeystorePath).isFile &&
    releaseKeystorePass.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPass.isNotEmpty()

android {
    namespace = "com.vltd.automation"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.vltd.automation"
        minSdk = 24
        targetSdk = 35
        versionCode = 15
        versionName = "1.3.8"

        // Keep English resources only to avoid bundling 80+ unused Material/AppCompat locales
        resourceConfigurations += listOf("en")
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(releaseKeystorePath)
                storePassword = releaseKeystorePass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
                // Enable V1 alongside V2/V3 so getPackageArchiveInfo() verifies signatures on API 24-27;
                // Android 7+ still verifies V2/V3 first at install time.
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/DEPENDENCIES"
            )
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }

    testOptions {
        unitTests.all {
            it.maxHeapSize = "128m"
            it.jvmArgs("-XX:+UseSerialGC", "-XX:MaxMetaspaceSize=128m")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
