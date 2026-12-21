import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import javax.inject.Inject

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

/** Copies the Iron Log web app from the repository root into the APK's assets, under web/. */
abstract class BundleIronLog @Inject constructor(private val fs: FileSystemOperations) : DefaultTask() {
    @get:Internal
    abstract val webRoot: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val webFiles get() = webRoot.asFileTree.matching { include(*WEB_FILES) }

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    private companion object {
        val WEB_FILES = arrayOf("index.html", "manifest.webmanifest", "*.png", "ocr/**")
    }

    @TaskAction
    fun copy() {
        fs.sync {
            from(webRoot) { include(*WEB_FILES) }
            into(outputDir.dir("web"))
        }
    }
}

val bundleIronLog = tasks.register<BundleIronLog>("bundleIronLog") {
    webRoot.set(rootProject.layout.projectDirectory.dir(".."))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(bundleIronLog, BundleIronLog::outputDir)
    }
}

android {
    namespace = "com.ironlog.scale"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.ironlog.scale"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    // Drive sync to Iron Log only works with the one signing key registered with Google (its SHA-1).
    // That key is not in git: CI writes it from the KEYSTORE_BASE64 secret, and locally you put it in
    // android/keystore/ironscale.jks. Without it the build falls back to the normal debug key.
    val keystore = rootProject.file("keystore/ironscale.jks")
    val keystorePassword = System.getenv("KEYSTORE_PASSWORD")
        ?: rootProject.file("keystore/password.txt").takeIf { it.exists() }?.readText()?.trim()
    val haveKey = keystore.exists() && keystorePassword != null
    if (!haveKey) logger.warn("Iron Scale: no signing key found, using the default debug key. Drive sync will not work with this APK.")

    signingConfigs {
        if (haveKey) create("ironscale") {
            storeFile = keystore
            storePassword = keystorePassword
            keyAlias = "ironscale"
            keyPassword = keystorePassword
        }
    }

    buildTypes {
        debug {
            if (haveKey) signingConfig = signingConfigs.getByName("ironscale")
            // Shrinks the APK from about 60 MB to about 10 MB.
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.health.connect:connect-client:1.1.0")
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
