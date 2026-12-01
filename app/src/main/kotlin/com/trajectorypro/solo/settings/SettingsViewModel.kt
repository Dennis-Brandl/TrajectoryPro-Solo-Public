package com.trajectorypro.solo.settings

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The device lines of Settings, read together. */
data class DeviceLines(val notifications: Boolean, val exactAlarms: Boolean, val storage: StorageSizes)

/**
 * Settings (design call P10): the stored values from [store], the name field's text (saved as it is typed, in
 * order), and the device lines from [device], read on IO by [refresh] (the screen calls it on every resume, so a
 * grant made in system settings shows on return).
 */
class SettingsViewModel(
    private val store: SettingsStore,
    private val device: DeviceStatus,
) : ViewModel() {
    val settings: StateFlow<Settings?> = store.settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _name = MutableStateFlow<String?>(null)
    /** The name field's text; null until the stored name is read. */
    val name: StateFlow<String?> = _name

    private val _device = MutableStateFlow<DeviceLines?>(null)
    val deviceLines: StateFlow<DeviceLines?> = _device

    /** Typed names waiting to be saved; only the newest matters. */
    private val typed = MutableSharedFlow<String>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        viewModelScope.launch {
            try {
                _name.value = store.settings.first().signerName
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "settings read failed", e)
                _name.value = SettingsStore.DEFAULT_NAME
            }
        }
        viewModelScope.launch {
            typed.collect { n ->
                try {
                    store.setSignerName(n)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "name save failed", e)
                }
            }
        }
    }

    /** The field changed: show [text] (capped like the store) and save it. */
    fun setName(text: String) {
        val t = text.take(SettingsStore.MAX_NAME)
        _name.value = t
        typed.tryEmit(t)
    }

    fun setTheme(theme: Theme) { write { store.setTheme(theme) } }

    fun setTextScale(scale: Float) { write { store.setTextScale(scale) } }

    fun setLateTolerance(minutes: Int) { write { store.setLateToleranceMinutes(minutes) } }

    /** Read the permission statuses and storage sizes again (on IO). */
    fun refresh() {
        viewModelScope.launch {
            try {
                _device.value = withContext(Dispatchers.IO) {
                    DeviceLines(device.notificationsAllowed(), device.exactAlarmsAllowed(), device.storage())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "device status failed", e) // keep the last lines
            }
        }
    }

    private fun write(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "settings write failed", e)
            }
        }
    }

    class Factory(
        private val store: SettingsStore,
        private val device: DeviceStatus,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            SettingsViewModel(store, device) as T
    }

    private companion object { const val TAG = "Settings" }
}
