import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        // Stops JDK 21 calls that Android does not have from compiling here.
        freeCompilerArgs.add("-Xjdk-release=17")
        allWarningsAsErrors = true
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}

val sharedVectors = rootProject.layout.projectDirectory.file("../testdata/vectors.json")

tasks.test {
    useJUnit()
    systemProperty("homeward.vectors", sharedVectors.asFile.absolutePath)
    // Not declared optional on purpose: without the shared vectors these tests must fail, not skip.
    inputs.files(sharedVectors).withPropertyName("sharedVectors").withPathSensitivity(PathSensitivity.NONE)
}
