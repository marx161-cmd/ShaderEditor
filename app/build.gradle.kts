import java.security.MessageDigest

plugins {
	alias(libs.plugins.android.application)
}

android {
	namespace = "com.termux.shadereditor"

	compileSdk = 36

	defaultConfig {
		minSdk = 23
		targetSdk = compileSdk

		versionCode = 153
		versionName = "2.36.27"

		vectorDrawables {
			useSupportLibrary = true
		}
	}

	signingConfigs {
		create("release") {
			keyAlias = providers.gradleProperty("TERMUX_KEY_ALIAS").orNull
			keyPassword = providers.gradleProperty("TERMUX_KEY_PASSWORD").orNull
			storePassword = providers.gradleProperty("TERMUX_STORE_PASSWORD").orNull
			storeFile = providers.gradleProperty("TERMUX_KEYSTORE").map { file(it) }.orNull
		}
	}

	buildTypes {
		debug {
			applicationIdSuffix = ".debug"
		}

		release {
			isMinifyEnabled = true
			isShrinkResources = true
			signingConfig = signingConfigs["release"]
		}
	}
	lint {
		checkReleaseBuilds = false
	}

	testOptions {
		unitTests.all {
			it.maxHeapSize = "2g"
			it.systemProperty("songinput.dir",
				providers.gradleProperty("songinput.dir")
					.getOrElse("/home/comrade/builds/amd/shader-backdrop/song_input"))
			it.systemProperty("songinput.packs",
				providers.gradleProperty("songinput.packs")
					.getOrElse(System.getProperty("user.home") + "/.local/share/shader-backdrop/features_v2"))
			it.testLogging { events("failed"); showStandardStreams = true }
		}
	}

	// 2026-11-05 ROM-READY (docs-consolidated/70-crdroid-rom.md standing rule): dex + native libs stored
	// uncompressed and aligned, so the release APK goes into the ROM's prebuilts as built -- no repack step
	packaging {
		dex { useLegacyPackaging = false }
		jniLibs { useLegacyPackaging = false }
	}

	buildFeatures {
		buildConfig = true
		viewBinding = true
	}

	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_17
		targetCompatibility = JavaVersion.VERSION_17
	}
}

dependencies {
	implementation(libs.androidx.appcompat)
	implementation(libs.material)
	implementation(libs.androidx.preference)

	implementation(libs.androidx.camera.core)
	implementation(libs.androidx.camera.camera2)
	implementation(libs.androidx.camera.lifecycle)

	debugImplementation(libs.leakcanary.android)

	// SONG_INPUT_SPEC.md P1: the song layer's plain-Java classes are checked on comrade (./gradlew test)
	// against song_input/song_input_vectors.json
	testImplementation("junit:junit:4.13.2")
}

// SONG_INPUT_SPEC.md S1: the asset copy of song_input_names.json must be the shared file, byte for byte.
// Pinned SHA-256 (names file v1); when the shared vectors file is on this machine it must agree too.
val verifySongInputNames by tasks.registering {
	val asset = layout.projectDirectory.file("src/main/assets/song_input_names.json")
	val vectors = File(providers.gradleProperty("songinput.dir")
		.getOrElse("/home/comrade/builds/amd/shader-backdrop/song_input"), "song_input_vectors.json")
	val pinned = providers.gradleProperty("songinput.namesFileSha256").get()
	inputs.file(asset)
	doLast {
		val md = MessageDigest.getInstance("SHA-256")
		val got = md.digest(asset.asFile.readBytes()).joinToString("") { "%02x".format(it) }
		if (got != pinned) {
			throw GradleException("song_input_names.json asset sha256 $got != pinned $pinned (gradle.properties)")
		}
		if (vectors.exists()) {
			val head = vectors.inputStream().use { it.readNBytes(4096) }.toString(Charsets.UTF_8)
			val m = Regex("\"names_file_sha256\":\"([0-9a-f]{64})\"").find(head)
			if (m != null && m.groupValues[1] != got) {
				throw GradleException("song_input_names.json asset sha256 $got != vectors' names_file_sha256 ${m.groupValues[1]}")
			}
		}
	}
}
tasks.named("preBuild") { dependsOn(verifySongInputNames) }
