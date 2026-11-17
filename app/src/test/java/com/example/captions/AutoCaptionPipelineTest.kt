package com.example.captions

import com.example.ai.AIToolsService
import com.ahstudio.captions.transcript.GeminiTranscriptParser
import com.example.data.local.TimelineSerializer
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the Auto Captions fix:
 *  - the Gemini transcript parser must survive real-world response drift (fences, prose,
 *    object wrappers, float timings, seconds units) instead of killing the whole run,
 *  - caption timestamps must map from file-relative to project-relative coordinates through
 *    the owning clip (trim / offset / speed),
 *  - the autoCaptionRun marker must persist with the project so re-running Generate can
 *    replace the previous batch instead of duplicating it.
 */
class AutoCaptionPipelineTest {

  // ---------------------------------------------------------------------------------------
  // GeminiTranscriptParser.extractJsonArrayBlock
  // ---------------------------------------------------------------------------------------

  @Test
  fun `extracts a plain json array`() {
    val body = """[{"text":"hello","startMs":0,"durationMs":900}]"""
    assertEquals(body, GeminiTranscriptParser.extractJsonArrayBlock(body))
  }

  @Test
  fun `extracts the array from markdown fences`() {
    val body = "```json\n[{\"text\":\"hi\",\"startMs\":0,\"durationMs\":500}]\n```"
    val extracted = GeminiTranscriptParser.extractJsonArrayBlock(body)
    assertNotNull(extracted)
    assertTrue(extracted!!.startsWith("["))
    assertTrue(extracted.endsWith("]"))
  }

  @Test
  fun `extracts the array when the model adds prose around it`() {
    val body = "Here is the transcription:\n[{\"text\":\"salam\",\"startMs\":100,\"durationMs\":800}]\nHope this helps!"
    val extracted = GeminiTranscriptParser.extractJsonArrayBlock(body)
    assertNotNull(extracted)
    assertTrue(extracted!!.contains("salam"))
  }

  @Test
  fun `extracts the array from an object wrapper`() {
    val body = """{"captions":[{"text":"a","startMs":0,"durationMs":400}]}"""
    val extracted = GeminiTranscriptParser.extractJsonArrayBlock(body)
    assertNotNull(extracted)
    assertTrue(extracted!!.startsWith("["))
  }

  @Test
  fun `returns null when no array is present`() {
    assertNull(GeminiTranscriptParser.extractJsonArrayBlock("Sorry, I cannot transcribe that."))
  }

  @Test
  fun `handles brackets inside quoted strings`() {
    val body = """[{"text":"array [1] literal","startMs":0,"durationMs":600}]"""
    assertEquals(body, GeminiTranscriptParser.extractJsonArrayBlock(body))
  }

  // ---------------------------------------------------------------------------------------
  // GeminiTranscriptParser.parseTranscriptArray
  // ---------------------------------------------------------------------------------------

  @Test
  fun `parses integer timings`() {
    val captions = GeminiTranscriptParser.parseTranscriptArray(
      """[{"text":"hello world","startMs":1000,"durationMs":1500,
            "words":[{"word":"hello","startMs":0,"durationMs":700},{"word":"world","startMs":750,"durationMs":700}]}]"""
    )
    assertEquals(1, captions.size)
    assertEquals("hello world", captions[0].text)
    assertEquals(1000L, captions[0].startMs)
    assertEquals(1500L, captions[0].durationMs)
    assertEquals(2, captions[0].words.size)
    assertEquals(750L, captions[0].words[1].startMs)
  }

  @Test
  fun `float timings no longer crash the parser`() {
    // The old org.json getLong() path threw on "startMs": 1234.5 and killed the run.
    val captions = GeminiTranscriptParser.parseTranscriptArray(
      """[{"text":"floaty","startMs":1234.5,"durationMs":800.25}]"""
    )
    assertEquals(1, captions.size)
    assertEquals(1234L, captions[0].startMs)
    assertEquals(800L, captions[0].durationMs)
  }

  @Test
  fun `missing word timings are derived from the text tokens`() {
    val captions = GeminiTranscriptParser.parseTranscriptArray(
      """[{"text":"three words here","startMs":0,"durationMs":900}]"""
    )
    assertEquals(1, captions.size)
    assertEquals(3, captions[0].words.size)
    assertEquals("three", captions[0].words[0].word)
    assertEquals("here", captions[0].words[2].word)
  }

  @Test
  fun `second-based fields are converted to milliseconds`() {
    val captions = GeminiTranscriptParser.parseTranscriptArray(
      """[{"text":"seconds","startSeconds":1.5,"durationSeconds":0.8}]"""
    )
    assertEquals(1, captions.size)
    assertEquals(1500L, captions[0].startMs)
    assertEquals(800L, captions[0].durationMs)
  }

  @Test
  fun `items without text are skipped instead of failing the batch`() {
    val captions = GeminiTranscriptParser.parseTranscriptArray(
      """[{"startMs":0,"durationMs":300},{"text":"kept","startMs":500,"durationMs":400}]"""
    )
    assertEquals(1, captions.size)
    assertEquals("kept", captions[0].text)
  }

  @Test
  fun `malformed array text degrades to an empty list`() {
    assertTrue(GeminiTranscriptParser.parseTranscriptArray("not json at all").isEmpty())
  }

  // ---------------------------------------------------------------------------------------
  // File-relative -> project-relative caption mapping (AIToolsService.mapToProjectWindow)
  // ---------------------------------------------------------------------------------------

  private fun window(
    clipStartMs: Long = 0L,
    sourceStartMs: Long = 0L,
    sourceEndMs: Long = 30_000L,
    durationMs: Long = 30_000L,
    speed: Float = 1f,
  ) = AIToolsService.MediaWindow(clipStartMs, sourceStartMs, sourceEndMs, durationMs, speed)

  @Test
  fun `untrimmed clip at zero maps identity`() {
    val mapped = AIToolsService(null).mapToProjectWindow(1000L, 2000L, window())
    assertEquals(1000L to 2000L, mapped)
  }

  @Test
  fun `trimmed and shifted clip maps into project time`() {
    // Clip starts at 5s on the timeline and shows file range 2s..32s.
    val w = window(clipStartMs = 5000L, sourceStartMs = 2000L, sourceEndMs = 32_000L, durationMs = 30_000L)
    // Speech at file 3s -> project 6s.
    assertEquals(6000L to 1500L, AIToolsService(null).mapToProjectWindow(3000L, 1500L, w))
  }

  @Test
  fun `speech before the trim start is dropped`() {
    val w = window(clipStartMs = 0L, sourceStartMs = 2000L, sourceEndMs = 32_000L, durationMs = 30_000L)
    assertNull(AIToolsService(null).mapToProjectWindow(500L, 400L, w))
  }

  @Test
  fun `speech beyond the clip end is dropped`() {
    val w = window(clipStartMs = 0L, sourceStartMs = 0L, sourceEndMs = 30_000L, durationMs = 30_000L)
    assertNull(AIToolsService(null).mapToProjectWindow(31_000L, 1500L, w))
  }

  @Test
  fun `caption straddling the clip end is clamped`() {
    val w = window(clipStartMs = 0L, sourceStartMs = 0L, sourceEndMs = 30_000L, durationMs = 30_000L)
    val (start, dur) = AIToolsService(null).mapToProjectWindow(29_000L, 3000L, w)!!
    assertEquals(29_000L, start)
    assertEquals(1000L, dur)
  }

  @Test
  fun `sped up clip divides the caption times`() {
    // 2x speed: file 4s appears 2s into a clip placed at 1s -> project 3s.
    val w = window(clipStartMs = 1000L, sourceStartMs = 0L, sourceEndMs = 30_000L, durationMs = 15_000L, speed = 2f)
    assertEquals(3000L, AIToolsService(null).mapToProjectWindow(4000L, 1000L, w)!!.first)
  }

  @Test
  fun `null window passes through unchanged`() {
    assertEquals(1234L to 567L, AIToolsService(null).mapToProjectWindow(1234L, 567L, null))
  }

  // ---------------------------------------------------------------------------------------
  // autoCaptionRun persistence (replace-on-regenerate contract)
  // ---------------------------------------------------------------------------------------

  @Test
  fun `auto caption run marker round-trips through the serializer`() {
    val timeline = Timeline(
      textClips = listOf(
        TextClip(id = "a", text = "auto one", autoCaptionRun = "auto_123"),
        TextClip(id = "m", text = "manual text", autoCaptionRun = null),
      ),
    )
    val back = TimelineSerializer.fromJsonOrNull(TimelineSerializer.serializeTimeline(timeline))!!
    assertEquals("auto_123", back.textClips[0].autoCaptionRun)
    assertNull(back.textClips[1].autoCaptionRun)
  }

  @Test
  fun `projects saved before the marker existed still load with null`() {
    val json = JSONObject(TimelineSerializer.serializeTimeline(
      Timeline(textClips = listOf(TextClip(id = "a", text = "old caption")))
    ))
    val back = TimelineSerializer.fromJsonOrNull(json.toString())!!
    assertNull(back.textClips[0].autoCaptionRun)
    assertFalse(back.textClips[0].text.isBlank())
    assertNotEquals("", back.textClips[0].id)
  }
}
