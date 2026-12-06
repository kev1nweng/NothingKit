import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The transition director's core: pure Kotlin on the JVM. It has no Android dependency on its
// classpath, so an `android.*` import does not compile (docs/launcher-director.md §2.1).
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    // What :app compiles for.
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

// The module's current spring math is pure Kotlin too: tests compile the shipped sources as the
// reference the new dynamics must agree with, instead of a transcription that could drift.
val legacyReference by tasks.registering(Sync::class) {
    from(rootProject.file("app/src/main/kotlin")) {
        include("**/xposed/motion/Spring.kt", "**/xposed/util/ReleaseSpring.kt")
    }
    into(layout.buildDirectory.dir("legacy-reference"))
}

kotlin.sourceSets.named("test") {
    kotlin.srcDir(legacyReference)
}

dependencies {
    testImplementation(libs.junit)
}

tasks.test {
    useJUnit()
    systemProperty("nothingkit.director.strict", "true")
    // The expanded transition tables are kept under docs/ for review; -PupdateTables rewrites them.
    systemProperty("nothingkit.director.tables", rootProject.file("docs/launcher-director-tables.txt").path)
    systemProperty("nothingkit.director.updateTables", providers.gradleProperty("updateTables").isPresent.toString())
    inputs.file(rootProject.file("docs/launcher-director-tables.txt")).optional()
    testLogging {
        events("failed")
        showStandardStreams = true
    }
}
