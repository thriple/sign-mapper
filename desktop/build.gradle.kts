// Memap Desktop: turns a scan zip exported from the phone into the shared 3D view (HTML), training
// new splats on the computer's GPU. Separate from the Android build; reuses the app's pure-Kotlin code.
plugins {
    kotlin("jvm") version "2.2.10"
    application
}

repositories { mavenCentral() }

dependencies {
    implementation("org.json:json:20240303")
    // Learned feature matching for photo alignment (LearnedMatch.kt): CoreML on the Mac; the CUDA
    // build on Windows (CUDA 13 + cuDNN 9, falls back to the CPU without them).
    val windows = System.getProperty("os.name").startsWith("Windows")
    implementation("com.microsoft.onnxruntime:${if (windows) "onnxruntime_gpu" else "onnxruntime"}:1.32.0")
    testImplementation("junit:junit:4.13.2")
}

kotlin { jvmToolchain(21) }

application {
    mainClass.set("com.signmapper.desktop.MainKt")
    applicationName = "memap-desktop"
}

val app = "../app/src/main"
sourceSets {
    main {
        kotlin.srcDir("$app/java")
        kotlin.include(
            "com/signmapper/desktop/**",
            "com/signmapper/app/geo/**",
            "com/signmapper/app/export/**",
            "com/signmapper/app/measure/**",
            "com/signmapper/app/splat/SplatPack.kt",
            "com/signmapper/app/splat/SplatCloud.kt",
            "com/signmapper/app/splat/SplatInit.kt",
            "com/signmapper/app/splat/ColorMatch.kt",
            "com/signmapper/app/splat/Haze.kt",
        )
        // The page template and splat shaders the phone uses for its shared 3D view.
        resources.srcDir("$app/assets")
        resources.include("viewer/**", "splat/**")
    }
}
