package com.androidharness.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The id a restored chat gets.
 *
 * The Room write itself needs a device, so the decision that produces the new id is tested
 * here on its own and the checkpoint mapping tests build on the same rule.
 */
class ChatRestoreIdsTest {

    private fun write(id: String): String {
        val decision = ChatRestoreIds.decide(id, exists = false, policy = DuplicatePolicy.SKIP)
        assertTrue(decision is ChatRestoreIds.Decision.Write)
        return (decision as ChatRestoreIds.Decision.Write).id
    }

    @Test
    fun `a chat that is not present keeps its own id`() {
        assertEquals("chat-1", write("chat-1"))
    }

    @Test
    fun `a duplicate is skipped under the skip policy`() {
        val decision = ChatRestoreIds.decide("chat-1", exists = true, policy = DuplicatePolicy.SKIP)
        assertEquals(ChatRestoreIds.Decision.Skip, decision)
    }

    @Test
    fun `a duplicate becomes a copy under the keep both policy`() {
        val decision = ChatRestoreIds.decide("chat-1", exists = true, policy = DuplicatePolicy.KEEP_BOTH)
        assertTrue(decision is ChatRestoreIds.Decision.Write)
        val id = (decision as ChatRestoreIds.Decision.Write).id
        assertNotEquals("a copy must not reuse the id", "chat-1", id)
        assertTrue("a copy id must be usable as a key", id.isNotBlank())
    }

    @Test
    fun `two copies of the same chat get different ids`() {
        val first = ChatRestoreIds.decide("chat-1", exists = true, policy = DuplicatePolicy.KEEP_BOTH)
        val second = ChatRestoreIds.decide("chat-1", exists = true, policy = DuplicatePolicy.KEEP_BOTH)
        assertNotEquals(
            (first as ChatRestoreIds.Decision.Write).id,
            (second as ChatRestoreIds.Decision.Write).id,
        )
    }
}
