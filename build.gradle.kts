plugins {
    kotlin("jvm") version "2.3.0"
    `maven-publish`
}

group = "io.ingreio.forvalte"
version = "0.1.0"

repositories { mavenCentral() }

java {
    withSourcesJar()
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation(kotlin("test"))
}

tasks.test { useJUnitPlatform() }

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            artifactId = "forvalte"
            pom {
                name.set("Forvalte")
                description.set("Forvalte billing API client, offline license verification and purchase flow")
                url.set("https://github.com/ingreio/forvalte-kotlin")
                licenses { license { name.set("MIT"); url.set("https://opensource.org/license/mit") } }
                scm { url.set("https://github.com/ingreio/forvalte-kotlin") }
            }
        }
    }
}
