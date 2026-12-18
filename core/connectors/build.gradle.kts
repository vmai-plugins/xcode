plugins {
    id("vmstudio.android.library")
    id("vmstudio.android.hilt")
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "digital.vmstudio.code.core.connectors"
}

dependencies {
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    api(projects.core.common)
    api(projects.core.network)
    implementation(projects.core.database)
    api(projects.core.git)
    implementation(projects.core.security)
    implementation(projects.core.ssh)
    implementation(projects.core.sftp)
    implementation(projects.core.ai)
    api(projects.core.project)
    implementation(libs.androidx.core.ktx)
    api(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
}
