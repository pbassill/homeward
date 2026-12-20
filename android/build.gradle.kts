// Declaring the Kotlin plugins here puts Kotlin 2.5.0 on the build classpath ahead of the older
// version that the Android plugin's built-in Kotlin support would otherwise use.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
