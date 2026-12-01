package com.trajectorypro.solo.history

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.trajectorypro.solo.engine.core.HistoryRecord
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.run.RunGateway
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

sealed interface RecordLoad {
    data object Loading : RecordLoad
    data object Failed : RecordLoad
    data class Loaded(val view: RecordView) : RecordLoad
}

/**
 * One finished run (`history/{historyId}`). A history record never changes, so it is read once. The authored spec
 * (for the ` · rules not checked` note) is the run's instance spec while the instance is kept, else the library's
 * stored version of the same oid and version; without either, only the stored role rule is known.
 */
class HistoryRecordViewModel(
    private val runs: RunGateway,
    private val library: LibraryGateway,
    private val historyId: String,
    private val zone: () -> ZoneId,
) : ViewModel() {
    private val _load = MutableStateFlow<RecordLoad>(RecordLoad.Loading)
    val load: StateFlow<RecordLoad> = _load

    init {
        viewModelScope.launch {
            _load.value = try {
                val rec = runs.historyRecord(historyId)
                if (rec == null) RecordLoad.Failed
                else {
                    val spec = if (rec.signatures.any { it.outcome == "signed" }) authoredSpec(rec) else null
                    RecordLoad.Loaded(withContext(Dispatchers.Default) { recordView(rec, spec, zone()) })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "record failed", e)
                RecordLoad.Failed
            }
        }
    }

    private suspend fun authoredSpec(rec: HistoryRecord): JsonObject? = try {
        runs.instanceSpec(rec.row.instanceId) ?: run {
            val versions = library.versions(rec.row.masterOid).filter { it.key.version == rec.row.masterVersion }
            val v = versions.firstOrNull { it.key.state == rec.row.masterState } ?: versions.firstOrNull()
            v?.let { library.record(it.id) }?.let { r ->
                withContext(Dispatchers.Default) { Json.parseToJsonElement(r.specJson) as? JsonObject }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "authored spec unavailable", e) // the record still shows, without the authored-rule note
        null
    }

    class Factory(
        private val runs: RunGateway,
        private val library: LibraryGateway,
        private val historyId: String,
        private val zone: () -> ZoneId = ZoneId::systemDefault,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            HistoryRecordViewModel(runs, library, historyId, zone) as T
    }

    private companion object { const val TAG = "HistoryRecord" }
}
