package com.trajectorypro.solo.engine.spec

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

class ParseEnvironmentTest {
    private val envJson = """{"local_id":"env","oid":"env1","version":"1.0.0","last_modified_date":"2026-01-01",
        "resource_property_specifications":[{"local_id":"r","oid":"r1","version":"1.0.0","last_modified_date":"2026-01-01"}]}"""

    @Test
    fun rawIsAttachedAndMatchesTheEnvParsedThroughParseElement() {
        val el = Json.parseToJsonElement(envJson)
        val env = SpecJson.parseEnvironment(el)
        assertEquals("env1", env.oid)
        val res = env.resourcePropertySpecifications!!.single()
        assertNotNull(res.raw)
        assertEquals((el as JsonObject)["resource_property_specifications"]!!.let { (it as kotlinx.serialization.json.JsonArray)[0] }, res.raw)

        val wfJson = """{"local_id":"wf","oid":"w","version":"1.0.0","last_modified_date":"2026-01-01","steps":[],"connections":[],
            "environment_specifications":[$envJson]}"""
        val viaWf = SpecJson.parse(wfJson).environmentSpecifications!!.single()
        assertEquals(viaWf.oid, env.oid)
        assertEquals(viaWf.resourcePropertySpecifications!!.single().raw, res.raw)
    }
}
