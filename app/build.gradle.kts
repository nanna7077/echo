plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nannan.echo"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nannan.echo"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("ECHO_KEYSTORE_PATH")
                ?: "${System.getProperty("user.home")}/.android/echo-release.jks"
            val ks = file(ksPath)
            val sp = System.getenv("ECHO_STORE_PASSWORD")
                ?: (project.findProperty("ECHO_STORE_PASSWORD") as String?)
            val ka = System.getenv("ECHO_KEY_ALIAS")
                ?: (project.findProperty("ECHO_KEY_ALIAS") as String?)
            val kp = System.getenv("ECHO_KEY_PASSWORD")
                ?: (project.findProperty("ECHO_KEY_PASSWORD") as String?)
            if (ks.exists() && sp != null && ka != null && kp != null) {
                storeFile = ks
                storePassword = sp
                keyAlias = ka
                keyPassword = kp
            }
        }
    }

    buildTypes {
        release {
            val relSigning = signingConfigs.getByName("release")
            if (relSigning.storeFile != null) {
                signingConfig = relSigning
            }
            isMinifyEnabled = true
            isShrinkResources = true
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

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("io.github.jaredmdobson:concentus:1.0.2")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    testImplementation("junit:junit:4.13.2")
}
