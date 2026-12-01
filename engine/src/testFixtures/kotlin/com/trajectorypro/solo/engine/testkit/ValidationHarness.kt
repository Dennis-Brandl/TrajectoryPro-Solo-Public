package com.trajectorypro.solo.engine.testkit

import com.trajectorypro.solo.engine.validation.Validator

/**
 * The validation-fixture check: the verdict must match the fixture's `expected.valid`, and an
 * expected-invalid fixture that pins an `error_code` must report exactly that code.
 */
object ValidationHarness {
    fun run(f: Fixture): FixtureResult {
        val r = Validator.validate(f.workflow)
        if (r.valid != f.expected.valid) {
            return FixtureResult(false, "valid: expected <${f.expected.valid}>, got <${r.valid}> (error: ${r.errorCode} ${r.errorMessage})")
        }
        if (!f.expected.valid && f.expected.errorCode != null && f.expected.errorCode != r.errorCode) {
            return FixtureResult(false, "error_code: expected <${f.expected.errorCode}>, got <${r.errorCode}> (${r.errorMessage})")
        }
        return FixtureResult(true)
    }
}
