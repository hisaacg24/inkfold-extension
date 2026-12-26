import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.ScopedArtifacts
import java.util.Properties
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry

buildscript {
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2")
        mavenCentral()
    }
    dependencies {
        classpath(libs.kotlin.gradle)
    }
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * Increment `extVersionCode` on every release so Tachimanga / Mihon detects updates.
 * `versionName` MUST remain `"$extLib.$extVersionCode"`.
 */
val extLib = "1.6"
val extVersionCode = 2
val extVersionName = "$extLib.$extVersionCode"

/** Pinned source ID: md5("inkfold/all/1") masked to 63 bits (matches HttpSource.generateId). */
val sourceId = 6240198877786736055L

android {
    namespace = "eu.kanade.tachiyomi.extension.all.inkfold"
    compileSdk = 36

    defaultConfig {
        applicationId = "eu.kanade.tachiyomi.extension.all.inkfold"
        minSdk = 26
        targetSdk = 36
        versionCode = extVersionCode
        versionName = extVersionName
        buildConfigField("long", "SOURCE_ID", "${sourceId}L")
        buildConfigField("String", "EXT_LIB", "\"$extLib\"")
        manifestPlaceholders["extLib"] = extLib
    }

    signingConfigs {
        create("release") {
            val ks = rootProject.file("signingkey.jks")
            if (ks.exists()) {
                storeFile = ks
                storePassword = System.getenv("KEY_STORE_PASSWORD")
                keyAlias = System.getenv("ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = if (rootProject.file("signingkey.jks").exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    compileOnly(libs.tachiyomix)
    compileOnly(libs.okhttp)
    compileOnly(libs.serialization.json)
    compileOnly(libs.coroutines.core)
    compileOnly(libs.jsoup)
    compileOnly(libs.injekt)
    compileOnly(libs.rxjava)

    testImplementation(libs.junit)
    testImplementation(libs.tachiyomix)
    testImplementation(libs.serialization.json)
    testImplementation(libs.jsoup)
    testImplementation(libs.okhttp)
}

/**
 * Packages the compiled JVM bytecode classes, merged AndroidManifest.xml, and APK resources into a
 * direct JVM `.jar` for Suwayomi / Tachimanga (`resources.jarUrl` in index.pb / index.json).
 */
abstract class CreateExtensionJarTask : DefaultTask() {
    @get:InputFiles
    abstract val jars: ListProperty<RegularFile>

    @get:InputFiles
    abstract val dirs: ListProperty<Directory>

    @get:InputFile
    abstract val manifestFile: RegularFileProperty

    @get:InputFiles
    abstract val apkDir: DirectoryProperty

    @get:OutputFile
    abstract val outputJar: RegularFileProperty

    @TaskAction
    fun create() {
        val apk = apkDir.get().asFile.walkTopDown().first { it.extension == "apk" }
        val written = HashSet<String>()
        fun entry(name: String) = ZipEntry(name).apply { time = 0L }

        JarOutputStream(outputJar.get().asFile.outputStream().buffered()).use { out ->
            out.putNextEntry(entry("AndroidManifest.xml"))
            manifestFile.get().asFile.inputStream().use { it.copyTo(out) }
            out.closeEntry()

            dirs.get().forEach { dir ->
                val root = dir.asFile
                root.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { f ->
                    val name = f.relativeTo(root).invariantSeparatorsPath
                    if (written.add(name)) {
                        out.putNextEntry(entry(name))
                        f.inputStream().use { it.copyTo(out) }
                        out.closeEntry()
                    }
                }
            }

            jars.get().forEach { jar ->
                JarFile(jar.asFile).use { src ->
                    src.entries().asSequence().filter { !it.isDirectory }.sortedBy { it.name }.forEach { e ->
                        if (written.add(e.name)) {
                            out.putNextEntry(entry(e.name))
                            src.getInputStream(e).use { it.copyTo(out) }
                            out.closeEntry()
                        }
                    }
                }
            }

            JarFile(apk).use { src ->
                src.entries().asSequence()
                    .filter { !it.isDirectory && (it.name.startsWith("res/") || it.name == "resources.arsc") }
                    .sortedBy { it.name }
                    .forEach { e ->
                        out.putNextEntry(entry(e.name))
                        src.getInputStream(e).use { it.copyTo(out) }
                        out.closeEntry()
                    }
            }
        }
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        val task = tasks.register<CreateExtensionJarTask>("createReleaseExtensionJar") {
            manifestFile.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
            apkDir.set(variant.artifacts.get(SingleArtifact.APK))
            outputJar.set(layout.buildDirectory.file("outputs/jar/tachiyomi-all.inkfold-v$extVersionName.jar"))
        }
        variant.artifacts.forScope(ScopedArtifacts.Scope.PROJECT)
            .use(task)
            .toGet(ScopedArtifact.CLASSES, CreateExtensionJarTask::jars, CreateExtensionJarTask::dirs)
    }
}

tasks.register("sourceInfo") {
    val out = layout.buildDirectory.file("source-info.properties")
    outputs.file(out)
    doLast {
        Properties().apply {
            setProperty("packageName", "eu.kanade.tachiyomi.extension.all.inkfold")
            setProperty("name", "Inkfold")
            setProperty("lang", "all")
            setProperty("versionCode", extVersionCode.toString())
            setProperty("versionName", extVersionName)
            setProperty("extLib", extLib)
            setProperty("sourceId", sourceId.toString())
            setProperty("apk", "tachiyomi-all.inkfold-v$extVersionName.apk")
        }.store(out.get().asFile.writer(), "generated by ./gradlew sourceInfo")
    }
}
