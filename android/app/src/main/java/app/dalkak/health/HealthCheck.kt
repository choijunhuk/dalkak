package app.dalkak.health

/**
 * The status check as a pure function: what the macros use and what the device says go in, the list of
 * items and the overall state come out. Nothing here touches Android, so every rule can be tested.
 */

enum class HealthLevel { OK, ATTENTION, STOPPED }

enum class HealthItemId {
    SERVICE, BATTERY_OPTIMIZATION, EXACT_ALARM, NOTIFICATIONS, INTENT_SETTING,
    INTERRUPTED_RUNS, TRIGGER_PROBLEMS, UNREADABLE_FILES, SCHEDULE_SAVE_FAILED, LEDGER_DAMAGE, LEDGER_UNREADABLE,
    ALARMS_NOT_SET, OUTCOMES_PENDING, DELETIONS_PENDING, OVERLAY_PERMISSION, POLICY_ACCESS,
    NOTIFICATION_ACCESS, WIFI_NAME_UNSUPPORTED, UNDELIVERED, DELIVERY_QUEUED,
    SMS_RECEIVE_PERMISSION, SMS_SEND_PERMISSION,
}

/** What the button of an item does. Items that are fine have none. */
enum class HealthAction {
    RESTART_SERVICE, OPEN_BATTERY_SETTINGS, OPEN_EXACT_ALARM_SETTINGS, REQUEST_NOTIFICATIONS,
    OPEN_DEVELOPER_SETTINGS, OPEN_RUNS, OPEN_EDITOR, OPEN_OVERLAY_SETTINGS, OPEN_POLICY_SETTINGS, OPEN_NOTIFICATION_ACCESS_SETTINGS,
    REQUEST_SMS_PERMISSION,
}

data class HealthItem(
    val id: HealthItemId,
    val level: HealthLevel,
    /** A count the text shows (interrupted runs, unreadable files, problem triggers). */
    val count: Int = 0,
    val action: HealthAction? = null,
    /** The macro the button opens, when it opens one. */
    val target: String? = null,
    /** A second number the text shows (hours since the oldest request that could not be delivered). */
    val detail: Long = 0,
)

data class HealthReport(val items: List<HealthItem>, val level: HealthLevel, val usesBackground: Boolean) {
    companion object {
        val Empty = HealthReport(emptyList(), HealthLevel.OK, false)
    }
}

data class HealthInput(
    /** An enabled macro waits for something that needs the foreground service. */
    val needsService: Boolean,
    val usesExactTime: Boolean,
    val usesIntentTrigger: Boolean,
    /** An enabled macro sends notifications. */
    val usesNotifications: Boolean,
    val serviceRunning: Boolean,
    val batteryOptimizationIgnored: Boolean,
    val canScheduleExactAlarms: Boolean,
    val notificationsAllowed: Boolean,
    val intentTriggersEnabled: Boolean,
    /** Runs the app had to finish itself in the last 24 hours: interrupted, not started, dropped, missed. */
    val systemIssuesLast24h: Int,
    /** The macro with the newest of those records. */
    val latestIssueMacroId: String? = null,
    val problemTriggers: Int,
    /** A macro whose trigger could not be registered as written. */
    val firstProblemMacroId: String? = null,
    val unreadableFiles: Int,
    /** A file that cannot run. */
    val firstUnreadableId: String? = null,
    /** The alarm schedule could not be written the last time it was changed. */
    val scheduleSaveFailed: Boolean = false,
    /** Damaged ledger files put aside in the last 24 hours. */
    val ledgerDamage: Int = 0,
    /** The ledger cannot be read: the firings it holds wait. */
    val ledgerUnreadable: Boolean = false,
    /** Alarms Android refused to set (they are set again at every chance). */
    val unarmedAlarms: Int = 0,
    /** Outcomes whose record is not written yet (storage fails; they are written when it works again). */
    val pendingOutcomes: Int = 0,
    /** Macros the user deleted whose file or records could not be removed yet (they are tried again). */
    val pendingDeletions: Int = 0,
    /** An enabled macro opens a screen (app.open, url.open, settings.open_panel). */
    val opensScreens: Boolean = false,
    /** "Display over other apps" is allowed: the screen then opens from the background. */
    val overlayAllowed: Boolean = true,
    /** The notice that opens the screen when the overlay is off can be shown (notifications on, channel not off). */
    val openNoticeAllowed: Boolean = true,
    /** An enabled macro may switch the ringer to silent. */
    val usesSilentRinger: Boolean = false,
    /** Do Not Disturb access is allowed. */
    val policyAccessAllowed: Boolean = true,
    /** An enabled macro waits for `notification.received`. */
    val usesNotificationTrigger: Boolean = false,
    /** The user allowed this app to read notifications (system settings, "notification access"). */
    val notificationAccessAllowed: Boolean = true,
    /** An enabled macro waits for `sms.received` (the `full` build only; always false in `play`). */
    val usesSmsReceive: Boolean = false,
    val smsReceiveAllowed: Boolean = true,
    /** An enabled macro has an `sms.send` step (the `full` build only). */
    val usesSmsSend: Boolean = false,
    val smsSendAllowed: Boolean = true,
    /** Wi-Fi triggers that name a network (`ssid`): not supported yet, so not registered. */
    val unsupportedSsidTriggers: Int = 0,
    val firstUnsupportedSsidMacroId: String? = null,
    /** Queued requests that could not be delivered and were not looked at yet. */
    val undelivered: Int = 0,
    /** Whole hours since the oldest of those was given up on. */
    val oldestUndeliveredHours: Long = 0,
    val oldestUndeliveredMacroId: String? = null,
    /** Queued requests waiting for a network (or for their next try). */
    val queuedDeliveries: Int = 0,
)

object HealthCheck {
    fun evaluate(input: HealthInput): HealthReport {
        val items = buildList {
            if (input.needsService) {
                add(
                    if (input.serviceRunning) HealthItem(HealthItemId.SERVICE, HealthLevel.OK)
                    else HealthItem(HealthItemId.SERVICE, HealthLevel.STOPPED, action = HealthAction.RESTART_SERVICE),
                )
                add(
                    if (input.batteryOptimizationIgnored) HealthItem(HealthItemId.BATTERY_OPTIMIZATION, HealthLevel.OK)
                    else HealthItem(HealthItemId.BATTERY_OPTIMIZATION, HealthLevel.ATTENTION, action = HealthAction.OPEN_BATTERY_SETTINGS),
                )
            }
            if (input.usesExactTime) {
                add(
                    if (input.canScheduleExactAlarms) HealthItem(HealthItemId.EXACT_ALARM, HealthLevel.OK)
                    else HealthItem(HealthItemId.EXACT_ALARM, HealthLevel.ATTENTION, action = HealthAction.OPEN_EXACT_ALARM_SETTINGS),
                )
            }
            if (input.needsService || input.usesNotifications) {
                add(
                    if (input.notificationsAllowed) HealthItem(HealthItemId.NOTIFICATIONS, HealthLevel.OK)
                    else HealthItem(HealthItemId.NOTIFICATIONS, HealthLevel.ATTENTION, action = HealthAction.REQUEST_NOTIFICATIONS),
                )
            }
            if (input.usesIntentTrigger) {
                add(
                    if (input.intentTriggersEnabled) HealthItem(HealthItemId.INTENT_SETTING, HealthLevel.OK)
                    else HealthItem(HealthItemId.INTENT_SETTING, HealthLevel.ATTENTION, action = HealthAction.OPEN_DEVELOPER_SETTINGS),
                )
            }
            if (input.opensScreens) {
                add(
                    if (input.overlayAllowed) HealthItem(HealthItemId.OVERLAY_PERMISSION, HealthLevel.OK)
                    // count 1: the notice that stands in for the overlay is off too, so the screen cannot open at all.
                    else HealthItem(
                        HealthItemId.OVERLAY_PERMISSION, HealthLevel.ATTENTION, count = if (input.openNoticeAllowed) 0 else 1,
                        action = HealthAction.OPEN_OVERLAY_SETTINGS,
                    ),
                )
            }
            if (input.usesSilentRinger) {
                add(
                    if (input.policyAccessAllowed) HealthItem(HealthItemId.POLICY_ACCESS, HealthLevel.OK)
                    else HealthItem(HealthItemId.POLICY_ACCESS, HealthLevel.ATTENTION, action = HealthAction.OPEN_POLICY_SETTINGS),
                )
            }
            if (input.usesNotificationTrigger) {
                add(
                    if (input.notificationAccessAllowed) HealthItem(HealthItemId.NOTIFICATION_ACCESS, HealthLevel.OK)
                    else HealthItem(HealthItemId.NOTIFICATION_ACCESS, HealthLevel.ATTENTION, action = HealthAction.OPEN_NOTIFICATION_ACCESS_SETTINGS),
                )
            }
            if (input.usesSmsReceive) {
                add(
                    if (input.smsReceiveAllowed) HealthItem(HealthItemId.SMS_RECEIVE_PERMISSION, HealthLevel.OK)
                    else HealthItem(HealthItemId.SMS_RECEIVE_PERMISSION, HealthLevel.ATTENTION, action = HealthAction.REQUEST_SMS_PERMISSION),
                )
            }
            if (input.usesSmsSend) {
                add(
                    if (input.smsSendAllowed) HealthItem(HealthItemId.SMS_SEND_PERMISSION, HealthLevel.OK)
                    else HealthItem(HealthItemId.SMS_SEND_PERMISSION, HealthLevel.ATTENTION, action = HealthAction.REQUEST_SMS_PERMISSION),
                )
            }
            if (input.unsupportedSsidTriggers > 0) {
                add(HealthItem(
                        HealthItemId.WIFI_NAME_UNSUPPORTED, HealthLevel.ATTENTION, input.unsupportedSsidTriggers, HealthAction.OPEN_EDITOR,
                        input.firstUnsupportedSsidMacroId,
                    ))
            }
            if (input.problemTriggers > 0) {
                add(HealthItem(
                        HealthItemId.TRIGGER_PROBLEMS, HealthLevel.ATTENTION, input.problemTriggers, HealthAction.OPEN_EDITOR,
                        input.firstProblemMacroId,
                    ))
            }
            if (input.unreadableFiles > 0) {
                add(HealthItem(
                        HealthItemId.UNREADABLE_FILES, HealthLevel.ATTENTION, input.unreadableFiles, HealthAction.OPEN_EDITOR,
                        input.firstUnreadableId,
                    ))
            }
            if (input.undelivered > 0) {
                add(HealthItem(
                    HealthItemId.UNDELIVERED, HealthLevel.ATTENTION, input.undelivered, HealthAction.OPEN_RUNS,
                    input.oldestUndeliveredMacroId, input.oldestUndeliveredHours,
                ))
            }
            // Only information: a waiting request is not a fault, it is what the queue is for.
            if (input.queuedDeliveries > 0) add(HealthItem(HealthItemId.DELIVERY_QUEUED, HealthLevel.OK, input.queuedDeliveries))
            if (input.scheduleSaveFailed) add(HealthItem(HealthItemId.SCHEDULE_SAVE_FAILED, HealthLevel.ATTENTION))
            if (input.ledgerUnreadable) add(HealthItem(HealthItemId.LEDGER_UNREADABLE, HealthLevel.ATTENTION))
            if (input.ledgerDamage > 0) add(HealthItem(HealthItemId.LEDGER_DAMAGE, HealthLevel.ATTENTION, input.ledgerDamage))
            if (input.unarmedAlarms > 0) add(HealthItem(HealthItemId.ALARMS_NOT_SET, HealthLevel.ATTENTION, input.unarmedAlarms))
            if (input.pendingOutcomes > 0) add(HealthItem(HealthItemId.OUTCOMES_PENDING, HealthLevel.ATTENTION, input.pendingOutcomes))
            if (input.pendingDeletions > 0) add(HealthItem(HealthItemId.DELETIONS_PENDING, HealthLevel.ATTENTION, input.pendingDeletions))
            // Shown even when nothing is wrong: "no interrupted runs" is the fact the user wants to see.
            add(
                if (input.systemIssuesLast24h > 0) {
                    HealthItem(
                        HealthItemId.INTERRUPTED_RUNS, HealthLevel.ATTENTION, input.systemIssuesLast24h, HealthAction.OPEN_RUNS,
                        input.latestIssueMacroId,
                    )
                } else HealthItem(HealthItemId.INTERRUPTED_RUNS, HealthLevel.OK),
            )
        }
        val level = when {
            items.any { it.level == HealthLevel.STOPPED } -> HealthLevel.STOPPED
            items.any { it.level == HealthLevel.ATTENTION } -> HealthLevel.ATTENTION
            else -> HealthLevel.OK
        }
        return HealthReport(items, level, input.needsService)
    }
}
