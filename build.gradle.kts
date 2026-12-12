plugins {
    kotlin("jvm") version "2.3.0"
    `maven-publish`
}

group = "com.ingreio.forvalte"
version = "0.1.0"
val artifactName = "forvalte"
base { archivesName.set(artifactName) }

repositories { mavenCentral() }

java {
    withSourcesJar()
    withJavadocJar()
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation(kotlin("test"))
}

tasks.test { useJUnitPlatform() }

// The JDK javadoc task skips Kotlin sources.
tasks.named<Jar>("javadocJar") { from("src/main/javadoc") }

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            artifactId = artifactName
            pom {
                name.set("Forvalte")
                description.set("Forvalte billing API client, offline license verification and purchase flow")
                url.set("https://github.com/ingreio/forvalte-kotlin")
                licenses { license { name.set("MIT"); url.set("https://opensource.org/license/mit") } }
                developers {
                    developer {
                        id.set("ingreio")
                        name.set("Ingreio")
                        url.set("https://github.com/ingreio")
                    }
                }
                scm {
                    url.set("https://github.com/ingreio/forvalte-kotlin")
                    connection.set("scm:git:https://github.com/ingreio/forvalte-kotlin.git")
                    developerConnection.set("scm:git:ssh://git@github.com/ingreio/forvalte-kotlin.git")
                }
            }
        }
    }
}

// Stage only release files for detached signing and checksums.
tasks.register<Sync>("stageCentralBundle") {
    val release = "$artifactName-${project.version}"
    into(layout.buildDirectory.dir("central"))
    into("${project.group.toString().replace('.', '/')}/$artifactName/${project.version}") {
        from(tasks.jar, tasks.named("sourcesJar"), tasks.named("javadocJar"))
        from(tasks.named("generatePomFileForMavenPublication")) {
            rename { "$release.pom" }
        }
        from(tasks.named("generateMetadataFileForMavenPublication")) {
            rename { "$release.module" }
        }
    }
}
