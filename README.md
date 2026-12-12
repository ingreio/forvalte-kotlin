# Forvalte (Kotlin)

Kotlin/JVM client for the Forvalte billing API: purchase flow, offline license verification and the API client.

## Install

```kotlin
repositories { maven("https://jitpack.io") }

dependencies {
    implementation("com.github.ingreio:forvalte-kotlin:v0.1.0")
}
```

Registry publish pending: Maven Central `io.ingreio.forvalte:forvalte:0.1.0`.

To use a local Maven repository while JitPack builds the tag, run the following commands with JDK 17 or 21.

```sh
git clone --branch v0.1.0 https://github.com/ingreio/forvalte-kotlin
cd forvalte-kotlin
./gradlew publishToMavenLocal
```

Add `mavenLocal()` to your repositories and use `implementation("io.ingreio.forvalte:forvalte:0.1.0")`.
