package app.dalkak.market

import app.dalkak.store.atomicWrite
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import org.json.JSONException
import org.json.JSONObject

/** The anonymous account's tokens. Kept only in `files/market/session.json` (app private, `allowBackup=false`); never logged. */
data class MarketSession(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtSeconds: Long,
    val userId: String,
    /** The confirmed email of a linked account; null while the account is anonymous. */
    val email: String? = null,
) {
    override fun toString() = "MarketSession"
}

class SessionStore(private val file: File) {
    /** Null when there is no session, or the file cannot be read as one (the client then signs in again, once: it keeps the new session in memory even when the file cannot be written). */
    fun read(): MarketSession? = try {
        val json = JSONObject(file.readText(Charsets.UTF_8))
        // Every key is needed (the user id too: installs are tied to it). A file without one is a broken file.
        MarketSession(
            json.getString("access_token"), json.getString("refresh_token"), json.getLong("expires_at"),
            json.getString("user_id").also { if (it.isEmpty()) throw JSONException("no user id") },
            if (json.isNull("email")) null else json.getString("email"),
        )
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    }

    @Throws(IOException::class)
    fun write(session: MarketSession) {
        atomicWrite(
            file,
            JSONObject().put("access_token", session.accessToken).put("refresh_token", session.refreshToken)
                .put("expires_at", session.expiresAtSeconds).put("user_id", session.userId)
                .put("email", session.email ?: JSONObject.NULL).toString(),
        )
    }

    /** Removes the session (the account is gone). A file that is not there is fine. */
    fun clear() {
        java.nio.file.Files.deleteIfExists(file.toPath())
    }
}

/**
 * A random 128-bit id made once and kept in `files/market/device.json`. The server gets only [hash], the SHA-256 of
 * the id's hex text, as `device_hash`.
 */
class DeviceStore(private val file: File, private val random: () -> ByteArray = { ByteArray(16).also(SecureRandom()::nextBytes) }) {
    @Synchronized
    fun hash(): String {
        val id = read() ?: create()
        return sha256Hex(id)
    }

    private fun read(): String? = try {
        JSONObject(file.readText(Charsets.UTF_8)).getString("device_id").takeIf { ID.matches(it) }
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    }

    private fun create(): String {
        val id = random().joinToString("") { "%02x".format(it) }
        require(ID.matches(id))
        atomicWrite(file, JSONObject().put("device_id", id).toString())
        return id
    }

    private companion object {
        val ID = Regex("[0-9a-f]{32}")
    }
}

internal fun sha256Hex(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** `files/market/`: the session, the device id, the sync state and `links/`. */
class MarketFiles(val root: File) {
    val session = SessionStore(File(root, "session.json"))
    val device = DeviceStore(File(root, "device.json"))
    val syncState = SyncStateStore(File(root, "sync.json"))
    val linksDirectory = File(root, "links")
    val forksDirectory = File(root, "forks")
}
