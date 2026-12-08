plugins { id("org.jetbrains.kotlin.jvm") }
kotlin { jvmToolchain(17) }
// Plain-JVM tests (no JUnit needed): ./gradlew :protocol:protocolTests
tasks.register<JavaExec>("protocolTests") {
    group = "verification"
    val testCompile = tasks.register<Exec>("compileProtocolTests") {
        commandLine("kotlinc", "src/main/kotlin", "src/test/kotlin", "-d", layout.buildDirectory.file("tests.jar").get().asFile.absolutePath)
    }
    dependsOn(testCompile)
    classpath = files(layout.buildDirectory.file("tests.jar"), configurations.runtimeClasspath)
    mainClass.set("ProtocolTestsKt")
}
