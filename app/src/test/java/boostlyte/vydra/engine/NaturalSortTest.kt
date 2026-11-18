package boostlyte.vydra.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class NaturalSortTest {
    @Test
    fun sortsNumbersAndSceneNamesInHumanOrder() {
        val input = listOf(
            "scene_10.mp4",
            "scene_2.mp4",
            "scene_01.mp4",
            "10.jpg",
            "02.jpg",
            "1.jpg",
            "01.jpg",
            "Scene_03.png",
            "ep2_shot10.mp4",
            "ep2_shot2.mp4",
        )
        val sorted = input.sortedWith(NaturalSort)
        assertEquals(
            listOf(
                "1.jpg",
                "01.jpg",
                "02.jpg",
                "10.jpg",
                "ep2_shot2.mp4",
                "ep2_shot10.mp4",
                "scene_01.mp4",
                "scene_2.mp4",
                "Scene_03.png",
                "scene_10.mp4",
            ),
            sorted,
        )
    }

    @Test
    fun safeNameKeepsSimpleSceneNamesIntact() {
        assertEquals("scene_01.mp4", Projects.safeName("scene_01.mp4"))
        assertEquals("01.jpg", Projects.safeName("01.jpg"))
    }
}
