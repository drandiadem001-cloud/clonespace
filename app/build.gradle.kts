import com.android.build.api.artifact.SingleArtifact
import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
  alias(libs.plugins.android.application)
}

android {
  namespace = "com.example"
  compileSdk = 34

  defaultConfig {
    applicationId = "com.aistudio.clonespace.vbxkrm"
    minSdk = 24
    // targetSdk 28 keeps legacy behaviors needed by the virtualization engine on Android 7-14
    // (legacy external storage compat, non-restricted package visibility fallback, permissive
    // background activity launches from stubs, and legacy PendingIntent/Broadcast defaults),
    // while Android 10-14 rules (read-only dex, exported flags, foreground service types,
    // PendingIntent mutability, scoped/all-files storage, POST_NOTIFICATIONS) are handled explicitly.
    targetSdk = 28
    versionCode = 1
    versionName = "1.0"

    ndk {
      abiFilters += listOf("armeabi-v7a", "arm64-v8a")
    }
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }

  lint {
    // Allow targetSdk 28 intentionally required by the virtualization engine without aborting builds.
    abortOnError = false
    checkReleaseBuilds = false
  }

  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
      version = "3.22.1"
    }
  }

  packaging {
    jniLibs {
      useLegacyPackaging = true
    }
  }

  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

abstract class CopyApkToDrandiTask : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val apkFolder: DirectoryProperty

  @get:Internal
  abstract val destinationApk: RegularFileProperty

  @TaskAction
  fun copyApk() {
    val sourceApk = apkFolder.get().asFile.listFiles()
      ?.firstOrNull {
        it.isFile && it.name.endsWith(".apk") && !it.name.contains("unsigned", ignoreCase = true) && it.length() > 0L
      }
      ?: return
    val targetFile: File = destinationApk.get().asFile
    val parent = targetFile.parentFile
    if (parent != null && !parent.exists()) {
      parent.mkdirs()
    }
    val tmpFile = File(parent, "${targetFile.name}.tmp")
    sourceApk.copyTo(tmpFile, overwrite = true)
    if (targetFile.exists()) {
      targetFile.delete()
    }
    if (!tmpFile.renameTo(targetFile)) {
      tmpFile.copyTo(targetFile, overwrite = true)
      tmpFile.delete()
    }
    logger.lifecycle("CloneSpace APK updated at: ${targetFile.absolutePath}")
  }
}

androidComponents {
  onVariants { variant ->
    val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
    val copyTask = tasks.register<CopyApkToDrandiTask>("copy${capName}ApkToDrandi") {
      apkFolder.set(variant.artifacts.get(SingleArtifact.APK))
      destinationApk.set(rootProject.layout.projectDirectory.file("DRANDI/CloneSpace.apk"))
      outputs.upToDateWhen { false }
    }
    tasks.matching {
      it.name == "assemble$capName" || (variant.name == "debug" && it.name == "package$capName")
    }.configureEach {
      finalizedBy(copyTask)
    }
  }
}

dependencies {
  implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")
  testImplementation(libs.junit)
}
