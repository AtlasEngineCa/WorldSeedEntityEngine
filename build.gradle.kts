plugins {
    `java-library`
    `maven-publish`
}

group = "ca.atlasengine"
version = "14.0.4"

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25

    withSourcesJar()
    withJavadocJar()
}

repositories {
    mavenCentral()
    maven("https://reposilite.atlasengine.ca/public")
}

publishing {
    publications.create<MavenPublication>("maven") {
        groupId = "ca.atlasengine"
        artifactId = "wsee"
        version = project.version.toString()

        from(components["java"])

        pom {
            name.set("WorldSeedEntityEngine")
            description.set("Multipart Bedrock entity and animation engine for Minestom.")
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

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.api)
    testRuntimeOnly(libs.junit.engine)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    compileOnlyApi(libs.minestom)
    testImplementation(libs.minestom)

    // Optional integration: auto-detected at runtime when present on the classpath.
    compileOnly("net.worldseed.particleemitter:ParticleEmitter:2.1.0")
    testImplementation("net.worldseed.particleemitter:ParticleEmitter:2.1.0")

    testImplementation(libs.commons.io)
    testImplementation(libs.zt.zip)
    testImplementation(libs.sqlite.jdbc)
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "2g"
    // A Minestom server is static, so classes run side by side only in JVMs of their own.
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 3).coerceIn(1, 5)
    systemProperty("java.awt.headless", "true")
    // The GPU curve-fit budget is wall-clock time; tests deny fits explicitly instead.
    systemProperty("wsee.gpu.fitBudgetMicros", providers.gradleProperty("fitBudgetMicros").getOrElse("0"))
    // Curves are fitted in place, so results do not depend on when another thread is done.
    systemProperty("wsee.gpu.fitThreads", "0")
    // Poses worked out on several threads have to be just as exact; -PposeThreads=4 tests that way.
    systemProperty("wsee.gpu.poseThreads", providers.gradleProperty("poseThreads").getOrElse("1"))
    // Exact-playback tests run without the per-model byte limit; one scenario turns it on.
    systemProperty("wsee.gpu.modelBytesPerSecond", providers.gradleProperty("modelBytesPerSecond").getOrElse("0"))
}

tasks.register<JavaExec>("demoServer") {
    group = "demo"
    description = "Runs the demo server (src/test/java/Main.java) on localhost:25565 for Minecraft 26.4.1"
    mainClass.set("Main")
    classpath = sourceSets["test"].runtimeClasspath
    maxHeapSize = "4g"
    jvmArgs("-XX:+UseZGC", "--enable-native-access=ALL-UNNAMED")
    // The city is 25 chunks across: the film's cameras see all of it.
    systemProperty("minestom.chunk-view-distance", "14")
    systemProperty("wsee.gpu.fitBudgetMicros", "4000")
    systemProperty("wsee.gpu.poseThreads", (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4))
    systemProperty("wsee.gpu.curveCacheSize", "8192")
    // demo.port, demo.packPort, demo.packUrl and demo.stories: ./gradlew demoServer -Ddemo.port=25566
    systemProperties(providers.systemPropertiesPrefixedBy("demo.").get())
}

tasks.register<JavaExec>("benchmark") {
    group = "demo"
    description = "Measures 100 to 2,000 models in each render mode and writes build/benchmark.csv: join localhost:25565"
    mainClass.set("Benchmark")
    classpath = sourceSets["test"].runtimeClasspath
    maxHeapSize = "4g"
    jvmArgs("-XX:+UseZGC", "--enable-native-access=ALL-UNNAMED")
    systemProperty("minestom.chunk-view-distance", "10")
    systemProperty("minestom.entity-view-distance", "8")
    systemProperties(providers.systemPropertiesPrefixedBy("demo.").get())
}

tasks.register<JavaExec>("buildDemoPack") {
    group = "demo"
    description = "Compiles the demo .bbmodel files into src/test/resources (resource pack, models, mappings)"
    mainClass.set("BuildPack")
    // Without the test resources: they are copied to build/ afterwards, with the files this task writes.
    classpath = sourceSets["test"].output.classesDirs + sourceSets["main"].output + configurations.testRuntimeClasspath.get()
    finalizedBy(tasks.processTestResources)
}
tasks.processTestResources { mustRunAfter("buildDemoPack") }

