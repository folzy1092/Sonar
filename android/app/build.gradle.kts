plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

fun updatePublicKeys(name: String): String {
    val keys = System.getenv(name).orEmpty().split(',').joinToString(",") { it.trim() }
    require(keys.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "-_," }) {
        "Неверный список открытых ключей обновления: $name"
    }
    return "\"$keys\""
}

android {
    namespace = "com.folzy.sonar"
    // Compose 1.13 требует compileSdk ≥ 37.1; на 37.2 собираем (минорный релиз API — platforms;android-37.2)
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.folzy.sonar"
        testInstrumentationRunner = "com.folzy.sonar.core.importer.ImportRecoveryCheck"
        minSdk = 26
        targetSdk = 37
        // Номер сборки задаёт CI (`SONAR_BUILD`): по нему сервер находит дату выпуска установленной сборки
        buildConfigField("long", "RELEASE_AT", System.currentTimeMillis().toString() + "L")
        buildConfigField("String", "SONAR_UPDATE_CI_PUBLIC_KEYS", updatePublicKeys("SONAR_UPDATE_CI_PUBLIC_KEYS"))
        buildConfigField("String", "SONAR_UPDATE_DECISION_PUBLIC_KEYS", updatePublicKeys("SONAR_UPDATE_DECISION_PUBLIC_KEYS"))
        // Enable only after the access registry/API is deployed. Old/public recovery builds stay usable offline.
        buildConfigField("boolean", "SONAR_INSTALLED_BUILD_GATE", (System.getenv("SONAR_ENFORCE_BUILD_ACCESS") == "1").toString())
        versionCode = System.getenv("SONAR_BUILD")?.toIntOrNull() ?: 1
        versionName = "1.2.0"
    }

    // Подпись release — из окружения CI; без пути к хранилищу release остаётся неподписанным (локально не нужен)
    val keystorePath = System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    if (keystorePath != null) {
        signingConfigs {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystorePath != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("test").kotlin.directories.add("src/sharedTest/kotlin")
        getByName("androidTest").kotlin.directories.add("src/sharedTest/kotlin")
    }

    testOptions {
        // словари для I18nTest лежат в assets приложения — тесты читают их с диска
        unitTests.all {
            it.systemProperty("sonar.assets", file("src/main/assets").absolutePath)
            it.systemProperty("sonar.signingVectors", rootProject.file("../updates/signing-vectors.json").absolutePath)
            it.systemProperty("sonar.flagsVectors", rootProject.file("../updates/flags-vectors.json").absolutePath)
        }
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation("org.bouncycastle:bcprov-jdk15to18:1.83")
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.work.runtime.ktx)

    testImplementation(libs.junit)
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
