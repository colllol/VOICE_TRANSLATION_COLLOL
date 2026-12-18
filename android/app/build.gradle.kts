plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.livevoice.app"
    compileSdk = 36
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "com.livevoice.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 7
        versionName = "3.0.0-dev6"

        externalNativeBuild {
            cmake {
                // Không bật -fopenmp: NDK không kèm runtime OpenMP.
                arguments += listOf("-DANDROID_STL=c++_shared")
                // Cờ tối ưu được đặt trong cpp/CMakeLists.txt chứ không ở đây:
                // `cFlags` của AGP không đi tới CMAKE_C_FLAGS (CMakeCache ghi rỗng),
                // nên đặt tại đó là cách duy nhất chắc chắn phủ cả C lẫn C++.
                cppFlags += listOf("-O3")
            }
        }
        ndk {
            // Baseline OD: chỉ arm64. armeabi-v7a thêm ở OD-8 sau khi có máy để đo.
            abiFilters += listOf("arm64-v8a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets.getByName("main").assets.srcDir("../../models/pocket-dev6/assets")
    androidResources.noCompress += "onnx"
    // Sherpa 1.13.0's static AAR still bundles a shared ORT for x86. AGP merges
    // it before applying abiFilters. Never pick an arbitrary ORT for arm64.
    packaging.jniLibs.excludes += "lib/x86/**"

    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // WebRTC cho cuoc goi 1-1 audio-only (docs/WEBRTC-DECISION.md §1).
    // io.github.webrtc-sdk:android la ban maintained cua org.webrtc tren Maven Central,
    // BSD-3-Clause; AAR chi dong goi .so arm64 vi defaultConfig.ndk.abiFilters o tren.
    // Trao doi SDP thu cong (khong trickle ICE), TURN chi dung khi P2P that bai.
    implementation("io.github.webrtc-sdk:android:150.7871.10")

    // MT on-device: :mtcore là Kotlin/JVM thuần (tokenizer + decode loop), ORT lấy từ AAR
    // Android. :mtcore khai báo ORT là compileOnly nên không trùng class/native lib.
    // Static ORT avoids colliding with the shared runtime used by :mtcore.
    val pocket = file("../../models/pocket-dev6")
    val sherpa = pocket.resolve("sherpa-onnx-static-link-onnxruntime-1.13.0.aar")
    tasks.named("preBuild").configure {
        doFirst {
            // This directory is packaged wholesale. Reject partial downloads and stray recordings.
            val assets = pocket.resolve("assets")
            val required = setOf(
                "lm_flow.int8.onnx", "lm_main.int8.onnx", "encoder.onnx", "decoder.int8.onnx",
                "text_conditioner.onnx", "vocab.json", "token_scores.json", "LICENSE", "README.md",
                "LICENSE-sherpa.txt", "LICENSE-onnxruntime.txt",
            ).map { "pocket/$it" }.toSet()
            val actual = assets.walkTopDown().filter { it.isFile }
                .map { it.relativeTo(assets).invariantSeparatorsPath }.toSet()
            check(sherpa.isFile && sherpa.length() > 0 && actual == required &&
                required.all { assets.resolve(it).length() > 0 }) {
                "Check models/pocket-dev6/assets for unexpected files, then run python scripts/fetch_personal_voice.py from the repository root."
            }
        }
    }
    implementation(files(sherpa))
    implementation(project(":mtcore"))
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")

    // Quy tắc chọn model ASR là logic thuần (không gọi Android), nên kiểm bằng unit test
    // trên JVM: `./gradlew :app:testDebugUnitTest --tests '*AsrModelsTest'`.
    testImplementation("junit:junit:4.13.2")
    // android.jar dùng khi chạy unit test là bản "stub" — org.json trong đó ném
    // RuntimeException("Stub!"). Kéo org.json thật vào classpath test để kiểm được phần
    // đọc JSON của Summarizer mà không cần thiết bị.
    testImplementation("org.json:json:20240303")
    // SQLite thật cho unit test: SessionRepository chứa toàn bộ SQL của nhật ký hội thoại, và
    // các ràng buộc (UNIQUE, AUTOINCREMENT, LIMIT … OFFSET) chỉ kiểm được bằng engine thật.
    // Chỉ nằm ở classpath test — APK không mang theo driver JDBC này.
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
}

/**
 * Unit test chạy trên JVM của Gradle, mặc định dùng `java.io.tmpdir` — trên máy này là ổ C:,
 * nơi chỉ còn vài trăm MB. `AsrModelsTest` tạo file sparse cỡ 59 MB cho mỗi lần kiểm `resolve()`,
 * nên nó đỏ vì "There is not enough space on the disk" chứ không phải vì logic sai — một test
 * đỏ vì ổ đĩa làm mất giá trị của cả suite.
 *
 * Trỏ tmpdir vào `build/tmp` (cùng ổ với project, và Gradle tự dọn) để suite không phụ thuộc
 * dung lượng còn lại của ổ hệ thống.
 */
tasks.withType<Test>().configureEach {
    val scratch = layout.buildDirectory.dir("tmp/jvm-test").get().asFile
    doFirst { scratch.mkdirs() }
    systemProperty("java.io.tmpdir", scratch.absolutePath)
}