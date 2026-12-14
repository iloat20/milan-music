package com.milan.music.play

import com.milan.music.data.model.Track
import java.util.concurrent.ConcurrentHashMap

/**
 * `mediaId` → [Track], shared between the UI that builds the queue and the session
 * that exposes it to the system.
 *
 * ## Why this exists
 *
 * The player is fed `MediaItem`s directly (see [PlayerController.playQueue]) instead
 * of going through `MediaSession.Callback.onAddMediaItems`, so each item already
 * carries its own `MediaMetadata` for the notification and lock screen. What the
 * queue does **not** carry is the [Track] object the UI needs: shuffle reorders the
 * timeline, and `currentMediaItemIndex` is a position in shuffled order, not an
 * index into the list the library handed over. Resolving the playing track (and its
 * neighbours) by `mediaId` through this map is the only correct lookup.
 *
 * The session also reads it for items it did not build: a library browser starts its
 * own queue, and the system can resume one after process death. Those items enter
 * through `onAddMediaItems`, which seeds this map so the in-app player screen can
 * show the same title, artwork and neighbours.
 *
 * ## Lifecycle
 *
 * Replaced wholesale on every [PlayerController.playQueue] and never cleared by
 * `PlayerController.onUiStopped()`: the controller and its listener live for the
 * process, and a paused queue can outlive the UI. It is therefore bounded by "the
 * tracks of the current queue", not by process lifetime.
 *
 * ## Same-process assumption
 *
 * This works only because `PlaybackService` runs in the application process: both
 * sides reach the same [com.milan.music.di.AppContainer] and therefore the same map.
 * Declaring the service with `android:process` would give each side its own instance —
 * the controller would fill one, the session would read the other, and every item
 * would play with no title, artist or artwork and no error anywhere. If the service
 * ever moves out of process, this has to become an explicit IPC contract.
 */
class PlaybackTrackIndex {

    private val byId = ConcurrentHashMap<String, Track>()

    /** Replaces the whole index. Called before the session is given the new queue. */
    fun replace(tracks: List<Track>) {
        byId.clear()
        tracks.forEach { byId[it.id.toString()] = it }
    }

    /**
     * Adds one track without disturbing the rest of the index.
     *
     * Used when playback was started outside the app (a library browser, or the
     * system resuming a queue after process death): the controller never saw a
     * `playQueue` call, so it has no list of its own, but the session can still hand
     * it the identity behind each `mediaId`.
     */
    fun put(track: Track) {
        byId[track.id.toString()] = track
    }

    /** The track for a `mediaId`, or null when the queue no longer contains it. */
    fun get(mediaId: String?): Track? = mediaId?.let(byId::get)
}
