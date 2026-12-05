import java.io.RandomAccessFile
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeHostTest
import org.jetbrains.kotlin.gradle.tasks.KotlinNativeLink

plugins {
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.kotlinMultiplatform)
}

compose.resources {
    publicResClass = true
    packageOfResClass = "winflasher.resources"
}

kotlin {
    mingwX64 {
        compilations.all {
            compilerOptions.configure {
                freeCompilerArgs.add("-Xklib-duplicated-unique-name-strategy=allow-first-with-warning")
            }
        }

        binaries.executable {
            entryPoint = "main"
            baseName = "MiuixWinSample"
            linkerOpts("-mwindows")
            freeCompilerArgs = listOf(
                "-Xbinary=gc=cms",
                "-Xbinary=gcSchedulerType=adaptive",
                "-Xklib-duplicated-unique-name-strategy=allow-first-with-warning",
            )
        }
    }

    sourceSets {
        mingwX64Test.dependencies {
            implementation(kotlin("test"))
        }
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation(libs.miuix.ui)
            implementation(libs.miuix.preference)
            implementation(libs.miuix.icons)
            implementation(libs.miuix.blur)
        }
    }
}

val angleDllDir = layout.projectDirectory.dir("libs")
val toolDir = rootProject.layout.projectDirectory.dir("META-INF")
val firmwareDir = rootProject.layout.projectDirectory.dir("firmware-update")
val composeResourceDir = layout.buildDirectory.dir("generated/compose/resourceGenerator/preparedResources/commonMain/composeResources")
val appIconPng = layout.projectDirectory.file("src/commonMain/composeResources/drawable/app_icon.png")
val appIconIco = layout.projectDirectory.file("src/commonMain/composeResources/drawable/app_icon.ico")
val embedExeIconScript = rootProject.layout.projectDirectory.file("tools/embed-exe-icon.py")

val bundledRootFiles = buildSet {
    add("magisk/Magisk-v31.1.apk")
    addAll(listOf("kptools.exe", "msys-2.0.dll", "msys-z.dll", "folkpatch/kpimg", "apatch/kpimg").map { "kernelpatch/$it" })
    val kmis = listOf("android12-5.10", "android13-5.10", "android13-5.15", "android14-5.15",
        "android14-6.1", "android15-6.6", "android16-6.12", "android17-6.18")
    for ((variant, prefix) in mapOf("kernelsu-official" to "lkm-aarch64-", "sukisu-ultra" to "lkm-aarch64-",
        "kernelsu-next" to "aarch64_", "resukisu" to "")) {
        add("kernelsu/$variant/ksuinit-aarch64")
        for (kmi in kmis) add("kernelsu/$variant/$prefix${kmi}_kernelsu.ko")
    }
}
val metaInputs = fileTree(toolDir) { exclude("**/temp.gz") }
fun checkBundledTools(meta: File) {
    val tools = meta.resolve("tools")
    val found = tools.walkTopDown().filter { it.isFile && it.name != "temp.gz" }
        .map { it.relativeTo(tools).invariantSeparatorsPath }.toSet()
    check(found == bundledRootFiles) { "Bundled ROOT manifest mismatch. Missing ${bundledRootFiles - found}, unexpected ${found - bundledRootFiles}" }
    for (file in listOf("magiskboot.exe", "cygwin1.dll") + bundledRootFiles.map { "tools/$it" }) {
        check(meta.resolve(file).length() > 0) { "Missing or empty bundled file: $file" }
    }
}

tasks.withType<KotlinNativeLink>().configureEach {
    inputs.files(metaInputs).withPropertyName("bundledMetaInf").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("bundledRootManifest", bundledRootFiles.sorted())
    outputs.dir(outputFile.map { it.parentFile.resolve("META-INF") })
    doFirst { checkBundledTools(toolDir.asFile) }
    doLast {
        val dllFiles = angleDllDir.asFile.listFiles()?.filter { it.extension.equals("dll", ignoreCase = true) } ?: emptyList()
        val outputDir = outputFile.get().parentFile
        val bundledAdb = outputDir.resolve("META-INF").resolve("adb.exe")
        if (bundledAdb.exists()) {
            runCatching {
                ProcessBuilder(bundledAdb.absolutePath, "kill-server")
                    .directory(outputDir)
                    .start()
                    .waitFor()
                Thread.sleep(300)
            }
        }
        dllFiles.forEach { dll ->
            dll.copyTo(outputDir.resolve(dll.name), overwrite = true)
        }
        delete(outputDir.resolve("META-INF"))
        copy {
            from(metaInputs)
            into(outputDir.resolve("META-INF"))
        }
        checkBundledTools(outputDir.resolve("META-INF"))
        if (firmwareDir.asFile.exists()) {
            delete(outputDir.resolve("firmware-update"))
            copy {
                from(firmwareDir)
                into(outputDir.resolve("firmware-update"))
            }
        }
        val composeOutputDirs = listOf(
            outputDir.resolve("composeResources").resolve("winflasher.resources"),
            outputDir.resolve("bin").resolve("composeResources").resolve("winflasher.resources"),
            outputDir.resolve("META-INF").resolve("composeResources").resolve("winflasher.resources"),
        )
        val preparedComposeResources = composeResourceDir.get().asFile
        if (preparedComposeResources.exists()) {
            composeOutputDirs.forEach { composeOutputDir ->
                delete(composeOutputDir)
                copy {
                    from(preparedComposeResources)
                    into(composeOutputDir)
                }
            }
        }
        outputDir.resolve("bin").mkdirs()
        outputDir.resolve("META-INF").resolve("bin").mkdirs()
        listOf(appIconPng.asFile, appIconIco.asFile)
            .filter { it.exists() }
            .forEach { source ->
                source.copyTo(outputDir.resolve("bin").resolve(source.name), overwrite = true)
                source.copyTo(outputDir.resolve("META-INF").resolve("bin").resolve(source.name), overwrite = true)
            }
        if (appIconIco.asFile.exists() && embedExeIconScript.asFile.exists()) {
            val process = ProcessBuilder(
                "python",
                embedExeIconScript.asFile.absolutePath,
                outputFile.get().absolutePath,
                appIconIco.asFile.absolutePath,
            )
                .inheritIO()
                .start()
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                logger.warn("Failed to embed executable icon (exit code: $exitCode), continuing build without icon embedding")
            }
        }
    }
}

val unitTests = tasks.named<KotlinNativeHostTest>("mingwX64Test") {
    filter.excludeTestsMatching("OfflinePatchSmokeTest.*")
    val temp = layout.buildDirectory.dir("tmp/unit-tests").get().asFile
    environment("TEMP", temp.absolutePath)
    environment("TMP", temp.absolutePath)
    doFirst { temp.mkdirs() }
}

val smokeDir = layout.buildDirectory.dir("offline-patch-smoke").get().asFile
val smokeBoot = rootProject.file(providers.gradleProperty("offlineSmokeBoot").getOrElse("fixtures/offline-patch/boot.img"))
val smokeInit = rootProject.file(providers.gradleProperty("offlineSmokeInitBoot").getOrElse("fixtures/offline-patch/init_boot.img"))
val prepareSmoke = tasks.register("prepareOfflinePatchSmoke") {
    dependsOn("linkDebugTestMingwX64")
    inputs.files(smokeBoot, smokeInit, metaInputs)
    doLast {
        check(smokeBoot.isFile && smokeInit.isFile) { "Supply -PofflineSmokeBoot and -PofflineSmokeInitBoot (stock Android images with AVB footers)" }
        check(listOf(smokeBoot, smokeInit).none { it.canonicalFile.toPath().startsWith(smokeDir.canonicalFile.toPath()) }) { "Source fixture inside smoke output" }
        delete(smokeDir)
        smokeDir.mkdirs()
        val binary = unitTests.get().executable
        copy {
            from(binary.parentFile) { include(binary.name, "*.dll") }
            into(smokeDir)
        }
        copy { from(metaInputs); into(smokeDir.resolve("META-INF")) }
        val fixtures = smokeDir.resolve("fixtures").apply { mkdirs() }
        smokeDir.resolve("firmware-update").mkdirs()
        smokeDir.resolve("temp").mkdirs()
        smokeInit.copyTo(smokeDir.resolve("firmware-update/init_boot.img"))
        val boot = smokeBoot.copyTo(fixtures.resolve("boot.img"))
        // Use the payload length recorded by the stock footer to create the bare fixture.
        RandomAccessFile(boot, "r").use { input ->
            require(input.length() >= 4096)
            input.seek(input.length() - 64)
            require(input.readInt() == 0x41564266 && input.readInt() == 1 && input.readInt() == 0) { "Boot fixture needs an AVB 1.0 footer" }
            val payloadSize = input.readLong()
            require(payloadSize in 4096..(input.length() - 64)) { "Invalid AVB original image size" }
            val bare = boot.copyTo(fixtures.resolve("bare.img"))
            RandomAccessFile(bare, "rw").use { it.setLength(payloadSize) }
        }
    }
}

tasks.register<KotlinNativeHostTest>("offlinePatchSmokeTest") {
    group = "verification"
    description = "Run all offline patchers on stock boot and init_boot fixtures."
    binaryResultsDirectory.set(layout.buildDirectory.dir("test-results/$name/binary"))
    reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/$name"))
    reports.html.outputLocation.set(layout.buildDirectory.dir("reports/tests/$name"))
    dependsOn(prepareSmoke)
    executable(smokeDir.resolve("test.exe"))
    workingDir = smokeDir.absolutePath
    environment("TEMP", smokeDir.resolve("temp").absolutePath)
    environment("TMP", smokeDir.resolve("temp").absolutePath)
    filter.includeTestsMatching("OfflinePatchSmokeTest.*")
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("Real patchers must run on every invocation") { true }
    doLast {
        val leftovers = smokeDir.walkTopDown().filter { it.isFile && (it.name == "temp.gz" || it.extension in setOf("ps1", "log")) }.toList()
        check(leftovers.isEmpty()) { "Unexpected smoke artifacts: $leftovers" }
    }
}
