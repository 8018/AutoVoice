package com.autovoice.business.navigation

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RefinementNameTest {
    @Test fun missingStopInterpretationMatchesTheGateway() {
        val cases = File("../../shared/fixtures/navigation-refinements.tsv").readLines()
        assertTrue(cases.isNotEmpty())
        for (row in cases) {
            val fields = row.split('\t')
            assertEquals(2, fields.size, row)
            assertEquals(fields[1].takeUnless { it == "<reject>" }, refinementName(fields[0]), row)
        }
    }
}
