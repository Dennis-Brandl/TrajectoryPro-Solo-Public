package com.trajectorypro.solo.engine.core

/** The only seam to action servers. v1 has no ACTION PROXY execution. */
interface ActionGateway {
    /** Failure message for an ACTION PROXY step the engine cannot run. */
    fun unsupported(stepOid: String): String
}

object UnsupportedActionGateway : ActionGateway {
    override fun unsupported(stepOid: String): String = "ACTION PROXY steps are not supported in standalone mode"
}
