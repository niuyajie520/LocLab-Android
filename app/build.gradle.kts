import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.loclab.freelocation"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.loclab.freelocation"
        minSdk = 24
        targetSdk = 35
        versionCode = 20003
        versionName = "2.0.0-beta.3"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // 发布签名放在仓库外：默认读 ~/.loclab/signing.properties（或 LOCLAB_SIGNING_PROPS 指向的文件），
    // 字段 storeFile / storePassword / keyAlias / keyPassword。没有这个文件时 release 退回 debug 签名，
    // 别人 clone 下来也能直接构建。
    val signingProps = Properties()
    val signingFile = file(System.getenv("LOCLAB_SIGNING_PROPS") ?: "${System.getProperty("user.home")}/.loclab/signing.properties")
    if (signingFile.isFile) signingFile.inputStream().use { stream -> signingProps.load(stream) }
    val releaseStore = signingProps.getProperty("storeFile")
    val hasReleaseKey = releaseStore != null && file(releaseStore).isFile

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(releaseStore!!)
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
        getByName("release") {
            signingConfig = if (hasReleaseKey) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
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

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("androidx.fragment:fragment-ktx:1.8.4")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    compileOnly(project(":xposed-stub"))

    testImplementation("junit:junit:4.13.2")
    // Android 的 org.json 在本地 JVM 单测里是空桩，测 JSON 解析需要真实实现
    testImplementation("org.json:json:20240303")
    // 用真 SQLite 跑一遍 1.x → 2.0 的数据库迁移（只在单测里用，不进 APK）
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
}
