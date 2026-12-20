package com.trajectorypro.solo

import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.engine.core.isUserWaiting
import com.trajectorypro.solo.run.RunGateway
import kotlinx.coroutines.runBlocking

// Spec JSON and device set-up shared by the device tests that run a real engine.

/** One step of a workflow spec as JSON text; [extra] is more members (`"k":v,...`) for it. */
internal fun stepJson(oid: String, type: String, extra: String = "") =
    """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""

/** START -> USER_INTERACTION `ask` -> END: stays live until answered. */
internal fun waitSpecJson(oid: String) =
    """{"local_id":"$oid","oid":"$oid","version":"1.0.0","state":"Effective","last_modified_date":"2026-01-01","schemaVersion":"5.0",""" +
        """"steps":[${stepJson("start", "START")},${stepJson("ask", "USER_INTERACTION")},${stepJson("end", "END")}],""" +
        """"connections":[{"from_step_id":"start","to_step_id":"ask"},{"from_step_id":"ask","to_step_id":"end"}]}"""

/** The row of [stepOid] in [instanceId] that waits for the user. */
internal fun RunGateway.waitingRow(instanceId: String, stepOid: String): String = runBlocking {
    activeSteps(instanceId).single { it.stepOid == stepOid && it.isUserWaiting }.stepRowId
}

/** B9: granted, so MainActivity's one-time permission ask does not put the system dialog over the app. */
internal fun grantNotificationPermission() {
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation
            .grantRuntimePermission(instrumentation.targetContext.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
    }
}
