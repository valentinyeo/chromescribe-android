package org.crolab.chromescribe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.crolab.chromescribe.ListenEvent.AudioReady
import org.crolab.chromescribe.ListenEvent.FocusGained
import org.crolab.chromescribe.ListenEvent.FocusLost
import org.crolab.chromescribe.ListenEvent.Jump
import org.crolab.chromescribe.ListenEvent.ListFailed
import org.crolab.chromescribe.ListenEvent.ListLoaded
import org.crolab.chromescribe.ListenEvent.ListRequested
import org.crolab.chromescribe.ListenEvent.LoadFailed
import org.crolab.chromescribe.ListenEvent.Next
import org.crolab.chromescribe.ListenEvent.Pause
import org.crolab.chromescribe.ListenEvent.Play
import org.crolab.chromescribe.ListenEvent.PlayPause
import org.crolab.chromescribe.ListenEvent.Previous
import org.crolab.chromescribe.ListenEvent.Stop
import org.crolab.chromescribe.ListenEvent.TrackEnded

class ListenQueueTest {

    private fun item(id: String, short: Boolean = false) =
        TranscriptMeta(id, "Title $id", "Channel", 0L, isShort = short)

    private fun after(start: ListenState, vararg events: ListenEvent) = events.fold(start, ::reduce)

    private fun loaded(vararg ids: String) =
        after(ListenState(), ListRequested, ListLoaded(ids.map { item(it) }))

    private fun playing(vararg ids: String) = after(loaded(*ids), Play, AudioReady(ids.first()))

    private fun ListenState.ids() = items.map { it.id }

    @Test fun queueLeavesOutShortsAndHeardButKeepsServerOrder() {
        val list = listOf(item("5"), item("4", short = true), item("3"), item("2"), item("1"))
        assertEquals(listOf("5", "2", "1"), playable(list, setOf("3")).map { it.id })
    }

    @Test fun loadingTheListDoesNotStartAudio() {
        val s = loaded("1", "2")
        assertEquals(Phase.Idle, s.phase)
        assertEquals("1", s.current?.id)
    }

    @Test fun emptyOrFailedListIsReported() {
        assertEquals(Phase.Finished, after(ListenState(), ListRequested, ListLoaded(emptyList())).phase)
        val signedOut = after(ListenState(), ListRequested, ListFailed(FailReason.SIGNED_OUT))
        assertEquals(Phase.Failed(FailReason.SIGNED_OUT), signedOut.phase)
    }

    @Test fun finishedTracksAdvanceUntilTheQueueIsDone() {
        val second = after(playing("1", "2"), TrackEnded("1"))
        assertEquals("2", second.current?.id)
        assertEquals(Phase.Loading, second.phase)
        val done = after(second, AudioReady("2"), TrackEnded("2"))
        assertEquals(Phase.Finished, done.phase)
        assertNull(done.current)
        assertEquals("2", after(done, Previous).current?.id)
    }

    @Test fun resultsForAnotherItemAreIgnored() {
        val s = after(loaded("1", "2"), Play)
        assertEquals(s, after(s, AudioReady("2")))
        assertEquals(s, after(s, TrackEnded("2")))
        assertEquals(s, after(s, LoadFailed("2", FailReason.VOICE)))
    }

    @Test fun itemWithoutAudioIsSkipped() {
        val s = after(loaded("1", "2"), Play, LoadFailed("1", FailReason.UNAVAILABLE))
        assertEquals("2", s.current?.id)
        assertEquals(Phase.Loading, s.phase)
        assertEquals(listOf("2"), s.ids())
    }

    @Test fun skippingEndsWhenEveryItemFails() {
        var s = after(loaded("1", "2", "3"), Play)
        repeat(3) { s = reduce(s, LoadFailed(s.current!!.id, FailReason.UNAVAILABLE)) }
        assertEquals(Phase.Finished, s.phase)
        assertNull(s.current)
    }

    @Test fun unavailablePrefetchIsDroppedWithoutInterruptingPlayback() {
        val s = after(playing("1", "2", "3"), LoadFailed("2", FailReason.UNAVAILABLE))
        assertEquals(Phase.Playing, s.phase)
        assertEquals("1", s.current?.id)
        assertEquals("3", s.next?.id)
    }

    @Test fun failedPrefetchForOtherReasonsIsLeftForLater() {
        val s = playing("1", "2")
        assertEquals(s, after(s, LoadFailed("2", FailReason.OFFLINE)))
    }

    @Test fun signedOutOfflineAndVoiceFailuresStopAndCanBeRetried() {
        for (reason in listOf(FailReason.SIGNED_OUT, FailReason.OFFLINE, FailReason.VOICE)) {
            val s = after(loaded("1", "2"), Play, LoadFailed("1", reason))
            assertEquals(Phase.Failed(reason), s.phase)
            assertEquals("1", s.current?.id)
            assertEquals(Phase.Loading, after(s, PlayPause).phase)
        }
    }

    @Test fun pausingWhileTheVoiceIsPreparedKeepsItPaused() {
        val s = after(loaded("1"), Play, Pause, AudioReady("1"))
        assertEquals(Phase.Paused(), s.phase)
    }

    @Test fun borrowedAudioFocusResumesButAUserPauseDoesNot() {
        val interrupted = after(playing("1"), FocusLost(transient = true))
        assertEquals(Phase.Loading, after(interrupted, FocusGained).phase)
        assertEquals(Phase.Paused(), after(interrupted, Pause, FocusGained).phase)
        assertEquals(Phase.Paused(), after(interrupted, FocusLost(transient = false), FocusGained).phase)
        assertEquals(Phase.Paused(), after(playing("1"), Pause, FocusLost(true), FocusGained).phase)
    }

    @Test fun nextAndPreviousStayInsideTheQueue() {
        val s = playing("1", "2")
        assertEquals(s, after(s, Previous))
        assertEquals("2", after(s, Next).current?.id)
        assertEquals(Phase.Finished, after(s, Next, Next).phase)
    }

    @Test fun choosingAnItemBeforePlayDoesNotStartAudioButTappingARowDoes() {
        val moved = after(loaded("1", "2", "3"), Next)
        assertEquals("2", moved.current?.id)
        assertEquals(Phase.Idle, moved.phase)
        val tapped = after(moved, Jump("3"))
        assertEquals("3", tapped.current?.id)
        assertEquals(Phase.Loading, tapped.phase)
    }

    @Test fun stopKeepsTheQueueAndIgnoresLateAudio() {
        val s = after(playing("1", "2"), Stop, AudioReady("1"), TrackEnded("1"))
        assertEquals(Phase.Idle, s.phase)
        assertEquals("1", s.current?.id)
    }

    @Test fun speedCyclesThroughFourSteps() {
        assertEquals(listOf(1.25f, 1.5f, 2f, 1f), generateSequence(1f, ::nextSpeed).drop(1).take(4).toList())
    }

    @Test fun listResponseCarriesTheShortFlag() {
        val body = """{"success":true,"data":[
            {"id":2,"title":"A","channel":"C","is_short":false},
            {"id":1,"title":"B","channel":"C","is_short":true}],"total":2,"shorts":1}"""
        assertEquals(listOf("2"), playable(Api.parseTranscriptList(body), emptySet()).map { it.id })
    }
}
