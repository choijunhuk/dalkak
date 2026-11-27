package app.dalkak.triggers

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
    val text: String,
    val postedAtMillis: Long,
    /** `FLAG_ONGOING_EVENT`: a notification of something that is going on (a player, a download, a call). */
    val ongoing: Boolean = false,
    /** `FLAG_GROUP_SUMMARY`: the line that stands for a group whose members are posted on their own. */
    val groupSummary: Boolean = false,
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
     * pattern) of the title or the text, compared without regard to upper and lower case (`ignoreCase`, which
     * folds each character, so it does not depend on the device language).
     */
    fun matches(spec: TriggerSpec.NotificationReceived, info: NotificationInfo): Boolean =
        (spec.app.isEmpty() || spec.app == info.packageName) &&
            (spec.textContains.isEmpty() ||
                info.title.contains(spec.textContains, ignoreCase = true) || info.text.contains(spec.textContains, ignoreCase = true))
}

/**
 * Remembers what each notification key last showed, so the same notification posted again with the same
 * content (apps refresh their notifications for no visible reason, and a listener reconnect repeats them) does
 * not run a macro again, while a changed content does. A removed notification is forgotten: a new one under the
 * same key is a new notification. Bounded: the oldest keys go first.
 */
class NotificationDedupe(private val capacity: Int = 256) {
    private data class Content(val packageName: String, val title: String, val text: String)

    private val seen = object : LinkedHashMap<String, Content>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Content>) = size > capacity
    }

    /** True when [info] is new or changed since it was last seen (and remembers it); false for a repeat. */
    @Synchronized
    fun isNew(info: NotificationInfo): Boolean {
        val content = Content(info.packageName, info.title, info.text)
        if (seen[info.key] == content) return false
        seen[info.key] = content
        return true
    }

    @Synchronized
    fun forget(key: String) {
        seen.remove(key)
    }
}
