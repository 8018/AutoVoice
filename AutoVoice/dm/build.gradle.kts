plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin { jvmToolchain(21) }

dependencies {
    api(project(":voice-core"))
    api(project(":engine:api"))
    api(project(":business:api"))
    api(project(":tts:api"))
    api(libs.coroutines.core)
    testImplementation("org.ow2.asm:asm:9.7.1")
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

val mainClasses = sourceSets.main.get().output.classesDirs
tasks.test {
    useJUnitPlatform()
    inputs.files(mainClasses)
    systemProperty("dm.mainClasses", mainClasses.asPath)
}
