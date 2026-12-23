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
        versionCode = 20005
        versionName = "2.0.0-beta.5"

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

tasks.withType<Test>().configureEach {
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Koog 按 info 级把工具参数（可能有 API Key、密码）写进日志，slf4j-simple 会把它打到 logcat，绝不能带上。
// Jackson 用了 MethodHandle，要 API 26；我们支持到 24，JSON 一律走 kotlinx-serialization。
configurations.configureEach {
    exclude(group = "org.slf4j", module = "slf4j-simple")
    exclude(group = "ai.koog", module = "serialization-jackson")
    exclude(group = "com.fasterxml.jackson.core")
    exclude(group = "com.fasterxml.jackson.module")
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    implementation("com.squareup.okhttp3:okhttp:5.2.1")
    // AI 助手：Koog 跑 Agent 循环和工具，MCP SDK 连外部工具（版本跟着 Koog 用的走，别单独升）
    implementation("ai.koog:agents-core:1.4.0")
    implementation("io.modelcontextprotocol:kotlin-sdk-client:0.11.1")
    implementation("io.ktor:ktor-client-okhttp:3.3.3")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    compileOnly(project(":xposed-stub"))

    testImplementation("junit:junit:4.13.2")
    // Android 的 org.json 在本地 JVM 单测里是空桩，测 JSON 解析需要真实实现
    testImplementation("org.json:json:20240303")
    // 版本跟着 ktor-client-okhttp 带进来的 OkHttp 走
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.2.1")
    // 用真 SQLite 跑一遍 1.x → 2.0 的数据库迁移（只在单测里用，不进 APK）
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
}
