import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
    id("org.jetbrains.intellij.platform.grammarkit") version "2.20.1"
}

group = "de.podolak.tools.twincat.st"
version = "1.0.0"

kotlin {
    jvmToolchain(25)
}

sourceSets {
    main {
        java.srcDirs("src/main/gen")
    }
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        intellijIdea("2026.3")
        bundledPlugin("com.intellij.modules.jna")
        bundledModule("intellij.platform.buildView")
        testFramework(TestFrameworkType.Platform)
    }

    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
}

intellijPlatform {
    buildSearchableOptions = false
    instrumentCode = false

    pluginConfiguration {
        id = "de.twincat.st.plugin"
        name = "PLC Structured Text Tools"
        version = project.version.toString()

        ideaVersion {
            sinceBuild = "263"
        }
    }

    pluginVerification {
        failureLevel = listOf(
            FailureLevel.COMPATIBILITY_PROBLEMS,
            FailureLevel.INVALID_PLUGIN,
            FailureLevel.MISSING_DEPENDENCIES,
            FailureLevel.INTERNAL_API_USAGES,
            FailureLevel.NOT_DYNAMIC,
            FailureLevel.OVERRIDE_ONLY_API_USAGES,
            FailureLevel.NON_EXTENDABLE_API_USAGES,
        )
        ides {
            val localPlatformPathFile = layout.projectDirectory
                .dir(".intellijPlatform/localPlatformArtifacts")
                .asFile
                .listFiles()
                ?.asSequence()
                ?.filter { it.isDirectory }
                ?.map { it.resolve("platform-path.txt") }
                ?.firstOrNull { it.isFile }
            val localIdeDir = localPlatformPathFile
                ?.readText()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let(::file)
            if (localIdeDir != null && localIdeDir.isDirectory) {
                local(localIdeDir)
            } else {
                recommended()
            }
        }
    }
}

val lexerSourceFile = layout.projectDirectory.file("src/main/grammar/StructuredText.flex")
val parserSourceFile = layout.projectDirectory.file("src/main/grammar/StructuredText.bnf")

tasks {
    processResources {
        from("LICENSE") {
            into("META-INF")
        }
    }

    generateLexer {
        sourceFile.set(lexerSourceFile)
        targetRootOutputDir.set(layout.projectDirectory.dir("src/main/gen"))
        purgeOldFiles.set(true)
        enabled = lexerSourceFile.asFile.exists()
    }

    generateParser {
        sourceFile.set(parserSourceFile)
        targetRootOutputDir.set(layout.projectDirectory.dir("src/main/gen"))
        pathToParser.set("de/podolak/tools/twincat/st/parser/StructuredTextParser.java")
        pathToPsiRoot.set("de/podolak/tools/twincat/st/psi")
        purgeOldFiles.set(true)
        enabled = parserSourceFile.asFile.exists()
    }

    compileKotlin {
        dependsOn(generateLexer, generateParser)
    }

    compileJava {
        dependsOn(generateLexer, generateParser)
    }

    test {
        useJUnitPlatform()
    }
}
