/*
 * The desktop's own Compose UI — the player, lyrics, queue and the Home /
 * Explore / Library / Search pages.
 *
 * Packages and the resource class keep the `sharedui` naming they were written
 * with, so the desktop's imports did not move.
 */
val cmp = "1.10.3"

/**
 * What the desktop graph resolves, and what this module is compiled against.
 *
 * Skia's Matrix33 became an inline float[9] between skiko 0.9 and 0.15
 * (`makeTranslate` went from returning a Matrix33 to a name-mangled float[]
 * overload), so bytecode compiled against 0.9 linked its object call and
 * crashed with NoSuchMethodError on a desktop running 0.15 the first time a
 * lyric line grew. Compiling against the version the desktop actually resolves
 * keeps the compile-time link and the runtime link the same.
 */
val CMP_DESKTOP =
    // Haze 1.7.x, which the Windows build uses (see desktopApp/build.gradle.kts), was compiled
    // against a ShaderBrush.createShader that returns skia's Shader; 1.12 changed that return
    // type, so on 1.12 every blur dies with NoSuchMethodError. Windows stays on the plugin's
    // own 1.10.3 / skiko 0.9; only Linux moves to 1.12.
    if (System.getProperty("os.name").contains("Windows", ignoreCase = true)) "1.10.3" else "1.12.0"

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// material-icons-extended is tens of megabytes for a few dozen icons, so only the classes the
// desktop sources name are kept. An icon the scan misses is an unresolved reference at compile time.
val materialIconsExtended: Configuration by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
    }
}

dependencies {
    materialIconsExtended("org.jetbrains.compose.material:material-icons-extended-desktop:1.7.3")
}

val materialIconsSubset by tasks.registering(Jar::class) {
    val sources = files(
        fileTree("src") { include("**/*.kt") },
        fileTree(rootProject.file("desktopApp/src")) { include("**/*.kt") },
    )
    inputs.files(sources).withPathSensitivity(PathSensitivity.RELATIVE)
    archiveBaseName.set("material-icons-subset")
    from(materialIconsExtended.elements.map { jars -> jars.map { zipTree(it.asFile) } })
    includeEmptyDirs = false

    val referenced by lazy {
        val imported = Regex("""androidx\.compose\.material\.icons\.((?:automirrored\.)?[a-z]+)\.([A-Za-z0-9_]+)""")
        val qualified = Regex("""Icons\.(AutoMirrored\.)?(Default|Filled|Outlined|Rounded|Sharp|TwoTone)\.([A-Za-z0-9_]+)""")
        sources.files.flatMap { file ->
            val text = file.readText()
            imported.findAll(text).map { match ->
                match.groupValues[1].replace('.', '/') to match.groupValues[2]
            }.toList() + qualified.findAll(text).map { match ->
                val (mirrored, style, name) = match.destructured
                val directory = if (style == "Default") "filled" else style.lowercase()
                (if (mirrored.isEmpty()) directory else "automirrored/$directory") to name
            }.toList()
        }.map { (directory, name) -> "androidx/compose/material/icons/$directory/${name}Kt.class" }.toSet()
    }
    // The Kotlin module file is what makes the kept top-level properties resolvable.
    exclude { !it.isDirectory && !it.path.endsWith(".kotlin_module") && it.path !in referenced }
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    applyDefaultHierarchyTemplate()

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    sourceSets {
        // With one target this is simply the body of jvmMain.
        val jvmSharedMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(jvmSharedMain)

        commonMain.dependencies {
            api(project(":shared"))
            api("org.jetbrains.compose.runtime:runtime:$cmp")
            api("org.jetbrains.compose.foundation:foundation:$cmp")
            api("org.jetbrains.compose.animation:animation:$cmp")
            api("org.jetbrains.compose.ui:ui:$cmp")
            api("org.jetbrains.compose.material3:material3:1.7.3")
            api("org.jetbrains.compose.material:material-icons-core:1.7.3")
            api(files(materialIconsSubset.flatMap { it.archiveFile }))
            api("org.jetbrains.compose.components:components-resources:$cmp")
            api("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
            api("io.coil-kt.coil3:coil-compose:3.0.4")
            api("dev.chrisbanes.haze:haze:1.3.1")
            api("dev.chrisbanes.haze:haze-materials:1.3.1")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
        }
        // See CMP_DESKTOP above.
        jvmMain.dependencies {
            api("org.jetbrains.compose.ui:ui-desktop:$CMP_DESKTOP")
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation("junit:junit:4.13.2")
        }
    }
}

compose.resources {
    publicResClass = true
    // Pinned so the desktop's `Res` imports do not follow the module name.
    packageOfResClass = "com.music.bitchord.sharedui.resources"
    generateResClass = always
}
