buildscript {
    if (file("google-services.json").isFile) {
        repositories { google(); mavenCentral() }
        dependencies { classpath("com.google.gms:google-services:4.4.2") }
    }
}
plugins {
    id("com.android.application") version "8.9.2"
    id("org.jetbrains.kotlin.android") version "2.1.21"
}

val firebaseConfigured = file("google-services.json").isFile
if (firebaseConfigured) apply(plugin = "com.google.gms.google-services")

android {
    namespace = "ooo.penguin.remote"
    compileSdk = 35

    defaultConfig {
        applicationId = "ooo.penguin.remote"
        minSdk = 28
        targetSdk = 35
        versionCode = 4
        versionName = "0.1.3"
        manifestPlaceholders["firebaseEnabled"] = firebaseConfigured.toString()
    }

    androidResources {
        localeFilters += listOf("en", "b+zh+Hans")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets.named("main") {
        assets.srcDir(rootProject.file("../ios/PenguinRemote/Resources"))
        java.srcDir(if (firebaseConfigured) "src/firebase/java" else "src/noFirebase/java")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core:1.2.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    implementation("androidx.webkit:webkit:1.12.1")
    if (firebaseConfigured) implementation("com.google.firebase:firebase-messaging:24.1.2")
}

// Execute the dependency-free JVM policy tests without requiring an Android device.
val remotePushPolicyTestClasses = layout.buildDirectory.dir("remote-push-policy-test")
val compileRemotePushPolicyTest = tasks.register<JavaCompile>("compileRemotePushPolicyTest") {
    source(
        "src/main/java/ooo/penguin/remote/RemotePushPolicy.java",
        "src/test/java/ooo/penguin/remote/RemotePushPolicyTest.java",
    )
    classpath = files()
    destinationDirectory.set(remotePushPolicyTestClasses)
    sourceCompatibility = "17"
    targetCompatibility = "17"
}
val testRemotePushPolicy = tasks.register<JavaExec>("testRemotePushPolicy") {
    dependsOn(compileRemotePushPolicyTest)
    classpath = files(remotePushPolicyTestClasses)
    mainClass.set("ooo.penguin.remote.RemotePushPolicyTest")
}
tasks.named("check") { dependsOn(testRemotePushPolicy) }
