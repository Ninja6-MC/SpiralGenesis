import io.papermc.hangarpublishplugin.PageSyncTask
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

plugins {
    `java-library`
    id("com.gradleup.shadow") version "9.6.1"
    // NOTE: `runServer` is currently unusable. 2.x resolves servers through PaperMC's v2
    // API, which now returns 403 ("Unknown Paper Version"), and every 3.x release that
    // speaks the v3 API requires Gradle 9. Use scripts/dev-server.sh until the wrapper is
    // upgraded; it resolves servers the same way .github/scripts/smoke-test.sh does.
    id("xyz.jpenilla.run-paper") version "3.1.0"
    // Hangar has no publish API that a generic action can drive, so publication goes
    // through PaperMC's own Gradle plugin. Modrinth is published from the workflow.
    id("io.papermc.hangar-publish-plugin") version "0.1.4"
}

group = "com.ninja6.spiralgenesis"
version = project.findProperty("pluginVersion")?.toString() ?: "1.0.0-SNAPSHOT"
description = "Deterministic Square Spiral Genesis & Territory Allocation Engine for PaperMC"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    withSourcesJar()
    withJavadocJar()
}

repositories {
    mavenCentral()
    // PaperMC repository
    maven("https://repo.papermc.io/repository/maven-public/")
    // GeyserMC / Floodgate repository
    maven("https://repo.opencollab.dev/main/")
    // AuthMe-Reloaded repository
    maven("https://repo.codemc.io/repository/maven-public/")
    // GriefPrevention repository. JitPack is where GriefPrevention's own documentation
    // points and the only public repository that carries it - it is on neither Maven
    // Central nor CodeMC, checked rather than assumed.
    maven("https://jitpack.io")
    // Sonatype snapshots fallback
    maven("https://oss.sonatype.org/content/repositories/snapshots/")
}

// A stand-in login plugin, built as its own jar for the CI smoke test only. Kept in a
// separate source set rather than under src/test so it compiles to a real, installable
// plugin, and so it can never be picked up by shadowJar and shipped.
sourceSets {
    create("testLimbo")
    create("spawnSafety")
    create("botClient") {
        java.srcDir("src/botClientProtocol/java")
    }
    create("botClient26") {
        java.srcDir("src/botClient/java")
    }
}

dependencies {
    // PaperMC Server API (1.20.4 target, runtime compatible with 1.20.x - 1.21.x)
    compileOnly("io.papermc.paper:paper-api:1.20.4-R0.1-SNAPSHOT")

    // Floodgate API for Bedrock client detection (Soft-dependency)
    compileOnly("org.geysermc.floodgate:api:2.2.2-SNAPSHOT")

    // AuthMe-Reloaded API for Java authentication gating (Soft-dependency)
    compileOnly("fr.xephi:authme:5.6.0-SNAPSHOT")

    // GriefPrevention API for spawn protection claims (Soft-dependency).
    //
    // Pinned to the oldest release whose API this plugin uses, not the newest, because a
    // compileOnly dependency decides the minimum version a server can run rather than the
    // maximum. Every signature and field referenced - DataStore.createClaim, PlayerData,
    // Claim.setPermission, config_claims_minWidth, config_claims_minArea,
    // config_claims_claimsExtendIntoGroundDistance - was checked with javap to be
    // unchanged through 18.0.0, the current release, so the range this compiles against is
    // 16.18.2 upward. The provider still catches Throwable at every call site: that check
    // covers the versions that exist today, not the ones that do not.
    compileOnly("com.github.TechFortress:GriefPrevention:16.18.2")

    // Unit Testing
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    // compileOnly dependencies are not inherited by the test compile classpath.
    // YamlConfiguration runs standalone (no server instance), so this is enough to
    // cover configuration parsing and validation.
    testImplementation("io.papermc.paper:paper-api:1.20.4-R0.1-SNAPSHOT")

    // Same reason for GriefPrevention: the provider's decision helpers - minimum claim
    // size, claim block affordability - are what is worth testing, and loading the class
    // that holds them needs its imports resolvable. Nothing in the suite starts
    // GriefPrevention; there is no server for it to attach to.
    testImplementation("com.github.TechFortress:GriefPrevention:16.18.2")

    // In-process Bukkit server mock, for exercising allocation against a real World.
    testImplementation("com.github.seeseemelk:MockBukkit-v1.20:3.93.2")

    // The stand-in login plugin compiles against the same server API and bundles nothing.
    "testLimboCompileOnly"("io.papermc.paper:paper-api:1.20.4-R0.1-SNAPSHOT")

    "spawnSafetyCompileOnly"("io.papermc.paper:paper-api:1.20.4-R0.1-SNAPSHOT")
    "spawnSafetyCompileOnly"("com.github.TechFortress:GriefPrevention:16.18.2")

    // A real protocol client, for driving an actual player connection in CI. From the
    // GeyserMC repository already declared above for Floodgate.
    "botClientImplementation"("org.geysermc.mcprotocollib:protocol:1.21.11-SNAPSHOT")
    "botClient26Implementation"("org.geysermc.mcprotocollib:protocol:26.3-3")
}

// Hangar publication. Everything is driven by properties and the HANGAR_API_TOKEN
// environment variable so the release workflow can set them per tag; no part of this
// runs during an ordinary build or test.
//
// `platformVersions` must contain versions Hangar itself recognises, or the publish
// request is rejected. It is a property rather than a literal so the list can be widened
// for a new Minecraft release without touching this file.
hangarPublish {
    publications.register("plugin") {
        id.set(providers.gradleProperty("hangarProject").orElse("SpiralGenesis"))
        version.set(project.version.toString())
        channel.set(providers.gradleProperty("hangarChannel").orElse("Release"))
        apiKey.set(providers.environmentVariable("HANGAR_API_TOKEN"))
        // Written by the release workflow before it publishes. Absent during a local
        // build, in which case the fallback text applies.
        changelog.set(
            providers.fileContents(layout.buildDirectory.file("release-notes.md")).asText
                .orElse("See the GitHub release for this version.")
        )

        platforms {
            paper {
                // The publisher supplies the downloaded, validated candidate. No archive
                // task is attached to Hangar's publication graph.
                jar.set(providers.gradleProperty("releaseCandidateJar").map {
                    layout.projectDirectory.file(it)
                })
                platformVersions.set(
                    providers.gradleProperty("hangarPlatformVersions")
                        .orElse("1.20.x,1.21.x,26.1,26.1.1,26.1.2,26.2,26.3,26.4,26.4.1")
                        .map { versions -> versions.split(",").map(String::trim).filter(String::isNotEmpty) }
                )
                // The softdepend list in plugin.yml, all optional, matching the Modrinth
                // dependencies in release.yml. Keep the three in step.
                //
                // hangar(...) takes the project slug, not owner/slug: Hangar resolves it
                // with `lower(slug) = lower(:slug)` and rejects the whole upload
                // (invalidPluginDependencyNamespace) when nothing matches. Floodgate is
                // GeyserMC/Floodgate, GriefPrevention is GriefPrevention/GriefPrevention
                // and Multiverse-Core is Multiverse/Multiverse-Core.
                // AuthMeReloaded has no Hangar project, so it is an external link.
                dependencies {
                    hangar("Floodgate") {
                        required.set(false)
                    }
                    hangar("GriefPrevention") {
                        required.set(false)
                    }
                    url("AuthMeReloaded", "https://modrinth.com/plugin/authmereloaded") {
                        required.set(false)
                    }
                    hangar("Multiverse-Core") {
                        required.set(false)
                    }
                }
            }
        }

        // The Hangar resource page, synced by syncPluginPublicationMainResourcePagePageToHangar
        // (PATCH pages/edit/<id>, which needs the edit_page permission on the API key). The
        // text is docs/modrinth-description.md without its generated comment and the blank
        // lines around it. Read through a provider, so only the sync task reads the file;
        // a build or test reads neither it nor the token.
        pages {
            resourcePage(
                providers.fileContents(layout.projectDirectory.file("docs/modrinth-description.md")).asText
                    .map { text ->
                        check(text.startsWith("<!--") && "-->" in text) {
                            "docs/modrinth-description.md must start with its generated comment; " +
                                "run python scripts/modrinth-description.py"
                        }
                        text.substringAfter("-->").trim()
                    }
            )
        }
    }
}

gradle.taskGraph.whenReady {
    if (allTasks.any { it.name == "publishPluginPublicationToHangar" }) {
        check(providers.gradleProperty("releaseCandidateJar").isPresent) {
            "Hangar publication requires -PreleaseCandidateJar=<verified candidate>"
        }
        check(allTasks.none { it.name in setOf("shadowJar", "jar", "build", "assemble") }) {
            "Hangar publication must not build or package a JAR"
        }
    }
}

// The page sync cannot fail on its own: hangar-publish-plugin 0.1.4 logs a rejected edit
// (a 403 for a key without edit_page, a 404 for a wrong slug) and lets the task succeed.
// So the task reads the page back from the public endpoint and fails unless Hangar now
// holds exactly the content it sent. A rejected edit of an already identical page still
// passes here; its "Error using endpoint" line in the log is the only sign of it.
tasks.withType<PageSyncTask>().configureEach {
    doLast {
        val expected = page.get().content.get()
        val url = apiEndpoint.get() + "pages/main/" + id.get()
        val response = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create(url)).GET().build(),
            HttpResponse.BodyHandlers.ofString(Charsets.UTF_8)
        )
        if (response.statusCode() != 200 || response.body() != expected) {
            throw GradleException(
                "Hangar resource page for '${id.get()}' does not match docs/modrinth-description.md " +
                    "after the sync (GET $url returned ${response.statusCode()}). Check the log " +
                    "above for the rejected edit; the API key needs the edit_page permission."
            )
        }
        logger.lifecycle("Hangar resource page for '${id.get()}' matches docs/modrinth-description.md.")
    }
}

tasks {
    withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.release.set(21)
    }

    processResources {
        val props = mapOf(
            "name" to rootProject.name,
            "version" to project.version,
            "description" to project.description,
            "apiVersion" to "1.20"
        )
        inputs.properties(props)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }

    javadoc {
        // Prose docs are intentional here; missing @param/@return on self-describing
        // accessors should not flood the build log.
        (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:none", "-quiet")
    }

    test {
        useJUnitPlatform()
        testLogging {
            events("passed", "skipped", "failed")
        }

        // A skipped test must fail the build, because in this project skipping is not
        // usually a choice. MockBukkit's UnimplementedOperationException extends JUnit's
        // TestAbortedException, so a test that touches any mock operation MockBukkit has
        // not implemented is silently reported as skipped and the build still succeeds.
        // That is indistinguishable from coverage, which is the one thing test results are
        // for. Nothing here is deliberately disabled; if that ever changes, this is the
        // right place to argue about it.
        val skipped = mutableListOf<String>()
        addTestListener(object : TestListener {
            override fun beforeSuite(suite: TestDescriptor) {}
            override fun afterSuite(suite: TestDescriptor, result: TestResult) {}
            override fun beforeTest(testDescriptor: TestDescriptor) {}
            override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
                if (result.resultType == TestResult.ResultType.SKIPPED) {
                    skipped += "${testDescriptor.className}.${testDescriptor.displayName}"
                }
            }
        })
        doLast {
            if (skipped.isNotEmpty()) {
                throw GradleException(
                    skipped.joinToString(
                        separator = System.lineSeparator() + "  - ",
                        prefix = "Tests were skipped rather than run, which this build treats as "
                            + "failure. If a mock operation is unimplemented, substitute a seam; "
                            + "do not let the test abort." + System.lineSeparator() + "  - "
                    )
                )
            }
        }
    }

    shadowJar {
        archiveBaseName.set("SpiralGenesis")
        archiveClassifier.set("")
        // No runtime dependencies are bundled (every dependency is compileOnly),
        // so minimize() would have nothing to strip and only risks removing
        // classes that are resolved reflectively.
    }

    /**
     * Packages the stand-in login plugin. Deliberately not wired into `build`: it is only
     * ever wanted by the smoke test, and building it by default would put a second,
     * confusable jar in build/libs on every developer machine.
     */
    register<Jar>("testLimboJar") {
        archiveBaseName.set("TestLimbo")
        archiveClassifier.set("")
        // Unversioned: the smoke test refers to this jar by name, and the fixture has no
        // version of its own to track.
        archiveVersion.set("")
        destinationDirectory.set(layout.buildDirectory.dir("test-fixtures"))
        from(sourceSets["testLimbo"].output)
    }

    register<Jar>("spawnSafetyJar") {
        archiveBaseName.set("SpawnSafety")
        archiveClassifier.set("")
        archiveVersion.set("")
        destinationDirectory.set(layout.buildDirectory.dir("test-fixtures"))
        from(sourceSets["spawnSafety"].output)
    }

    /**
     * Packages the protocol client as a runnable fat jar. Like testLimboJar, deliberately
     * not wired into `build`: only the smoke test wants it.
     */
    register<Jar>("botClientJar") {
        archiveBaseName.set("GateProbeBot")
        archiveClassifier.set("")
        archiveVersion.set("")
        destinationDirectory.set(layout.buildDirectory.dir("test-fixtures"))
        manifest { attributes["Main-Class"] = "com.ninja6.botclient.GateProbeBot" }
        from(sourceSets["botClient"].output)
        // Runs as its own process against a live server, so unlike the plugin it does need
        // its dependencies inside it.
        from(configurations["botClientRuntimeClasspath"].map { if (it.isDirectory) it else zipTree(it) })
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "module-info.class")
    }

    // A separate client keeps the 1.21.11 regression runs on their own wire protocol.
    register<Jar>("botClient26Jar") {
        archiveBaseName.set("GateProbeBot-26.3")
        archiveClassifier.set("")
        archiveVersion.set("")
        destinationDirectory.set(layout.buildDirectory.dir("test-fixtures"))
        manifest { attributes["Main-Class"] = "com.ninja6.botclient.GateProbeBot" }
        from(sourceSets["botClient26"].output)
        // Runs as its own process against a live server, so unlike the plugin it does need
        // its dependencies inside it.
        from(configurations["botClient26RuntimeClasspath"].map { if (it.isDirectory) it else zipTree(it) })
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "module-info.class")
    }

    build {
        dependsOn(shadowJar)
    }

    runServer {
        minecraftVersion("1.20.4")
    }
}
