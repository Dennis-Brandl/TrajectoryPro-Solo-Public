package com.trajectorypro.solo.background

import android.content.Context
import com.trajectorypro.solo.settings.AndroidDeviceStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether this app may set exact alarms ([AndroidDeviceStatus.exactAlarmsAllowed]), as a flow. The
 * permission changes outside the app, so the host calls [refresh] when the activity starts and when
 * the grant broadcast arrives. The initial read is a cheap system-service call.
 */
class ExactAlarmState(context: Context) {
    private val status = AndroidDeviceStatus(context)
    private val _allowed = MutableStateFlow(status.exactAlarmsAllowed())

    /** The last value read. */
    val allowed: StateFlow<Boolean> = _allowed.asStateFlow()

    /** Read the permission again. */
    fun refresh() {
        _allowed.value = status.exactAlarmsAllowed()
    }
}
