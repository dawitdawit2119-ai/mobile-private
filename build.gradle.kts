buildscript {
    repositories {
        maven { url = java.net.URI("file://${rootDir}/repo") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        classpath("com.android.tools.build:gradle:8.12.1")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.2.0")
        classpath("org.jetbrains.kotlin:kotlin-daemon-client:2.2.0")
        classpath("jakarta.xml.bind:jakarta.xml.bind-api:2.3.2")
        classpath("javax.xml.bind:jaxb-api:2.3.1")
        classpath("com.sun.istack:istack-commons-runtime:3.0.8")
        classpath("org.glassfish.jaxb:jaxb-runtime:2.3.2")
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
}