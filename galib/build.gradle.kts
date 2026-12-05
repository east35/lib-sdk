plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val idSuffix = providers.gradleProperty("idSuffix").orNull?.takeIf { it.isNotBlank() }

android {
    namespace = "com.readershell.manga"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.readershell.manga"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "0.1.1"
        idSuffix?.let { applicationIdSuffix = it }
        buildConfigField("int", "PROXY_PORT", if (idSuffix != null) "38767" else "38766")
        manifestPlaceholders["appLabel"] = if (idSuffix != null) "GaLib Test" else "@string/app_name"
        manifestPlaceholders["setupLabel"] = if (idSuffix != null) "GaLib Test Setup" else "@string/setup_name"
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
            buildConfigField("String", "DEFAULT_CLOUD_URL", "\"https://galib.razerblade.dev\"")
            buildConfigField("String", "DEFAULT_PASSWORD", "\"wade-buster-hugely\"")
        }
        getByName("release") {
            isMinifyEnabled = false
            buildConfigField("String", "DEFAULT_CLOUD_URL", "\"\"")
            buildConfigField("String", "DEFAULT_PASSWORD", "\"\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    androidResources {
        noCompress += "onnx"
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(layout.buildDirectory.dir("generated/webAssets"))
        }
    }
}

// GaLib is normally a sibling of a standalone lib-sdk checkout. When lib-sdk
// is checked out as HonLib's android/ submodule, it is two levels up instead.
// An explicit -PgalibWebRoot remains useful for CI and release builders.
val configuredWebUiRoot = providers.gradleProperty("galibWebRoot").orNull?.let(::file)
val webUiRoot = listOfNotNull(
    configuredWebUiRoot,
    file("${rootDir}/../GaLib"),
    file("${rootDir}/../../GaLib"),
).firstOrNull { File(it, "static/index.html").isFile }
    ?: configuredWebUiRoot
    ?: file("${rootDir}/../GaLib")
val webUiSourceStatic = File(webUiRoot, "static")
val webUiSourceFonts  = File(webUiRoot, "fonts")
val panelModel = File(webUiRoot, "models/panel-bubble-1024.onnx")

val copyWebAssets by tasks.registering(Copy::class) {
    val dest = layout.buildDirectory.dir("generated/webAssets")
    into(dest)
    from(webUiSourceStatic) { into("web") }
    if (webUiSourceFonts.isDirectory) {
        from(webUiSourceFonts)  { into("web/fonts") }
    }
    from(panelModel) { into("models") }
    doFirst {
        require(webUiSourceStatic.isDirectory) {
            "GaLib static dir not found at $webUiSourceStatic — adjust path in galib/build.gradle.kts"
        }
        require(panelModel.isFile) {
            "GaLib panel model not found at $panelModel"
        }
    }
}

afterEvaluate {
    tasks.matching {
        val name = it.name
        (name.startsWith("merge") && name.endsWith("Assets")) ||
            name.startsWith("lintAnalyze") || name.startsWith("lintVitalAnalyze") ||
            (name.startsWith("generate") && name.contains("Lint") && name.endsWith("Model"))
    }.configureEach { dependsOn(copyWebAssets) }
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")

    testImplementation("junit:junit:4.13.2")
}
