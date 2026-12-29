import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.gms.google-services")
}

// Número de build de CI (GitHub Actions) para versionar y auto-actualizar
val ciBuild: Int = (System.getenv("GITHUB_RUN_NUMBER") ?: "").toIntOrNull() ?: 0

// Motor de los canales acestream:// (ver AceStream.kt). No se guarda en el repositorio: se
// baja de su versión publicada y se comprueba que es exactamente el fichero esperado.
val motorVersion = "1.7.0"
val motorAbis = buildMap {
    put("arm64-v8a", "aarch64-linux-android" to "b61403c556a1e6a3a32b6cf8795fb7d70e7e671335d0e135d7e4c82630a9b814")
    put("armeabi-v7a", "armv7-linux-androideabi" to "1eb410a1a0ccb23097bf2966a142bc90a5982e0d37a651ec7924ab0a56b95d6a")
    // Solo para el emulador de las pruebas: ningún aparato nuestro lo necesita
    if (System.getenv("MOTOR_X86") == "1")
        put("x86_64", "x86_64-linux-android" to "ee4483570e1f9c42810ad09d4bae20d6c12c16d782e3c71321cbc22a8c0f1781")
}
val motorDir = layout.buildDirectory.dir("motorAce/lib")
val motorAce = tasks.register("motorAce") {
    inputs.property("version", motorVersion)
    inputs.property("abis", motorAbis.toString())
    outputs.dir(motorDir)
    doLast {
        val out = motorDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        for ((abi, v) in motorAbis) {
            val (target, sha) = v
            val name = "outpace-$motorVersion-$target"
            val tgz = File(temporaryDir, "$name.tar.gz")
            URI("https://github.com/outpace-stream/outpace-engine/releases/download/v$motorVersion/$name.tar.gz")
                .toURL().openStream().use { i -> tgz.outputStream().use { i.copyTo(it) } }
            val got = MessageDigest.getInstance("SHA-256").digest(tgz.readBytes()).joinToString("") { "%02x".format(it) }
            if (got != sha) throw GradleException("El motor $name no es el esperado: $got")
            project.copy {
                from(project.tarTree(project.resources.gzip(tgz))) { include("*/outpace") }
                eachFile { path = "liboutpace.so" }
                includeEmptyDirs = false
                into(File(out, abi))
            }
        }
    }
}
tasks.named("preBuild") { dependsOn(motorAce) }

android {
    namespace = "com.carbaxo.torrentbox"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.carbaxo.torrentbox"
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 34
        versionCode = if (ciBuild > 0) 1000 + ciBuild else 2
        versionName = if (ciBuild > 0) "2.$ciBuild" else "2.0-dev"
        // Con qué build de CI se compiló (0 = local); la app lo compara con la Release
        buildConfigField("int", "CI_BUILD", "$ciBuild")
        // Clave TMDB inyectada desde un secreto de CI (-PTMDB_KEY=...)
        buildConfigField("String", "TMDB_KEY", "\"${project.findProperty("TMDB_KEY") ?: ""}\"")
        // ID de cliente web de Google (para el login con Google, milestone sync)
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"${project.findProperty("GOOGLE_WEB_CLIENT_ID") ?: ""}\"")
    }

    // Firma estable (misma SHA-1 en cada build): hace falta para registrar la app
    // en Firebase, para que funcione el login con Google y, sobre todo, para que
    // Android acepte un APK nuevo como ACTUALIZACIÓN del ya instalado.
    //
    // La clave NO vive en el repositorio, que es público. Quien tenga la clave y su
    // contraseña puede firmar un APK que Android instalará encima de esta app, así
    // que va como secreto de CI y, en local, como fichero que no se versiona. Si no
    // hay clave, se compila igual: Android usa su clave de depuración por defecto,
    // pero el APK resultante NO servirá para actualizar los ya instalados.
    val keystoreFile = file(System.getenv("VIZPLAY_KEYSTORE") ?: "../vizplay.keystore")
    val keystorePass = System.getenv("VIZPLAY_KEYSTORE_PASSWORD")
        ?: project.findProperty("KEYSTORE_PASSWORD") as String?
    val aliasName = System.getenv("VIZPLAY_KEY_ALIAS")
        ?: project.findProperty("KEY_ALIAS") as String? ?: "vizplay"
    val aliasPass = System.getenv("VIZPLAY_KEY_PASSWORD")
        ?: project.findProperty("KEY_PASSWORD") as String? ?: keystorePass
    val canSign = keystoreFile.exists() && !keystorePass.isNullOrBlank()

    signingConfigs {
        if (canSign) {
            create("app") {
                storeFile = keystoreFile
                storePassword = keystorePass
                keyAlias = aliasName
                keyPassword = aliasPass
                // Con minSdk 24 el AGP firma SOLO con v2 (el esquema del bloque de
                // firma), porque v2 existe justo desde Android 7.0. Se fuerza v1
                // (la firma JAR de META-INF) además de v2 por dos motivos:
                // instaladores de algunos Android TV baratos verifican v2 mal y
                // rechazan el APK con "App no instalada", y sin v1 ni keytool ni
                // jarsigner pueden leer quién firmó el APK, que es justo lo que
                // hace falta para diagnosticar un fallo de instalación.
                // El certificado es el mismo, así que la identidad de firma NO
                // cambia: sigue actualizando las instalaciones existentes.
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        // findByName y no getByName: sin clave la configuración no existe, y
        // getByName reventaría la compilación en vez de recurrir a la de
        // depuración, que es lo que se quiere para quien clone el repo.
        debug {
            signingConfigs.findByName("app")?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("app")?.let { signingConfig = it }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        // media3 marca su API de Cast/ExoPlayer como "unstable"; se acepta en todo
        // el módulo para no anotar cada función que la usa.
        freeCompilerArgs += "-opt-in=androidx.media3.common.util.UnstableApi"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "3g"
            it.setForkEvery(1)
            it.maxParallelForks = 2
        }
    }
    sourceSets["main"].jniLibs.srcDir(motorDir)
    packaging {
        jniLibs {
            // Android solo ejecuta el motor si está suelto en el disco, no dentro del APK
            useLegacyPackaging = true
            keepDebugSymbols += "**/liboutpace.so"
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    // Animación del foco en la tele (anillo + zoom al enfocar con el mando)
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // Descargas propias: worker en primer plano que sobrevive a cerrar la app
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // Reproductor
    implementation("androidx.media3:media3-exoplayer:1.5.0")
    // HLS va en su PROPIO artefacto: sin esto un .m3u8 no se reproduce, y los
    // canales de TV en directo son todos HLS.
    implementation("androidx.media3:media3-exoplayer-hls:1.5.0")
    implementation("androidx.media3:media3-ui:1.5.0")
    // El audio que Android no trae: DTS, DTS-HD, TrueHD, AC3 y E-AC3, por FFmpeg (como
    // VLC). Es GPL v3, y su versión tiene que ser LA MISMA que la de media3.
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")

    // Chromecast — el diálogo de Cast necesita AppCompat. Sin media3-cast a propósito:
    // su CastPlayer cierra la app con lo que no ha enviado él (ver CastManager)
    implementation("com.google.android.gms:play-services-cast-framework:22.0.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.mediarouter:mediarouter:1.7.0")

    // Cliente HTTP para la búsqueda (apibay) y TMDB
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Carga de imágenes (carátulas TMDB)
    implementation("io.coil-kt:coil-compose:2.7.0")

    // Cifrado del token de Real-Debrid en disco
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Firebase: login con Google + Firestore (sincroniza con la cuenta del PC)
    implementation(platform("com.google.firebase:firebase-bom:33.5.1"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.google.android.gms:play-services-auth:21.2.0")

    // Entrar con un QR: pintarlo (zxing) y leerlo (el lector de Google, que no pide
    // permiso de cámara)
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")

    // Pruebas de las reglas (visto, packs, qué se manda a la tele): sin Android
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.work:work-testing:2.9.1")
    testImplementation("org.json:json:20240303")
    // Capturas de las pantallas sin emulador (CapturasTest)
    testImplementation("org.robolectric:robolectric:4.13")
    // El reproductor de verdad, en un emulador (AudioTest)
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
