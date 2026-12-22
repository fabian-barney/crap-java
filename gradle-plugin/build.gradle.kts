import com.github.spotbugs.snom.Confidence
import com.github.spotbugs.snom.Effort
import com.github.spotbugs.snom.SpotBugsTask
import net.ltgt.gradle.errorprone.CheckSeverity
import net.ltgt.gradle.errorprone.errorprone
import org.cyclonedx.Version
import org.cyclonedx.gradle.CyclonedxDirectTask
import org.gradle.plugin.compatibility.compatibility
import org.gradle.api.file.RegularFile
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.jvm.tasks.Jar
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.plugins.signing.Sign
import org.gradle.testing.jacoco.plugins.JacocoPlugin
import org.gradle.testing.jacoco.tasks.JacocoReport
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    `java-gradle-plugin`
    id("com.gradle.plugin-publish") version "2.2.1"
    id("org.cyclonedx.bom") version "3.5.1"
    id("com.github.spotbugs") version "6.5.15"
    id("net.ltgt.errorprone") version "5.2.0" apply false
    jacoco
    signing
}

group = "media.barney"
version = "2.0.3"

repositories {
    mavenCentral()
}

jacoco {
    toolVersion = parentPomProperty("jacoco.version")
}

val spotbugsVersion = parentPomProperty("spotbugs.version")

spotbugs {
    toolVersion.set(spotbugsVersion)
    effort.set(Effort.MAX)
    reportLevel.set(Confidence.MEDIUM)
    ignoreFailures.set(false)
}

val projectVersion = version.toString()
val javaRelease = parentPomProperty("maven.compiler.release").toInt()
val jtoonVersion = parentPomProperty("jtoon.version")
val jacksonVersion = parentPomProperty("jackson.version")
val woodstoxVersion = parentPomProperty("woodstox.version")
val stax2Version = parentPomProperty("stax2.version")
val junitVersion = parentPomProperty("junit.version")
val jspecifyVersion = parentPomProperty("jspecify.version")
val errorproneVersion = parentPomProperty("errorprone.version")
val nullawayVersion = parentPomProperty("nullaway.version")
val nullawayAnnotatedPackages = parentPomProperty("nullaway.annotated.packages")
val qualityNullaway = providers.gradleProperty("qualityNullaway").map(String::toBoolean).getOrElse(false)
val coreJar = layout.projectDirectory.file("../core/target/crap-java-core-${projectVersion}.jar")
val gpgPrivateKey = providers.environmentVariable("MAVEN_GPG_PRIVATE_KEY")
val gpgPassphrase = providers.environmentVariable("MAVEN_GPG_PASSPHRASE")
val gpgHome = providers.environmentVariable("GNUPGHOME").filter(String::isNotBlank)
val signingEnabled = !gpgPrivateKey.orNull.isNullOrBlank()
val mavenCentralTokenUsername = providers.gradleProperty("mavenCentralTokenUsername")
    .map(String::trim)
    .filter(String::isNotEmpty)
    .orElse(providers.environmentVariable("MAVEN_CENTRAL_TOKEN_USERNAME")
        .map(String::trim)
        .filter(String::isNotEmpty))
val mavenCentralTokenPassword = providers.gradleProperty("mavenCentralTokenPassword")
    .map(String::trim)
    .filter(String::isNotEmpty)
    .orElse(providers.environmentVariable("MAVEN_CENTRAL_TOKEN_PASSWORD")
        .map(String::trim)
        .filter(String::isNotEmpty))

if (qualityNullaway) {
    apply(plugin = "net.ltgt.errorprone")
}

val verifyCoreJar = tasks.register("verifyCoreJar") {
    doLast {
        if (!coreJar.asFile.exists()) {
            throw GradleException(
                "Missing ${coreJar.asFile}. Run `mvn -pl core -am package` from the repository root first."
            )
        }
    }
}

tasks.withType<JavaCompile>().configureEach {
    dependsOn(verifyCoreJar)
    options.release.set(javaRelease)
}

java {
    sourceCompatibility = JavaVersion.toVersion(javaRelease)
    targetCompatibility = JavaVersion.toVersion(javaRelease)
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

dependencies {
    implementation(files(coreJar.asFile))
    implementation("dev.toonformat:jtoon:$jtoonVersion")
    implementation(platform("tools.jackson:jackson-bom:$jacksonVersion"))
    implementation("tools.jackson.core:jackson-databind")
    implementation("tools.jackson.dataformat:jackson-dataformat-xml")
    constraints {
        implementation("com.fasterxml.woodstox:woodstox-core:$woodstoxVersion")
        implementation("org.codehaus.woodstox:stax2-api:$stax2Version")
    }
    compileOnly("org.jspecify:jspecify:$jspecifyVersion")
    if (qualityNullaway) {
        add("errorprone", "com.google.errorprone:error_prone_core:$errorproneVersion")
        add("errorprone", "com.uber.nullaway:nullaway:$nullawayVersion")
    }
    testImplementation(platform("org.junit:junit-bom:$junitVersion"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation(gradleTestKit())
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

if (qualityNullaway) {
    tasks.withType<JavaCompile>().configureEach {
        val nullawayEnabled = name == "compileJava"
        options.errorprone {
            isEnabled = nullawayEnabled
            if (nullawayEnabled) {
                disableAllChecks.set(true)
                check("NullAway", CheckSeverity.ERROR)
                option("NullAway:AnnotatedPackages", nullawayAnnotatedPackages)
            }
        }
        if (!nullawayEnabled) {
            return@configureEach
        }
        options.isFork = true
        options.forkOptions.jvmArgs = (options.forkOptions.jvmArgs ?: mutableListOf()) + listOf(
            "--add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED",
            "--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
            "--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED"
        )
        options.compilerArgs.addAll(listOf(
            "-XDcompilePolicy=simple",
            "--should-stop=ifError=FLOW",
            "-XDaddTypeAnnotationsToSymbol=true"
        ))
    }
}

fun parentPomProperty(name: String): String {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    val document = factory.newDocumentBuilder().parse(layout.projectDirectory.file("../pom.xml").asFile)
    return document.getElementsByTagName(name).item(0)?.textContent
        ?: throw GradleException("Missing parent POM property: $name")
}

tasks.withType<Test>().configureEach {
    dependsOn(verifyCoreJar)
    useJUnitPlatform()
    testLogging {
        exceptionFormat = TestExceptionFormat.FULL
    }
}

tasks.named<JacocoReport>("jacocoTestReport") {
    dependsOn(tasks.named<Test>("test"))
    reports {
        xml.required.set(true)
        csv.required.set(false)
        html.required.set(false)
    }
}

tasks.named<SpotBugsTask>("spotbugsMain") {
    dependsOn(verifyCoreJar)
}

tasks.named("pluginUnderTestMetadata") {
    dependsOn(verifyCoreJar)
}

tasks.named<Jar>("jar") {
    dependsOn(verifyCoreJar)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(layout.projectDirectory.file("../LICENSE")) {
        into("META-INF")
        rename("LICENSE", "LICENSE-crap-java")
    }
    from(zipTree(coreJar))
}

tasks.named<CyclonedxDirectTask>("cyclonedxDirectBom") {
    schemaVersion = Version.VERSION_16
    includeBomSerialNumber = false
    includeLicenseText = false
    includeBuildSystem = false
    includeConfigs = listOf("runtimeClasspath")
    jsonOutput = layout.buildDirectory.file("reports/sbom/crap-java-gradle-plugin-${projectVersion}.cdx.json")
    xmlOutput.convention(null as RegularFile?)
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("crap-java Gradle Plugin")
            description.set("Gradle plugin exposing the crap-java-check verification task.")
            url.set("https://github.com/fabian-barney/crap-java")
            licenses {
                license {
                    name.set("Apache License 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    distribution.set("repo")
                }
            }
            developers {
                developer {
                    id.set("fabian-barney")
                    name.set("Fabian Barney")
                    url.set("https://github.com/fabian-barney")
                }
            }
            scm {
                connection.set("scm:git:https://github.com/fabian-barney/crap-java.git")
                developerConnection.set("scm:git:ssh://git@github.com/fabian-barney/crap-java.git")
                url.set("https://github.com/fabian-barney/crap-java")
            }
        }
    }
    repositories {
        maven {
            name = "centralPortalOssrhStaging"
            url = uri("https://ossrh-staging-api.central.sonatype.com/service/local/staging/deploy/maven2/")
            credentials {
                val usernameValue = mavenCentralTokenUsername.orNull
                val passwordValue = mavenCentralTokenPassword.orNull
                if (usernameValue != null && passwordValue != null) {
                    username = usernameValue
                    password = passwordValue
                }
            }
        }
    }
}

tasks.withType<PublishToMavenRepository>().configureEach {
    onlyIf("Maven Central publishing requires both token credentials") {
        repository.name != "centralPortalOssrhStaging"
                || (mavenCentralTokenUsername.isPresent && mavenCentralTokenPassword.isPresent)
    }
}

signing {
    if (signingEnabled) {
        val importedHome = gpgHome.orNull
            ?: throw GradleException("Import the signing key and export GNUPGHOME before signing publications.")
        val passphrase = gpgPassphrase.orNull
            ?: throw GradleException("MAVEN_GPG_PASSPHRASE is required for signing publications.")
        project.extra["signing.gnupg.homeDir"] = importedHome
        project.extra["signing.gnupg.passphrase"] = passphrase
        useGpgCmd()
        sign(publishing.publications)
    }
}

tasks.withType<Sign>().configureEach {
    onlyIf { signingEnabled }
}

gradlePlugin {
    website.set("https://github.com/fabian-barney/crap-java")
    vcsUrl.set("https://github.com/fabian-barney/crap-java")
    plugins {
        create("crap-java") {
            id = "media.barney.crap-java"
            implementationClass = "media.barney.crap.gradle.CrapJavaGradlePlugin"
            displayName = "crap-java Gradle Plugin"
            description = "Registers the crap-java-check verification task for Gradle Java projects."
            tags.set(listOf("java", "jacoco", "quality", "metrics", "verification"))
            compatibility {
                features {
                    configurationCache = true
                }
            }
        }
    }
}

// CI runs this once per dependency change, with -PqualityNullaway=true, and caches the result for
// the jobs that build this plugin, so they work offline instead of each downloading the same
// artifacts from Maven Central at once (#278). Running any task also resolves the build script
// classpath; this task resolves every resolvable configuration on top of that.
val resolvableConfigurations = configurations.matching { it.isCanBeResolved }
tasks.register("resolveDependencies") {
    group = "build setup"
    description = "Resolves every resolvable configuration to prime the Gradle dependency cache."
    notCompatibleWithConfigurationCache("Resolves configurations directly to prime the dependency cache.")
    // The functional tests' fixture builds get JaCoCo from this plugin at Gradle's default version,
    // not at jacoco.version, and read this cache through GRADLE_RO_DEP_CACHE, so prime that too.
    val fixtureJacoco = project.configurations.detachedConfiguration(
        project.dependencies.create("org.jacoco:org.jacoco.agent:${JacocoPlugin.DEFAULT_JACOCO_VERSION}"),
        project.dependencies.create("org.jacoco:org.jacoco.ant:${JacocoPlugin.DEFAULT_JACOCO_VERSION}")
    )
    doLast {
        resolvableConfigurations.forEach { it.resolve() }
        fixtureJacoco.resolve()
    }
}

