package com.trajectorypro.solo.engine.testkit

/** Fixtures the execution suites skip, with the reason (see conformance/PROVENANCE.md). */
object KnownSkips {
    /** Fail in the reference runner itself; the port does not reproduce their expectations. */
    val referenceFailures = setOf("exec-child-001", "exec-child-002", "exec-child-003")

    /** Need ACTION PROXY execution, which arrives in v2. */
    val deferredToV2 = setOf("exec-action-proxy-001")

    /**
     * Reference test files (MissionEngine/test) not ported: they exercise Action-Property bindings
     * (REST property reads / property events), which arrive in v2 (design 5.3).
     */
    val deferredToV2Tests = setOf(
        "gate-bindings.test.ts",
        "gate-property-events.test.ts",
        "script-bindings.test.ts",
    )
}
