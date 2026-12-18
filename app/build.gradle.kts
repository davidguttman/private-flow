plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

// Run npm ci in pear/ first. All native code is linked at build time; the worklet
// loads only APK assets and packaged libraries, never downloaded JavaScript.
val pear = rootProject.layout.projectDirectory.dir("pear")
val pearAssets = layout.buildDirectory.dir("generated/pear/assets")
val pearLibs = layout.buildDirectory.dir("generated/pear/jniLibs")
val hosts = listOf("android-arm64", "android-arm", "android-x64", "android-ia32").flatMap { listOf("--host", it) }

fun Exec.pearTool(name: String) {
    workingDir(pear)
    inputs.files(pear.asFileTree.matching { include("*.js", "package*.json") })
    executable("node")
    args("node_modules/$name/bin.js")
    args(hosts)
}
val bundlePear by tasks.registering(Exec::class) {
    pearTool("bare-pack")
    val bundle = pearAssets.get().file("private-flow.bundle")
    outputs.file(bundle)
    args("--linked", "--out", bundle.asFile, "android.js")
}
val linkPear by tasks.registering(Exec::class) {
    pearTool("bare-link")
    val libs = pearLibs.get().asFile
    outputs.dir(libs)
    doFirst { libs.deleteRecursively() } // remove stale versioned add-ons from this generated directory
    args("--out", libs, "android.js")
}
// UDX requires the LLVM shared C++ runtime, not bundled by QuickJS.
val ndkRelease = "28.2.13676358"
val cppLibs = layout.buildDirectory.dir("generated/pear/cxx")
val copyPearRuntime by tasks.registering(Sync::class) {
    val toolchains = androidComponents.sdkComponents.sdkDirectory.map {
        it.dir("ndk/$ndkRelease/toolchains/llvm/prebuilt")
    }
    val targets = mapOf("arm64-v8a" to "aarch64-linux-android", "armeabi-v7a" to "arm-linux-androideabi",
        "x86" to "i686-linux-android", "x86_64" to "x86_64-linux-android")
    for ((abi, target) in targets) {
        from(toolchains) {
            include("*/sysroot/usr/lib/$target/libc++_shared.so")
            eachFile { path = "$abi/libc++_shared.so" }
        }
    }
    includeEmptyDirs = false
    into(cppLibs)
}
tasks.named("preBuild") {
    dependsOn(bundlePear, linkPear, copyPearRuntime)
    doLast {
        check(cppLibs.get().asFile.walkTopDown().count { it.name == "libc++_shared.so" } == 4) {
            "Install Android NDK $ndkRelease before building."
        }
    }
}

android {
    namespace = "dev.privateflow"
    compileSdk = 36
    ndkVersion = ndkRelease
    defaultConfig {
        applicationId = "dev.privateflow"
        minSdk = 33
        targetSdk = 35
        versionCode = 12
        versionName = "0.8.0"
        val preview = providers.gradleProperty("directPreview").isPresent
        if (preview) {
            applicationIdSuffix = ".direct"
            versionCode = 13
            versionName = "0.9.0-direct.1"
        }
        manifestPlaceholders["flowName"] = if (preview) "Private Flow Direct" else "Private Flow"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    sourceSets.named("main") {
        assets.srcDir(pearAssets)
        jniLibs.srcDir(pearLibs)
        jniLibs.srcDir(cppLibs)
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
tasks.withType<Test>().configureEach {
    listOf("corpus.in", "corpus.out").forEach { k -> System.getProperty(k)?.let { systemProperty(k, it) } }
}
dependencies {
    implementation("com.github.holepunchto.bare-kit-kotlin:bare-kit-kotlin-quickjs-android:v0.2.10")
    // AGPL-3.0-only; see app/SCANNER-EXCEPTION.md for the section 7 QR scanner permission.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    testImplementation("junit:junit:4.13.2")
}
