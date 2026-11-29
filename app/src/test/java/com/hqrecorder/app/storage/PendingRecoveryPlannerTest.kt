package com.hqrecorder.app.storage

import com.hqrecorder.app.storage.PendingRecoveryPlanner.PartKind
import org.junit.Assert.assertEquals
import org.junit.Test

/** TEST_SPEC.md 2.13.5 / 2.13.6: 未保存partの判定・並び順、保存進捗の割合。 */
class PendingRecoveryPlannerTest {

    private fun manifest(formatType: String, parts: Map<String, PendingPart> = emptyMap()) = PendingRecordingManifest(
        recordingId = "id",
        baseName = "base",
        folderUri = "content://tree",
        formatType = formatType,
        sampleRateHz = 48_000,
        bitDepth = 24,
        aacBitrateBps = 0,
        createdAtEpochMs = 0L,
        parts = parts
    )

    @Test
    fun plan_classifiesWavParts() {
        val m = manifest(
            "WAV",
            mapOf(
                "base.wav" to PendingPart(finalized = true),
                "base_part2.wav" to PendingPart(finalized = true, copyingUri = "content://stale")
            )
        )

        val plans = PendingRecoveryPlanner.plan(m, listOf("base_part3.wav", "base_part2.wav", "base.wav", "session.json"))

        assertEquals(listOf("base.wav", "base_part2.wav", "base_part3.wav"), plans.map { it.fileName })
        assertEquals(listOf(PartKind.FINALIZED, PartKind.FINALIZED, PartKind.NEEDS_WAV_REPAIR), plans.map { it.kind })
        assertEquals(listOf(null, "content://stale", null), plans.map { it.staleCopyUri })
    }

    @Test
    fun plan_skipsSavedPartsAndSidecars() {
        val m = manifest("WAV", mapOf("base.wav" to PendingPart(finalized = true, savedUri = "content://saved")))

        val plans = PendingRecoveryPlanner.plan(m, listOf("base.wav", "base_part2.wav", "base_part2.wav.chain.json"))

        assertEquals(listOf("base_part2.wav"), plans.map { it.fileName })
    }

    @Test
    fun plan_unfinishedAac() {
        val m = manifest("AAC", mapOf("base.m4a" to PendingPart(finalized = true)))

        val plans = PendingRecoveryPlanner.plan(m, listOf("base.m4a", "base_part2.m4a"))

        assertEquals(listOf(PartKind.FINALIZED, PartKind.UNFINISHED_AAC), plans.map { it.kind })
    }

    @Test
    fun plan_sortsNumericallyNotLexically() {
        val names = (1..11).map { if (it == 1) "base.wav" else "base_part$it.wav" }.shuffled()

        val plans = PendingRecoveryPlanner.plan(manifest("WAV"), names)

        assertEquals((1..11).toList(), plans.map { it.partIndex })
    }

    @Test
    fun progressPercent() {
        assertEquals(0, PendingRecoveryPlanner.progressPercent(0L, 1_000L))
        assertEquals(49, PendingRecoveryPlanner.progressPercent(499L, 1_000L))
        assertEquals(100, PendingRecoveryPlanner.progressPercent(1_000L, 1_000L))
        assertEquals(100, PendingRecoveryPlanner.progressPercent(2_000L, 1_000L))
        assertEquals(100, PendingRecoveryPlanner.progressPercent(0L, 0L))
    }

    @Test
    fun progressPercent_largeSizesDoNotOverflow() {
        val total = 20_000_000_000L
        assertEquals(50, PendingRecoveryPlanner.progressPercent(total / 2, total))
    }
}
