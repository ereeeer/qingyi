package app.qingyi

import org.junit.Assert.*
import org.junit.Test

class NumberSafety104RegressionTest {
    private fun allows(source: String, translation: String) {
        val result = NumberSafety.checkTranslationConsistency(source, translation)
        assertTrue("$source → $translation: ${result.reason}", result.ok)
    }

    private fun rejects(source: String, translation: String) {
        val result = NumberSafety.checkTranslationConsistency(source, translation)
        assertFalse("$source → $translation: ${result.reason}", result.ok)
    }

    @Test
    fun quantityAndModelTokenWithSameMagnitudeDoNotBorrowFromEachOther() {
        allows("5B model and 5B users", "5B模型和50亿用户")
        rejects("5B model and 5B users", "5B模型和5亿用户")
        rejects("5B model and 5B users", "5B模型和5B用户")
    }

    @Test
    fun validCurrencyAndRoundingRemainOnScreenWhileActualDriftIsRejected() {
        allows("1.13 billion users", "11亿用户")
        allows("\$1.13 billion revenue", "11亿美元收入")
        rejects("\$1.13 billion revenue", "11亿人民币收入")
        rejects("1.16 billion users", "11亿用户")
        allows("50% off", "百分之五十折扣")
        rejects("50% off", "百分之四十折扣")
    }

    @Test
    fun repeatedSameNumberRequiresDistinctTranslationOccurrences() {
        allows("100 and 100 users", "100和100用户")
        rejects("100 and 100 users", "100用户")
    }
}
