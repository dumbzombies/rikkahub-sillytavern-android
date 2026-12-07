import org.gradle.kotlin.dsl.withType
plugins {
    id("rikkahub.android.library")
}

android {
    namespace = "me.rerere.vscreen"
}

dependencies {
    implementation(libs.androidx.core.ktx)
    testImplementation("junit:junit:4.13.2")
}
