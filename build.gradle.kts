// Root: tooling that translates the original Cocoon APK into JVM inputs.
//   apk --cocoon-tools extract-apk--> dex + assets + resources.ap_ (+ decoded manifest)
//   dex --baksmali--> smali --cocoon-tools fix-ctors--> smali --smali--> dex --dex2jar--> jar
//   jars --cocoon-tools package-inputs--> app.jar --translator (frames, interface refs, paths)--> app-verified.jar
// Input: -Pcocoon.apk=<path to the original .apk>  (an unpacked folder works only if nothing was lost)
plugins { base }
repositories { mavenCentral(); google() }

val dex2jar = configurations.create("dex2jar")
val smaliTools = configurations.create("smaliTools")
val jadxTools = configurations.create("jadxTools") {
    // jadx-cli is published plain and as a "-all" jar (which lacks jadx-core); use the plain one.
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    }
}
val androidAll = configurations.create("androidAll") { isTransitive = false }
dependencies {
    dex2jar("de.femtopedia.dex2jar:dex-tools:2.4.39")
    smaliTools("com.android.tools.smali:smali-baksmali:3.0.10")
    smaliTools("com.android.tools.smali:smali:3.0.10")
    jadxTools("io.github.skylot:jadx-cli:1.5.6")
    // The Android framework (API 36) that Robolectric runs; stands in for the SDK's android.jar.
    androidAll("org.robolectric:android-all:16-robolectric-13921718")
}

// Input: -Pcocoon.apk=<path to the original .apk>. It is never part of this project.
val apkProp = providers.gradleProperty("cocoon.apk").orNull
val apkInput = file(apkProp ?: "cocoon.apk")
// jadx (manifest decoding): from Maven, or -Pcocoon.jadx=<a jadx-all jar>.
val jadxClasspath: FileCollection = providers.gradleProperty("cocoon.jadx").orNull?.let { files(it) } ?: jadxTools
// Android API jar: -Pcocoon.androidJar, else the Android SDK's if installed, else Robolectric's android-all from Maven.
val sdkAndroidJar = System.getenv("LOCALAPPDATA")?.let { file("$it/Android/Sdk/platforms/android-37.0/android.jar") }
val androidJarFile: Provider<File> = providers.gradleProperty("cocoon.androidJar").map { file(it) }
    .orElse(provider { if (sdkAndroidJar?.isFile == true) sdkAndroidJar else androidAll.singleFile })
extra["androidJarFile"] = androidJarFile

// cocoon-tools.exe (tools/rust, Rust): the build's own helper steps. Rebuilt here when Rust is
// installed; otherwise the copy in tools/bin is used (the shareable zip ships one), so building
// Cocoon does not need Rust.
val toolsExe = file("tools/bin/cocoon-tools.exe")
val rustDir = file("tools/rust")
val cargoHome = File(System.getenv("CARGO_HOME") ?: (System.getProperty("user.home") + "/.cargo"))
val cargoExe: File? = (listOf(File(cargoHome, "bin/cargo.exe")) +
    (System.getenv("PATH") ?: "").split(File.pathSeparator).map { File(it, "cargo.exe") }).firstOrNull { it.isFile }
val cocoonTools = tasks.register("cocoonTools") {
    group = "translate"
    inputs.dir(rustDir.resolve("src")); inputs.files(rustDir.resolve("Cargo.toml"), rustDir.resolve("Cargo.lock"))
    outputs.file(toolsExe)
    onlyIf("Rust (cargo) is installed") { cargoExe != null }
    doLast {
        val target = layout.buildDirectory.dir("cargo").get().asFile
        // The exe records source file paths (for error messages): replace this PC's folders in them.
        val flags = listOf("--remap-path-prefix=${cargoHome.absolutePath}=cargo", "--remap-path-prefix=${rustDir.absolutePath}=cocoon-tools")
        // Rust's usual Windows toolchain links with Visual Studio's C++ tools; its GNU toolchain
        // (rustup toolchain install stable-x86_64-pc-windows-gnu) brings its own linker.
        var errors = ""
        val ok = listOf(listOf(), listOf("+stable-x86_64-pc-windows-gnu")).any { toolchain ->
            val run = providers.exec {
                commandLine(listOf(cargoExe!!.path) + toolchain + listOf("build", "--release", "--locked"))
                workingDir(rustDir); isIgnoreExitValue = true
                environment("CARGO_TARGET_DIR", target.path); environment("CARGO_ENCODED_RUSTFLAGS", flags.joinToString("\u001f"))
            }
            (run.result.get().exitValue == 0).also { if (!it) errors += run.standardError.asText.get().lines().takeLast(6).joinToString("\n") + "\n" }
        }
        if (ok) {
            File(target, "release/cocoon-tools.exe").copyTo(toolsExe, overwrite = true)
        } else if (toolsExe.isFile) {
            logger.warn("cocoon-tools could not be rebuilt with Rust; using the included tools/bin/cocoon-tools.exe.\n$errors")
        } else {
            throw GradleException("cocoon-tools could not be built:\n$errors")
        }
    }
}
val tr = layout.buildDirectory.dir("translated")
val dexNames = listOf("classes") + (2..6).map { "classes$it" }

val extractApk = tasks.register<Exec>("extractApk") {
    group = "translate"
    dependsOn(cocoonTools)
    doFirst {
        check(apkInput.exists()) { "No APK: pass -Pcocoon.apk=C:\\path\\to\\cocoon.apk (looked for ${apkInput.path})" }
        check(toolsExe.isFile) { "tools/bin/cocoon-tools.exe is missing: install Rust (https://rustup.rs) so the build can make it" }
    }
    inputs.files(apkInput); inputs.file(toolsExe)
    outputs.dir(tr.map { it.dir("apk") })
    commandLine(toolsExe.path, "extract-apk", apkInput.path, tr.get().dir("apk").asFile.path)
}
// Robolectric reads the manifest as text XML; decode the binary one (resources stay binary).
val decodeManifest = tasks.register<JavaExec>("decodeManifest") {
    group = "translate"; dependsOn(extractApk)
    inputs.file(tr.map { it.file("apk/resources.ap_") }); outputs.dir(tr.map { it.dir("manifest") })
    classpath = jadxClasspath; mainClass.set("jadx.cli.JadxCLI"); maxHeapSize = "2g"
    argumentProviders.add(CommandLineArgumentProvider {
        listOf("-s", "--log-level", "ERROR", "-d", tr.get().dir("manifest").asFile.path, tr.get().file("apk/resources.ap_").asFile.path)
    })
}

val disasm = dexNames.map { name ->
    tasks.register<JavaExec>("baksmali_$name") {
        group = "translate"; dependsOn(extractApk)
        val input = tr.get().file("apk/dex/$name.dex").asFile; val out = tr.map { it.dir("smali/$name") }
        inputs.file(input); outputs.dir(out)
        classpath = smaliTools; mainClass.set("com.android.tools.smali.baksmali.Main"); maxHeapSize = "4g"
        argumentProviders.add(CommandLineArgumentProvider {
            listOf("d", "--api", "36", "-o", out.get().asFile.path, input.path)
        })
    }
}
val fixCtors = tasks.register<Exec>("fixCtorShortcuts") {
    group = "translate"; dependsOn(disasm, cocoonTools)
    inputs.dir(tr.map { it.dir("smali") }); inputs.file(toolsExe)
    outputs.dir(tr.map { it.dir("smali-fixed") })
    commandLine(toolsExe.path, "fix-ctors", tr.get().dir("smali").asFile.path, tr.get().dir("smali-fixed").asFile.path)
}
val asm = dexNames.map { name ->
    tasks.register<JavaExec>("smali_$name") {
        group = "translate"; dependsOn(fixCtors)
        val src = tr.map { it.dir("smali-fixed/$name") }; val out = tr.map { it.file("dex/$name.dex") }
        inputs.dir(src); outputs.file(out)
        classpath = smaliTools; mainClass.set("com.android.tools.smali.smali.Main"); maxHeapSize = "6g"
        doFirst { out.get().asFile.parentFile.mkdirs() }
        argumentProviders.add(CommandLineArgumentProvider {
            listOf("a", "--api", "35", "-o", out.get().asFile.path, src.get().asFile.path)
        })
    }
}
val perDex = dexNames.mapIndexed { i, name ->
    tasks.register<JavaExec>("dex2jar_$name") {
        group = "translate"; dependsOn(asm[i])
        val input = tr.map { it.file("dex/$name.dex") }; val output = tr.map { it.file("jars/$name.jar") }
        inputs.file(input); outputs.file(output)
        classpath = dex2jar; mainClass.set("com.googlecode.dex2jar.tools.Dex2jarCmd"); maxHeapSize = "6g"
        doFirst { output.get().asFile.parentFile.mkdirs() }
        argumentProviders.add(CommandLineArgumentProvider {
            listOf("--force", "-o", output.get().asFile.path, input.get().asFile.path)
        })
    }
}
tasks.register("disassemble") { group = "translate"; dependsOn(disasm) }
tasks.register("translateDex") { group = "translate"; dependsOn(perDex) }

val packageInputs = tasks.register<Exec>("packageInputs") {
    group = "translate"; dependsOn("translateDex", decodeManifest, cocoonTools)
    inputs.dir(tr.map { it.dir("jars") }); inputs.file(toolsExe)
    outputs.file(tr.map { it.file("app.jar") }); outputs.dir(tr.map { it.dir("config") })
    commandLine(toolsExe.path, "package-inputs", tr.get().asFile.path)
}
val fixFrames = tasks.register("fixFrames") {
    group = "translate"; dependsOn(packageInputs, ":translator:installDist")
    inputs.file(tr.map { it.file("app.jar") }); inputs.dir("translator/src")
    outputs.file(tr.map { it.file("app-verified.jar") })
    doLast {
        val t = tr.get().asFile
        val launcher = file("translator/build/install/translator/bin/translator.bat")
        val p = ProcessBuilder(launcher.path, File(t, "app.jar").path, File(t, "app-verified.jar").path,
            androidJarFile.get().path,
            File(t, "frame-failures.txt").path).inheritIO().start()
        check(p.waitFor() == 0) { "frame recomputation failed" }
    }
}
tasks.register("translate") { group = "translate"; description = "APK -> verified JVM jar + resources"; dependsOn(fixFrames) }
