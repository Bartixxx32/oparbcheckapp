package com.bartixxx.oneplusarbchecker.worker

/**
 * Decides what to do with notification alerts on a worker run.
 *
 * The stored notified-ids value has three distinct states:
 * - null: nothing was ever stored. That is either a truly first fetch
 *   (fresh install, worker never ran) or an existing user whose previous
 *   fetches never contained a notification alert for their device (for
 *   example only a device-specific alert for another model, or only
 *   banner alerts), so the old code never wrote anything.
 * - empty set: alerts were fetched before and there was nothing to
 *   notify about. The next alert is genuinely new.
 * - non-empty set: ids already notified (or silently seeded).
 *
 * Treating null/empty as "first fetch, seed silently" ate the first
 * relevant alert for every existing user in the second group.
 */
object AlertNotificationLogic {

    enum class Action {
        /** First fetch with nothing to notify: store an empty set. */
        INITIALIZE_EMPTY,

        /** Truly first fetch: store current ids, notify about none. */
        SEED_SILENTLY,

        /** Notify about [Result.newAlertIds] and store the updated set. */
        NOTIFY_NEW,

        /** Nothing new. */
        NONE
    }

    data class Result(
        val action: Action,
        val newAlertIds: List<String> = emptyList(),
        val idsToStore: Set<String>? = null
    )

    fun decide(
        storedIds: Set<String>?,
        notifyAlertIds: List<String>,
        hasRunBefore: Boolean
    ): Result {
        if (storedIds == null) {
            return when {
                notifyAlertIds.isEmpty() -> Result(
                    action = Action.INITIALIZE_EMPTY,
                    idsToStore = emptySet()
                )
                // Fresh install: do not spam notifications for alerts
                // that already existed before the app was installed.
                // They still show as a banner in the app.
                !hasRunBefore -> Result(
                    action = Action.SEED_SILENTLY,
                    idsToStore = notifyAlertIds.toSet()
                )
                // Existing user, previous fetches simply had no
                // notification alert for this device. This alert is
                // new to them and must notify.
                else -> Result(
                    action = Action.NOTIFY_NEW,
                    newAlertIds = notifyAlertIds,
                    idsToStore = notifyAlertIds.toSet()
                )
            }
        }

        val newAlertIds = notifyAlertIds.filter { it !in storedIds }
        return if (newAlertIds.isEmpty()) {
            Result(action = Action.NONE)
        } else {
            Result(
                action = Action.NOTIFY_NEW,
                newAlertIds = newAlertIds,
                idsToStore = storedIds + newAlertIds
            )
        }
    }
}
