package com.nodal.app.data.communication

import com.nodal.app.data.communication.CommunicationOwnership.Mode
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class CommunicationOwnershipTest {
    @Test fun defaultOptOutKeepsForegroundCommunicationAvailable() {
        val owner = CommunicationOwnership()
        val ui = Any()
        assertFalse(CommunicationPreferences().enabled)
        assertFalse(CommunicationPreferences().previews)
        owner.visible(ui)
        assertEquals(Mode.FOREGROUND, owner.mode)
        assertNull(owner.request(bluetoothReady = true))
        owner.hidden(ui)
        assertEquals(Mode.STOPPED, owner.mode)
    }

    @Test fun serviceRequiresVisibleUiPermissionAndLiveStartTicket() {
        val owner = CommunicationOwnership()
        owner.authorize(true)
        assertNull(owner.request(bluetoothReady = true))
        owner.visible(Any())
        assertNull(owner.request(bluetoothReady = false))
        val request = checkNotNull(owner.request(bluetoothReady = true))
        assertNull(owner.request(bluetoothReady = true))
        assertFalse(owner.checkPromotion(request, bluetoothReady = false))
        owner.ended(request)
        assertFalse(owner.checkPromotion(request, bluetoothReady = true))
        assertEquals(Mode.FOREGROUND, owner.mode)
        assertNotNull(owner.request(bluetoothReady = true))
    }

    @Test fun activityRecreationAndServiceHandoffUseOneEffectiveOwner() {
        val owner = CommunicationOwnership()
        val first = Any()
        val second = Any()
        owner.visible(first)
        owner.authorize(true)
        val ticket = checkNotNull(owner.request(bluetoothReady = true))
        assertTrue(owner.checkPromotion(ticket, bluetoothReady = true))
        assertTrue(owner.promoted(ticket))
        assertEquals(Mode.FOREGROUND, owner.mode)
        owner.hidden(first)
        assertEquals(Mode.BACKGROUND, owner.mode)
        owner.visible(second)
        owner.hidden(first)
        assertEquals(Mode.FOREGROUND, owner.mode)
        assertNull(owner.request(bluetoothReady = true))
        owner.hidden(second)
        owner.authorize(false)
        assertEquals(Mode.STOPPED, owner.mode)
        assertFalse(owner.promoted(ticket))
    }

    @Test fun staleServiceShutdownDoesNotRemoveNewOwnerAndRestoreBlocksPromotion() {
        val owner = CommunicationOwnership()
        val ui = Any()
        owner.authorize(true)
        owner.visible(ui)
        val old = checkNotNull(owner.request(bluetoothReady = true))
        owner.ended(old)
        val fresh = checkNotNull(owner.request(bluetoothReady = true))
        owner.ended(old)
        assertTrue(owner.promoted(fresh))
        owner.hidden(ui)
        assertEquals(Mode.BACKGROUND, owner.mode)
        owner.maintaining = true
        owner.clearService()
        assertEquals(Mode.STOPPED, owner.mode)
        assertFalse(owner.checkPromotion(fresh, bluetoothReady = true))
        val recreated = CommunicationOwnership()
        assertFalse(recreated.checkPromotion(fresh, bluetoothReady = true))
    }

    @Test fun scanWindowsUseCooldownAndBackOffAfterFailures() {
        var time = 0L
        val schedule = BackgroundDiscoverySchedule({ time }) { 20_000 }
        assertTrue(schedule.openWindow())
        time = 94_999
        assertFalse(schedule.openWindow())
        time++
        assertTrue(schedule.openWindow())
        schedule.failed()
        time += 139_999
        assertFalse(schedule.openWindow())
        time++
        assertTrue(schedule.openWindow())
        schedule.failed()
        time += 140_000
        assertFalse(schedule.openWindow())
        schedule.available()
        assertTrue(schedule.openWindow())
    }

    @Test fun notificationPermissionAndVisibleConversationGatePresentation() {
        val owner = UUID.randomUUID()
        val a = ChatTarget(owner, UUID.randomUUID())
        val b = ChatTarget(owner, UUID.randomUUID())
        assertFalse(shouldNotifyMessage(false, a, null))
        assertFalse(shouldNotifyMessage(true, a, a))
        assertTrue(shouldNotifyMessage(true, a, b))
        assertTrue(shouldNotifyMessage(true, a, null))
    }
}
