import groovy.json.JsonOutput
import java.util.UUID
import groovy.json.JsonSlurper
import java.util.zip.ZipFile
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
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

        // Platform tests use port doubles. Exercise actual transports in :common and :app only.
        val platform = project(":engine:android")
        for (config in platform.configurations.filter {
            it.isCanBeResolved && (it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath"))
        }) {
            val result = config.incoming.resolutionResult
            val leaks = result.allComponents.map { it.id }.filter { id ->
                id is ProjectComponentIdentifier && id.projectPath == ":common" ||
                    id is ModuleComponentIdentifier && id.group in
                        setOf("com.squareup.okhttp3", "com.squareup.retrofit2", "com.nimbusds")
            }
            check(leaks.isEmpty()) {
                "Engine platform ${config.name} exposes $leaks. Inject :common:api ports from :app."
            }
        }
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
    filter { includeTestsMatching("com.autovoice.business.navigation.NavigationLaunchBoundaryTest") }
    inputs.file("../shared/architecture/module-graph.json")
    val classes = objects.fileCollection()
    for (module in subprojects) {
        // Consume production compiler outputs, not test classes or packaged third-party code.
        val kotlin = module.tasks.withType<KotlinCompile>().matching { !it.name.contains("test", true) }
        val java = module.tasks.withType<JavaCompile>().matching { !it.name.contains("test", true) }
        classes.from(kotlin.map { it.destinationDirectory }, java.map { it.destinationDirectory })
        dependsOn(kotlin, java)
    }
    inputs.files(classes).withPathSensitivity(PathSensitivity.RELATIVE)
    doFirst { systemProperty("navigation.production.classes", classes.asPath) }
    for (module in subprojects.map { it.projectDir.relativeTo(rootDir) }) {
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
            val projects = dependencies(module)
                .mapNotNull { (it.id as? ProjectComponentIdentifier)?.takeIf { id -> id.build.isCurrentBuild }?.projectPath }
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

apply(from = "../shared/architecture/source-ownership.gradle")

val matrixFile = rootProject.file("../shared/architecture/module-graph.json")
check(matrixFile.isFile) { "[ARCH-GUARD-A00] Missing module matrix: ${matrixFile.absolutePath}" }
@Suppress("UNCHECKED_CAST")
val graphJson = JsonSlurper().parse(matrixFile) as Map<String, Any?>
@Suppress("UNCHECKED_CAST")
val androidSection = graphJson["android"] as Map<String, Any?>
@Suppress("UNCHECKED_CAST")
val androidModules = androidSection["modules"] as Map<String, Map<String, Any?>>

// Test.classpath can include detached configurations, files and providers absent from
// the dependency graph. Accept only resolved runtime artifacts and owned compiler outputs.
fun checkTestClasspath(owner: Project, worker: Test) {
    val spec = androidModules.getValue(owner.path)
    val forbidden = spec["forbiddenGroups"] as List<*>
    val projects = spec["allowedCompileProjects"] as List<*>
    val runtime = owner.configurations.getByName("testRuntimeClasspath")
    val allowed = runtime.incoming.artifacts.artifacts.filter { artifact ->
        when (val id = artifact.id.componentIdentifier) {
            is ModuleComponentIdentifier -> id.group !in forbidden
            is ProjectComponentIdentifier -> if (id.build.isCurrentBuild) id.projectPath in projects
                else id.build.buildPath == ":shared" && id.projectPath in (graphJson["sharedConsumers"] as Map<*, *>).keys
            else -> false
        }
    }.map { it.file.canonicalFile }.toMutableSet()
    val build = owner.layout.buildDirectory.get().asFile.canonicalFile.toPath()
    for (source in owner.extensions.getByType<SourceSetContainer>()) {
        val output = source.output
        for (dir in output.classesDirs.files + listOfNotNull(output.resourcesDir)) {
            val path = dir.canonicalFile.toPath()
            if (path.startsWith(build.resolve("classes")) || path.startsWith(build.resolve("resources"))) {
                allowed += path.toFile()
            }
        }
    }
    val extra = worker.classpath.files.filter { it.canonicalFile !in allowed }
    check(extra.isEmpty()) {
        "[ARCH-GUARD-A04] ${owner.path} (${worker.name}) has unapproved Test.classpath entries: $extra. " +
            "Remediation: declare test dependencies on the verified test runtime and use API ports."
    }
}

val transportFreeProjects = androidModules.filterValues { (it["forbiddenGroups"] as? List<*>)?.isNotEmpty() == true }
    .keys.map { project(it) }
for (owner in transportFreeProjects) {
    owner.tasks.withType<Test>().configureEach {
        doFirst { checkTestClasspath(owner, this as Test) }
    }
}
verifyNavigationLaunchBoundary.configure {
    doFirst { checkTestClasspath(project(":business"), this as Test) }
}

val verifyModuleGraph by tasks.registering {
    dependsOn("verifySourceOwnership")
    dependsOn(gradle.includedBuild("shared").task(":verifySharedBoundaries"))
    group = "verification"
    description = "Enforce default-deny Android module dependency matrix declared in shared/architecture/module-graph.json."
    doLast {
        val sharedConsumers = graphJson["sharedConsumers"] as Map<*, *>
        val actualSubprojects = subprojects.map { it.path }.toSet()
        val unregistered = (actualSubprojects - androidModules.keys).sorted()
        check(unregistered.isEmpty()) {
            "[ARCH-GUARD-A01] Unregistered Android subproject(s): $unregistered. " +
                "Remediation: declare each module's layer and allowedCompileProjects in shared/architecture/module-graph.json."
        }
        val stale = (androidModules.keys - actualSubprojects).sorted()
        check(stale.isEmpty()) {
            "[ARCH-GUARD-A02] Stale Android module(s) in shared/architecture/module-graph.json: $stale."
        }

        val scanned = mutableSetOf<Pair<File, Set<String>>>()
        val transportPackages = mapOf("com.squareup.okhttp3" to "okhttp3/",
            "com.squareup.retrofit2" to "retrofit2/", "com.nimbusds" to "com/nimbusds/")
        for ((modulePath, spec) in androidModules) {
            val sub = project(modulePath)
            @Suppress("UNCHECKED_CAST")
            val allowedProjects = (spec["allowedCompileProjects"] as? List<String> ?: emptyList()).toSet()
            @Suppress("UNCHECKED_CAST")
            val forbiddenGroups = (spec["forbiddenGroups"] as? List<String> ?: emptyList()).toSet()
            @Suppress("UNCHECKED_CAST")
            val allowedExternalModules = (spec["allowedExternalModules"] as? List<String>)?.toSet()
            val rejectLocalLibraries = spec["rejectLocalLibraries"] == true ||
                forbiddenGroups.isNotEmpty() || allowedExternalModules != null

            // Transport-free modules enforce the same graph on every JVM source set.
            val transportFree = forbiddenGroups.isNotEmpty()
            val classpaths = sub.configurations.filter { config ->
                val name = config.name
                config.isCanBeResolved && (transportFree || !name.contains("test", ignoreCase = true)) &&
                    (name.endsWith("CompileClasspath", true) || name.endsWith("RuntimeClasspath", true))
            }
            for (suffix in listOf("CompileClasspath", "RuntimeClasspath")) {
                check(classpaths.any { !it.name.contains("test", true) && it.name.endsWith(suffix, true) }) {
                    "[ARCH-GUARD-A03] Missing production $suffix in $modulePath."
                }
            }

            if (transportFree) {
                for (name in listOf("testCompileClasspath", "testRuntimeClasspath")) {
                    check(classpaths.any { it.name == name }) {
                        "[ARCH-GUARD-A03] Missing test classpath $name in $modulePath."
                    }
                }
            }

            for (conf in classpaths) {
                val runtime = conf.name.endsWith("RuntimeClasspath", true)
                if (rejectLocalLibraries) {
                    check(conf.allDependencies.none { it is FileCollectionDependency }) {
                        "[ARCH-GUARD-A04] Local file library dependency is forbidden in $modulePath (${conf.name}). " +
                            "Remediation: use registered API modules and dependencies with module coordinates."
                    }
                }
                val result = conf.incoming.resolutionResult
                check(result.allDependencies.none { it is UnresolvedDependencyResult }) {
                    "[ARCH-GUARD-A05] Unresolved dependency in $modulePath (${conf.name})."
                }
                for (edge in result.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()) {
                    val target = edge.selected.id as? ProjectComponentIdentifier ?: continue
                    if (target.build.isCurrentBuild) continue
                    val owner = edge.from.id as? ProjectComponentIdentifier
                    val consumers = (sharedConsumers[target.projectPath] as? Map<*, *>)?.get("android") as? List<*>
                    check(target.build.buildPath == ":shared" && owner != null && owner.build.isCurrentBuild &&
                        consumers != null && owner.projectPath in consumers) {
                        "[ARCH-GUARD-B04] Forbidden composite edge $edge. Remediation: use the registered shared adapter."
                    }
                }
                val resolvedProjects = result.allComponents
                    .mapNotNull { (it.id as? ProjectComponentIdentifier)?.takeIf { id -> id.build.isCurrentBuild }?.projectPath }
                    .filter { it != modulePath }
                    .toSet()
                // Runtime includes implementation edges of dependencies. Validate every
                // direct edge against its own owner, without exposing adapters to app compilation.
                // Transport-free modules also forbid transitive implementation leaks at runtime.
                val checkedProjects = if (runtime && !transportFree) {
                    result.root.dependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                        .mapNotNull { it.selected.id as? ProjectComponentIdentifier }
                        .filter { it.build.isCurrentBuild }.map { it.projectPath }.toSet() - modulePath
                } else resolvedProjects
                val unexpectedProjects = (checkedProjects - allowedProjects).sorted()
                check(unexpectedProjects.isEmpty()) {
                    "[ARCH-GUARD-A06] Module $modulePath (${conf.name}) depends on forbidden project(s): $unexpectedProjects " +
                        "(allowed: ${allowedProjects.sorted()}). " +
                        "Remediation: depend on the corresponding :*:api contract module and wire implementations in :app."
                }
                if (forbiddenGroups.isNotEmpty()) {
                    val leakedGroups = result.allComponents
                        .mapNotNull { it.id as? ModuleComponentIdentifier }
                        .filter { it.group in forbiddenGroups }
                        .map { "${it.group}:${it.module}" }
                        .sorted()
                        .distinct()
                    check(leakedGroups.isEmpty()) {
                        "[ARCH-GUARD-A07] Module $modulePath (${conf.name}) leaks forbidden external library(ies): $leakedGroups. " +
                            "Remediation: remove direct/transitive implementation dependencies (e.g. :common) and depend on :common:api."
                    }
                }
                if (rejectLocalLibraries) {
                    // ResolutionResult omits file dependencies, including files exported by a project.
                    val external = conf.incoming.artifactView {
                        componentFilter { it !is ProjectComponentIdentifier }
                    }.artifacts.artifacts
                    for (artifact in external) {
                        val file = artifact.file
                        check(artifact.id.componentIdentifier is ModuleComponentIdentifier) {
                            "[ARCH-GUARD-A04] Unidentified artifact $file in $modulePath (${conf.name}). " +
                                "Remediation: remove local libraries from the dependency closure."
                        }
                        if (!scanned.add(file to forbiddenGroups)) continue
                        val prefixes = forbiddenGroups.mapNotNull(transportPackages::get)
                        fun forbidden(path: String) = path.endsWith(".class") &&
                            prefixes.any { path.startsWith(it) || path.contains("/$it") }
                        val leak = if (file.isDirectory) {
                            file.walkTopDown().filter { it.isFile }.map { it.relativeTo(file).invariantSeparatorsPath }
                                .firstOrNull(::forbidden)
                        } else ZipFile(file).use { zip -> zip.entries().asSequence().map { it.name }.firstOrNull(::forbidden) }
                        check(leak == null) {
                            "[ARCH-GUARD-A07] $modulePath (${conf.name}) contains $leak in $file. " +
                                "Remediation: isolate transport implementations in :common."
                        }
                    }
                }
                if (allowedExternalModules != null) {
                    val unexpectedExternal = result.allComponents
                        .mapNotNull { it.id as? ModuleComponentIdentifier }
                        .map { "${it.group}:${it.module}" }
                        .filter { it !in allowedExternalModules }
                        .sorted()
                        .distinct()
                    check(unexpectedExternal.isEmpty()) {
                        "[ARCH-GUARD-A08] Pure module $modulePath (${conf.name}) has unexpected external dependencies: $unexpectedExternal."
                    }
                }
            }
        }
        for (owner in transportFreeProjects) {
            owner.tasks.withType<Test>().forEach { checkTestClasspath(owner, it) }
        }
        checkTestClasspath(project(":business"), verifyNavigationLaunchBoundary.get())
    }
}

val verifyArchitecture by tasks.registering {
    group = "verification"
    description = "Runs all Android module graph and architecture boundary guards."
    dependsOn(
        verifyModuleGraph,
        "verifyEngineBoundary",
        "verifyBusinessBoundary",
        "verifyCommunicationBoundary",
        "verifyTtsBoundary",
    )
}

tasks.matching { it.name == "check" }.configureEach {
    dependsOn(verifyArchitecture)
}
if (tasks.findByName("check") == null) {
    tasks.register("check") {
        group = "verification"
        dependsOn(verifyArchitecture)
    }
}

// A23 uses only compiler destinations from each app variant's production closure.
tasks.register("writeAndroidClassInputs") {
    group = "verification"
    val app = project(":app")
    val shared = gradle.includedBuild("shared")
    val variants = listOf("iflytekDebug", "iflytekRelease", "openDebug", "openRelease")
    val report = layout.buildDirectory.file("reports/architecture/android-class-inputs.json")
    outputs.file(report)
    outputs.upToDateWhen { false } // Issue a fresh manifest even for cached bytecode.
    val commit = providers.exec { commandLine("git", "rev-parse", "HEAD") }.standardOutput.asText
    val buildId = providers.gradleProperty("architectureBuildId").orElse(UUID.randomUUID().toString())

    val collectors = variants.associateWith { variant ->
        val projects = sortedSetOf<String>()
        for (suffix in listOf("CompileClasspath", "RuntimeClasspath")) {
            val graph = app.configurations.getByName(variant + suffix).incoming.resolutionResult
            check(graph.allDependencies.none { it is UnresolvedDependencyResult }) {
                "[ARCH-GUARD-A23] Unresolved dependency in $variant$suffix"
            }
            for (component in graph.allComponents) {
                val id = component.id as? ProjectComponentIdentifier ?: continue
                check(id.build.buildPath in setOf(":", ":shared"))
                projects += if (id.build.buildPath == ":") id.projectPath else ":shared" + id.projectPath
            }
        }
        check(":app" in projects)
        projects.map { module ->
            val outputs = mutableListOf<() -> Map<String, String>?>()
            if (module.startsWith(":shared:")) {
                // The included build is a Java-only build with standard main destinations.
                val sub = module.removePrefix(":shared:")
                dependsOn(shared.task(":$sub:compileJava"))
                outputs.add {
                    mapOf("module" to module, "task" to "$module:compileJava", "sourceSet" to "main",
                        "compiler" to "java", "directory" to shared.projectDir.resolve("$sub/build/classes/java/main").absolutePath)
                }
            } else {
                val owner = project(module)
                val buildType = if (variant.endsWith("Debug")) "debug" else "release"
                val source = listOf(variant, buildType, "main").first {
                    val name = if (it == "main") "compileJava" else "compile${it.replaceFirstChar(Char::uppercase)}JavaWithJavac"
                    name in owner.tasks.names
                }
                val suffix = if (source == "main") "" else source.replaceFirstChar(Char::uppercase)
                fun collect(task: Task, compiler: String, directory: DirectoryProperty) {
                    dependsOn(task)
                    outputs.add {
                        check(task.state.executed && task.state.failure == null) { "[ARCH-GUARD-A23] Missing ${task.path}" }
                        // After the last Java source is removed Gradle may execute compileJava
                        // solely to delete stale outputs, without reporting NO-SOURCE.
                        val removedJava = task is JavaCompile && task.source.isEmpty &&
                            directory.get().asFile.walkTopDown().none { it.extension == "class" }
                        if (task.state.noSource || removedJava) null else mapOf("module" to module, "task" to task.path,
                            "sourceSet" to source, "compiler" to compiler, "directory" to directory.get().asFile.absolutePath)
                    }
                }
                val javaName = if (suffix.isEmpty()) "compileJava" else "compile${suffix}JavaWithJavac"
                val java = owner.tasks.named<JavaCompile>(javaName).get()
                collect(java, "java", java.destinationDirectory)
                val kotlin = owner.tasks.findByName("compile${suffix}Kotlin") as? KotlinCompile
                if (kotlin != null) collect(kotlin, "kotlin", kotlin.destinationDirectory)
            }
            val collect = {
                outputs.mapNotNull { it() }.also { rows ->
                    check(rows.isNotEmpty()) { "[ARCH-GUARD-A23] No production outputs for $variant $module" }
                    for (row in rows) check(File(row.getValue("directory")).walkTopDown().any { it.extension == "class" }) {
                        "[ARCH-GUARD-A23] Empty compiler output $row"
                    }
                }
            }
            collect
        }
    }
    doLast {
        val rows = collectors.mapValues { (_, collect) -> collect.flatMap { it() } }
        val resources = variants.associateWith { variant ->
            val java = app.tasks.named<JavaCompile>("compile${variant.replaceFirstChar(Char::uppercase)}JavaWithJavac").get()
            java.classpath.files.single { it.name == "R.jar" }.absolutePath
        }
        val manifest = mapOf("commit" to commit.get().trim(), "buildId" to buildId.get(),
            "variants" to rows, "resources" to resources)
        report.get().asFile.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(manifest)))
    }
}
