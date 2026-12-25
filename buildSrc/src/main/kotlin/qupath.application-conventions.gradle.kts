/**
 * This configures the application extension, used when calling
 * ./gradlew run as well as when building packages.
 */

import org.gradle.kotlin.dsl.extra

plugins {
    application
}

application {
    mainClass = "qupath.QuPath"

    val qupathAppName = gradle.extra["qupath.app.name"] as String

    applicationName = qupathAppName
    applicationDefaultJvmArgs += getDefaultJvmArgs()

    // Workaround for https://bugs.openjdk.org/browse/JDK-8396142
    // TODO: Remove if fixed in JavaFX 28+
    applicationDefaultJvmArgs += "-Dprism.maxTextureSize=8192"

    // Necessary when using ./gradlew run to support style manager to change themes
    applicationDefaultJvmArgs += "--add-opens"
    applicationDefaultJvmArgs += "javafx.graphics/com.sun.javafx.css=ALL-UNNAMED"

    // Necessary when using JavaFX 24+
    // See https://gluonhq.com/products/javafx/openjfx-24-release-notes/
    applicationDefaultJvmArgs += "--enable-native-access"
    applicationDefaultJvmArgs += "javafx.graphics,javafx.media,javafx.web"

    // Necessary when using JavaCPP (for now anyway)
    applicationDefaultJvmArgs += "--enable-native-access"
    applicationDefaultJvmArgs += "ALL-UNNAMED"

    // Necessary when using ./gradlew run to support project metadata autocomplete
    // See https://github.com/controlsfx/controlsfx/issues/1505
    applicationDefaultJvmArgs += "--add-opens"
    applicationDefaultJvmArgs += "javafx.base/com.sun.javafx.event=ALL-UNNAMED"

}

/**
 * Make starting faster by keeping the loaded classes in a file.
 * Java writes this when QuPath closes for the first time, and again whenever the jars or Java itself have changed.
 */
tasks.named<JavaExec>("run") {
    // Only jars are supported, not folders with classes
    classpath = classpath.filter { it.isFile }
    val archive = layout.buildDirectory.file("qupath-classes.jsa")
    val defaultArgs = application.applicationDefaultJvmArgs
    doFirst {
        val file = archive.get().asFile
        file.parentFile.mkdirs()
        // Adding any argument here replaces those of the application, so they need to be given again
        jvmArgs(defaultArgs)
        jvmArgs("-XX:+AutoCreateSharedArchive", "-XX:SharedArchiveFile=$file", "-Xlog:cds=off", "-Xlog:aot=off")
    }
}

fun getDefaultJvmArgs(): List<String> {
    val args = gradle.extra.properties.getOrDefault("qupath.jvm.args", null)
    return when {
        (args is String) -> listOf(args)
        (args is List<*>) -> args.filterIsInstance<String>()
        else -> emptyList()
    }
}