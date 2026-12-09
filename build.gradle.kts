plugins {
    kotlin("jvm") version "2.5.0"
}

group = "com.mkmaint"
version = "1.0.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/") {
        name = "papermc"
    }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.+")

    testImplementation("io.papermc.paper:paper-api:26.3.build.+")
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(25)
}

tasks.withType<ProcessResources>().configureEach {
    val props = mapOf(
        "version" to project.version.toString(),
        "kotlinVersion" to kotlin.coreLibrariesVersion,
    )
    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") {
        expand(props)
    }
}

tasks.test {
    useJUnitPlatform()
}

val devSourceSet = sourceSets.create("dev")
configurations.named(devSourceSet.compileOnlyConfigurationName) {
    extendsFrom(configurations.compileOnly.get())
    extendsFrom(configurations.implementation.get())
}

tasks.register<Jar>("devJar") {
    archiveBaseName.set("DevAutoOp")
    archiveVersion.set("")
    from(devSourceSet.output)
}
