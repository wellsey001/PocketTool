plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Each GitHub build gets a higher number, so a new APK installs over the old one.
val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

// Same signing setup as Folio for Android: the key and its password are GitHub secrets
// (SIGNING_KEYSTORE_BASE64 and SIGNING_PASSWORD); the workflow writes the key to
// android/signing/release.jks before building. Without them, builds use a temporary key.
val signingPassword: String? = System.getenv("SIGNING_PASSWORD")?.takeIf { it.isNotBlank() }
val releaseKeystore = rootProject.file("signing/release.jks")
val hasReleaseKey = signingPassword != null && releaseKeystore.exists()

// PocketTool's page and its bundled libraries come from the main project, so the phone app
// always has the same tools as the desktop and web versions.
val webOut = layout.buildDirectory.dir("generated/pocketWeb")
val copyWeb = tasks.register<Copy>("copyWeb") {
    from(rootProject.file("../app/index.html")) { into("www") }
    from(rootProject.file("../offline")) {
        into("www/offline")
        exclude("hf/**", "FULL-BUILD")      // the AI models download on first use instead
    }
    into(webOut)
}

android {
    namespace = "com.wellsey.pockettool"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wellsey.pockettool"
        minSdk = 30
        targetSdk = 34
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
    }

    signingConfigs {
        create("release") {
            if (hasReleaseKey) {
                storeFile = releaseKeystore
                storePassword = signingPassword
                keyAlias = "apps"
                keyPassword = signingPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (hasReleaseKey) "release" else "debug")
        }
    }

    sourceSets {
        getByName("main") { assets.srcDir(webOut) }
    }

    // Package every bundled file, including ones whose names start with "." or "_"
    androidResources {
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:!CVS:!thumbs.db:!picasa.ini:!*~"
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

tasks.named("preBuild") { dependsOn(copyWeb) }

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")

    // Reel on the phone's video hardware: trim, compress, convert to MP4, extract audio
    implementation("androidx.media3:media3-transformer:1.4.1")
    implementation("androidx.media3:media3-effect:1.4.1")
    implementation("androidx.media3:media3-common:1.4.1")

    // Folio's "Scan a document": edge detection, cropping and PDF from Google's on-device scanner
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0-beta1")
}
