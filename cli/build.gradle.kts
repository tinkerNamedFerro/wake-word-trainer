plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
}

application {
    applicationName = "wwt"
    mainClass.set("wwt.cli.MainKt")
    applicationDefaultJvmArgs = listOf("-Xmx8g")
}
