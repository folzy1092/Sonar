// Корневой скрипт: только версии плагинов (libs.versions.toml), сам код — в :app.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
