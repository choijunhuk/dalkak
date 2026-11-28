plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("org.snakeyaml:snakeyaml-engine:3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

tasks.test {
    useJUnitPlatform()
}

// registry.json and the golden corpus for the market server's tests (M4a-1 reads build/market-data/).
val goldenDir = layout.projectDirectory.dir("src/test/resources/market-golden")
val marketDataDir = layout.buildDirectory.dir("market-data")
tasks.register<JavaExec>("exportMarketData") {
    group = "market"
    description = "Writes build/market-data/registry.json and copies the golden corpus."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("app.dalkak.engine.market.ExportMarketDataKt")
    inputs.dir(goldenDir)
    inputs.files(sourceSets["main"].runtimeClasspath)
    outputs.dir(marketDataDir)
    doFirst { args(marketDataDir.get().asFile.path, goldenDir.asFile.path) }
}
