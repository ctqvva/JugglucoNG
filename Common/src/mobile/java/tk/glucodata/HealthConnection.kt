/*      This file is part of Juggluco, an Android app to receive and display         */
/*      glucose values from Freestyle Libre 2 and 3 sensors.                         */
/*                                                                                   */
/*      Copyright (C) 2021 Jaap Korthals Altes <jaapkorthalsaltes@gmail.com>         */
/*                                                                                   */
/*      Juggluco is free software: you can redistribute it and/or modify             */
/*      it under the terms of the GNU General Public License as published            */
/*      by the Free Software Foundation, either version 3 of the License, or         */
/*      (at your option) any later version.                                          */
/*                                                                                   */
/*      Juggluco is distributed in the hope that it will be useful, but              */
/*      WITHOUT ANY WARRANTY; without even the implied warranty of                   */
/*      MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.                         */
/*      See the GNU General Public License for more details.                         */
/*                                                                                   */
/*      You should have received a copy of the GNU General Public License            */
/*      along with Juggluco. If not, see <https://www.gnu.org/licenses/>.            */
/*                                                                                   */
/*      Sun Mar 10 11:37:11 CET 2024                                                 */


package tk.glucodata

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Device.Companion.TYPE_UNKNOWN
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class HealthConnection(private val client: HealthConnectClient) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val exportQueue = HealthConnectExportQueue(scope, ::exportSensor)

    private fun writeAllIns(sensorptr: Long, sensorName: String) {
        if (sensorptr == 0L) return
        exportQueue.request(sensorptr, sensorName)
    }

    private suspend fun exportSensor(request: HealthConnectExportQueue.Request): Boolean {
        val sensorptr = request.sensorPtr
        val sensorName = request.sensorName
        return try {
            if (WRITE_GLUCOSE !in client.permissionController.getGrantedPermissions()) return false
            val startSeconds = Natives.getSensorStartmsecFromSensorptr(sensorptr) / 1000L
            val stablePrefix = HealthConnectRecordMetadata.prefixForSensor(sensorptr, sensorName, startSeconds)
            val meta = androidx.health.connect.client.records.metadata.Metadata.unknownRecordingMethod(
                device = Device(TYPE_UNKNOWN, "Libre", sensorName),
            )
            runHealthConnectExportPass(
                snapshot = {
                    val range = Natives.healthConnectfromSensorptr(sensorptr)
                    (range and 0xFFFF) to (range ushr 16)
                },
                insert = { start, count ->
                    val batch = GlucoseList(meta, sensorptr, start, count, stablePrefix, startSeconds, System.currentTimeMillis())
                    client.insertRecords(batch).recordIdsList.isNotEmpty()
                },
                acknowledge = { Natives.healthConnectWritten(sensorptr, it) },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (th: Exception) {
            Log.stack(LOG_ID, "writeAll", th)
            false
        }
    }

    companion object {
        private const val LOG_ID = "HealthConnection"
        internal val WRITE_GLUCOSE by lazy {
            HealthPermission.getWritePermission(BloodGlucoseRecord::class)
        }

        @Volatile
        private var instance: HealthConnection? = null

        fun init(activity: MainActivity) {
            if (Build.VERSION.SDK_INT < 28 || instance != null) return
            try {
                when (HealthConnectClient.getSdkStatus(activity)) {
                    HealthConnectClient.SDK_AVAILABLE -> {
                        val client = HealthConnectClient.getOrCreate(activity.applicationContext)
                        val export = HealthConnection(client)
                        instance = export
                        MainActivity.tryHealth = 0
                        activity.lifecycleScope.launch {
                            try {
                                val granted = client.permissionController.getGrantedPermissions()
                                if (instance === export && WRITE_GLUCOSE !in granted) {
                                    activity.permHealth?.request(setOf(WRITE_GLUCOSE))
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                Log.stack(LOG_ID, "Glucose export permission", failure)
                            }
                        }
                    }
                    HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> openProviderStore(activity)
                }
            } catch (failure: Exception) {
                Log.stack(LOG_ID, "Glucose export initialization", failure)
            }
        }

        internal fun openProviderStore(activity: MainActivity) {
            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("market://details?id=com.google.android.apps.healthdata&url=healthconnect://onboarding"),
            ).setPackage("com.android.vending")
                .putExtra("overlay", true)
                .putExtra("callerId", activity.packageName)
            try {
                activity.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                Log.i(LOG_ID, "Health Connect provider store unavailable")
            }
        }

        fun writeAll(sensorptr: Long, sensorname: String) {
            instance?.writeAllIns(sensorptr, sensorname)
        }

        fun stop() {
            val export = instance
            instance = null
            export?.scope?.cancel()
        }
    }
}
