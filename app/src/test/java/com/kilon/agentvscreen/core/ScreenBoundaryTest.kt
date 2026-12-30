package com.kilon.agentvscreen.core

import org.junit.Assert.*
import org.junit.Test

class ScreenBoundaryTest {
    private val start = RouteFacts(setOf(1,2,3), setOf(9), 0, 9)
    @Test fun unrelatedTasksClosed() = assertNull(start.copy(main=setOf(1)).problem(start))
    @Test fun pickerReturns() = assertNull(start.copy(main=setOf(2,3)).problem(start))
    @Test fun recentsOpens() = assertNull(start.copy(main=setOf(4,1,2,3)).problem(start))
    @Test fun movedToMain() = assertEquals("TASK_TO_MAIN", RouteFacts(setOf(1,9), setOf(8),0,8).problem(start))
    @Test fun pulledFromMain() = assertEquals("TASK_FROM_MAIN", RouteFacts(setOf(1),setOf(2,9),0,9).problem(start))
    @Test fun lostFocus() = assertEquals("TOP_FOCUS_OFF_MAIN",start.copy(focus=396).problem(start))
    @Test fun unknownFocus() = assertEquals("ROUTE_UNKNOWN",start.copy(focus=-1).problem(start))
    @Test fun ambiguous() = assertEquals("TASK_CONFLICT",start.copy(main=setOf(9)).problem(start))
    @Test fun missingMain() = assertEquals("ROUTE_UNKNOWN",start.copy(main=emptySet()).problem(start))
    @Test fun emptyOnlyBeforeLaunch() {
        val empty = start.copy(side=emptySet(),target=null)
        assertNull(empty.problem(needTarget=false))
        assertEquals("TARGET_UNKNOWN",empty.problem())
    }
    @Test fun sideAbsentThenMain() {
        val h = RouteHistory()
        assertNull(h.accept(start.copy(side=setOf(8,9))))
        assertNull(h.accept(start))
        assertEquals("TASK_TO_MAIN",h.accept(start.copy(main=setOf(1,8))))
    }
    @Test fun mainAbsentThenSide() {
        val h = RouteHistory()
        assertNull(h.accept(start))
        val next = start.copy(main=setOf(1))
        assertNull(h.accept(next))
        assertEquals("TASK_FROM_MAIN",h.accept(next.copy(side=setOf(2,9))))
    }
    @Test fun replacementRequiresObservation() {
        assertEquals("TARGET_CHANGED",start.copy(side=setOf(8),target=8).problem(start))
    }
}
