// Top-level build file for the ncm-converter Android backend + Compose app.
// Libraries live in :backend (android/backend); the Compose front end lives in :app (android/app).
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.chaquopy) apply false
}
