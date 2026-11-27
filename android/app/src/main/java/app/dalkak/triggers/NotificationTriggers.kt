package app.dalkak.triggers

import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * A posted notification as the listener reports it. Nothing here is Android: the listener fills it in and
 * these rules decide. The content is personal data: it goes into trigger values (clipped there) and nowhere
 * else, and it is never logged.
 */
data class NotificationInfo(
    /** The system's key of the notification; the same key posted again is an update of it. */
    val key: String,
    val packageName: String,
    val title: String,
    /** The body that goes into `trigger.text`: the expanded one (big text, or the lines of an inbox style), else the plain one. */
    val text: String,
    val postedAtMillis: Long,
    /** `FLAG_ONGOING_EVENT`: a notification of something that is going on (a player, a download, a call). */
    val ongoing: Boolean = false,
    /** `FLAG_GROUP_SUMMARY`: the line that stands for a group whose members are posted on their own. */
    val groupSummary: Boolean = false,
    /** The plain one-line body (`EXTRA_TEXT`). Only the filter reads it, for a keyword that the expanded body leaves out. */
    val shortText: String = "",
)

object NotificationRules {
    /**
     * Whether a notification can start a macro at all. The app's own notifications are ignored (a macro that
     * notifies would start itself without end, and the foreground service notice is always there), and so are
     * ongoing notifications (they change all the time without anything being "received") and group summaries
     * (their members arrive as notifications of their own, so the summary would run a macro twice for one message).
     */
    fun relevant(info: NotificationInfo, ownPackage: String): Boolean =
        info.packageName != ownPackage && !info.ongoing && !info.groupSummary

    /**
     * [NotificationReceived.app] is compared exactly; [NotificationReceived.textContains] is a plain substring (no
     * pattern) of the title, the body or the plain one-line body, compared without regard to upper and lower case
     * (`ignoreCase`, which folds each character, so it does not depend on the device language).
     */
    fun matches(spec: TriggerSpec.NotificationReceived, info: NotificationInfo): Boolean =
        (spec.app.isEmpty() || spec.app == info.packageName) &&
            (spec.textContains.isEmpty() ||
                info.title.contains(spec.textContains, ignoreCase = true) || info.text.contains(spec.textContains, ignoreCase = true) ||
                info.shortText.contains(spec.textContains, ignoreCase = true))
}

/**
 * Remembers what each notification key last showed, so the same notification posted again with the same
 * content (apps refresh their notifications for no visible reason, and a reconnect of the listener or a new
 * process repeats them) does not run a macro again, while a changed content does. The only thing that makes it
 * forget a key is the removal of the notification ([forget]). The bound is far above the number of
 * notifications that can be showing; past it the oldest-posted key goes first. What is kept is a digest of the
 * content, so a long body costs 32 bytes.
 */
class NotificationDedupe(private val capacity: Int = DEFAULT_CAPACITY) {
    private val seen = object : LinkedHashMap<String, ByteBuffer>(16, 0.75f) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteBuffer>) = size > capacity
    }

    private fun digest(info: NotificationInfo): ByteBuffer {
        val sha = MessageDigest.getInstance("SHA-256")
        // Every field is followed by a length, so two contents cannot run together into one.
        listOf(info.packageName, info.title, info.text, info.shortText).forEach {
            sha.update(it.toByteArray(Charsets.UTF_8))
            sha.update(it.length.toString().toByteArray())
            sha.update(0)
        }
        return ByteBuffer.wrap(sha.digest())
    }

    /** True when [info] is new or changed since it was last seen (and remembers it); false for a repeat. */
    @Synchronized
    fun isNew(info: NotificationInfo): Boolean {
        val content = digest(info)
        if (seen[info.key] == content) return false
        // Taken out first so that the key counts as the newest in the order of the map.
        seen.remove(info.key)
        seen[info.key] = content
        return true
    }

    /** Notes a notification that is showing already (nothing starts): its repost with the same content is a repeat. */
    @Synchronized
    fun remember(info: NotificationInfo) {
        isNew(info)
    }

    @Synchronized
    fun forget(key: String) {
        seen.remove(key)
    }

    companion object {
        /**
         * Android keeps few notifications showing per app (the platform's own cap is 50 per package) and a device
         * has a few dozen apps that post, so a few hundred is the most that can be showing. 4096 is more than ten
         * times that and costs about a megabyte (key + 32 bytes each).
         */
        const val DEFAULT_CAPACITY = 4096
    }
}
