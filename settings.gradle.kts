rootProject.name = "cocoon-win-port"
include("host", "translator")
// Optional tool for reading the decompiled app (not needed to build or run).
if (file("deobf").isDirectory) include("deobf")
