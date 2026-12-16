package com.example.ui.components

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import com.example.domain.model.AspectRatio
import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution
import com.example.domain.model.UserSettings
import com.example.ui.StudioViewModel

/**
 * DP-12: single shared "start a new project" entry point.
 *
 * The picker launcher + [onStartNewProject] lambda pair used to be duplicated verbatim in
 * HomeScreen, CreatorScreen, AccountScreen and TemplatesScreen. All four now call this
 * composable; behavior is byte-identical to the removed copies:
 *  - when [UserSettings.openEditorDirectlyOnNewProject] is set, create an empty 9:16 / 1080p /
 *    30fps project named "New Project" and jump straight into the editor;
 *  - otherwise launch the system video picker (up to 10 items) and hand the selected URIs to
 *    [StudioViewModel.createProjectWithMedia].
 */
@Composable
fun rememberStartNewProjectLauncher(
  viewModel: StudioViewModel,
  settings: UserSettings
): () -> Unit {
  val instantVideoPicker = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 10)
  ) { uris: List<Uri> ->
    if (uris.isNotEmpty()) {
      viewModel.createProjectWithMedia("Video Project", uris.map { it.toString() }, isVideo = true)
    }
  }

  return {
    if (settings.openEditorDirectlyOnNewProject) {
      viewModel.createNewProject(
        name = "New Project",
        aspectRatio = AspectRatio.RATIO_9_16,
        resolution = Resolution.RES_1080P,
        fps = FrameRate.FPS_30,
        initialMediaClips = emptyList()
      )
    } else {
      instantVideoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }
  }
}
