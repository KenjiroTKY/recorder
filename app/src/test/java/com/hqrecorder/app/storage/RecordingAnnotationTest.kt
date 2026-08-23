package com.hqrecorder.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC.md 3.11 (issue #34): 名前付け・メモのうち、Android依存を持たない純粋なロジックの検証。 */
class RecordingAnnotationTest {

    private fun metadata(
        id: String = "rec1",
        certificateStatus: String = "NONE",
        certificateFileUri: String? = null,
        startCertificateFileUri: String? = null,
        signatureFileUri: String? = null,
        publicKeyFileUri: String? = null,
        customLabel: String? = null,
        note: String? = null
    ) = RecordingMetadata(
        id = id,
        displayName = "20260729_143210_WAV48-24",
        fileUri = "content://folderA/$id.wav",
        folderUri = "content://folderA",
        createdAtEpochMs = 0L,
        durationMs = 0L,
        fileSizeBytes = 0L,
        formatType = "WAV",
        sampleRateHz = 48_000,
        bitDepth = 24,
        aacBitrateBps = 0,
        certificateStatus = certificateStatus,
        certificateFileUri = certificateFileUri,
        startCertificateFileUri = startCertificateFileUri,
        signatureFileUri = signatureFileUri,
        publicKeyFileUri = publicKeyFileUri,
        customLabel = customLabel,
        note = note
    )

    @Test
    fun `plain recording has no certificate artifacts and can be renamed`() {
        val r = metadata()
        assertFalse(RecordingAnnotation.hasCertificateArtifacts(r))
        assertTrue(RecordingAnnotation.canRename(r))
    }

    @Test
    fun `issued certificate blocks rename`() {
        val r = metadata(certificateStatus = "ISSUED", certificateFileUri = "content://folderA/rec1.tsr")
        assertTrue(RecordingAnnotation.hasCertificateArtifacts(r))
        assertFalse(RecordingAnnotation.canRename(r))
    }

    @Test
    fun `pending certificate blocks rename`() {
        assertFalse(RecordingAnnotation.canRename(metadata(certificateStatus = "PENDING")))
    }

    @Test
    fun `evidence sidecars block rename even when status is NONE`() {
        assertFalse(RecordingAnnotation.canRename(metadata(signatureFileUri = "content://folderA/rec1.sig")))
        assertFalse(RecordingAnnotation.canRename(metadata(startCertificateFileUri = "content://folderA/rec1.start.tsr")))
        assertFalse(RecordingAnnotation.canRename(metadata(publicKeyFileUri = "content://folderA/rec1.pub")))
    }

    @Test
    fun `normalizeText trims and maps blank to null`() {
        assertEquals("会議メモ", RecordingAnnotation.normalizeText("  会議メモ  "))
        assertNull(RecordingAnnotation.normalizeText("   "))
        assertNull(RecordingAnnotation.normalizeText(""))
        assertNull(RecordingAnnotation.normalizeText(null))
    }

    @Test
    fun `applyAnnotation updates only the target recording`() {
        val recordings = listOf(metadata("rec1"), metadata("rec2"))

        val updated = RecordingAnnotation.applyAnnotation(recordings, "rec1", "面談", "重要")

        val rec1 = updated.first { it.id == "rec1" }
        val rec2 = updated.first { it.id == "rec2" }
        assertEquals("面談", rec1.customLabel)
        assertEquals("重要", rec1.note)
        assertNull(rec2.customLabel)
        assertNull(rec2.note)
    }

    @Test
    fun `applyAnnotation leaves list equal when target id is absent`() {
        val recordings = listOf(metadata("rec1"), metadata("rec2"))

        val updated = RecordingAnnotation.applyAnnotation(recordings, "missing", "x", "y")

        assertEquals(recordings, updated)
    }

    @Test
    fun `applyAnnotation leaves list equal when values are unchanged`() {
        val recordings = listOf(metadata("rec1", customLabel = "面談", note = "重要"))

        val updated = RecordingAnnotation.applyAnnotation(recordings, "rec1", "面談", "重要")

        assertEquals(recordings, updated)
    }
}
