// Windows host: runs Cocoon's original (translated) bytecode on the real Android
// framework (Robolectric android-all + native graphics runtime) inside a Windows window.
plugins { java; application }
repositories { mavenCentral(); google() }

java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }

val translated = rootProject.layout.buildDirectory.dir("translated")

dependencies {
    implementation("org.robolectric:robolectric:4.18.1") {
        // The app ships its own BouncyCastle; keep a single copy (the app's) in the process.
        exclude(group = "org.bouncycastle")
    }
    implementation("junit:junit:4.13.2")
    // Media codecs (Android's are native libraries): FFmpeg, with its Windows x64 natives.
    val javacpp = "1.5.12"; val ffmpeg = "7.1.1-$javacpp"
    implementation("org.bytedeco:javacpp:$javacpp"); runtimeOnly("org.bytedeco:javacpp:$javacpp:windows-x86_64")
    implementation("org.bytedeco:ffmpeg:$ffmpeg"); runtimeOnly("org.bytedeco:ffmpeg:$ffmpeg:windows-x86_64")
    // Compile-time view of the Android API (runtime uses Robolectric android-all for SDK 36).
    // The Android SDK's android.jar if installed, else Robolectric's android-all (see the root build).
    @Suppress("UNCHECKED_CAST")
    val androidJar = files(rootProject.extra["androidJarFile"] as Provider<File>)
    compileOnly(androidJar)
    runtimeOnly(androidJar) // only for annotation reflection outside the sandbox
    // Original app bytecode (dex -> JVM) and packaged original resources config.
    runtimeOnly(files(translated.map { it.file("app-verified.jar") }))
    runtimeOnly(files(translated.map { it.dir("config") }))
}

application {
    mainClass.set("cocoon.host.Main")
    applicationDefaultJvmArgs = listOf(
        "-Xmx6g",
        "-Drobolectric.graphicsMode=NATIVE",
        "-Drobolectric.pixelCopyRenderMode=hardware",
        "-Drobolectric.logging=stdout",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.io=ALL-UNNAMED",
        "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
    )
}
tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
    // Forward -Pcocoon.xxx=... to the app as system properties.
    systemProperties(providers.gradlePropertiesPrefixedBy("cocoon.").get())
    // -Pcocoon.jfr=file.jfr records a Java Flight Recorder profile of the run.
    providers.gradleProperty("cocoon.jfr").orNull?.let { jvmArgs("-XX:StartFlightRecording=filename=$it,settings=profile") }
}
tasks.register("printRuntimeClasspath") { doLast { println(configurations.runtimeClasspath.get().files.joinToString("\n")) } }

// Robolectric needs androidx.test classes that are only published as AARs; unpack their classes.jar.
val aars = configurations.create("aars") { isTransitive = false }
dependencies {
    aars("androidx.test:monitor:1.8.0@aar")
    aars("androidx.test.espresso:espresso-idling-resource:3.7.0@aar")
}
val unpackAars = tasks.register<Sync>("unpackAars") {
    into(layout.buildDirectory.dir("aar-classes"))
    aars.files.forEach { aar -> from(zipTree(aar)) { include("classes.jar"); rename { aar.nameWithoutExtension + ".jar" } } }
}
dependencies { runtimeOnly(files(layout.buildDirectory.dir("aar-classes").map { d -> d.asFileTree.matching { include("*.jar") } }).builtBy(unpackAars)) }
tasks.register<JavaExec>("mediaCheck") {
    classpath = sourceSets["main"].runtimeClasspath; mainClass.set("cocoon.media.EngineCheck")
    args = (providers.gradleProperty("files").orNull ?: "").split(";").filter { it.isNotEmpty() }
    systemProperties(providers.gradlePropertiesPrefixedBy("cocoon.").get())
}

// Cocoon.bat in the project folder: starts the built app with Java 21, without Gradle.
// Options as -D system properties before the class, e.g. set COCOON_OPTS=-Dcocoon.data=D:\CocoonData
tasks.register("launcher") {
    group = "application"; description = "Writes Cocoon.bat, which runs the app without Gradle"
    dependsOn("classes", "unpackAars", ":fixFrames")
    val java = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }
    val cp = sourceSets["main"].runtimeClasspath
    val jvm = application.applicationDefaultJvmArgs
    val root = rootProject.projectDir
    doLast {
        val args = File(root, "build/launch.args")
        args.parentFile.mkdirs()
        fun q(s: String) = "\"" + s.replace("\\", "\\\\") + "\""
        args.writeText((jvm.map(::q) + listOf("-cp", q(cp.files.joinToString(File.pathSeparator)), "cocoon.host.Main")).joinToString("\n"))
        File(root, "Cocoon.bat").writeText("""
            |@echo off
            |rem Starts Cocoon for Windows (made by gradlew :host:launcher). Settings and data: the data folder here,
            |rem or set COCOON_OPTS=-Dcocoon.data=C:\path before running. Other options: README.md.
            |cd /d "%~dp0"
            |"${java.get().executablePath.asFile.path}" %COCOON_OPTS% @build\launch.args %*
            |""".trimMargin().replace("\n", "\r\n"))
        println("Wrote ${File(root, "Cocoon.bat")}")
    }
}
