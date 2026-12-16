package com.example.engine.history

import com.example.domain.model.Timeline
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class TimelineActionType(val displayName: String) {
  MOVE_CLIP("Move Clip"),
  TRIM_LEFT("Trim Start"),
  TRIM_RIGHT("Trim End"),
  TRIM_TO_PLAYHEAD("Trim to Playhead"),
  DELETE_CLIP("Delete Clip"),
  RIPPLE_DELETE("Ripple Delete"),
  SPLIT_CLIP("Split Clip"),
  ADD_CLIP("Add Clip"),
  DUPLICATE_CLIP("Duplicate Clip"),
  CREATE_COMPOUND_CLIP("Create Compound Clip"),
  BREAK_COMPOUND_CLIP("Break Apart Compound Clip"),
  REPLACE_COMPOUND_TIMELINE("Edit Compound Clip"),
  CHANGE_SPEED("Change Speed"),
  REPLACE_MEDIA("Replace Media"),
  APPLY_FILTER("Filter"),
  APPLY_ADJUSTMENTS("Adjustment"),
  ADD_TRANSITION("Add Transition"),
  REMOVE_TRANSITION("Remove Transition"),
  KEYFRAME_EDIT("Keyframe Edit"),
  AUDIO_VOLUME("Volume Change"),
  ALIGN_TO_PLAYHEAD("Align to Playhead"),
  CLIP_RENAME("Rename Clip"),
  MASK_EDIT("Mask & Shape"),
  BLEND_MODE_CHANGE("Blend Mode"),
  SPEED_CURVE_EDIT("Speed Curve"),
  COLOR_GRADE_EDIT("Color Grade"),
  RETOUCH_EDIT("Retouch"),
  FACE_RESHAPE_EDIT("Face Reshape"),
  AR_OVERLAY_EDIT("AR Filter"),
  AUDIO_EFFECTS_EDIT("Audio Effects & EQ"),
  TRACK_SETTINGS_EDIT("Track Settings"),
  AUTO_DUCKING_EDIT("Auto-Ducking"),
  BEAT_SYNC("Beat Sync"),
  SCENE_SPLIT("Split Scenes"),
  AUTO_REFRAME("Auto Reframe"),
  SPEECH_CLEANUP("Remove Filler / Pauses"),
  CAPTION_WORD_EDIT("Caption Words"),
  PASTE_ATTRIBUTES("Paste Attributes"),
  GENERIC_EDIT("Timeline Edit"),
  REVERSE_VIDEO("Reverse Video"),
  /** Background removal switched on/off, or the persistent matte result of a still image changed. */
  BG_REMOVAL("Background Removal"),
  /** Crop settings applied to one media clip; never changes source/timeline in/out points. */
  CROP_EDIT("Crop"),
  /** One whole drag / pinch / rotate gesture on a preview element = exactly one undo step. */
  TRANSFORM_ELEMENT("Transform")
}

data class TimelineAction(
  val id: String = UUID.randomUUID().toString(),
  val type: TimelineActionType,
  val description: String,
  val timestampMs: Long = System.currentTimeMillis(),
  val beforeState: Timeline,
  val afterState: Timeline,
  val affectedClipIds: Set<String> = emptySet()
)

class TimelineActionManager(
  private val maxHistorySize: Int = 50
) {
  private val undoStack = ArrayDeque<TimelineAction>()
  private val redoStack = ArrayDeque<TimelineAction>()

  private val _canUndo = MutableStateFlow(false)
  val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

  private val _canRedo = MutableStateFlow(false)
  val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

  private val _lastAction = MutableStateFlow<TimelineAction?>(null)
  val lastAction: StateFlow<TimelineAction?> = _lastAction.asStateFlow()

  private val _undoActionTitle = MutableStateFlow<String?>(null)
  val undoActionTitle: StateFlow<String?> = _undoActionTitle.asStateFlow()

  private val _redoActionTitle = MutableStateFlow<String?>(null)
  val redoActionTitle: StateFlow<String?> = _redoActionTitle.asStateFlow()

  private val _actionHistory = MutableStateFlow<List<TimelineAction>>(emptyList())
  val actionHistory: StateFlow<List<TimelineAction>> = _actionHistory.asStateFlow()

  private val _statusMessage = MutableStateFlow<String?>(null)
  val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

  // Transaction support for continuous gestures (move drag, trim handle drag)
  private var activeTransaction: Transaction? = null

  /**
   * TL-15: actions finalized while a gesture transaction is open (e.g. a layer-reorder drag that
   * ends while a preview transform drag is still down) are queued here instead of being dropped
   * by the transaction early-return, and are committed with the transaction in
   * [commitTransaction]. [cancelTransaction] discards them together with the revert.
   */
  private var queuedDuringTransaction: List<TimelineAction> = emptyList()

  private data class Transaction(
    val type: TimelineActionType,
    val description: String,
    val initialTimeline: Timeline,
    val clipId: String? = null
  )

  val isTransactionActive: Boolean
    @Synchronized get() = activeTransaction != null

  @Synchronized
  fun beginTransaction(
    type: TimelineActionType,
    description: String,
    currentTimeline: Timeline,
    clipId: String? = null
  ) {
    if (activeTransaction == null) {
      activeTransaction = Transaction(type, description, currentTimeline, clipId)
    }
  }

  @Synchronized
  fun commitTransaction(finalTimeline: Timeline): Boolean {
    val tx = activeTransaction ?: return false
    activeTransaction = null
    val queued = queuedDuringTransaction
    queuedDuringTransaction = emptyList()
    if (tx.initialTimeline == finalTimeline) {
      // The gesture itself changed nothing; still commit any sub-actions that were finalized
      // while the gesture transaction was open (TL-15) so they are not lost.
      queued.forEach { pushAction(it) }
      return queued.isNotEmpty()
    }
    // TL-15 chain rule: sub-actions recorded while this transaction was open are pushed first,
    // and the transaction entry starts from the state the last queued sub-action produced, so
    // undo/redo always walks a chain of real timeline states.
    val chainStart = queued.lastOrNull()?.afterState ?: tx.initialTimeline
    queued.forEach { pushAction(it) }
    pushAction(
      TimelineAction(
        type = tx.type,
        description = tx.description,
        // TL-12 single-snapshot storage: the after-state is reconstructed by [undo] from the
        // live timeline, so no post-edit snapshot is retained here.
        beforeState = chainStart,
        afterState = chainStart,
        affectedClipIds = if (tx.clipId != null) setOf(tx.clipId) else emptySet()
      )
    )
    return true
  }

  @Synchronized
  fun cancelTransaction(): Timeline? {
    val tx = activeTransaction ?: return null
    activeTransaction = null
    // The revert restores the pre-transaction state, so sub-actions queued during it (TL-15)
    // describe states that no longer exist and are discarded with the gesture.
    queuedDuringTransaction = emptyList()
    return tx.initialTimeline
  }

  @Synchronized
  fun recordPreEditHistory(
    type: TimelineActionType = TimelineActionType.GENERIC_EDIT,
    description: String = type.displayName,
    currentTimeline: Timeline,
    clipIds: Set<String> = emptySet()
  ) {
    if (activeTransaction != null) return
    // TL-12: pre-edit entries already store one snapshot (before == after references the same
    // instance); [undo] reconstructs the after-state for redo from the live timeline.
    val action = TimelineAction(
      type = type,
      description = description,
      beforeState = currentTimeline,
      afterState = currentTimeline,
      affectedClipIds = clipIds
    )
    undoStack.addLast(action)
    if (undoStack.size > maxHistorySize) {
      undoStack.removeFirst()
    }
    redoStack.clear()
    updateState()
  }

  @Synchronized
  fun recordAction(
    type: TimelineActionType,
    description: String,
    beforeState: Timeline,
    afterState: Timeline,
    clipIds: Set<String> = emptySet()
  ) {
    if (beforeState == afterState) return
    if (activeTransaction != null) {
      // TL-15: never drop an action just because a gesture transaction is open - queue it and
      // commit it with the transaction (see commitTransaction's chain rule).
      queuedDuringTransaction = queuedDuringTransaction + TimelineAction(
        type = type,
        description = description,
        beforeState = beforeState,
        afterState = afterState,
        affectedClipIds = clipIds
      )
      return
    }
    pushAction(
      TimelineAction(
        type = type,
        description = description,
        // TL-12 single-snapshot storage: only the pre-edit state is retained; [undo] patches
        // the after-state from the live timeline (LIFO guarantees it is exact) before the
        // entry ever reaches the redo stack, so undo/redo behaviour is unchanged while each
        // entry retains one snapshot instead of two.
        beforeState = beforeState,
        afterState = beforeState,
        affectedClipIds = clipIds
      )
    )
  }

  private fun pushAction(action: TimelineAction) {
    undoStack.addLast(action)
    if (undoStack.size > maxHistorySize) {
      undoStack.removeFirst()
    }
    redoStack.clear()
    updateState()
  }

  @Synchronized
  fun undo(currentTimeline: Timeline): Timeline? {
    // Entries recorded just before an edit that ended up changing nothing (rejected or no-op edits)
    // restore the state we are already in; skip them so Undo always visibly steps back.
    while (undoStack.isNotEmpty()) {
      val action = undoStack.removeLast()
      if (action.beforeState == currentTimeline) continue
      val actionWithAfter = if (action.afterState == action.beforeState) {
        action.copy(afterState = currentTimeline)
      } else action
      redoStack.addLast(actionWithAfter)
      _statusMessage.value = "Undid: ${action.description}"
      updateState()
      return action.beforeState
    }
    updateState()
    return null
  }

  @Synchronized
  fun redo(currentTimeline: Timeline): Timeline? {
    if (redoStack.isEmpty()) return null
    val action = redoStack.removeLast()
    val actionWithBefore = if (action.beforeState == action.afterState) {
      action.copy(beforeState = currentTimeline)
    } else action
    undoStack.addLast(actionWithBefore)
    _statusMessage.value = "Redid: ${action.description}"
    updateState()
    return action.afterState
  }

  @Synchronized
  fun clear() {
    undoStack.clear()
    redoStack.clear()
    activeTransaction = null
    queuedDuringTransaction = emptyList()
    _statusMessage.value = null
    updateState()
  }

  fun dismissStatusMessage() {
    _statusMessage.value = null
  }

  private fun updateState() {
    _canUndo.value = undoStack.isNotEmpty()
    _canRedo.value = redoStack.isNotEmpty()
    _lastAction.value = undoStack.lastOrNull()
    _undoActionTitle.value = undoStack.lastOrNull()?.let { "Undo ${it.description}" }
    _redoActionTitle.value = redoStack.lastOrNull()?.let { "Redo ${it.description}" }
    _actionHistory.value = undoStack.toList()
  }
}
