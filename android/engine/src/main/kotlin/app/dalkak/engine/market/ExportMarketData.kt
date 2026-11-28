package app.dalkak.engine.market

import java.io.File

/**
 * `:engine:exportMarketData` entry point. Args: output directory, golden corpus directory. Writes
 * `registry.json` and copies the corpus to `golden/` for the server tests (market design section 3).
 */
fun main(args: Array<String>) {
    require(args.size == 2) { "usage: <outputDir> <goldenDir>" }
    val out = File(args[0])
    out.deleteRecursively()
    out.mkdirs()
    File(out, "registry.json").writeText(MarketJson.write(MarketRegistry.toJson()))
    File(args[1]).copyRecursively(File(out, "golden"))
}
