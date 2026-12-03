package dev.marvinbarretto.jimbo.push

import android.content.Context
import android.util.Log
import dev.marvinbarretto.jimbo.data.StepsDatabase
import dev.marvinbarretto.jimbo.telemetry.PushCollector
import dev.marvinbarretto.jimbo.telemetry.RawEvent
import dev.marvinbarretto.jimbo.telemetry.toEntity
import kotlinx.coroutines.CancellationException

const val PUSH_TAG = "JimboPush"

/** Push events onto the telemetry queue. A failed write is logged and never stops the push itself. */
object PushEvents {
    suspend fun record(context: Context, event: RawEvent) {
        try {
            val database = StepsDatabase.getInstance(context.applicationContext)
            // An unseeded setting row (before the first sync) means the collector's default: on.
            if (database.collectorSettingDao().isEnabled(PushCollector.ID) == false) return
            database.eventDao().insertAll(listOf(event.toEntity()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(PUSH_TAG, "Event ${event.type} not recorded", e)
        }
    }
}
