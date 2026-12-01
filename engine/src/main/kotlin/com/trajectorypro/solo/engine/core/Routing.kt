package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.WorkflowConnection

/** Read access to resolved property values (the PropertyStore implements it; Task 9 widens the store). */
interface PropertyView {
    fun get(key: String): String?
}

/**
 * Port of the connection-selection rules of core/transition.ts `getRoutedConnections` (C.5).
 * String comparisons follow C.11.5 (`JsValues.lowerRoot` for case folding).
 */
object Routing {
    /**
     * Connections leaving [step] given the step's [routedValue] (its routing result reduced to one
     * string): SELECT 1 -> the chosen connection id; YES_NO -> the button output as a source
     * handle (unconditional edges never fire); any other step -> a condition value.
     * A null/empty [routedValue] routes every outgoing connection. [props] is reserved for
     * property-valued conditions; the C.5 rules read none today.
     */
    @Suppress("UNUSED_PARAMETER")
    fun outgoing(
        spec: MasterWorkflowSpecification, step: MasterWorkflowStep, routedValue: String?, props: PropertyView,
    ): List<WorkflowConnection> {
        val all = spec.connections.filter { it.fromStepId == step.oid }
        if (routedValue.isNullOrEmpty()) return all
        val routing = when (step.canonical()) {
            "SELECT 1" -> RoutingResult(connectionId = routedValue)
            "YES_NO" -> RoutingResult(conditionValue = routedValue, sourceHandleId = routedValue, excludeUnconditional = true)
            else -> RoutingResult(conditionValue = routedValue)
        }
        return select(all, routing)
    }

    /** The four C.5 branches over the step's [all] outgoing connections, in connection order. */
    internal fun select(all: List<WorkflowConnection>, routing: RoutingResult?): List<WorkflowConnection> {
        if (routing == null) return all
        fun lower(s: String) = JsValues.lowerRoot(s)

        if (!routing.connectionId.isNullOrEmpty()) return all.filter { it.connectionId == routing.connectionId }

        val handle = routing.sourceHandleId
        if (!handle.isNullOrEmpty()) {
            val matched = all.filter { c ->
                c.sourceHandleId == handle ||
                    (handle == "true" && c.sourceHandleId == "yes") ||
                    (handle == "false" && c.sourceHandleId == "no") ||
                    (!c.condition.isNullOrEmpty() && lower(c.condition) == lower(handle))
            }
            if (matched.isNotEmpty()) return matched
            return all.filter { c -> c.condition != null && lower(c.condition) == lower(handle) }
        }

        val v = routing.conditionValue
        if (!v.isNullOrEmpty()) {
            return all.filter { c ->
                (routing.excludeUnconditional != true && c.condition.isNullOrEmpty()) ||
                    c.condition == v || (c.condition != null && lower(c.condition) == lower(v))
            }
        }
        return all
    }
}

/** transition.ts `getRoutedConnections`: the step's outgoing edges filtered by its stored routing result. */
internal fun getRoutedConnections(ctx: WorkflowContext, stepOid: String): List<WorkflowConnection> =
    Routing.select(
        ctx.spec.connections.filter { it.fromStepId == stepOid },
        RoutingResult.fromJson(ctx.state.routingContext[stepOid]),
    )
