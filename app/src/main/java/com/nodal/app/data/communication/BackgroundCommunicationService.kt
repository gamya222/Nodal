package com.nodal.app.data.communication

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
internal class BackgroundCommunicationService : Service() {
    @Inject lateinit var owner: CommunicationOwner
    @Inject lateinit var notifications: MessageNotifications
    private var ticket: Int? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            owner.enable(false)
            stopSelf()
            return START_NOT_STICKY
        }
        val requested = intent?.getIntExtra(TICKET, 0)
        if (requested == null || !owner.checkPromotion(requested)) {
            requested?.let(owner::rejected)
            if (ticket == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        try {
            startForeground(MessageNotifications.SERVICE_ID, notifications.ongoing(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            if (owner.promoted(requested)) ticket = requested else stopSelfResult(startId)
        } catch (_: IllegalStateException) {
            owner.rejected(requested)
            stopSelfResult(startId)
        } catch (_: SecurityException) {
            owner.rejected(requested)
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ticket?.let(owner::serviceEnded)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val TICKET = "background_communication_ticket"
        const val STOP = "com.nodal.app.STOP_BACKGROUND_COMMUNICATION"
    }
}
