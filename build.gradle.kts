plugins {
    `java-library`
    `maven-publish`
}

group = providers.gradleProperty("maven_group").get()
version = providers.gradleProperty("lib_version").get()

java {
    withSourcesJar()
    withJavadocJar()
}

tasks.withType<JavaCompile> {
    options.release = 17
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.compileJava {
    options.debugOptions.debugLevel = "lines,source"
}

tasks.javadoc {
    isFailOnError = true
    (options as StandardJavadocDocletOptions).apply {
        encoding = "UTF-8"
        charSet = "UTF-8"
        addStringOption("Xdoclint:all", "-quiet")
        addBooleanOption("Werror", true)
    }
}

tasks.jar {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(rootProject.file("LICENSE")) {
        into("META-INF")
    }
    manifest {
        attributes(
            "Automatic-Module-Name" to "pl.skidam.tomledit",
            "Implementation-Title" to project.name,
            "Implementation-Version" to project.version
        )
    }
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("com.google.code.gson:gson:2.11.0")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

tasks.register<JavaExec>("fuzz") {
    jvmArgs("-Xmx1g")
    group = "verification"
    description = "Byte-level mutation and edit-sequence fuzz; -Pseed=N -Piters=N"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "pl.skidam.tomledit.FuzzMain"
    systemProperty("tomledit.seed", project.findProperty("seed") ?: "0")
    systemProperty("tomledit.iters", project.findProperty("iters") ?: "50000")
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            pom {
                name.set("toml-edit")
                description.set("Zero-dependency Java 17 lossless TOML 1.1.0 concrete syntax tree (CST) editor.")
                url.set("https://github.com/Skidamek/toml-edit")
                licenses {
                    license {
                        name.set("BSD 3-Clause License")
                        url.set("https://opensource.org/licenses/BSD-3-Clause")
                    }
                }
                developers {
                    developer {
                        id.set("Skidamek")
                        name.set("skidam")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/Skidamek/toml-edit.git")
                    developerConnection.set("scm:git:ssh://git@github.com:Skidamek/toml-edit.git")
                    url.set("https://github.com/Skidamek/toml-edit")
                }
            }
        }
    }
    repositories {
        maven {
            name = "mavenRepo"
            url = providers
                .gradleProperty("mavenRepoDir")
                .map { rootProject.file(it).toURI() }
                .orElse(
                    rootProject.layout.buildDirectory
                        .dir("maven-repo")
                        .map { it.asFile.toURI() },
                )
                .get()
        }
    }
}
