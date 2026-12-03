plugins {
    `java-library`
    id("com.vanniktech.maven.publish") version "0.34.0"
    id("com.diffplug.spotless") version "6.25.0"
}

group = "com.doublecrawl"
version = "0.1.0" // x-release-please-version

repositories {
    mavenCentral()
}

dependencies {
    api("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.17.2")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2")

    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(11)
    options.encoding = "UTF-8"
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("doublecrawl.version", version.toString())
}

// `./gradlew test -PdependencyFloor` runs the suite against the oldest supported Jackson and OkHttp.
if (providers.gradleProperty("dependencyFloor").isPresent) {
    configurations.testRuntimeClasspath {
        resolutionStrategy.force(
            "com.fasterxml.jackson.core:jackson-core:2.13.5",
            "com.fasterxml.jackson.core:jackson-annotations:2.13.5",
            "com.fasterxml.jackson.core:jackson-databind:2.13.5",
            "com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.13.5",
            "com.squareup.okhttp3:okhttp:4.12.0",
        )
    }
}

tasks.processResources {
    val version = project.version.toString()
    inputs.property("version", version)
    filesMatching("**/version.properties") { expand("version" to version) }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.jar {
    from(listOf("LICENSE", "README.md", "CHANGELOG.md")) { into("META-INF") }
    manifest {
        attributes(
            "Automatic-Module-Name" to "com.doublecrawl",
            "Implementation-Title" to "doublecrawl",
            "Implementation-Version" to project.version,
        )
    }
}

spotless {
    java {
        googleJavaFormat("1.24.0").aosp()
    }
}

mavenPublishing {
    coordinates("com.doublecrawl", "doublecrawl", version.toString())
    publishToMavenCentral()
    // Signing needs the release key, which only the release job has; Maven Central rejects
    // unsigned uploads, so a release without it fails there instead of publishing.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
    pom {
        name.set("DoubleCrawl")
        description.set("Java client for the DoubleCrawl fetch and Billing APIs.")
        url.set("https://github.com/doubledata/doublecrawl-sdk")
        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
            }
        }
        developers {
            developer {
                id.set("doubledata")
                name.set("DoubleData")
                organization.set("DoubleData")
                organizationUrl.set("https://doublecrawl.com")
            }
        }
        scm {
            url.set("https://github.com/doubledata/doublecrawl-sdk")
            connection.set("scm:git:https://github.com/doubledata/doublecrawl-sdk.git")
            developerConnection.set("scm:git:ssh://git@github.com/doubledata/doublecrawl-sdk.git")
        }
    }
}
