package org.crolab.chromescribe

enum class FailReason { UNAVAILABLE, SIGNED_OUT, OFFLINE, VOICE, SERVER, PLAYBACK }

sealed class Phase {
    object Idle : Phase()
    object Loading : Phase()
    object Playing : Phase()
    /** [transient] means audio focus was borrowed and playback resumes when it returns. */
    data class Paused(val transient: Boolean = false) : Phase()
    data class Failed(val reason: FailReason) : Phase()
    object Finished : Phase()
}

/** [index] equals items.size once the queue has been played through. */
data class ListenState(
    val items: List<TranscriptMeta> = emptyList(),
    val index: Int = 0,
    val phase: Phase = Phase.Idle,
) {
    val current: TranscriptMeta? get() = items.getOrNull(index)
    val next: TranscriptMeta? get() = items.getOrNull(index + 1)
    val isActive: Boolean get() = current != null && (phase == Phase.Loading || phase == Phase.Playing)
    val awaitingList: Boolean get() = items.isEmpty() && phase == Phase.Loading
}

sealed class ListenEvent {
    object ListRequested : ListenEvent()
    data class ListLoaded(val items: List<TranscriptMeta>) : ListenEvent()
    data class ListFailed(val reason: FailReason) : ListenEvent()
    object Play : ListenEvent()
    object Pause : ListenEvent()
    object PlayPause : ListenEvent()
    object Next : ListenEvent()
    object Previous : ListenEvent()
    data class Jump(val id: String) : ListenEvent()
    data class AudioReady(val id: String) : ListenEvent()
    data class TrackEnded(val id: String) : ListenEvent()
    data class LoadFailed(val id: String, val reason: FailReason) : ListenEvent()
    data class FocusLost(val transient: Boolean) : ListenEvent()
    object FocusGained : ListenEvent()
    object Stop : ListenEvent()
}

/** Newest first as the server sends it, without Shorts and already heard items. */
fun playable(list: List<TranscriptMeta>, heard: Set<String>): List<TranscriptMeta> =
    list.filter { !it.isShort && it.id !in heard }.distinctBy { it.id }

val SPEEDS = listOf(1f, 1.25f, 1.5f, 2f)

fun nextSpeed(speed: Float): Float = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.size]

/** Every playback transition. Events that no longer apply return the state unchanged. */
fun reduce(s: ListenState, e: ListenEvent): ListenState = when (e) {
    ListenEvent.ListRequested -> ListenState(phase = Phase.Loading)
    is ListenEvent.ListLoaded ->
        if (!s.awaitingList) s
        else ListenState(e.items, 0, if (e.items.isEmpty()) Phase.Finished else Phase.Idle)
    is ListenEvent.ListFailed -> if (!s.awaitingList) s else s.copy(phase = Phase.Failed(e.reason))
    ListenEvent.Play -> {
        val startable = s.phase == Phase.Idle || s.phase is Phase.Paused || s.phase is Phase.Failed
        if (s.current != null && startable) s.copy(phase = Phase.Loading) else s
    }
    ListenEvent.Pause ->
        if (s.isActive || s.phase is Phase.Paused) s.copy(phase = Phase.Paused()) else s
    ListenEvent.PlayPause -> reduce(s, if (s.isActive) ListenEvent.Pause else ListenEvent.Play)
    ListenEvent.Next -> moveTo(s, s.index + 1)
    ListenEvent.Previous -> if (s.index == 0) s else moveTo(s, s.index - 1)
    is ListenEvent.Jump -> {
        val at = s.items.indexOfFirst { it.id == e.id }
        if (at < 0 || (at == s.index && s.isActive)) s else s.copy(index = at, phase = Phase.Loading)
    }
    is ListenEvent.AudioReady ->
        if (s.phase == Phase.Loading && s.current?.id == e.id) s.copy(phase = Phase.Playing) else s
    is ListenEvent.TrackEnded ->
        if (s.phase == Phase.Playing && s.current?.id == e.id) moveTo(s, s.index + 1) else s
    is ListenEvent.LoadFailed -> loadFailed(s, e)
    is ListenEvent.FocusLost -> when {
        s.isActive -> s.copy(phase = Phase.Paused(e.transient))
        s.phase == Phase.Paused(true) && !e.transient -> s.copy(phase = Phase.Paused())
        else -> s
    }
    ListenEvent.FocusGained -> if (s.phase == Phase.Paused(true)) s.copy(phase = Phase.Loading) else s
    ListenEvent.Stop -> if (s.current == null) ListenState() else s.copy(phase = Phase.Idle)
}

private fun moveTo(s: ListenState, target: Int): ListenState = when {
    s.items.isEmpty() -> s
    target >= s.items.size ->
        if (s.phase == Phase.Idle) s else s.copy(index = s.items.size, phase = Phase.Finished)
    s.phase == Phase.Idle -> s.copy(index = target)
    else -> s.copy(index = target, phase = Phase.Loading)
}

/**
 * An item with no audio is dropped from the queue, so skipping always ends: the
 * list only shrinks. Every other failure stops on the current item for a retry.
 */
private fun loadFailed(s: ListenState, e: ListenEvent.LoadFailed): ListenState {
    val at = s.items.indexOfFirst { it.id == e.id }
    val isCurrent = at >= 0 && at == s.index
    val live = s.isActive || s.phase is Phase.Paused
    if (e.reason != FailReason.UNAVAILABLE) {
        return if (isCurrent && live) s.copy(phase = Phase.Failed(e.reason)) else s
    }
    val isNext = at >= 0 && at == s.index + 1
    if (!isNext && !(isCurrent && live)) return s
    val items = s.items.filterIndexed { i, _ -> i != at }
    if (!isCurrent) return s.copy(items = items)
    val phase = when {
        s.index >= items.size -> Phase.Finished
        s.phase is Phase.Paused -> s.phase
        else -> Phase.Loading
    }
    return ListenState(items, s.index, phase)
}
