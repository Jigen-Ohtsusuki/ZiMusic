plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.zemer.cipher"
    compileSdk = 37

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }
}

dependencies {
    implementation(libs.kotlin.coroutines)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.client.okhttp)
    implementation("androidx.collection:collection-ktx:1.5.0")
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("com.jakewharton.timber:timber:5.0.1")
}

kotlin {
    jvmToolchain(libs.versions.jvm.get().toInt())
}
