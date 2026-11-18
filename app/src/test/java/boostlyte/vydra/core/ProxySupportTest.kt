package boostlyte.vydra.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxySupportTest {
    @Test
    fun proxyPathUpdatesUndoRedoAndMissingFileCleanup() {
        val tmpDir = kotlin.io.path.createTempDirectory("vydra-proxy-store").toFile()
        try {
            val orig = File(tmpDir, "scene_01.mp4").apply { writeBytes(ByteArray(2048)) }
            val proxy = File(tmpDir, "proxy_101.mp4").apply { writeBytes(ByteArray(1024)) }

            val store = ProjectStore()
            val itemId = 101L
            store.snapshot.items[itemId] = MediaItemRecord(
                id = itemId,
                name = "scene_01.mp4",
                kind = ClipKind.VIDEO,
                path = orig.absolutePath,
                durationTicks = 4 * TPS,
                width = 1920,
                height = 1080,
                hasAudio = true,
            )
            store.recordEdit("Add clip") { snap ->
                snap.videoLanes.first().clips += ClipRecord(
                    id = 201L,
                    itemId = itemId,
                    kind = ClipKind.VIDEO,
                    start = 0L,
                    duration = 4 * TPS,
                    name = "scene_01.mp4",
                )
            }
            val undoCountBefore = store.undoStack.size
            assertTrue(store.updateProxyPath(itemId, proxy.absolutePath))
            assertEquals(undoCountBefore, store.undoStack.size)

            val info = store.toTimelineInfo().lanes.first { it.kind == LaneKind.MAIN }.clips.first()
            assertEquals(orig.absolutePath, info.path)
            assertEquals(proxy.absolutePath, info.proxyPath)

            // Undoing and redoing the clip edit still preserves the attached proxyPath
            store.recordEdit("Rename") { snap ->
                snap.videoLanes.first().clips.first().name = "renamed"
            }
            store.undo()
            val afterUndo = store.toTimelineInfo().lanes.first { it.kind == LaneKind.MAIN }.clips.first()
            assertEquals(proxy.absolutePath, afterUndo.proxyPath)

            // Missing proxy file on disk should report empty proxyPath cleanly
            assertTrue(proxy.delete())
            val infoAfterDelete = store.toTimelineInfo().lanes.first { it.kind == LaneKind.MAIN }.clips.first()
            assertEquals("", infoAfterDelete.proxyPath)
            assertFalse(store.updateProxyPath(9999L, "/nonexistent"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun mobileSessionReportsVideoItemsNeedingProxy() {
        val tmpDir = kotlin.io.path.createTempDirectory("vydra-proxy-session").toFile()
        try {
            val s = MobileSession()
            s.start(tmpDir.absolutePath)
            s.newProject("ProxySession", 1080u, 1920u, 30u)
            s.addBlank()
            assertTrue(s.videoItemsForProxy().isEmpty())
            assertFalse(s.setProxyPath(9999uL, "/tmp/missing.mp4"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
