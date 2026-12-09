plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    application
    `java-library`
    `maven-publish`
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    api(project(":sonic-core"))
    api("com.sidpatchy.sparrow:opensubsonic:0.1.0-SNAPSHOT")
    implementation("org.xerial:sqlite-jdbc:3.54.1.0")
    testImplementation(kotlin("test-junit"))
    testImplementation("io.ktor:ktor-client-mock:3.5.0")
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

application {
    mainClass.set("com.sidpatchy.sparrow.sonic.standalone.MainKt")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
    applicationName = "sparrow-sonic"
}

publishing {
    publications {
        create<MavenPublication>("standalone") {
            from(components["java"])
        }
    }
}
