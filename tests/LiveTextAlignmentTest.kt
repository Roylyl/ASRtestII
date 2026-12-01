package org.hotwordtest

fun main() {
    val primary = "周五，可以交。"
    val aligned = LiveTextAlignment.preserve(primary, listOf("周五。", "可以交"))
    check(aligned == LiveTextAlignment.Result.Aligned(listOf("周五，", "可以交。")))
    check(LiveTextAlignment.preserve(primary, listOf(primary)) == LiveTextAlignment.Result.Aligned(listOf(primary)))
    check(LiveTextAlignment.preserve(primary, listOf("", "周五可以交", "。")) ==
        LiveTextAlignment.Result.Aligned(listOf("", primary, "")))

    val mismatches = listOf(
        listOf("周五", "交"),
        listOf("周五", "还可以交"),
        listOf("周五", "周五可以交"),
        listOf("可以交", "周五"),
        listOf("周五交")
    )
    for (split in mismatches) {
        check(LiveTextAlignment.preserve(primary, split) == LiveTextAlignment.Result.Fallback.CONTENT_MISMATCH)
    }

    for (split in listOf(emptyList(), listOf(""), listOf("", "。", " "))) {
        check(LiveTextAlignment.preserve(primary, split) == LiveTextAlignment.Result.Fallback.EMPTY)
    }
    println("PASS primary text preserved, split deletions/additions/repetitions/reordering rejected, empty split reported")
}
