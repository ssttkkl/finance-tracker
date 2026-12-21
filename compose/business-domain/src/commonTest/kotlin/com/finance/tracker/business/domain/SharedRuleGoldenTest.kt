package com.finance.tracker.business.domain

import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals

class SharedRuleGoldenTest {
    private val golden = Json.parseToJsonElement(sharedRuleGoldenJson).jsonObject

    @Test fun decimalAcceptanceMatchesTheOriginalPythonNumericBoundary() {
        for (value in golden.getValue("decimals").jsonArray) {
            val case = value.jsonObject
            val text = case.getValue("input").jsonPrimitive.content
            assertEquals(case.getValue("valid").jsonPrimitive.boolean, LedgerDecimal.parseOrNull(text) != null, text)
        }
    }

}
