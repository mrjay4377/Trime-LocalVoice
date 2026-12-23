/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
@file:Suppress("UnstableApiUsage")

plugins {
    id("com.osfans.trime.app-convention")
    id("com.osfans.trime.native-app-convention")
    id("com.osfans.trime.data-checksums")
    id("com.osfans.trime.native-cache-hash")
    id("com.osfans.trime.opencc-data")
    alias(libs.plugins.aboutlibraries)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.ksp)
}

// 版本口径统一：构建脚本传入 -PbuildVersionName=v162 时，文件名 / 关于页 / 系统应用信息
// 都显示 v162（关于页再带 -release 后缀），versionCode 随包号递增，不再出现 3.3.14 干扰。
// 未传参时回退上游 git describe 与旧版版本号，避免影响原版构建。
val buildVersion = project.buildVersionName
val releaseNumber = buildVersion.removePrefix("v").toIntOrNull()

android {
    namespace = "com.osfans.trime"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        // 本地语音分支：独立 applicationId，可与原版 com.osfans.trime 同时安装（共存）。
        // namespace 保持 com.osfans.trime 不变，代码类名/R 类/provider 占位符均自动适配。
        applicationId = "com.osfans.trime.localvoice"
        minSdk = 21
        targetSdk = 37
        versionCode = if (releaseNumber != null) 20270000 + releaseNumber else 20270101
        versionName = releaseNumber?.let { "v$it" } ?: "3.3.14"

        multiDexEnabled = true
        buildConfigField("String", "BUILDER", "\"${project.builder}\"")
        buildConfigField("long", "BUILD_TIMESTAMP", project.buildTimestamp)
        buildConfigField("String", "BUILD_COMMIT_HASH", "\"${project.buildCommitHash}\"")
        buildConfigField("String", "BUILD_GIT_REPO", "\"${project.buildGitRepo}\"")
        buildConfigField("String", "BUILD_VERSION_NAME", "\"$buildVersion\"")
    }

    base {
        // https://www.norio.be/blog/archivesBaseName-removed-from-gradle9.html
        archivesName = "${android.defaultConfig.applicationId}-$buildVersion"
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
        resValues = true
        // 手写推理跨进程 AIDL：生成 IHandwritingInference.Stub / Proxy。
        aidl = true
    }

    buildTypes {
        release {
            // 与 debug 保持一致：本地 AAPT2 对部分第三方 AAR 的 PNG/9-patch 资源编译失败，
            // 关闭 PNG crunching 绕过。否则离线编译 release 会在资源合并阶段直接报错。
            isCrunchPngs = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig =
                project.signKeyFile?.let {
                    signingConfigs.create("release") {
                        storeFile = it
                        storePassword = project.signKeyStorePwd
                        keyAlias = project.signKeyAlias
                        keyPassword = project.signKeyPwd
                    }
                }

            resValue("string", "trime_app_name", "@string/app_name_release")
        }
        debug {
            applicationIdSuffix = ".debug"
            // 本地 AAPT2 对部分第三方 AAR 的 PNG/9-patch 资源编译失败，暂时禁用 PNG crunching 绕过
            isCrunchPngs = false
            // debug 也做代码收缩：删掉未引用的库类能显著减小 dex；
            // proguard-rules.pro 里是 -dontobfuscate，类名保持不变，反射调用不会被改名破坏。
            isMinifyEnabled = true
            // 同步裁掉未被引用 / 已被代码收缩判定无用的资源（release 同样开启）。
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )

            // 应用名统一用正式名称，不再在桌面 / 输入法列表显示「调试 / 除错模式 / (Debug)」字样。
            resValue("string", "trime_app_name", "@string/app_name_release")
        }
        all {
            // remove META-INF/version-control-info.textproto
            @Suppress("UnstableApiUsage")
            vcsInfo.include = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources {
            excludes +=
                setOf(
                    "/META-INF/*.version",
                    "/META-INF/*.kotlin_module", // cannot be excluded actually
                    "/META-INF/androidx/**",
                    "/DebugProbesKt.bin",
                    "/kotlin-tooling-metadata.json",
                )
        }
        jniLibs {
            // 说点啥 v4.6.0 用 useLegacyPackaging 压缩 native 库减包；本分支实测 .so
            // 在默认配置下已经是 deflate 压缩，强开该选项无收益，故保持默认不改运行时行为。
            // Java 层只 System.loadLibrary("sherpa-onnx-jni")，该 so 已静态包含 C API 实现
            // 且 DT_NEEDED 仅为 libonnxruntime.so；c-api / cxx-api 供外部 C/C++ 调用者使用，
            // 输入法用不到，排除后可少打约 2 MiB。
            excludes += setOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
        }
    }
}

aboutLibraries {
    collect {
        configPath.set(file("licenses").takeIf { it.exists() })
        fetchRemoteLicense.set(false)
        fetchRemoteFunding.set(false)
        includePlatform.set(false)
    }
    export {
        excludeFields.set(
            setOf("generated", "developers", "organization", "scm", "funding", "content"),
        )
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    ksp(project(":codegen"))
    // 本地语音输入（Qwen3-ASR 等）：sherpa-onnx 本地推理引擎（Apache-2.0，来自 BiBi-Keyboard）。
    // sherpa-onnx AAR：已替换其中 arm64 的 libonnxruntime.so 为官方 ORT 1.28.0 完整版
    // （原精简 core 缺算子，导致共用时手写推理返回空候选），libsherpa-onnx-jni.so 的
    // 版本需求同步 patch 为 VERS_1.28.0 以匹配新 core。手写模块共用这份 core，
    // APK 内只保留一份 ORT core，省去约 30MB。去 core 的 -noort.aar 保留供回退。
    implementation(files("libs/sherpa-onnx-2.0.1.aar"))
    // 独立手写模块：官方 ORT 1.28.0 的 classes.jar + 原生 JNI 桥，
    // native core 复用 app 侧 AAR 内的官方完整版 libonnxruntime.so，不再自带第二份 core。
    implementation(project(":handwriting"))
    // 离线翻译 Foxlet Translate 0.5.0（Bergamot / Marian + Mozilla 模型，MIT / MPL-2.0）。
    // AAR 声明 minSdk 28，而本分支 minSdk 21，故只取 classes.jar 与 arm64 native 库，
    // 运行时在 API 28+ 才启用（见 OfflineTranslator.isAvailable）。
    implementation(files("libs/foxlet-0.5.0-classes.jar"))
    implementation(libs.kotlinx.coroutines)
    implementation(libs.kotlinx.serialization.json)
    // WebDAV 需要 PROPFIND / MKCOL，Android 内置 HttpURLConnection 不支持这些动词；
    // OkHttp 原生支持任意方法（本地缓存已有 4.12.0，离线可构建）。
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.autofill)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.navigation.fragment)
    implementation(libs.androidx.navigation.ui)
    implementation(libs.androidx.paging.runtime.ktx)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.recyclerview)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    implementation(libs.androidx.viewpager2)
    // 拍照识字（PP-OCRv5）：CameraX 负责取景/拍照，模型首次进入时从远端下载（不入 APK）。
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.flexbox)
    implementation(libs.bravh)
    implementation(libs.timber)
    implementation(libs.xxpermissions)
    implementation(libs.kodein.di)
    implementation(libs.kaml)
    implementation(libs.storageaccess)
    implementation(libs.splitties.bitflags)
    implementation(libs.splitties.systemservices)
    implementation(libs.splitties.views.dsl)
    implementation(libs.splitties.views.dsl.constraintlayout)
    implementation(libs.splitties.views.dsl.coordinatorlayout)
    implementation(libs.splitties.views.dsl.recyclerview)
    implementation(libs.splitties.views.recyclerview)
    implementation(libs.aboutlibraries.core)
    implementation(libs.iconics.core)
    implementation(libs.community.material.typeface) {
        artifact { type = "aar" }
    }

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotest.assertions.core)
    androidTestImplementation(libs.junit)
}

configurations {
    all {
        // remove Baseline Profile Installer or whatever it is...
        exclude(group = "androidx.profileinstaller", module = "profileinstaller")
    }
}
