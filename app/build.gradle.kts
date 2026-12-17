plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "dev.privateflow"
    compileSdk = 35
    defaultConfig { applicationId = "dev.privateflow"; minSdk = 33; targetSdk = 35; versionCode = 12; versionName = "0.8.0" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
tasks.withType<Test>().configureEach {
    listOf("corpus.in", "corpus.out").forEach { k -> System.getProperty(k)?.let { systemProperty(k, it) } }
}
dependencies {
    // AGPL-3.0-only; see app/SCANNER-EXCEPTION.md for the section 7 QR scanner permission.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    testImplementation("junit:junit:4.13.2")
}
