// Desktop harness for splat work: the app's pure-Kotlin code (splat/, export/, geo/, measure/) on the JVM.
// `gradle -q test` runs those unit tests; `gradle -q run --args="<scan dir>"` writes init.ply (MakeInit.kt).
plugins {
    kotlin("jvm") version "2.2.10"
    application
}
// The plugin portal mirrors Maven Central; Maven Central itself often rate-limits the cloud container.
repositories { maven("https://plugins.gradle.org/m2/"); mavenCentral() }
dependencies { testImplementation("junit:junit:4.13.2") }
val app = "../../app/src"
val pkgs = listOf("measure", "geo", "export", "splat")
sourceSets {
    main {
        kotlin.srcDirs(pkgs.map { "$app/main/java/com/signmapper/app/$it" } + ".")
        // splat/ also holds Android code (worker, UI, GL view); only the pure parts build here.
        kotlin.exclude("**/SplatJobs.kt", "**/SplatWorker.kt", "**/SplatUi.kt", "**/SplatNative.kt", "**/SplatView.kt")
    }
    test { kotlin.srcDirs(pkgs.map { "$app/test/java/com/signmapper/app/$it" }) }
}
kotlin { jvmToolchain(21) }
application { mainClass.set("MakeInitKt") }
