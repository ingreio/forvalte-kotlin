# Forvalte (Kotlin)

Kotlin/JVM client for the Forvalte billing API: purchase flow, offline license verification and the API client.

## Install from Maven Central

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("com.ingreio.forvalte:forvalte:1.1.0")
}
```

## Identify

Call `identify` at signup, login, or during a server backfill to record the customer's stable external ID and optional `name` and `email`. Omitted (`null`) fields preserve stored values; empty strings (`""`) clear them.

```kotlin
val customer = client.identify(name = displayName, email = email)
```
