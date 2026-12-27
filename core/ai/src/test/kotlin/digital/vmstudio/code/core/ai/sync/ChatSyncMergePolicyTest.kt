package digital.vmstudio.code.core.ai.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSyncMergePolicyTest {

    @Test
    fun `missing local conversation always applies the remote copy`() {
        assertTrue(shouldApplyRemoteConversation(null, 1_000L))
    }

    @Test
    fun `strictly newer remote conversation replaces the local copy`() {
        assertTrue(shouldApplyRemoteConversation(1_000L, 1_001L))
    }

    @Test
    fun `equal or older remote conversation never replaces the local copy`() {
        assertFalse(shouldApplyRemoteConversation(1_000L, 1_000L))
        assertFalse(shouldApplyRemoteConversation(1_000L, 999L))
    }

    @Test
    fun `tombstone deletes a conversation that has not changed since the deletion`() {
        assertTrue(isDeletedByTombstone(2_000L, 1_000L))
        assertTrue(isDeletedByTombstone(1_000L, 1_000L))
    }

    @Test
    fun `a conversation changed after the deletion survives the tombstone`() {
        assertFalse(isDeletedByTombstone(1_000L, 1_001L))
        assertFalse(isDeletedByTombstone(null, 1_000L))
    }

    @Test
    fun `newer and equal timestamp conversations merge while older ones stay local`() {
        assertTrue(shouldMergeRemoteConversation(null, 1_000L))
        assertTrue(shouldMergeRemoteConversation(1_000L, 1_001L))
        assertTrue(shouldMergeRemoteConversation(1_000L, 1_000L))
        assertFalse(shouldMergeRemoteConversation(1_000L, 999L))
    }
}
