import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/**
 * `:demonio` — el bot de PrivChat: un nodo sin pantalla que habla el mismo
 * cable que la app con el mismo codigo (`:nucleo`), pensado para un servidor
 * Linux o una Raspberry del propio usuario (docs/diseno-bots.md §5).
 *
 * Aporta lo que un servidor tiene que poner donde el telefono ponia Android:
 * sellado de claves por passphrase (no hay Keystore, §5.2), SQLCipher por
 * JDBC (§4.2), registro a stderr, y encima de eso la API local (§7) y el CLI.
 */
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

// La version del demonio es la de la app con la que comparte :nucleo
// (diseno-bots.md §10) y la que Cli.VERSION anuncia en `estado`. Aqui ademas
// nombra el paquete: distZip -> privchat-bot-<version>.zip, que es el
// fichero que se publica en la web con su SHA-256.
version = "2.36.1"

// 17 y no 11: los sockets de dominio Unix de la API local
// (`UnixDomainSocketAddress`) existen desde Java 16.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

application {
    mainClass.set("es.secureaudit.privchat.demonio.Cli")
    applicationName = "privchat-bot"
    // La `.so` de arti se busca en lib/native/<sistema>-<arquitectura> del
    // paquete instalado; el marcador se sustituye en los scripts de arranque
    // (abajo) por una expresion que lo calcula en la maquina de destino.
    applicationDefaultJvmArgs = listOf("-Djava.library.path=__NATIVO__")
}

dependencies {
    implementation(project(":nucleo"))
    implementation(libs.bouncycastle)
    implementation(libs.kotlinx.coroutines.core)
    // org.json es compileOnly en el nucleo (Android lo trae de fabrica); en
    // la JVM lo ponemos nosotros. El driver SQLite con SQLCipher dentro se
    // registra por ServiceLoader: el nucleo solo habla java.sql.
    implementation(libs.org.json)
    implementation(libs.sqlite.jdbc.cifrado)
    // QR de invitacion de canal y de verificacion, como PNG (Java puro).
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
}

/**
 * Los binarios nativos: un directorio por plataforma bajo `nativo/` **en la
 * raiz del arbol** (los produce `arti-jni/build-linux.sh` y
 * `cargo build --release`), copiados al paquete bajo `lib/native/`. No van al
 * repositorio: 10 MB por plataforma y ningun modulo Android los necesita.
 *
 * Estaban en `demonio/lib/`. Se subieron a la raiz al aparecer el escritorio,
 * que usa exactamente el mismo artefacto: dos copias son una copia que un dia
 * se queda con un arti viejo --por ejemplo sin vanguards-- sin que nada lo
 * diga.
 */
distributions {
    main {
        contents {
            from(rootProject.layout.projectDirectory.dir("nativo")) {
                into("lib/native")
                // + el Bluetooth del Buzón (ble-jni/, fase 3c), solo Linux.
                include("*/libprivchat_arti.so", "*/privchat_arti.dll", "linux-*/libprivchat_ble.so")
                includeEmptyDirs = false
            }
            from(layout.projectDirectory.file("privchat-bot.service")) { into("etc") }
            from(layout.projectDirectory.file("README.md"))
        }
    }
}

tasks.named<CreateStartScripts>("startScripts") {
    doLast {
        // Linux: linux-x86_64, linux-aarch64… (uname -s en minusculas y uname -m).
        // El script de Gradle escapa DEFAULT_JVM_OPTS antes de usarlo (nada de
        // $VAR ni $(cmd) dentro sobrevive), asi que se sustituye la asignacion
        // entera por una con comillas dobles: el shell la expande al asignar y
        // lo que llega a java es ya la ruta real de esta maquina.
        unixScript.writeText(
            unixScript.readText().replace(
                Regex("DEFAULT_JVM_OPTS=.*"),
                Regex.escapeReplacement(
                    "DEFAULT_JVM_OPTS=\"-Djava.library.path=\$APP_HOME/lib/native/\$(uname -s | tr '[:upper:]' '[:lower:]')-\$(uname -m)\"",
                ),
            ),
        )
        windowsScript.writeText(
            windowsScript.readText().replace("__NATIVO__", "%APP_HOME%\\lib\\native\\windows-x86_64"),
        )
    }
}

// `gradle :demonio:run` en la maquina de desarrollo: la biblioteca nativa
// de esta plataforma, directamente del directorio del modulo.
tasks.named<JavaExec>("run") {
    val so = System.getProperty("os.name").lowercase()
    val plataforma = when {
        so.startsWith("windows") -> "windows-x86_64"
        else -> "linux-" + System.getProperty("os.arch").let { if (it == "amd64") "x86_64" else it }
    }
    systemProperty(
        "java.library.path",
        rootProject.layout.projectDirectory.dir("nativo/$plataforma").asFile.absolutePath,
    )
    standardInput = System.`in`
}

tasks.withType<Test>().configureEach {
    val so = System.getProperty("os.name").lowercase()
    val plataforma = if (so.startsWith("windows")) "windows-x86_64" else "linux-x86_64"
    systemProperty(
        "java.library.path",
        rootProject.layout.projectDirectory.dir("nativo/$plataforma").asFile.absolutePath,
    )
}
