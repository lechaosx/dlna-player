plugins {
    id("com.android.application")
}

val releaseVersion = providers.gradleProperty("dlna.version").orNull
val releaseCode = releaseVersion?.let { version ->
    val (major, minor, patch) = Regex("""(\d{1,4})\.(\d{1,3})\.(\d{1,3})(-[0-9A-Za-z.-]+)?""")
        .matchEntire(version)?.groupValues?.subList(1, 4)?.map(String::toLong)
        ?: throw GradleException("Expected dlna.version like 1.2.3 or 1.2.3-rc.1, got '$version'")
    val code = major * 1_000_000 + minor * 1_000 + patch
    require(code in 3L..2_100_000_000L) { "Version code must exceed v1.1's code and fit Android's limit" }
    code.toInt()
}

android {
    namespace = "io.github.lechaosx.dlna"
    compileSdk = 37
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    defaultConfig {
        minSdk = 26
        targetSdk = 37
        versionCode = releaseCode ?: 2
        versionName = releaseVersion ?: "1.1"
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("junit:junit:4.13.2")
}
