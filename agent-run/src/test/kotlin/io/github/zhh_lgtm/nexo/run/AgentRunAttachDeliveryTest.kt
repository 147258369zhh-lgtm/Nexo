package io.github.zhh_lgtm.nexo.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunAttachDeliveryTest {
    @Test fun projectionFailureCannotPreventAttachAcknowledgementOrTerminalDelivery() {
        val received = mutableListOf<String>()
        val delivery = AgentRunAttachDelivery<Event, Int>(onReplay = { error("fixture replay projection") },
            onEvent = { error("fixture live projection") }, onAttachResponse = { received += "attached" },
            onResult = { received += "result" })
        delivery.event(round(1))
        delivery.attachResponse(true)
        delivery.event(round(2))
        delivery.result(result())
        assertEquals(listOf("attached", "result"), received)
    }

    @Test
    fun historyIsPublishedOnceBeforeLiveEventsAndResult() {
        val deliveries = mutableListOf<String>()
        val replayBatches = mutableListOf<List<Event>>()
        val delivery = AgentRunAttachDelivery<Event, Int>(
            onReplay = { events ->
                replayBatches += events
                deliveries += "replay"
            },
            onEvent = { deliveries += "event-${it.round}" },
            onAttachResponse = { deliveries += "attached-$it" },
            onResult = { deliveries += "result" },
        )
        val history = listOf(round(1), round(2))
        history.forEach(delivery::event)
        assertTrue(deliveries.isEmpty())

        delivery.attachResponse(true)
        delivery.event(round(3))
        delivery.result(result())
        delivery.attachResponse(true)
        delivery.event(round(4))
        delivery.result(result())

        assertEquals(listOf(history), replayBatches)
        assertEquals(listOf("replay", "attached-true", "event-3", "result"), deliveries)
    }

    @Test
    fun successfulAttachPublishesAnEmptyHistorySnapshot() {
        val replayBatches = mutableListOf<List<Event>>()
        val responses = mutableListOf<Boolean>()
        val delivery = AgentRunAttachDelivery<Event, Int>(
            onReplay = replayBatches::add,
            onEvent = { error("没有实时事件") },
            onAttachResponse = responses::add,
            onResult = { error("没有终态") },
        )

        delivery.attachResponse(true)
        delivery.attachResponse(true)

        assertEquals(listOf(emptyList<Event>()), replayBatches)
        assertEquals(listOf(true), responses)
    }

    @Test
    fun rejectedAttachDiscardsHistoryAndClosesDelivery() {
        val responses = mutableListOf<Boolean>()
        val delivery = AgentRunAttachDelivery<Event, Int>(
            onReplay = { error("拒绝订阅不能发布历史") },
            onEvent = { error("拒绝订阅不能发布实时事件") },
            onAttachResponse = responses::add,
            onResult = { error("拒绝订阅不能发布终态") },
        )
        delivery.event(round(1))

        delivery.attachResponse(false)
        delivery.attachResponse(false)
        delivery.attachResponse(true)
        delivery.event(round(2))
        delivery.result(result())

        assertEquals(listOf(false), responses)
    }

    @Test
    fun legacyResultBeforeAttachResponseFlushesHistoryBeforeCompletion() {
        val deliveries = mutableListOf<String>()
        val replayBatches = mutableListOf<List<Event>>()
        val delivery = AgentRunAttachDelivery<Event, Int>(
            onReplay = {
                replayBatches += it
                deliveries += "replay"
            },
            onEvent = { error("所有事件均在终态之前回放") },
            onAttachResponse = { error("终态后的确认不能再次开放订阅") },
            onResult = { deliveries += "result" },
        )
        delivery.event(round(1))

        delivery.result(result())
        delivery.attachResponse(true)
        delivery.result(result())

        assertEquals(listOf(listOf(round(1))), replayBatches)
        assertEquals(listOf("replay", "result"), deliveries)
    }

    @Test
    fun legacyEventOnlyCallbackReceivesEveryEventInOrder() {
        val deliveries = mutableListOf<String>()
        val delivery = AgentRunAttachDelivery<Event, Int>(
            onEvent = { deliveries += "event-${it.round}" },
            onAttachResponse = { deliveries += "attached-$it" },
            onResult = { deliveries += "result" },
        )
        delivery.event(round(1))
        delivery.event(round(2))
        delivery.attachResponse(true)
        delivery.event(round(3))
        delivery.result(result())

        assertEquals(
            listOf("event-1", "event-2", "attached-true", "event-3", "result"),
            deliveries,
        )
    }

    @Test
    fun legacyEventOnlyCallbackAlsoHandlesResultBeforeAttachResponse() {
        val deliveries = mutableListOf<String>()
        val delivery = AgentRunAttachDelivery<Event, Int>(
            onEvent = { deliveries += "event" },
            onAttachResponse = { error("结果到达前没有确认") },
            onResult = { deliveries += "result" },
        )
        delivery.event(round(1))

        delivery.result(result())
        delivery.attachResponse(true)

        assertEquals(listOf("event", "result"), deliveries)
    }

    private data class Event(val round: Int)

    private fun round(index: Int) = Event(index)

    private fun result() = 1
}
