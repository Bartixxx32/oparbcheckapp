package com.bartixxx.oneplusarbchecker

import com.bartixxx.oneplusarbchecker.worker.AlertNotificationLogic
import com.bartixxx.oneplusarbchecker.worker.AlertNotificationLogic.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class AlertNotificationLogicTest {

    @Test
    fun `first fetch with no notification alerts initializes empty set`() {
        // e.g. only a banner alert, or only another device's alert:
        // this must be recorded, so the next alert is not eaten as
        // a "first fetch".
        val result = AlertNotificationLogic.decide(
            storedIds = null,
            notifyAlertIds = emptyList(),
            hasRunBefore = false
        )
        assertEquals(Action.INITIALIZE_EMPTY, result.action)
        assertEquals(emptySet<String>(), result.idsToStore)
    }

    @Test
    fun `fresh install seeds existing alerts silently`() {
        val result = AlertNotificationLogic.decide(
            storedIds = null,
            notifyAlertIds = listOf("alert_op16"),
            hasRunBefore = false
        )
        assertEquals(Action.SEED_SILENTLY, result.action)
        assertEquals(setOf("alert_op16"), result.idsToStore)
        assertEquals(emptyList<String>(), result.newAlertIds)
    }

    @Test
    fun `existing user with nothing stored still gets notified`() {
        // Regression: non-OP16 user, previous fetches had no
        // notification alert for their device, so nothing was ever
        // stored. The first all-device alert must notify, not be
        // silently seeded.
        val result = AlertNotificationLogic.decide(
            storedIds = null,
            notifyAlertIds = listOf("alert_new_year"),
            hasRunBefore = true
        )
        assertEquals(Action.NOTIFY_NEW, result.action)
        assertEquals(listOf("alert_new_year"), result.newAlertIds)
        assertEquals(setOf("alert_new_year"), result.idsToStore)
    }

    @Test
    fun `initialized empty set notifies about next alert`() {
        val result = AlertNotificationLogic.decide(
            storedIds = emptySet(),
            notifyAlertIds = listOf("alert_new_year"),
            hasRunBefore = true
        )
        assertEquals(Action.NOTIFY_NEW, result.action)
        assertEquals(listOf("alert_new_year"), result.newAlertIds)
        assertEquals(setOf("alert_new_year"), result.idsToStore)
    }

    @Test
    fun `only unseen alerts notify`() {
        val result = AlertNotificationLogic.decide(
            storedIds = setOf("alert_op16"),
            notifyAlertIds = listOf("alert_op16", "alert_new_year"),
            hasRunBefore = true
        )
        assertEquals(Action.NOTIFY_NEW, result.action)
        assertEquals(listOf("alert_new_year"), result.newAlertIds)
        assertEquals(setOf("alert_op16", "alert_new_year"), result.idsToStore)
    }

    @Test
    fun `already notified alerts do nothing`() {
        val result = AlertNotificationLogic.decide(
            storedIds = setOf("alert_op16"),
            notifyAlertIds = listOf("alert_op16"),
            hasRunBefore = true
        )
        assertEquals(Action.NONE, result.action)
        assertEquals(null, result.idsToStore)
    }
}
