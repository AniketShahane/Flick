package com.flick.sender.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Duplicate keys are refused in every object at every depth. Android's org.json keeps the
 * last of two equal keys silently, so the lexical pass is the only thing that sees them —
 * these call it directly because the reference org.json on this classpath would throw on
 * its own and hide a lexical pass that let them through.
 */
class StrictControlJsonDuplicateKeyTest {
    @Test fun theTopLevelRuleIsUnchanged() {
        assertFalse(StrictControlJson.hasUniqueTopLevelObject("""{"t":"x","t":"x"}"""))
        assertFalse(StrictControlJson.hasUniqueTopLevelObject("""{"t":"x","\u0074":"x"}"""))
        assertTrue(StrictControlJson.hasUniqueTopLevelObject("""{"t":"x","v":2}"""))
        assertTrue(StrictControlJson.hasUniqueTopLevelObject("""{}"""))
    }

    @Test fun aDuplicateInsideANestedObjectIsRefused() {
        assertFalse(StrictControlJson.hasUniqueTopLevelObject("""{"a":{"k":1,"k":2}}"""))
        assertFalse(StrictControlJson.hasUniqueTopLevelObject("""{"a":[{"index":0,"index":0}]}"""))
        assertFalse(StrictControlJson.hasUniqueTopLevelObject("""{"a":[{"k":1},{"k":1,"j":2,"k":3}]}"""))
        assertFalse(StrictControlJson.hasUniqueTopLevelObject("""{"a":[[{"deep":{"x":1,"x":1}}]]}"""))
        // The comparison is on the decoded name, as it is at the top level.
        assertFalse(StrictControlJson.hasUniqueTopLevelObject("""{"a":[{"ch":1,"\u0063h":1}]}"""))
        assertTrue(StrictControlJson.parse("""{"a":[{"k":1,"k":2}]}""") is StrictControlJson.Result.Malformed)
    }

    @Test fun equalKeysInSiblingObjectsOrAcrossLevelsAreNotDuplicates() {
        assertTrue(StrictControlJson.hasUniqueTopLevelObject("""{"a":[{"k":1},{"k":2}]}"""))
        assertTrue(StrictControlJson.hasUniqueTopLevelObject("""{"k":{"k":{"k":1}}}"""))
        assertTrue(StrictControlJson.hasUniqueTopLevelObject("""{"a":[{}, {"k":1}]}"""))
    }
}
