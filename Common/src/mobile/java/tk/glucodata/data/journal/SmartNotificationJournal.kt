package tk.glucodata.data.journal

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tk.glucodata.Log
import tk.glucodata.alerts.SmartNotification
import tk.glucodata.data.HistoryDatabase

internal object SmartNotificationJournal {
    internal val rapidProfiles = listOf(
        JournalBuiltInCurveProfile.RAPID_GENERIC, JournalBuiltInCurveProfile.ASPART,
        JournalBuiltInCurveProfile.LISPRO, JournalBuiltInCurveProfile.GLULISINE,
        JournalBuiltInCurveProfile.FIASP, JournalBuiltInCurveProfile.URLI,
    ).map { it.storageValue }

    @JvmStatic
    fun start(application: Application) {
        CoroutineScope(Dispatchers.IO).launch {
            while (isActive) {
                try {
                    val dao = HistoryDatabase.getInstance(application).journalDao()
                    dao.observeSmartNotificationBolus(rapidProfiles).collect { bolusAt ->
                        SmartNotification.updateLocalBolus(bolusAt ?: 0L)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    SmartNotification.updateLocalBolus(0L)
                    Log.stack("SmartNotification", "Unable to observe journal boluses", failure)
                    delay(30_000)
                }
            }
        }
    }
}
