// Root build file: declares the plugins the modules apply, so every module uses the version of the catalog.

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    // the Android plugin and the Compose compiler plugin share this class loader with the Kotlin plugin (AGP 9 needs that)
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
