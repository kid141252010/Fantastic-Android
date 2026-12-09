plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val generatedLicenseAssets = layout.buildDirectory.dir("generated/licenseAssets")
val privateRuntimeJniPath = providers.gradleProperty("privateAppleRuntimeJniDir").orNull
val privateRuntimeAssetsPath = providers.gradleProperty("privateAppleRuntimeAssetsDir").orNull
require((privateRuntimeJniPath == null) == (privateRuntimeAssetsPath == null)) {
    "privateAppleRuntimeJniDir and privateAppleRuntimeAssetsDir must be supplied together"
}

android {
    namespace = "io.github.kid141252010.fantastic"
    compileSdk = 35
    ndkVersion = "26.3.11579264"
    sourceSets.getByName("main").assets.srcDir(generatedLicenseAssets)
    // Explicit local input only; private runtime binaries never enter Git or public builds.
    privateRuntimeJniPath?.let { path ->
        val privateJni = rootProject.file(path)
        require(privateJni.isDirectory) { "Private Apple runtime JNI directory is missing" }
        require(listOf("libfantastic_apple_runtime.so", "libfantastic_apple_memory.so").all { name ->
            privateJni.resolve("arm64-v8a/$name").let { it.isFile && it.length() > 0 }
        }) { "Private Apple runtime arm64 bridge libraries are missing or empty" }
        val libraries = privateJni.walkTopDown().filter { it.isFile && it.extension == "so" }.toList()
        sourceSets.getByName("main").jniLibs.srcDir(privateJni)
        packaging.jniLibs.keepDebugSymbols += libraries.map {
            "**/${it.relativeTo(privateJni).invariantSeparatorsPath}"
        }
    }
    privateRuntimeAssetsPath?.let { path ->
        val privateAssets = rootProject.file(path)
        require(privateAssets.resolve("apple-runtime/Certificates.pem").isFile) {
            "Private Apple runtime certificate bundle is missing"
        }
        require(privateAssets.resolve("apple-runtime/client.json").isFile) {
            "Private Apple runtime client profile is missing"
        }
        sourceSets.getByName("main").assets.srcDir(privateAssets)
    }
    // Fonts are versioned application assets; no ignored local directory is required.
    val bundledFonts = file("src/main/assets/am-fonts")
    val requiredFonts = listOf(
        "sf_pro_android_ui.ttf", "sf_pro_rounded_android_ui.ttf",
        "hiragino_sans.ttc", "apple_sd_gothic_neo.ttc",
    )
    require(requiredFonts.all { bundledFonts.resolve(it).isFile }) { "Bundled font assets are incomplete" }
    // Share read-only APK mappings across font sizes and weights.
    androidResources.noCompress += listOf("ttc", "ttf")
    // Preserve AGP's standard ignores and exclude every legacy/local PingFang collection.
    androidResources.ignoreAssetsPatterns += listOf(
        "!.svn", "!.git", "!.ds_store", "!*.scc", ".*", "<dir>_*", "!CVS",
        "!thumbs.db", "!picasa.ini", "!*~", "!pingfang_ui_vf.ttc", "!pingfang_ui.ttc", "!pingfang.ttc",
    )

    defaultConfig {
        applicationId = "io.github.kid141252010.fantastic"
        minSdk = 26
        targetSdk = 35
        // Keep base and region/script-specific resources for every supported app language.
        resourceConfigurations += listOf("zh", "en", "en-rUS", "b+zh+Hans+CN", "b+zh+Hant+HK", "b+zh+Hant+TW")
        val releaseVersionCode = 209
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toInt()?.coerceAtLeast(releaseVersionCode) ?: releaseVersionCode
        versionName = "2.1.7"
        // 设置页「歌词诊断」显示构建对应的提交，便于确认手机上装的是哪个 nightly
        buildConfigField("String", "GIT_SHA", "\"${(System.getenv("GITHUB_SHA") ?: "local").take(7)}\"")
    }

    // 固定的调试签名（仓库里的 app/debug.keystore），每次 CI 构建签名一致，新包能直接覆盖安装。
    // 这把密钥是公开的，只用于调试版。发行包由专用密钥单独签名。
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storeType = "pkcs12"
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }
}

val verifyReleaseAppleRuntime by tasks.registering {
    group = "verification"
    description = "Require explicit Apple runtime inputs before building a Release APK."
    doLast {
        check(privateRuntimeJniPath != null && privateRuntimeAssetsPath != null) {
            "Release requires Apple Music runtime inputs. Supply both " +
                "-PprivateAppleRuntimeJniDir and -PprivateAppleRuntimeAssetsDir. " +
                "A runtime-free APK cannot sign in to Apple Music."
        }
    }
}

tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    dependsOn(verifyReleaseAppleRuntime)
}

tasks.register<Copy>("copyApacheLicense") {
    from(rootProject.file("LICENSE"))
    into(generatedLicenseAssets)
}
tasks.register<Copy>("copyThirdPartyLicenses") {
    from(rootProject.file("native/vendor/temari/LICENSE")) { rename { "temari.txt" } }
    from(rootProject.file("native/vendor/alac/LICENSE")) { rename { "alac.txt" } }
    into(rootProject.file("app/src/main/assets/licenses"))
}


tasks.named("preBuild").configure {
    dependsOn("copyApacheLicense", "copyThirdPartyLicenses")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-session:$media3")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.9.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt.coil3:coil-compose:3.0.4")
    // 玻璃效果：背后内容模糊（API 31+ RenderEffect，低版本退化为半透明底色）
    implementation("dev.chrisbanes.haze:haze:1.1.1")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.0.4")
    // Phrase-boundary hints for native lyric wrapping; Unicode legality remains in Android ICU.
    implementation("com.google.budoux:budoux:0.10.5")

    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("net.sf.kxml:kxml2:2.3.0")
}
