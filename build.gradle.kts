plugins {
    alias(libs.plugins.android.application) apply false
    id("com.chaquo.python") version "16.1.0" apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
