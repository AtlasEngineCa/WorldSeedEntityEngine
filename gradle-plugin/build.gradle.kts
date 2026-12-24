plugins {
    `java-gradle-plugin`
    `maven-publish`
}

group = rootProject.group
version = rootProject.version

java {
    withSourcesJar()
    withJavadocJar()
}

// The plugin runs inside the Gradle daemon, which may be older than the Java 25 the library needs.
tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.api)
    testRuntimeOnly(libs.junit.engine)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The GPU pack builder (Python) ships inside the plugin jar. Mojang's extracted shaders never do.
val toolsZip = tasks.register<Zip>("toolsZip") {
    from(rootProject.file("tools")) {
        include("*.py", "requirements.txt", "protocol/*.json", "vanilla-26.4/version.json")
        exclude("test_*.py")
    }
    archiveFileName.set("wsee-tools.zip")
    destinationDirectory.set(layout.buildDirectory.dir("generated/wsee-resources/ca/atlasengine/gradle"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

val pluginProperties = tasks.register<WriteProperties>("pluginProperties") {
    destinationFile.set(layout.buildDirectory.file("generated/wsee-properties/ca/atlasengine/gradle/wsee.properties"))
    property("version", version.toString())
}

sourceSets.main {
    resources.srcDir(files(layout.buildDirectory.dir("generated/wsee-resources")).builtBy(toolsZip))
    resources.srcDir(files(layout.buildDirectory.dir("generated/wsee-properties")).builtBy(pluginProperties))
}

tasks.test {
    useJUnitPlatform()
    // The demo models live in the main project.
    systemProperty("wsee.models", rootProject.file("src/test/resources/bbmodel"))
}

gradlePlugin {
    plugins.create("wsee") {
        id = "ca.atlasengine.wsee"
        implementationClass = "ca.atlasengine.gradle.WSEEPlugin"
        displayName = "WorldSeedEntityEngine"
        description = "Compiles .bbmodel files, builds the GPU resource pack and generates model name constants."
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        if (name == "pluginMaven") artifactId = "wsee-gradle-plugin"
        pom {
            name.set("WorldSeedEntityEngine Gradle plugin")
            description.set("Compiles .bbmodel files, builds the GPU resource pack and generates model name constants.")
            url.set("https://github.com/AtlasEngineCa/WorldSeedEntityEngine")
            licenses {
                license {
                    name.set("Apache-2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0")
                }
            }
            scm {
                url.set("https://github.com/AtlasEngineCa/WorldSeedEntityEngine")
            }
        }
    }
    repositories {
        maven {
            name = "AtlasEngine"
            url = uri("https://reposilite.atlasengine.ca/public")
            credentials(PasswordCredentials::class)
            authentication {
                create<BasicAuthentication>("basic")
            }
        }
    }
}
