package music.tune.android
import org.junit.Test
import org.junit.Assert.*

class QueueHandoffTest {
    @Test fun orderPositionAndRepeatedIdsSurviveMissingPredecessors() {
        val q=QueueHandoff(listOf("11","89","32","89"),2,82714L,true)
        assertEquals(q,QueueHandoff.parse(q.pack()))
        val ready=q.selected(mapOf("89" to Track("89","First"),"32" to Track("32","Current")))
        assertEquals(listOf("89","32","89"),ready.tracks.map { it.id })
        assertEquals(1,ready.index)
        assertThrows(MusicError::class.java){q.selected(emptyMap())}
    }
    @Test fun privateMalformedOrOversizedQueuesRejected() {
        for(id in listOf(PersonalSongs.NOW,"830000000000001","file:///test","-5","0","1:2")) {
            assertNull(QueueHandoff.parse(QueueHandoff(listOf(id),0,100,false).pack()))
        }
        assertNull(QueueHandoff.parse(QueueHandoff(listOf("11"),1,0,true).pack()))
        assertNull(QueueHandoff.parse(QueueHandoff(listOf("11"),0,-1,true).pack()))
        assertNull(QueueHandoff.parse(QueueHandoff(List(301){"10"},1,10,true).pack()))
    }
}
