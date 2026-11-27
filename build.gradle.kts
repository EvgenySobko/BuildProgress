plugins {
    java
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

group = "dev.buildprogress"
version = "0.3.2"

val studioPath = providers.gradleProperty("studioPath").orElse("/Applications/Android Studio.app")

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        local(studioPath)
        bundledPlugin("com.intellij.gradle")
        bundledPlugin("Git4Idea")
        bundledModule("intellij.platform.vcs.impl")
    }
    compileOnly(fileTree("${studioPath.get()}/Contents/plugins/gradle-plugin/lib") {
        include("gradle-api-*.jar")
    })
    testImplementation("junit:junit:4.13.2")
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

intellijPlatform {
    pluginConfiguration {
        id = "dev.buildprogress"
        name = "Studio Build Progress"
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "262"
            untilBuild = "262.*"
        }
    }
}
