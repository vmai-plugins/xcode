plugins {
    id("vmstudio.android.application")
    id("vmstudio.android.compose")
}

import digital.vmstudio.buildlogic.BuildConfig

android {
    namespace = "digital.vmstudio.xserver"

    defaultConfig {
        applicationId = BuildConfig.XSERVER_APPLICATION_ID
        versionCode = 106
        versionName = "0.22.0"
    }
}

dependencies {
    implementation(libs.androidx.activity.compose)
    implementation(projects.core.common)
    implementation(projects.core.ui)
    implementation(projects.core.security)
    implementation(projects.core.database)
}
