plugins {
    id("vmstudio.android.feature")
}

android {
    namespace = "digital.vmstudio.code.feature.editor"
}

dependencies {
    implementation(projects.core.editor)
    implementation(projects.core.ssh)
    implementation(projects.core.sftp)
    implementation(projects.core.git)
    implementation(projects.core.database)
    implementation(libs.androidx.activity.compose)
    implementation(libs.sora.editor)
}
