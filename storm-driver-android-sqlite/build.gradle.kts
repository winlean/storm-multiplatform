plugins {
    alias(libs.plugins.android.library)
}

dependencies {
    implementation(projects.stormCore)
        api(projects.stormDriverSqlite)
}

kotlin {
    explicitApi()
}

android {
    namespace = "com.zxhhyj.storm.sqlite.android"
    compileSdk = libs.versions.android.compile.sdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.android.min.sdk.get().toInt()
    }
}
