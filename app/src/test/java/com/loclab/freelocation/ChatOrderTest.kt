package com.loclab.freelocation

import com.loclab.freelocation.ai.ChatItem
import com.loclab.freelocation.ai.ChatItem.Kind
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatOrderTest {
    private fun item(id: Long, kind: Kind) = ChatItem(id, kind, "t$id")

    @Test
    fun routeCardMovesBelowAssistantTextWithinTurn() {
        val items = listOf(
            item(1, Kind.USER), item(2, Kind.TOOL), item(3, Kind.ROUTE), item(4, Kind.ASSISTANT),
            item(5, Kind.USER), item(6, Kind.ROUTE), item(7, Kind.TOOL), item(8, Kind.ROUTE), item(9, Kind.ASSISTANT),
        )
        val ids = ChatItem.routeCardsLast(items).map { it.id }
        assertEquals(listOf(1L, 2, 4, 3, 5, 7, 9, 6, 8), ids)
    }

    @Test
    fun noRouteKeepsSameList() {
        val items = listOf(item(1, Kind.USER), item(2, Kind.ASSISTANT))
        assertEquals(items, ChatItem.routeCardsLast(items))
    }
}
