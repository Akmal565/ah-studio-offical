package com.ahstudio.audio.master

import com.ahstudio.audio.master.integration.MasterAudioSettings
import com.example.data.local.TimelineSerializer
import com.example.domain.model.AudioClip
import com.example.domain.model.MasterAudioEdit
import com.example.domain.model.ProjectSettings
import com.example.domain.model.Timeline
import org.junit.Assert.*
import org.junit.Test

class MasterAudioPersistenceTest {
    @Test fun masterSourceAndSettingsSurviveTimelineRoundTrip() {
        val settings = MasterAudioSettings(eqEnabled = true, tempo = 1.5f, compressorEnabled = true)
        val edit = MasterAudioEdit("content://source", 1200, 4200, 3000, 1f, 5000,
            listOf(0.2f, 0.7f), "/files/master.wav", 2000, settings)
        val clip = AudioClip(id = "audio", uri = edit.renderedUri, title = "Audio", sourceEndMs = 2000, masterAudioEdit = edit)
        val timeline = Timeline(audioClips = listOf(clip))
        val restored = TimelineSerializer.fromJsonOrNull(TimelineSerializer.serializeTimeline(timeline))!!
        assertEquals(edit, restored.audioClips.single().masterAudioEdit)
        assertEquals(clip.uri, restored.audioClips.single().uri)
        val refs = TimelineSerializer.buildProjectPackage("id", "project", ProjectSettings(), timeline).mediaReferences
        assertTrue(refs.any { it.uri == edit.originalUri })
        assertTrue(refs.any { it.uri == edit.renderedUri })
    }

    @Test fun olderClipsHaveNoMasterEdit() {
        val timeline = Timeline(audioClips = listOf(AudioClip(id = "old", uri = "old.wav", title = "Old")))
        val restored = TimelineSerializer.fromJsonOrNull(TimelineSerializer.serializeTimeline(timeline))!!
        assertNull(restored.audioClips.single().masterAudioEdit)
    }
}
