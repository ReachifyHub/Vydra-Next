package boostlyte.vydra.ui.editor

import boostlyte.vydra.core.ClipInfo
import boostlyte.vydra.core.ClipKind
import boostlyte.vydra.ui.Glyphs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorTutorialCatalogTest {

    private fun fakeClip(kind: ClipKind, hasAudio: Boolean = true, speech: Boolean = false) = ClipInfo(
        id = 1uL,
        item = 1uL,
        kind = kind,
        start = 0L,
        duration = 1_000_000L,
        sourceIn = 0L,
        mediaDuration = 1_000_000L,
        speed = 1.0,
        name = "clip",
        text = "",
        path = "",
        mediaWidth = 1080u,
        mediaHeight = 1920u,
        hasAudio = hasAudio,
        muted = false,
        volume = 1.0,
        fadeIn = 0L,
        fadeOut = 0L,
        opacity = 1.0,
        mirrored = false,
        flipped = false,
        filter = "",
        filterAmount = 0.0,
        effect = "",
        effectAmount = 0.0,
        voiceover = false,
        speech = speech,
        audioClip = null,
    )

    @Test
    fun resolveToolkitCoversEveryToolbarContext() {
        assertEquals(ToolkitKind.MAIN, ToolkitTutorialCatalog.resolveToolkit(Submenu.None, null, false))
        assertEquals(ToolkitKind.ADD_AUDIO, ToolkitTutorialCatalog.resolveToolkit(Submenu.AddAudio, null, false))
        assertEquals(ToolkitKind.FILES, ToolkitTutorialCatalog.resolveToolkit(Submenu.Files, null, false))
        assertEquals(ToolkitKind.CAPTIONS, ToolkitTutorialCatalog.resolveToolkit(Submenu.None, null, true))

        assertEquals(ToolkitKind.VIDEO_CLIP, ToolkitTutorialCatalog.resolveToolkit(Submenu.None, fakeClip(ClipKind.VIDEO), false))
        assertEquals(ToolkitKind.IMAGE_CLIP, ToolkitTutorialCatalog.resolveToolkit(Submenu.None, fakeClip(ClipKind.IMAGE), false))
        assertEquals(ToolkitKind.AUDIO_CLIP, ToolkitTutorialCatalog.resolveToolkit(Submenu.None, fakeClip(ClipKind.AUDIO), false))
        assertEquals(ToolkitKind.TEXT_CLIP, ToolkitTutorialCatalog.resolveToolkit(Submenu.None, fakeClip(ClipKind.TEXT), false))
        assertEquals(ToolkitKind.STICKER_CLIP, ToolkitTutorialCatalog.resolveToolkit(Submenu.None, fakeClip(ClipKind.STICKER), false))
        assertEquals(ToolkitKind.ADJUST_CLIP, ToolkitTutorialCatalog.resolveToolkit(Submenu.None, fakeClip(ClipKind.ADJUSTMENT), false))

        assertEquals(ToolkitKind.RETIME, ToolkitTutorialCatalog.resolveToolkit(Submenu.Retime, fakeClip(ClipKind.VIDEO), false))
        assertEquals(ToolkitKind.CLIP_AUDIO, ToolkitTutorialCatalog.resolveToolkit(Submenu.ClipAudio, fakeClip(ClipKind.VIDEO), false))
    }

    @Test
    fun allToolbarTagsHaveCustomDescriptions() {
        val allTags = listOf(
            "editor_tool_overlay" to "Overlay",
            "editor_tool_audio" to "Audio",
            "editor_tool_text" to "Text",
            "editor_tool_stickers" to "Stickers",
            "editor_tool_adjust_layer" to "Adjust layer",
            "editor_tool_captions" to "Captions",
            "editor_tool_auto_assemble" to "Auto assemble",
            "editor_tool_pacing" to "Pacing",
            "editor_tool_files" to "Files",
            "editor_tool_blank" to "Blank",
            "editor_tool_aspect_ratio" to "Aspect ratio",
            "editor_tool_canvas" to "Canvas",
            "editor_tool_audio_files" to "Audio",
            "editor_tool_sfx" to "Sound FX",
            "editor_tool_voiceover" to "Voiceover",
            "editor_tool_text_to_speech" to "Text to speech",
            "editor_tool_extract_audio_file" to "Extract audio",
            "editor_tool_files_visual" to "Images and videos",
            "editor_tool_files_overlay" to "Overlay files",
            "editor_tool_files_folder" to "Import folder",
            "editor_tool_split" to "Split",
            "editor_tool_delete" to "Delete",
            "editor_tool_retime_submenu" to "Retime",
            "editor_tool_audio_submenu" to "Audio",
            "editor_tool_adjust" to "Adjust",
            "editor_tool_filters" to "Filters",
            "editor_tool_effects" to "Effects",
            "editor_tool_mask" to "Mask",
            "editor_tool_blend" to "Blend",
            "editor_tool_chroma_key" to "Chroma key",
            "editor_tool_crop" to "Crop",
            "editor_tool_animation" to "Animation",
            "editor_tool_opacity" to "Opacity",
            "editor_tool_flip_h" to "Mirror",
            "editor_tool_flip_v" to "Flip",
            "editor_tool_switch_track" to "To overlay",
            "editor_tool_duplicate" to "Duplicate",
            "editor_tool_replace" to "Replace",
            "editor_tool_edit_text" to "Edit text",
            "editor_tool_style" to "Style",
            "editor_tool_edit_sticker" to "Sticker",
            "editor_tool_edit_speech" to "Edit speech",
            "editor_tool_volume" to "Volume",
            "editor_tool_fade" to "Fade",
            "editor_tool_voice_fx" to "Voice FX",
            "editor_tool_beats" to "Beats",
            "editor_tool_denoise" to "Denoise",
            "editor_tool_silence" to "Silence",
            "editor_tool_speed" to "Speed",
            "editor_tool_speed_curve" to "Curve",
            "editor_tool_freeze" to "Freeze",
            "editor_tool_extract_audio" to "Extract audio",
            "editor_tool_edit_caption" to "Edit text",
            "editor_tool_caption_style" to "Style",
            "editor_tool_delete_caption" to "Delete",
        )
        allTags.forEach { (tag, label) ->
            val desc = ToolkitTutorialCatalog.descriptionFor(tag, label)
            assertFalse("Missing custom description for $tag", desc.startsWith("Use $label to edit"))
            assertTrue("Description too short for $tag", desc.length >= 15)
        }
    }

    @Test
    fun activeTutorialNavigationFlagsAreConsistent() {
        val steps = listOf(
            TutorialStep("a", "A", "Desc A", Glyphs.Play),
            TutorialStep("b", "B", "Desc B", Glyphs.Pause),
        )
        val first = ActiveToolkitTutorial(ToolkitKind.MAIN, steps, 0)
        assertTrue(first.isFirst)
        assertFalse(first.isLast)
        assertEquals("A", first.current?.title)

        val last = first.copy(index = 1)
        assertFalse(last.isFirst)
        assertTrue(last.isLast)
        assertEquals("B", last.current?.title)
    }
}
