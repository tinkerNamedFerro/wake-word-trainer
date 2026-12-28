plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(libs.serialization.json)
    testImplementation(libs.junit)
}

tasks.test {
    // training tests are CPU heavy
    maxHeapSize = "2g"
    systemProperty("assets", rootProject.file("app/src/main/assets").absolutePath)
}
