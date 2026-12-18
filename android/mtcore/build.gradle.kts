// Module JVM thuần: tokenizer + decode loop OPUS-MT, dùng chung cho app Android và test.
//
// ORT là `compileOnly`: chỉ cần API lúc biên dịch. Lúc chạy, app Android nhận native từ
// `onnxruntime-android`, còn unit test trên host nhận `onnxruntime` desktop. Nhờ vậy cùng
// một mã nguồn được kiểm chứng thật trên JVM trước khi chạy trên máy.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

// Máy dev chỉ có JDK 21. Không dùng `jvmToolchain(17)` vì Gradle sẽ đòi tải JDK 17
// (toolchain download repositories chưa cấu hình) — thay bằng ghim mức bytecode 17,
// javac sinh class 61 từ JDK 21 nên vẫn khớp `compileOptions` của :app.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

dependencies {
    compileOnly("com.microsoft.onnxruntime:onnxruntime:1.22.0")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.22.0")
    testImplementation("junit:junit:4.13.2")
}

tasks.named<Test>("test") {
    exclude("**/OfflineMtQualityTest*")
}

tasks.register<Test>("offlineMtQuality") {
    group = "verification"
    description = "Required semantic MT gate on bundled models; separate from 30-direction smoke tests."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    include("**/OfflineMtQualityTest*")
    dependsOn(tasks.named("testClasses"))
    outputs.upToDateWhen { false }
}

tasks.withType<Test>().configureEach {
    // Đường dẫn bộ model trên máy dev; có thể ghi đè bằng -Dlv.models=...
    systemProperty("lv.models", System.getProperty("lv.models") ?: "D:/Android/models/opus")
    maxHeapSize = "2g"
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
    }
}
