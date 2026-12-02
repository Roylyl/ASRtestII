package org.hotwordtest

import org.hotwordtest.QualityVadSession.ReportedSpan
import org.hotwordtest.QualityVadSession.Span

fun main(){
 val raw=listOf(
  ReportedSpan(500,20,true),
  ReportedSpan(10,40,false),
  ReportedSpan(-7,20,false),
  ReportedSpan(9,30,true),
  ReportedSpan(500,20,true),
  ReportedSpan(513,10,true),
  ReportedSpan(Int.MAX_VALUE-1,20,true),
  ReportedSpan(32,-3,false)
 )
 check(QualityVadSession.clippedUnion(raw,513)==listOf(Span(0,50),Span(500,513)))
 check(QualityVadSession.clippedUnion(raw,500)==listOf(Span(0,50)))
 check(QualityVadSession.clippedUnion(raw,0).isEmpty())
 check(QualityVadSession.clippedUnion(emptyList(),48000).isEmpty())
 check(QualityVadSession.clippedUnion(listOf(ReportedSpan(0,48000,true)),48000)==listOf(Span(0,48000)))
 println("QualityVadIntervalsTest passed")
}