plugins {
    alias(libs.plugins.android.library)
}

dependencies {
    implementation(projects.stormCore)
    implementation(projects.stormDriverAndroidxSqlite)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(projects.stormDriverAndroidSqlite)
    testImplementation(projects.stormPluginEntity)
    testImplementation(libs.androidx.sqlite.framework)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    androidTestImplementation(projects.stormDriverAndroidSqlite)
    androidTestImplementation(projects.stormPluginEntity)
    androidTestImplementation(libs.androidx.sqlite.framework)
    androidTestImplementation(libs.kotlin.test.junit)
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}

android {
    namespace = "com.zxhhyj.storm.tests.android"
    compileSdk = libs.versions.android.compile.sdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.android.min.sdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}