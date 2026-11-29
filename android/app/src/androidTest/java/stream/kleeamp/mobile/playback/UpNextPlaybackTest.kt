package stream.kleeamp.mobile.playback

import android.content.ComponentName
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.MoreExecutors
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import stream.kleeamp.mobile.KleeampApp
import stream.kleeamp.mobile.MainActivity
import stream.kleeamp.mobile.model.Station
import stream.kleeamp.mobile.model.StationSource
import stream.kleeamp.mobile.widget.WidgetControl

/** Real Media3 playback with local silent WAV fixtures; no remote audio dependency. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class UpNextPlaybackTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val connection get() = (context.applicationContext as KleeampApp).player
    private lateinit var activity: ActivityScenario<MainActivity>
    private var controller: MediaController? = null
    private val files = mutableListOf<File>()

    private fun onMain(action: () -> Unit) =
        InstrumentationRegistry.getInstrumentation().runOnMainSync(action)

    private fun awaitCondition(label: String = "condition", condition: () -> Boolean) = runBlocking {
        try {
            withTimeout(20_000) {
                while (!withContext(Dispatchers.Main) { condition() }) delay(20)
            }
        } catch (error: TimeoutCancellationException) {
            val detail = withContext(Dispatchers.Main) {
                "bus=${PlaybackBus.station.value?.name}, index=${connection.upNextIndex.value}, " +
                    "upNext=${connection.currentUpNext.size}, media=${controller?.currentMediaItem?.mediaMetadata?.title}, " +
                    "state=${controller?.playbackState}, playing=${controller?.isPlaying}, " +
                    "position=${controller?.currentPosition}, duration=${controller?.duration}, " +
                    "suppression=${controller?.playbackSuppressionReason}, error=${controller?.playerError}"
            }
            throw AssertionError("Waiting for $label: $detail", error)
        }
    }

    @Before fun setUp() {
        activity = ActivityScenario.launch(MainActivity::class.java)
        onMain {
            val future = MediaController.Builder(context,
                SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
            future.addListener({ controller = future.get() }, MoreExecutors.directExecutor())
        }
        awaitCondition { controller != null }
        var ready = false
        onMain { connection.doWhenReady { ready = true } }
        awaitCondition { ready }
        onMain {
            controller!!.pause()
            controller!!.volume = 0f
            controller!!.repeatMode = Player.REPEAT_MODE_OFF
            if (connection.shuffle.value) connection.toggleShuffle()
        }
    }

    @After fun tearDown() {
        onMain {
            controller?.stop()
            controller?.clearMediaItems()
            controller?.release()
            controller = null
            connection.release()
        }
        if (::activity.isInitialized) activity.close()
        files.forEach(File::delete)
    }

    private fun track(name: String, kind: StationSource = StationSource.Local): Station {
        val id = UUID.randomUUID().toString()
        val samples = 16_000 * 30
        val bytes = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(samples * 2)
        val file = File(context.cacheDir, "upnext-$id.wav").also { it.writeBytes(bytes.array()); files += it }
        return Station(id, name, file.toURI().toString(), kind, durationMs = 30_000)
    }

    private fun awaitPlaying(station: Station) = awaitCondition("playing ${station.name}") {
        controller?.currentMediaItem?.mediaId == station.id &&
            controller?.playbackState == Player.STATE_READY &&
            PlaybackBus.station.value?.id == station.id
    }

    private fun finishCurrent(expected: Station) {
        onMain {
            val player = controller!!
            player.seekTo(player.duration - 50)
            player.play()
        }
        awaitPlaying(expected)
    }

    /**
     * The cold-start queue is restored from DataStore, so the position must
     * follow playback, not the last explicit tap. Polls until the persisted
     * queue's remembered entry is [expected], as a restart would read it.
     */
    private fun awaitPersistedCurrent(expected: Station) {
        val prefs = (context.applicationContext as KleeampApp).prefs
        runBlocking {
            try {
                withTimeout(20_000) {
                    while (true) {
                        val stored = prefs.queue.first()
                        val index = prefs.queueIndex.first()
                        if (stored.getOrNull(index)?.id == expected.id) return@withTimeout
                        delay(50)
                    }
                }
            } catch (error: TimeoutCancellationException) {
                val stored = prefs.queue.first()
                val index = prefs.queueIndex.first()
                val remembered = stored.getOrNull(index)
                throw AssertionError(
                    "Expected ${expected.name} to persist; remembered " +
                        "${remembered?.name} at $index of ${stored.size}",
                    error,
                )
            }
        }
    }

    @Test fun automaticAdvanceFollowsArrangedUpNextOrder() {
        val tracks = listOf("A", "B", "C", "D", "E").map { track(it) }
        onMain { connection.play(tracks[0], tracks) }
        awaitPlaying(tracks[0])
        onMain { connection.reorderUpNext(3, 1) }
        awaitCondition { controller?.getMediaItemAt(1)?.mediaId == tracks[3].id }
        for (i in listOf(3, 1, 2, 4)) finishCurrent(tracks[i])
        onMain {
            assertEquals(connection.currentUpNext.lastIndex, connection.upNextIndex.value)
            controller!!.seekTo(controller!!.duration - 50)
        }
        awaitCondition { controller?.playbackState == Player.STATE_ENDED }
        onMain { assertEquals(tracks[4], PlaybackBus.station.value) }
    }

    @Test fun autoAdvancePersistsTheQueuePositionForAColdStart() {
        val tracks = listOf("A", "B", "C").map { track(it) }
        onMain { connection.play(tracks[0], tracks) }
        awaitPlaying(tracks[0])
        finishCurrent(tracks[1])
        awaitPersistedCurrent(tracks[1])
    }

    @Test fun shuffleTogglePersistsTheShuffledOrder() {
        val tracks = listOf("A", "B", "C", "D", "E", "F", "G", "H").map { track(it) }
        onMain { connection.play(tracks[0], tracks) }
        awaitPlaying(tracks[0])
        onMain { connection.toggleShuffle() }
        val shuffled = connection.currentUpNext.map { it.id }
        val prefs = (context.applicationContext as KleeampApp).prefs
        runBlocking {
            try {
                withTimeout(20_000) {
                    while (true) {
                        if (prefs.queue.first().map { it.id } == shuffled) return@withTimeout
                        delay(50)
                    }
                }
            } catch (error: TimeoutCancellationException) {
                throw AssertionError("Shuffled queue order never reached DataStore", error)
            }
        }
    }

    @Test fun playingAnotherSongRebuildsUpNextFromTheListOrder() {
        val tracks = listOf("A", "B", "C", "D", "E").map { track(it) }
        onMain { connection.play(tracks[0], tracks) }
        awaitPlaying(tracks[0])
        onMain { connection.reorderUpNext(3, 1) }
        awaitCondition { controller?.getMediaItemAt(1)?.mediaId == tracks[3].id }
        onMain { connection.play(tracks[2], tracks) }
        awaitPlaying(tracks[2])
        finishCurrent(tracks[3])
        finishCurrent(tracks[4])
        onMain { controller!!.seekTo(controller!!.duration - 50) }
        awaitCondition { controller?.playbackState == Player.STATE_ENDED }
        onMain { assertEquals(tracks[4], PlaybackBus.station.value) }
    }

    @Test fun longListWindowExtensionKeepsTheAudibleTrackAndPosition() {
        val audio = track("Fixture")
        val tracks = List(90) { audio.copy(id = "${audio.id}-$it", name = "Track $it") }
        onMain { connection.play(tracks[0], tracks) }
        awaitPlaying(tracks[0])
        onMain { connection.playUpNextEntry(58) }
        awaitPlaying(tracks[58])
        onMain { controller!!.seekTo(5_000) }
        awaitCondition("window at Track 58") { connection.currentUpNext.firstOrNull()?.id == tracks[58].id }
        awaitCondition("seek to 5 seconds") { (controller?.currentPosition ?: 0) >= 5_000 }
        onMain {
            assertEquals(tracks[58].id, controller!!.currentMediaItem?.mediaId)
            assertTrue(controller!!.currentPosition >= 5_000)
        }
        finishCurrent(tracks[59])
    }

    @Test fun rapidSameListTapsFollowTheLastTappedSong() {
        val tracks = listOf("A", "B", "C", "D").map { track(it) }
        onMain { connection.play(tracks[0], tracks) }
        awaitPlaying(tracks[0])
        onMain {
            connection.reorderUpNext(3, 1)
            connection.play(tracks[1], tracks)
            connection.play(tracks[2], tracks)
        }
        awaitPlaying(tracks[2])
        runBlocking { WidgetControl.step(context, 1) }
        awaitPlaying(tracks[3])
        onMain { assertEquals(tracks[3].id, connection.currentUpNext[connection.upNextIndex.value].id) }
    }

    @Test fun clearKeepsPlaybackPositionAndStopsAfterCurrentItem() {
        val tracks = listOf(track("A"), track("B"))
        onMain { connection.play(tracks[0], tracks) }
        awaitPlaying(tracks[0])
        onMain { controller!!.seekTo(5_000) }
        awaitCondition("seek reaches app controller") { connection.state.value.positionMs >= 5_000 }
        onMain { connection.clearUpNext() }
        awaitCondition { controller?.mediaItemCount == 1 }
        awaitPlaying(tracks[0])
        onMain {
            assertTrue(controller!!.currentPosition >= 5_000)
            assertEquals(tracks[0].id, controller!!.currentMediaItem?.mediaId)
            controller!!.seekTo(controller!!.duration - 50)
        }
        awaitCondition { controller?.playbackState == Player.STATE_ENDED }
        onMain { assertEquals(tracks[0], PlaybackBus.station.value) }
    }
}
