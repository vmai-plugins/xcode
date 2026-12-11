plugins {
    id("vmstudio.android.feature")
}

android {
    namespace = "digital.vmstudio.code.feature.ai"
}

dependencies {
    implementation(projects.core.ai)
    implementation(projects.core.connectors)
    implementation(projects.core.database)
    implementation(projects.core.git)
    implementation(projects.core.network)
    implementation(projects.core.security)
    implementation(projects.core.ssh)
    implementation(projects.core.sftp)
    implementation(projects.core.project)
    implementation(projects.core.update)
    implementation(projects.core.voice)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.documentfile)
}
