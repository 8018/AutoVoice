import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.artifacts.FileCollectionDependency
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.LibraryAndroidComponentsExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.compose.compiler) apply false
}


// App-level tests exercise the real module classes through both channel assemblies.
fun JacocoReport.includeChannelIntegrationTests(module: String) {
    val owner = project(module)
    for (channel in listOf("IflytekDebug", "OpenDebug")) {
        val testTask = "test${channel}UnitTest"
        val coverageDir = channel.replaceFirstChar { it.lowercase() } + "UnitTest"
        dependsOn("$module:$testTask")
        executionData.from(owner.layout.buildDirectory.file(
            "outputs/unit_test_code_coverage/$coverageDir/$testTask.exec",
        ))
    }
}

subprojects {
    pluginManager.withPlugin("java") {
        apply(plugin = "jacoco")

        tasks.withType<Test>().configureEach {
            finalizedBy(tasks.named("jacocoTestReport"))
        }
        tasks.named<JacocoReport>("jacocoTestReport") {
            dependsOn(tasks.withType<Test>())
            if (project.path in setOf(":engine", ":common")) {
                includeChannelIntegrationTests(":app")
                includeChannelIntegrationTests(":engine:android")
            }
            reports {
                xml.required.set(true)
                html.required.set(true)
            }
        }
    }
}

fun Project.configureAndroidUnitTestCoverage(variant: String = "debug") {
    val variantTask = variant.replaceFirstChar { it.uppercase() }
    apply(plugin = "jacoco")
    extensions.configure<JacocoPluginExtension> {
        toolVersion = "0.8.12"
    }

    tasks.register<JacocoReport>("jacoco${variantTask}UnitTestReport") {
        group = "verification"
        description = "Generates JaCoCo coverage for the debug JVM unit tests."
        dependsOn("test${variantTask}UnitTest")

        reports {
            xml.required.set(true)
            html.required.set(true)
        }

        val generatedClasses = listOf(
            "**/R.class",
            "**/R$*.class",
            "**/BuildConfig.*",
            "**/Manifest*.*",
            "**/*Test*.*",
            "android/**/*.*",
        )
        classDirectories.setFrom(
            files(
                fileTree(layout.buildDirectory.dir("tmp/kotlin-classes/$variant")) {
                    exclude(generatedClasses)
                },
                fileTree(layout.buildDirectory.dir("intermediates/javac/$variant/compile${variantTask}JavaWithJavac/classes")) {
                    exclude(generatedClasses)
                },
            ),
        )
        sourceDirectories.setFrom(files("src/main/kotlin", "src/main/java", "src/${variant.removeSuffix("Debug")}/kotlin"))
        executionData.setFrom(
            fileTree(layout.buildDirectory) {
                include(
                    "jacoco/test${variantTask}UnitTest.exec",
                    "outputs/unit_test_code_coverage/${variant}UnitTest/test${variantTask}UnitTest.exec",
                )
            },
        )
        if (project.name == "audio-frontend" && variant == "debug") {
            // Legacy VadSegmenter tests exercise the same public frontend classes.
            val legacy = project(":engine:audio-frontend-legacy")
            dependsOn(":engine:audio-frontend-legacy:testDebugUnitTest")
            executionData.from(legacy.layout.buildDirectory.file(
                "outputs/unit_test_code_coverage/debugUnitTest/testDebugUnitTest.exec",
            ))
            // App integration tests exercise the shared recorder through both channel assemblies.
            includeChannelIntegrationTests(":app")
        }
    }
}

subprojects {
    fun configureSpeechChannelCoverage() {
        configureAndroidUnitTestCoverage("iflytekDebug")
        configureAndroidUnitTestCoverage("openDebug")
        tasks.register("jacocoDebugUnitTestReport") {
            group = "verification"
            dependsOn("jacocoIflytekDebugUnitTestReport", "jacocoOpenDebugUnitTestReport")
        }
    }
    pluginManager.withPlugin("com.android.application") { configureSpeechChannelCoverage() }
    pluginManager.withPlugin("com.android.library") {
        if (path in setOf(":engine:channels", ":engine:android", ":engine:adapter-iflytek", ":tts:android")) configureSpeechChannelCoverage() else configureAndroidUnitTestCoverage()
    }
}

tasks.register("androidUnitTestCoverage") {
    dependsOn(":navigation-domain:jacocoTestReport")
    group = "verification"
    description = "Runs Android JVM unit tests and generates coverage reports for every Android module."
    dependsOn(subprojects.mapNotNull { it.tasks.findByName("jacocoDebugUnitTestReport") })
}

tasks.register("jvmUnitTest") {
    group = "verification"
    description = "Runs unit tests for every pure-JVM module; Android variants are covered by androidUnitTestCoverage."
    dependsOn(subprojects.filter { subproject ->
        subproject.pluginManager.hasPlugin("java") &&
            !subproject.pluginManager.hasPlugin("com.android.application") &&
            !subproject.pluginManager.hasPlugin("com.android.library") &&
            subproject.tasks.findByName("test") != null
    }.map { it.tasks.named("test") })
}

val androidDebugLint = tasks.register("androidDebugLint") {
    group = "verification"
    description = "Runs Android Lint for every Debug variant of every Android module, including both speech flavors."
}

subprojects {
    val target = this
    pluginManager.withPlugin("com.android.application") {
        extensions.configure<ApplicationAndroidComponentsExtension> {
            onVariants { variant ->
                if (!variant.name.endsWith("Debug", ignoreCase = true)) return@onVariants
                val lintTask = "${target.path}:lint${variant.name.replaceFirstChar { it.uppercase() }}"
                androidDebugLint.configure { dependsOn(lintTask) }
            }
        }
    }
    pluginManager.withPlugin("com.android.library") {
        extensions.configure<LibraryAndroidComponentsExtension> {
            onVariants { variant ->
                if (!variant.name.endsWith("Debug", ignoreCase = true)) return@onVariants
                val lintTask = "${target.path}:lint${variant.name.replaceFirstChar { it.uppercase() }}"
                androidDebugLint.configure { dependsOn(lintTask) }
            }
        }
    }
}

/** Guard the actual compile classpaths, including transitive API dependencies. */
tasks.register("verifyEngineBoundary") {
    group = "verification"
    doLast {
        fun projectPaths(owner: String, configuration: String): Set<String> =
            project(owner).configurations.getByName(configuration).incoming.resolutionResult
                .allComponents.mapNotNull { (it.id as? ProjectComponentIdentifier)?.projectPath }.toSet()

        val dmEngineDependencies = projectPaths(":dm", "compileClasspath")
            .filter { it == ":engine" || it.startsWith(":engine:") }.toSet()
        check(dmEngineDependencies == setOf(":engine:api")) {
            "DM must compile against the Engine API only. Found $dmEngineDependencies"
        }
        for (flavor in listOf("iflytek", "open")) {
            val exposedAdapters = projectPaths(":app", "${flavor}DebugCompileClasspath")
                .filter { it == ":engine" || it.startsWith(":engine:") && it !in setOf(":engine:android", ":engine:api") }
            check(exposedAdapters.isEmpty()) { "$flavor exposes Engine adapters to app: $exposedAdapters" }
            val domainDependencies = projectPaths(":engine:android", "${flavor}DebugCompileClasspath")
                .filter { it == ":app" || it == ":dm" || it.startsWith(":business") || it.startsWith(":tts") }
            check(domainDependencies.isEmpty()) { "$flavor Engine runtime imports $domainDependencies" }
        }
    }
}

val verifyNavigationLaunchBoundary by tasks.registering(Test::class) {
    group = "verification"
    description = "Check navigation map launch sites in every production source set."
    val business = project(":business")
    val tests = business.tasks.named<Test>("test").get()
    testClassesDirs = tests.testClassesDirs
    classpath = tests.classpath
    workingDir(business.projectDir)
    binaryResultsDirectory.set(layout.buildDirectory.dir("test-results/$name/binary"))
    reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/$name"))
    reports.html.outputLocation.set(layout.buildDirectory.dir("reports/tests/$name"))
    useJUnitPlatform()
    filter { includeTestsMatching("com.autovoice.voicebusiness.navigation.NavigationLaunchBoundaryTest") }
    for (module in listOf("app", "business", "dm")) {
        inputs.files(fileTree("$module/src") { include("**/*.kt", "**/*.java") })
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
}

tasks.register("verifyBusinessBoundary") {
    group = "verification"
    dependsOn(verifyNavigationLaunchBoundary)
    doLast {
        fun dependenciesOf(module: String) = project(module).configurations.getByName("compileClasspath")
            .incoming.resolutionResult.allComponents.mapNotNull { (it.id as? ProjectComponentIdentifier)?.projectPath }
        val dmBusiness = dependenciesOf(":dm").filter { it == ":business" || it.startsWith(":business:") }
        check(dmBusiness.toSet() == setOf(":business:api")) { "DM business dependencies: $dmBusiness" }
        check(":dm" !in dependenciesOf(":business")) { "Business cannot depend on DM implementation" }
        val domain = ":navigation-domain"
        val allowed = setOf("org.jetbrains.kotlin:kotlin-stdlib", "org.jetbrains:annotations")
        for (name in listOf("compileClasspath", "runtimeClasspath")) {
            val config = project(domain).configurations.getByName(name)
            val graph = config.incoming.resolutionResult
            check(graph.allDependencies.none { it is UnresolvedDependencyResult }) { "Unresolved $domain $name" }
            check(config.allDependencies.none { it is FileCollectionDependency }) { "Local library in $domain $name" }
            val forbidden = graph.allComponents.map { it.id }.filterNot { id ->
                when (id) {
                    is ProjectComponentIdentifier -> id.projectPath == domain
                    is ModuleComponentIdentifier -> "${id.group}:${id.module}" in allowed
                    else -> false
                }
            }
            check(forbidden.isEmpty()) { "Unexpected dependencies in $domain $name: $forbidden" }
        }
    }
}

tasks.register("verifyCommunicationBoundary") {
    group = "verification"
    doLast {
        fun dependencies(module: String) =
            project(module).configurations.getByName("compileClasspath").incoming.resolutionResult.allComponents
        val engine = dependencies(":engine")
        val commonModules = engine.mapNotNull { (it.id as? ProjectComponentIdentifier)?.projectPath }
            .filter { it == ":common" || it.startsWith(":common:") }
        check(commonModules.toSet() == setOf(":common:api")) { "Engine communication dependencies: $commonModules" }
        check(engine.none { it.moduleVersion?.group in setOf("com.squareup.okhttp3", "com.squareup.retrofit2") }) {
            "Engine cannot depend on HTTP or WebSocket implementations"
        }
        for (module in listOf(":common", ":common:api")) {
            val projects = dependencies(module).mapNotNull { (it.id as? ProjectComponentIdentifier)?.projectPath }
            check(projects.all { it in setOf(":voice-core", ":common", ":common:api") }) {
                "Unexpected application dependency in $module: $projects"
            }
        }
    }
}

tasks.register("verifyTtsBoundary") {
    group = "verification"
    doLast {
        val ttsDependencies = project(":dm").configurations.getByName("compileClasspath")
            .incoming.resolutionResult.allComponents.mapNotNull { (it.id as? ProjectComponentIdentifier)?.projectPath }
            .filter { it == ":tts" || it.startsWith(":tts:") }.toSet()
        check(ttsDependencies == setOf(":tts:api")) { "DM TTS dependencies: $ttsDependencies" }
    }
}
