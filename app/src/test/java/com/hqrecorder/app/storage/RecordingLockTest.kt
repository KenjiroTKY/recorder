package com.hqrecorder.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC.md 3.10 (issue #33): 削除保護(ロック)のうち、Android依存を持たない純粋なロジックの検証。 */
class RecordingLockTest {

    private fun metadata(id: String, locked: Boolean = false) = RecordingMetadata(
        id = id,
        displayName = id,
        fileUri = "content://folderA/$id.wav",
        folderUri = "content://folderA",
        createdAtEpochMs = 0L,
        durationMs = 0L,
        fileSizeBytes = 0L,
        formatType = "WAV",
        sampleRateHz = 44_100,
        bitDepth = 16,
        aacBitrateBps = 0,
        certificateStatus = "NONE",
        locked = locked
    )

    @Test
    fun `new metadata defaults to unlocked`() {
        assertFalse(metadata("rec1").locked)
    }

    @Test
    fun `unlocked recording can be deleted`() {
        assertTrue(RecordingLock.canDelete(metadata("rec1", locked = false)))
    }

    @Test
    fun `locked recording cannot be deleted`() {
        assertFalse(RecordingLock.canDelete(metadata("rec1", locked = true)))
    }

    @Test
    fun `apply locks only the target recording`() {
        val recordings = listOf(metadata("rec1"), metadata("rec2"))

        val updated = RecordingLock.apply(recordings, "rec1", locked = true)

        assertTrue(updated.first { it.id == "rec1" }.locked)
        assertFalse(updated.first { it.id == "rec2" }.locked)
    }

    @Test
    fun `apply unlocks a locked recording`() {
        val recordings = listOf(metadata("rec1", locked = true))

        val updated = RecordingLock.apply(recordings, "rec1", locked = false)

        assertFalse(updated.first { it.id == "rec1" }.locked)
    }

    @Test
    fun `apply leaves list equal when target id is absent`() {
        val recordings = listOf(metadata("rec1"), metadata("rec2"))

        val updated = RecordingLock.apply(recordings, "missing", locked = true)

        assertEquals(recordings, updated)
    }

    @Test
    fun `apply leaves list equal when lock state is unchanged`() {
        val recordings = listOf(metadata("rec1", locked = true))

        val updated = RecordingLock.apply(recordings, "rec1", locked = true)

        assertEquals(recordings, updated)
    }
}
