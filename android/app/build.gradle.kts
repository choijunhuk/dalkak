import java.util.concurrent.Callable
import com.android.build.api.artifact.SingleArtifact

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.dalkak"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.dalkak"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "app.dalkak.M2bInstrumentation"
    }

    flavorDimensions += "dist"
    productFlavors {
        create("play") {
            dimension = "dist"
            buildConfigField("boolean", "IS_FULL", "false")
        }
        create("full") {
            dimension = "dist"
            applicationIdSuffix = ".full"
            buildConfigField("boolean", "IS_FULL", "true")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":engine"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.vaadin.external.google:android-json:0.0.20131108.vaadin1")
}

// The merged manifest is what ships. The source manifest test cannot see permissions and components that
// libraries add, nor `uses-permission-sdk-23`, so this reads the merged file of each variant (debug and release) and
// compares it with an allow list. A library that adds a permission or an exported component fails the
// build until it is listed here with its protection and a reason in docs/DEVLOG.md.
val allowedPermissions = setOf(
    "android.permission.INTERNET",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
    "android.permission.RECEIVE_BOOT_COMPLETED",
    "android.permission.SCHEDULE_EXACT_ALARM",
    "android.permission.WAKE_LOCK",
    "android.permission.SYSTEM_ALERT_WINDOW",
    "android.permission.ACCESS_NOTIFICATION_POLICY",
    "android.permission.ACCESS_NETWORK_STATE",
    // The signature-level "<applicationId>.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION" that androidx.core adds is added per variant below.
)

// Every component in the merged manifest: its permission when it is exported, "-" when it is not exported.
val allowedComponents = mapOf(
    "app.dalkak.MainActivity" to "launcher",
    "app.dalkak.service.BackgroundService" to "-",
    // Bound by the system once the user allows notification access; not exported, and only the system holds the bind permission.
    "app.dalkak.triggers.DalkakNotificationListener" to "-",
    "app.dalkak.triggers.AlarmReceiver" to "-",
    // Home screen widget: not exported (the widget broadcasts come from the system process); the press receiver takes only this app's immutable pending intent.
    "app.dalkak.launchers.LauncherWidgetProvider" to "-",
    "app.dalkak.launchers.LauncherTapReceiver" to "-",
    // Quick settings tile: exported as the documentation requires, bindable only by the system (BIND_QUICK_SETTINGS_TILE).
    "app.dalkak.launchers.LauncherTileService" to "android.permission.BIND_QUICK_SETTINGS_TILE",
    // Widget configuration and tile preferences: started by the home screen and the system, so exported; it accepts only those two intents and checks its arguments.
    "app.dalkak.launchers.LauncherPickerActivity" to "picker",
    "app.dalkak.triggers.BootReceiver" to "-",
    "androidx.startup.InitializationProvider" to "-",
    // androidx.profileinstaller: exported on purpose so `adb` can trigger profile installs; only the shell may send.
    "androidx.profileinstaller.ProfileInstallReceiver" to "android.permission.DUMP",
)

androidComponents {
    onVariants { variant ->
        val capitalized = variant.name.replaceFirstChar { it.uppercase() }
        val verify = tasks.register("verifyMergedManifest$capitalized") {
            val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
            inputs.file(manifest)
            val applicationId = variant.applicationId
            val permissionsAllowed = allowedPermissions
            val componentsAllowed = allowedComponents
            doLast {
                val document = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
                    .newDocumentBuilder().parse(manifest.get().asFile)
                fun attr(element: org.w3c.dom.Element, name: String) = element.getAttribute("android:$name")
                val problems = mutableListOf<String>()
                val permissions = listOf("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m").flatMap { tag ->
                    val nodes = document.getElementsByTagName(tag)
                    (0 until nodes.length).map { attr(nodes.item(it) as org.w3c.dom.Element, "name") }
                }.toSet()
                val allowedHere = permissionsAllowed + "${applicationId.get()}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
                (permissions - allowedHere).forEach { problems += "permission not allowed: $it" }
                (allowedHere - permissions).forEach { problems += "allowed permission missing: $it" }
                val seen = mutableSetOf<String>()
                for (tag in listOf("activity", "activity-alias", "service", "receiver", "provider")) {
                    val nodes = document.getElementsByTagName(tag)
                    for (i in 0 until nodes.length) {
                        val element = nodes.item(i) as org.w3c.dom.Element
                        val name = attr(element, "name")
                        seen += name
                        val expected = componentsAllowed[name]
                        if (expected == null) {
                            problems += "component not allowed: $tag $name"
                            continue
                        }
                        val hasFilter = element.getElementsByTagName("intent-filter").length > 0
                        // A component with an intent filter and no exported attribute is exported on older targets.
                        val exported = if (element.hasAttribute("android:exported")) attr(element, "exported") == "true" else hasFilter
                        if (!element.hasAttribute("android:exported")) problems += "exported not stated: $name"
                        val protection = attr(element, "permission").ifEmpty { "-" }
                        when {
                            exported && (expected == "launcher" || expected == "picker") -> Unit
                            exported && protection == expected -> Unit
                            exported -> problems += "exported component without its protection: $name (permission=$protection)"
                            expected != "-" && expected != "launcher" && expected != "picker" -> problems += "component should be exported with $expected: $name"
                            expected == "picker" -> problems += "picker must be exported (the home screen and the system start it): $name"
                        }
                    }
                }
                (componentsAllowed.keys - seen).forEach { problems += "allowed component missing: $it" }
                // The system binds the listener only with this permission and this action; losing either silently ends notification triggers.
                val services = document.getElementsByTagName("service")
                val listener = (0 until services.length).map { services.item(it) as org.w3c.dom.Element }
                    .firstOrNull { attr(it, "name") == "app.dalkak.triggers.DalkakNotificationListener" }
                if (listener == null) {
                    problems += "notification listener service missing from the merged manifest"
                } else {
                    if (attr(listener, "permission") != "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE") {
                        problems += "notification listener without android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"
                    }
                    val actions = listener.getElementsByTagName("action")
                    val hasAction = (0 until actions.length).any {
                        attr(actions.item(it) as org.w3c.dom.Element, "name") == "android.service.notification.NotificationListenerService"
                    }
                    if (!hasAction) problems += "notification listener without the NotificationListenerService intent filter action"
                }
                // The exported picker answers two actions and nothing else; the tile and the widget provider keep theirs.
                fun actionsOf(component: String): Set<String>? {
                    for (tag in listOf("activity", "service", "receiver")) {
                        val nodes = document.getElementsByTagName(tag)
                        for (i in 0 until nodes.length) {
                            val element = nodes.item(i) as org.w3c.dom.Element
                            if (attr(element, "name") != component) continue
                            val actions = element.getElementsByTagName("action")
                            return (0 until actions.length).map { attr(actions.item(it) as org.w3c.dom.Element, "name") }.toSet()
                        }
                    }
                    return null
                }
                mapOf(
                    "app.dalkak.launchers.LauncherPickerActivity" to setOf(
                        "android.appwidget.action.APPWIDGET_CONFIGURE", "android.service.quicksettings.action.QS_TILE_PREFERENCES",
                    ),
                    "app.dalkak.launchers.LauncherTileService" to setOf("android.service.quicksettings.action.QS_TILE"),
                    "app.dalkak.launchers.LauncherWidgetProvider" to setOf("android.appwidget.action.APPWIDGET_UPDATE"),
                ).forEach { (component, wanted) ->
                    val found = actionsOf(component)
                    if (found != null && found != wanted) problems += "$component intent filter actions differ: $found"
                }
                if (problems.isNotEmpty()) {
                    throw GradleException("Merged manifest of $capitalized differs from the allow list in app/build.gradle.kts:\n" + problems.joinToString("\n") { "  - $it" })
                }
            }
        }
    }
}

// The gate runs the debug unit tests, so every variant's check (release ones too: the merged manifest of a
// release build needs no signing) hangs on them.
tasks.matching { it.name.matches(Regex("test(Play|Full)DebugUnitTest")) }.configureEach {
    dependsOn(Callable { tasks.matching { it.name.startsWith("verifyMergedManifest") }.toList() })
}
