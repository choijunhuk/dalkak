package app.dalkak.market

import app.dalkak.store.atomicWrite
import java.io.File
import java.io.IOException
import org.json.JSONException
import org.json.JSONObject

/**
 * Which market macro a copy was made from: `files/market/forks/<local macro id>.json` holds `{"macro_id": ...}`. Written when a
 * market macro is copied (the copy has no link of its own), read when the copy is uploaded, so the upload can say `forked_from`.
 * Source information only; the macro itself is the YAML file.
 *
 * Used by [MarketHub.recordFork] and [MarketHub.preparePublish]; no other store holds this. Read and written on the
 * Dalkak macro ids (`[a-z0-9-]`), nothing else of the macro.
 */
class MarketForks(private val directory: File) {
    /** The market id of the original, or null when the macro is not a copy (or the file cannot be read). */
    fun get(localId: String): String? {
        if (!ID.matches(localId)) return null
        return try {
            JSONObject(File(directory, "$localId.json").readText(Charsets.UTF_8)).getString("macro_id").takeIf { it.isNotEmpty() }
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        }
    }

    /** Throws [IOException] when it cannot be written. */
    fun put(localId: String, originMacroId: String) {
        require(ID.matches(localId)) { "올바른 매크로 id가 아닙니다." }
        atomicWrite(File(directory, "$localId.json"), JSONObject().put("macro_id", originMacroId).toString())
    }

    /** The macro is gone (or made again under the id): its record goes. */
    fun delete(localId: String) {
        if (!ID.matches(localId)) return
        try {
            java.nio.file.Files.deleteIfExists(File(directory, "$localId.json").toPath())
        } catch (_: IOException) {
            // A stale record only makes a later copy of the same id say "forked from" an original this account still has to have installed.
        }
    }

    private companion object {
        val ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    }
}
