plugins {
    kotlin("jvm") version "2.3.20"
    application
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("com.github.ajalt.clikt:clikt:5.0.3")
}

kotlin {
    // Compile and run on Temurin 25 (FFM / Panama is final since JDK 22).
    jvmToolchain(25)
}

application {
    mainClass.set("ai.et4.MainKt")
    // Restricted native-access methods (Linker / SymbolLookup) warn without this on
    // JDK 25 and are slated to hard-fail in a future release. Wire it in from day one.
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

val ds4Dir = providers.gradleProperty("ds4Dir").getOrElse("/Users/kashif/code/ai/ds4")

// Build libds4.dylib (links ds4's core objects; the ds4 Makefile stays pristine).
// Runs build-libds4.sh only when the dylib is missing — re-run it manually, or delete
// native/libds4.dylib, after changing ds4. `./run.sh` does the same check.
val buildLibds4 by tasks.registering(Exec::class) {
    workingDir = projectDir
    environment("DS4_DIR", ds4Dir)
    commandLine("./build-libds4.sh")
    onlyIf { !file("native/libds4.dylib").exists() }
}

// The ds4 Metal backend loads its shader sources at runtime from `metal/*.metal`
// relative to the process working directory. Until ET4 bundles those sources, run
// from the ds4 checkout so they resolve. Override with -Pds4Dir=/path/to/ds4.
tasks.named<JavaExec>("run") {
    dependsOn(buildLibds4)
    workingDir = file(ds4Dir)
    standardInput = System.`in` // forward stdin so the interactive chat loop can read turns
    // Forward configured paths as -D system properties; --model / --lib / env still override.
    for (key in listOf("et4.model", "et4.lib")) {
        providers.gradleProperty(key).orNull?.let { systemProperty(key, it) }
    }
}
