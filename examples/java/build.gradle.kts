plugins {
    application
    id("com.diffplug.spotless") version "6.25.0"
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("com.doublecrawl:doublecrawl:0.1.0")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(11)
    options.encoding = "UTF-8"
}

application {
    mainClass.set("Check")
}

spotless {
    java {
        googleJavaFormat("1.24.0").aosp()
    }
}
