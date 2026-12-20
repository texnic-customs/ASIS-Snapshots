package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class IssueChangeTest {
    @Test fun confirmOnlyTheRequestedAction() {
        val marked=mapOf(1 to IssueMark(100,false))
        assertTrue(issueChangeConfirmed("done",listOf(1),marked))
        assertFalse(issueChangeConfirmed("done",listOf(2),marked))
        assertFalse(issueChangeConfirmed("clear",listOf(1),marked))
        assertTrue(issueChangeConfirmed("clear",listOf(1),mapOf(1 to IssueMark(100,true))))
        assertTrue(issueChangeConfirmed("undo",listOf(1),emptyMap()))
        assertFalse(issueChangeConfirmed("undo",listOf(1),marked))
        assertFalse(issueChangeConfirmed("done",emptyList(),marked))
    }
}
