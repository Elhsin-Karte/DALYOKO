import java.time.LocalDate
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

private fun buildInfoGitShortSha(): String = runCatching {
    fun findGitDir(start: File): File? {
        var cur: File? = start
        while (cur != null) {
            val dotGit = File(cur, ".git")
            if (dotGit.isDirectory) return dotGit
            if (dotGit.isFile) {
                val line = dotGit.readLines().firstOrNull { it.startsWith("gitdir:") }?.substringAfter("gitdir:")?.trim()
                if (!line.isNullOrBlank()) {
                    val gd = File(line)
                    return if (gd.isAbsolute) gd else File(cur, line).canonicalFile
                }
            }
            cur = cur.parentFile
        }
        return null
    }
    val gitDir = findGitDir(rootDir) ?: return@runCatching "unknown"
    val head = File(gitDir, "HEAD").readText().trim()
    val fullSha = if (head.startsWith("ref:")) {
        val refName = head.substringAfter("ref:").trim()
        val refFile = File(gitDir, refName)
        if (refFile.isFile) {
            refFile.readText().trim()
        } else {
            val packed = File(gitDir, "packed-refs")
            if (packed.isFile) packed.readLines().firstOrNull { it.endsWith(" $refName") }?.substringBefore(' ') ?: "" else ""
        }
    } else head
    if (fullSha.matches(Regex("[0-9a-f]{40}"))) fullSha.take(7) else "unknown"
}.getOrDefault("unknown")

android {
    namespace = "com.example.dalyoko"
    compileSdk = 37

    defaultConfig {
        applicationId = if (providers.gradleProperty("isolatedTest").orNull == "true") {
            "com.example.dalyoko.validation"
        } else "com.example.dalyoko"
        minSdk = 26
        targetSdk = 37
        versionCode = 80302
        versionName = "8.3.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
        buildConfigField("String", "GIT_SHA", "\"${buildInfoGitShortSha()}\"")
        buildConfigField("String", "BUILD_DATE", "\"${LocalDate.now()}\"")
    }

    val releaseStoreFile = providers.environmentVariable("DALYOKO_RELEASE_STORE_FILE").orNull
    val releaseStorePassword = providers.environmentVariable("DALYOKO_RELEASE_STORE_PASSWORD").orNull
    val releaseKeyAlias = providers.environmentVariable("DALYOKO_RELEASE_KEY_ALIAS").orNull
    val releaseKeyPassword = providers.environmentVariable("DALYOKO_RELEASE_KEY_PASSWORD").orNull
    val hasReleaseSigning = listOf(releaseStoreFile, releaseStorePassword, releaseKeyAlias, releaseKeyPassword).all { !it.isNullOrBlank() }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_11)
    packaging.resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.02.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.activity:activity-compose:1.12.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.navigation:navigation-compose:2.9.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.compose.material:material-icons-extended-android:1.7.8") {
        exclude(group = "androidx.compose.material", module = "material-icons-core")
    }
    implementation("androidx.compose.material:material-icons-core-android:1.7.8")
    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    ksp("androidx.room:room-compiler:2.8.4")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}
