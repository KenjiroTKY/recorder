package com.hqrecorder.app.storage

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TEST_SPEC.md 2.13.4: session.json の保存・読み込みと作業ディレクトリの管理。 */
class PendingRecordingWorkspaceTest {

    private val root: File = Files.createTempDirectory("recording_work").toFile().apply { deleteOnExit() }
    private val workspace = RecordingWorkspace(root)

    private fun manifest(id: String = "rec-1") = PendingRecordingManifest(
        recordingId = id,
        baseName = "20261129_120000_WAV48-24",
        folderUri = "content://tree/primary%3ARec",
        formatType = "WAV",
        sampleRateHz = 48_000,
        bitDepth = 24,
        aacBitrateBps = 0,
        createdAtEpochMs = 1_000L
    )

    @Test
    fun create_thenRead_roundTrips() {
        val dir = workspace.create(manifest())

        assertTrue(File(dir, RecordingWorkspace.MANIFEST_FILE_NAME).exists())
        assertEquals(manifest(), workspace.read("rec-1"))
    }

    @Test
    fun update_recordsPartState() {
        workspace.create(manifest())
        workspace.update("rec-1") { m ->
            m.withPart("a.wav") { it.copy(finalized = true, durationMs = 10L, sizeBytes = 100L, chainFileName = "a.wav.chain.json") }
        }
        workspace.update("rec-1") { m -> m.withPart("a.wav") { it.copy(savedUri = "content://saved") } }

        val part = workspace.read("rec-1")!!.parts["a.wav"]!!
        assertEquals(PendingPart(true, 10L, 100L, "a.wav.chain.json", "content://saved", null), part)
        assertFalse(File(workspace.sessionDir("rec-1"), "${RecordingWorkspace.MANIFEST_FILE_NAME}.tmp").exists())
    }

    @Test
    fun update_returnsNullWhenNoManifest() {
        assertNull(workspace.update("missing") { it })
    }

    @Test
    fun read_ignoresUnknownKeys() {
        workspace.create(manifest())
        val file = File(workspace.sessionDir("rec-1"), RecordingWorkspace.MANIFEST_FILE_NAME)
        file.writeText(file.readText().replaceFirst("{", "{\"futureField\":1,"))

        assertEquals(manifest(), workspace.read("rec-1"))
    }

    @Test
    fun listRecordingIds_onlyDirectoriesWithManifest() {
        workspace.create(manifest("b"))
        workspace.create(manifest("a"))
        File(root, "no-manifest").mkdirs()

        assertEquals(listOf("a", "b"), workspace.listRecordingIds())
    }

    @Test
    fun delete_removesDirectory() {
        val dir = workspace.create(manifest())
        File(dir, "x.wav").writeBytes(ByteArray(10))

        workspace.delete("rec-1")

        assertFalse(dir.exists())
        assertTrue(workspace.listRecordingIds().isEmpty())
    }
}
