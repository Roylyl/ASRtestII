package org.hotwordtest

import org.hotwordtest.CrossWindowTracks.Span
import org.hotwordtest.CrossWindowTracks.Track

fun main() {
    val first = Span(0, 160000)
    val second = Span(160000, 320000)
    val shifted = Span(80000, 240000)
    val l1 = Track(first, "1", listOf(Span(120000, 159900)))
    val l2 = Track(second, "2", listOf(Span(160100, 210000)))
    val r1 = Track(shifted, "7", listOf(Span(120000, 210000)))
    check(CrossWindowTracks.connect(listOf(l1, l2), listOf(r1)) == mapOf(l1 to r1, l2 to r1))
    val l3 = l1.copy(id = "7", activity = listOf(Span(120500, 159300)))
    val ambiguous = CrossWindowTracks.connect(listOf(l1, l2, l3), listOf(r1))
    check(l1 !in ambiguous && l3 !in ambiguous && ambiguous[l2] == r1)
    check(CrossWindowTracks.connect(listOf(l1), listOf(r1, r1.copy(id="9"))).isEmpty())
    check(CrossWindowTracks.connect(listOf(l1), listOf(r1.copy(activity=listOf(Span(159800, 160200))))).isEmpty())
    val union = CrossWindowTracks.union(listOf(Span(0, 100), Span(70, 150), Span(150, 200), Span(205, 250)))
    check(union == listOf(Span(0, 200), Span(205, 250)))
    check(!CrossWindowTracks.covers(union, Span(190, 210)))
    println("PASS cross-window time matching, uniqueness in each view, and unsupported gaps")
}
