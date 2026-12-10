package com.gamelingo.mobile.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Captures what other apps play (games, media) through the screen-capture
 * MediaProjection. Android only delivers audio from apps that allow capture
 * and use USAGE_GAME, USAGE_MEDIA or USAGE_UNKNOWN; anything else is silent
 * here. Needs the RECORD_AUDIO permission and Android 10+.
 * Frames are 16 kHz mono PCM16, [FRAME_SAMPLES] samples (30 ms) each.
 *
 * Lifecycle: the reader coroutine owns the [AudioRecord] and releases it in
 * its finally block. [stop] cancels the job, stops the record (which unblocks
 * a pending read) and then waits for the reader thread to actually exit, so
 * no read can race the release or a later [start]. When [stop] is called from
 * the reader thread itself (e.g. from an onFrame callback) it only signals
 * the stop and returns: waiting there would deadlock, and the reader's
 * finally still performs the release as the loop unwinds.
 */
class PlaybackAudioCapture(private val projection: MediaProjection) {

    private val lock = Any()
    private var record: AudioRecord? = null
    private var job: Job? = null
    private var readerThread: Thread? = null
    private var readerDone: CountDownLatch? = null
    @Volatile private var stopping = false

    @SuppressLint("MissingPermission") // The caller checks RECORD_AUDIO before start().
    fun start(scope: CoroutineScope, onFrame: (ShortArray, Long) -> Unit, onFailure: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) { onFailure("android_10_required"); return }
        synchronized(lock) { if (job?.isActive == true) return }
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuffer, FRAME_SAMPLES * 2 * 8))
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "audio capture could not be created", e)
            onFailure("capture_create_failed"); return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); onFailure("capture_not_initialized"); return }
        val done = CountDownLatch(1)
        synchronized(lock) {
            if (job?.isActive == true) {
                rec.release()
                return
            }
            stopping = false
            record = rec
            readerDone = done
            job = scope.launch(Dispatchers.IO) {
                synchronized(lock) { readerThread = Thread.currentThread() }
                try {
                    rec.startRecording()
                    val clockStart = System.currentTimeMillis()
                    var frames = 0L
                    val buf = ShortArray(FRAME_SAMPLES)
                    while (isActive && !stopping) {
                        var got = 0
                        while (got < FRAME_SAMPLES && isActive && !stopping) {
                            val n = rec.read(buf, got, FRAME_SAMPLES - got)
                            if (n < 0) {
                                if (!stopping && isActive) onFailure("read_error_$n")
                                return@launch
                            }
                            got += n
                        }
                        if (got == FRAME_SAMPLES && !stopping) {
                            onFrame(buf.copyOf(), clockStart + frames * FRAME_MILLIS)
                            frames++
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    if (!stopping) {
                        Log.w(TAG, "audio capture loop failed", e)
                        onFailure("capture_loop_failed")
                    }
                } finally {
                    // The reader owns the record: stop+release here, after the
                    // last read has returned, never from another thread.
                    runCatching { rec.stop() }
                    runCatching { rec.release() }
                    synchronized(lock) {
                        if (record === rec) {
                            record = null
                            job = null
                            readerThread = null
                            readerDone = null
                        }
                    }
                    done.countDown()
                }
            }
        }
    }

    private data class StopSnapshot(
        val job: Job?,
        val record: AudioRecord?,
        val done: CountDownLatch?,
        val reader: Thread?,
    )

    fun stop() {
        val snapshot = synchronized(lock) {
            stopping = true
            StopSnapshot(job, record, readerDone, readerThread)
        }
        val activeJob = snapshot.job
        val activeRecord = snapshot.record
        val activeDone = snapshot.done
        val activeReader = snapshot.reader
        activeJob?.cancel()
        // Stopping the record unblocks a pending read so the reader can exit;
        // the release itself happens in the reader's finally.
        activeRecord?.let { runCatching { it.stop() } }
        if (activeDone == null) return
        if (!shouldAwaitReader(Thread.currentThread(), activeReader)) {
            // Called from the reader thread itself: never wait on ourselves.
            // The loop observes stopping/cancellation and
            // the finally block releases the record as it unwinds.
            return
        }
        // Wait for the reader to actually exit, but bounded: a wedged native
        // read must not hang the caller (possibly the main thread) forever.
        val exited = runCatching {
            activeDone.await(STOP_WAIT_MILLIS, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!exited) {
            Log.w(TAG, "audio capture reader did not exit within ${STOP_WAIT_MILLIS}ms")
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_MILLIS = 30
        const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MILLIS / 1000
        private const val TAG = "PlaybackAudioCapture"
        private const val STOP_WAIT_MILLIS = 2_000L

        /**
         * Pure stop-wait decision: await the reader only from a different,
         * known thread. A null reader (not yet registered) is still awaited
         * via the latch, which the reader counts down in its finally.
         */
        internal fun shouldAwaitReader(current: Thread, reader: Thread?): Boolean =
            reader == null || reader !== current
    }
}
