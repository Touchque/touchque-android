// Touchque Mobile SDK for Android: your own app approves for your users.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    `maven-publish`
    signing
}

group = "com.touchque"
version = "1.0.1"
val sdkVersion = version.toString()

android {
    namespace = "com.touchque.sdk"
    // A whole API level: a minor one (36.1) would oblige every app that uses the SDK to compile against it too.
    compileSdk = 36

    defaultConfig {
        // 26: java.util.Base64 and the current Keystore behaviour. The hardware
        // approval key itself needs 30 (biometric OR device credential).
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "SDK_VERSION", "\"$sdkVersion\"")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

// The unit tests read the shared vectors and the TLS pin list in fixtures/: at the repository root, or one level
// above it when this project sits in a larger checkout. Declared as an input, so a changed file runs them again.
val fixtures = listOf(rootDir.resolve("fixtures"), rootDir.resolve("../fixtures").normalize()).firstOrNull { it.isDirectory }
tasks.withType<Test>().configureEach {
    if (fixtures != null) inputs.dir(fixtures).withPropertyName("fixtures").withPathSensitivity(PathSensitivity.RELATIVE)
}

// com.touchque:touchque-android on Maven Central. `./gradlew :touchque:publishToMavenLocal` publishes an
// unsigned copy for local testing; a release goes through build/staging-repo (CONTRIBUTING.md, "Releasing").
val stagingRepo = layout.buildDirectory.dir("staging-repo")

publishing {
    publications {
        register<MavenPublication>("release") {
            artifactId = "touchque-android"
            afterEvaluate { from(components["release"]) }
            // The POM and module name the versions the release build resolved, Compose's (from its BOM) included.
            versionMapping {
                usage("java-api") { fromResolutionOf("releaseCompileClasspath") }
                usage("java-runtime") { fromResolutionOf("releaseRuntimeClasspath") }
            }
            pom {
                name.set("Touchque Mobile SDK for Android")
                description.set("Your own app approves for your users: end-to-end encrypted, Keystore-signed approvals with drop-in Compose screens.")
                // The homepage; the source is in scm, the documentation at https://support.touchque.com/docs.
                url.set("https://touchque.com")
                inceptionYear.set("2026")
                licenses {
                    license {
                        name.set("MIT")
                        url.set("https://opensource.org/licenses/MIT")
                        distribution.set("repo")
                    }
                }
                organization {
                    name.set("Touchque")
                    url.set("https://touchque.com")
                }
                developers {
                    developer {
                        id.set("touchque")
                        name.set("Touchque")
                        email.set("developer@touchque.com")
                        url.set("https://touchque.com")
                        organization.set("Touchque")
                        organizationUrl.set("https://touchque.com")
                    }
                }
                scm {
                    url.set("https://github.com/Touchque/touchque-android")
                    connection.set("scm:git:https://github.com/Touchque/touchque-android.git")
                    developerConnection.set("scm:git:ssh://git@github.com/Touchque/touchque-android.git")
                    tag.set(sdkVersion)
                }
                issueManagement {
                    system.set("GitHub")
                    url.set("https://github.com/Touchque/touchque-android/issues")
                }
            }
        }
    }
    repositories {
        // A Maven repository on disk, with checksums next to every file: a Central Portal bundle is its version folder zipped.
        maven {
            name = "staging"
            url = uri(stagingRepo)
        }
    }
}

// Start from an empty staging repository, so no file of an earlier run (unsigned, another version) is bundled.
tasks.withType<PublishToMavenRepository>().configureEach {
    if (name == "publishReleasePublicationToStagingRepository") {
        val dir = stagingRepo.get().asFile
        doFirst { dir.deleteRecursively() }
    }
}

// Maven Central needs an .asc signature next to every file. The gpg command signs, with a key from your GnuPG
// keyring named in the environment variable GPG_KEY_ID (only there: not a Gradle property). The passphrase never
// enters Gradle: unlock the key in gpg-agent before the build (CONTRIBUTING.md, "Releasing"); gpg then signs
// through the agent. Every other build (tests, publishToMavenLocal for the React Native and Flutter wrappers)
// stays unsigned.
val signingKey = providers.environmentVariable("GPG_KEY_ID").filter { it.isNotBlank() }
if (signingKey.isPresent) {
    extra["signing.gnupg.keyName"] = signingKey.get()
    signing {
        useGpgCmd()
        sign(publishing.publications["release"])
    }
    // A signing run is never stored in the configuration cache.
    tasks.withType<Sign>().configureEach {
        notCompatibleWithConfigurationCache("A release is signed by the gpg command, run by run.")
    }
}

// The Central Portal bundle: build/central/touchque-android-<version>-bundle.zip, the signed version folder
// of build/staging-repo (aar, sources, javadoc, module and POM, each with its .asc and checksums).
tasks.register<Zip>("centralBundle") {
    group = "publishing"
    description = "Publishes the signed release to build/staging-repo and zips it for a Maven Central (Central Portal) upload."
    dependsOn("publishReleasePublicationToStagingRepository")
    val versionPath = "com/touchque/touchque-android/$sdkVersion"
    val versionDir = stagingRepo.map { it.dir(versionPath) }
    from(stagingRepo) {
        include("$versionPath/**")
        // Not part of a Central bundle: the folder-level metadata, and checksums of the signatures.
        exclude("**/maven-metadata*", "**/*.asc.*")
    }
    destinationDirectory.set(layout.buildDirectory.dir("central"))
    archiveFileName.set("touchque-android-$sdkVersion-bundle.zip")
    doFirst {
        val files = versionDir.get().asFile.listFiles().orEmpty()
        val unsigned = files.filter { it.extension in setOf("aar", "jar", "module", "pom") && !File(it.path + ".asc").isFile }
        if (files.isEmpty() || unsigned.isNotEmpty()) {
            throw GradleException(
                "Maven Central refuses unsigned files (${unsigned.joinToString { it.name }.ifEmpty { "nothing was published" }}). " +
                    "Name the signing key in the environment variable GPG_KEY_ID.",
            )
        }
    }
}

dependencies {
    // Compose types are public API (TouchqueTheme's Color, Painter and Dp; the @Composable screens): api, so an
    // app compiles against them without declaring Compose itself.
    api(platform(libs.androidx.compose.bom))
    api(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.runtime.compose)
    api(libs.androidx.biometric)
    api(libs.androidx.fragment.ktx)
    implementation(libs.okhttp)
    api(libs.kotlinx.coroutines.android)
    implementation(libs.tink.android)
    testImplementation(libs.junit)
    // Android's org.json is a stub in unit tests; the real one for the JVM vector tests.
    testImplementation(libs.org.json)
}
