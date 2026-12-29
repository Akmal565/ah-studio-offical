package com.example.data.repository

import com.example.data.local.*
import com.example.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.util.UUID

class ProjectRepository(private val database: AppDatabase) {
  private val projectDao: ProjectDao = database.projectDao()
  private val exportedVideoDao = database.exportedVideoDao()
  private val crashRecoveryDao = database.crashRecoveryDao()

  /**
   * Saved projects only: rows whose timeline carries at least one track are listed. Blank rows
   * (an older build could save an untouched "new project") are hidden so the list only ever shows
   * projects that really contain something. Parsing runs off the main thread.
   */
  val allProjects: Flow<List<ProjectEntity>> = projectDao.getAllProjects()
    .map { projects -> projects.filter { it.hasSavedTrackContent() } }
    .flowOn(Dispatchers.Default)
  val drafts: Flow<List<ProjectEntity>> = projectDao.getDrafts()
    .map { projects -> projects.filter { it.hasSavedTrackContent() } }
    .flowOn(Dispatchers.Default)
  val exportedVideos: Flow<List<ExportedVideoEntity>> = exportedVideoDao.getAllExportedVideos()
  /** Crash-recovery banners for blank sessions are hidden, same rule as the project list. */
  val activeRecoverySession: Flow<CrashRecoveryEntity?> = crashRecoveryDao.getActiveSessionFlow()
    .map { session -> session?.takeIf { timelineJsonHasTrackContent(it.timelineJson) } }
    .flowOn(Dispatchers.Default)

  suspend fun getProjectById(id: String): ProjectEntity? {
    return projectDao.getProjectById(id)
  }

  suspend fun getActiveRecoverySession(): CrashRecoveryEntity? {
    return crashRecoveryDao.getActiveSession()
  }

  suspend fun saveCrashRecoverySession(
    projectId: String,
    projectName: String,
    timeline: Timeline,
    settings: ProjectSettings = ProjectSettings(),
    settingsJson: String = "{}"
  ) {
    // 16-agent memory/perf audit: this runs on a 1.2 s debounce after EVERY edit burst, and the
    // collector launches on viewModelScope (Main). Serializing the FULL project JSON on the UI
    // thread stalled the frame clock on every multi-track project (tens-hundreds of ms per
    // snapshot). buildProjectPackage + toPackageJson are pure CPU: move them off Main. The
    // timeline snapshot itself is still captured synchronously by the ViewModel caller, so the
    // TL-01 atomicity contract is unchanged.
    val entity = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
      val projectPackage = TimelineSerializer.buildProjectPackage(
        projectId = projectId,
        projectName = projectName,
        settings = settings,
        timeline = timeline,
        isDraft = true
      )
      val packageJson = TimelineSerializer.toPackageJson(projectPackage)
      CrashRecoveryEntity(
        id = "active_session",
        projectId = projectId,
        projectName = projectName,
        timestamp = System.currentTimeMillis(),
        timelineJson = packageJson,
        settingsJson = if (settingsJson.isBlank() || settingsJson == "{}") TimelineSerializer.settingsToJson(settings) else settingsJson,
        isDirty = true
      )
    }
    crashRecoveryDao.saveSession(entity)
  }

  suspend fun clearCrashRecoverySession() {
    crashRecoveryDao.clearSession()
  }

  suspend fun saveProject(
    id: String,
    name: String,
    durationMs: Long,
    thumbnailPath: String,
    aspectRatio: String,
    resolution: String,
    fps: Int,
    timeline: Timeline,
    isDraft: Boolean = true,
    sampleRate: Int = 48000,
    canvasColor: Long = 0xFF000000,
    hasMissingMedia: Boolean = false,
    extraMetadataJson: String = "{}",
    playheadMs: Long = 0L
  ): ProjectEntity {
    val projectSettings = ProjectSettings(
      aspectRatio = AspectRatio.values().find { it.label == aspectRatio } ?: AspectRatio.RATIO_9_16,
      resolution = Resolution.values().find { it.label == resolution } ?: Resolution.RES_1080P,
      fps = FrameRate.values().find { it.fps == fps } ?: FrameRate.FPS_30,
      sampleRateHz = sampleRate,
      canvasBackgroundColor = canvasColor,
      totalDurationMs = durationMs,
      playheadMs = playheadMs.coerceAtLeast(0L)
    )
    val projectPackage = TimelineSerializer.buildProjectPackage(
      projectId = id,
      projectName = name,
      settings = projectSettings,
      timeline = timeline,
      isDraft = isDraft
    )
    val packageJson = TimelineSerializer.toPackageJson(projectPackage)

    val entity = ProjectEntity(
      id = id,
      name = name,
      durationMs = durationMs,
      lastEditedTime = System.currentTimeMillis(),
      thumbnailPath = thumbnailPath,
      aspectRatio = aspectRatio,
      resolution = resolution,
      fps = fps,
      timelineJson = packageJson,
      isDraft = isDraft,
      sampleRate = sampleRate,
      canvasColor = canvasColor,
      hasMissingMedia = hasMissingMedia,
      extraMetadataJson = extraMetadataJson
    )
    projectDao.insertProject(entity)
    // Clear the active dirty recovery session because user project is saved
    crashRecoveryDao.clearSession()
    return entity
  }

  suspend fun updateMissingMediaStatus(id: String, hasMissing: Boolean) {
    projectDao.updateMissingMediaStatus(id, hasMissing)
  }

  /** Persists a generated project cover without touching the project's edited timestamp. */
  suspend fun updateThumbnailPath(id: String, thumbnailPath: String) {
    projectDao.updateThumbnailPath(id, thumbnailPath)
  }

  suspend fun duplicateProject(id: String): ProjectEntity? {
    val original = projectDao.getProjectById(id) ?: return null
    val duplicated = original.copy(
      id = UUID.randomUUID().toString(),
      name = "${original.name} (Copy)",
      lastEditedTime = System.currentTimeMillis()
    )
    projectDao.insertProject(duplicated)
    return duplicated
  }

  suspend fun renameProject(id: String, newName: String) {
    projectDao.renameProject(id, newName)
  }

  suspend fun deleteProject(id: String) {
    projectDao.deleteProjectById(id)
    val active = crashRecoveryDao.getActiveSession()
    if (active?.projectId == id) {
      crashRecoveryDao.clearSession()
    }
  }

  suspend fun recordExport(
    projectId: String,
    title: String,
    filePath: String,
    durationMs: Long,
    resolution: String,
    fps: Int,
    fileSizeBytes: Long
  ) {
    val entity = ExportedVideoEntity(
      id = UUID.randomUUID().toString(),
      projectId = projectId,
      title = title,
      filePath = filePath,
      durationMs = durationMs,
      resolution = resolution,
      fps = fps,
      timestamp = System.currentTimeMillis(),
      fileSizeBytes = fileSizeBytes
    )
    exportedVideoDao.insertExportedVideo(entity)
  }

  suspend fun deleteExportedVideo(id: String) {
    exportedVideoDao.deleteExportedVideo(id)
  }

  suspend fun createSampleProjectIfEmpty() {
    // Projects start clean and empty; no sample projects pre-seeded
  }
}

/**
 * True when the stored timeline of this row holds at least one clip on any track. Unreadable
 * project data is treated as content so a damaged project is never hidden from the user.
 */
private fun ProjectEntity.hasSavedTrackContent(): Boolean = timelineJsonHasTrackContent(timelineJson)

/** True when a stored timeline JSON holds at least one clip; unreadable data counts as content. */
private fun timelineJsonHasTrackContent(timelineJson: String): Boolean {
  // fromJsonOrNull understands both the v2 package wrapper and a bare timeline JSON.
  val timeline = TimelineSerializer.fromJsonOrNull(timelineJson) ?: return true
  return timeline.hasAnyTrackContent
}
