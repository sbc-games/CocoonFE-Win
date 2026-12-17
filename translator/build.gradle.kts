// Translator: finishes dex->JVM translation by recomputing verifier stack-map frames.
plugins { java; application }
repositories { mavenCentral() }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }
dependencies {
    implementation("org.ow2.asm:asm:9.9")
    implementation("org.ow2.asm:asm-commons:9.9")
    implementation("org.ow2.asm:asm-util:9.9")
}
application { mainClass.set("cocoon.translate.FrameFixer") }
