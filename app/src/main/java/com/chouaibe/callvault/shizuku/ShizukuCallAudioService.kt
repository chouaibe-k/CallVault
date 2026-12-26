package com.chouaibe.callvault.shizuku

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.annotation.Keep
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Privileged Shizuku UserService running inside `app_process` as UID 2000 (`com.android.shell`).
 * Because `com.android.shell` holds Android's `CAPTURE_AUDIO_OUTPUT` permission, opening
 * `AudioSource.VOICE_CALL` taps the cellular modem's digital uplink + downlink voice mix directly:
 * - Both caller & callee are crystal clear at equal studio volume (even on Bluetooth!).
 * - Zero handset mic / VOICE_RECOGNITION DSP contention, so Speaker ON -> OFF NEVER mutes!
 */
@Keep
class ShizukuCallAudioService : IShizukuCallAudioService.Stub {

    private val baseContext: Context?

    @Keep
    constructor() {
        this.baseContext = null
    }

    @Keep
    constructor(context: Context) {
        this.baseContext = context
    }

    private val running = AtomicBoolean(false)

    @Volatile
    private var activeRecord: AudioRecord? = null

    @Volatile
    private var streamThread: Thread? = null

    @Volatile
    private var activePipeOut: FileOutputStream? = null

    override fun getUid(): Int = Process.myUid()

    @SuppressLint("MissingPermission")
    override fun startVoiceCallCapture(
        writePipe: ParcelFileDescriptor?,
        preferredSampleRateHz: Int
    ): String {
        if (writePipe == null) return "ERR:null_pipe"

        stopCapture()

        val identityToken = Binder.clearCallingIdentity()
        try {
            val shellCtx = resolveShellAttributionContext()
                ?: return "ERR:no_shell_context(uid=${Process.myUid()})"

            val mainLooper = Looper.getMainLooper()
                ?: return "ERR:no_main_looper"

            val probeList = buildList {
                add(MediaRecorder.AudioSource.VOICE_CALL to preferredSampleRateHz.coerceIn(8000, 48000))
                if (preferredSampleRateHz != 16000) {
                    add(MediaRecorder.AudioSource.VOICE_CALL to 16000)
                }
                if (preferredSampleRateHz != 48000) {
                    add(MediaRecorder.AudioSource.VOICE_CALL to 48000)
                }
                add(MediaRecorder.AudioSource.VOICE_CALL to 8000)
                add(MediaRecorder.AudioSource.VOICE_DOWNLINK to 16000)
            }.distinct()

            val createdRef = AtomicReference<Triple<AudioRecord, Int, Int>?>(null)
            val errors = mutableListOf<String>()
            val latch = CountDownLatch(1)

            Handler(mainLooper).post {
                try {
                    for ((src, sr) in probeList) {
                        val res = tryOpenOnMainLooper(shellCtx, src, sr)
                        if (res.first != null) {
                            createdRef.set(Triple(res.first!!, src, sr))
                            break
                        } else {
                            errors.add("${sourceName(src)}@${sr}:${res.second}")
                        }
                    }
                } catch (t: Throwable) {
                    errors.add("main_exc:${t.javaClass.simpleName}:${t.message}")
                } finally {
                    latch.countDown()
                }
            }

            if (!latch.await(4, TimeUnit.SECONDS)) {
                runCatching { writePipe.close() }
                return "ERR:main_looper_timeout"
            }

            val opened = createdRef.get()
            if (opened == null) {
                runCatching { writePipe.close() }
                return "ERR:open_failed[${errors.joinToString("; ")}]"
            }

            val (rec, srcUsed, srUsed) = opened
            activeRecord = rec
            running.set(true)
            val outStream = ParcelFileDescriptor.AutoCloseOutputStream(writePipe)
            activePipeOut = outStream

            streamThread = thread(start = true, name = "CallVault-ShizukuPCM") {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val chunkBytes = ((srUsed / 25) * 2).coerceAtLeast(2048) // ~40ms 16-bit mono
                val buf = ByteArray(chunkBytes)
                try {
                    while (running.get()) {
                        val read = rec.read(buf, 0, buf.size)
                        if (read > 0) {
                            outStream.write(buf, 0, read)
                        } else if (read < 0) {
                            break
                        } else {
                            Thread.sleep(10L)
                        }
                    }
                } catch (_: Throwable) {
                    // Pipe closed by app when call ended
                } finally {
                    runCatching { outStream.flush() }
                    runCatching { outStream.close() }
                    releaseRecord(rec)
                }
            }

            return "OK:${sourceName(srcUsed)}:$srUsed"
        } catch (t: Throwable) {
            runCatching { writePipe.close() }
            return "ERR:${t.javaClass.simpleName}:${t.message}"
        } finally {
            Binder.restoreCallingIdentity(identityToken)
        }
    }

    override fun stopCapture() {
        running.set(false)
        val rec = activeRecord
        activeRecord = null
        releaseRecord(rec)
        runCatching { activePipeOut?.close() }
        activePipeOut = null
        runCatching { streamThread?.join(1500L) }
        streamThread = null
    }

    override fun destroy() {
        stopCapture()
        System.exit(0)
    }

    @SuppressLint("MissingPermission")
    private fun tryOpenOnMainLooper(
        shellCtx: Context,
        audioSource: Int,
        sampleRateHz: Int
    ): Pair<AudioRecord?, String> {
        val contextsToTry = buildList {
            add(shellCtx)
            if (shellCtx is ContextWrapper && shellCtx.baseContext != null) {
                add(shellCtx.baseContext)
            }
        }
        var lastErr = "uninit"
        for (ctx in contextsToTry) {
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)
                val bufSize = maxOf(minBuf * 4, sampleRateHz)

                val format = AudioFormat.Builder()
                    .setSampleRate(sampleRateHz)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()

                val builder = AudioRecord.Builder()
                    .setAudioSource(audioSource)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufSize)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    builder.setContext(ctx)
                }

                val rec = builder.build()
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { rec.release() }
                    lastErr = "uninit"
                    continue
                }
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { rec.release() }
                    lastErr = "not_recording"
                    continue
                }
                return rec to "ok"
            } catch (t: Throwable) {
                lastErr = "${t.javaClass.simpleName}:${t.message}"
            }
        }
        return null to lastErr
    }

    private fun releaseRecord(rec: AudioRecord?) {
        if (rec == null) return
        runCatching {
            if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                rec.stop()
            }
        }
        runCatching { rec.release() }
    }

    @SuppressLint("PrivateApi")
    private fun resolveShellAttributionContext(): Context? {
        val rawCtx = baseContext ?: runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val current = atClass.getMethod("currentActivityThread").invoke(null)
                ?: atClass.getMethod("systemMain").invoke(null)
            atClass.getMethod("getSystemContext").invoke(current) as? Context
        }.getOrNull() ?: return null

        // Try creating a real package context for com.android.shell first
        val pkgCtx = runCatching {
            rawCtx.createPackageContext("com.android.shell", 0)
        }.getOrNull() ?: rawCtx

        return ShellAttributionContext(pkgCtx)
    }

    private fun sourceName(src: Int): String = when (src) {
        MediaRecorder.AudioSource.VOICE_CALL -> "VOICE_CALL"
        MediaRecorder.AudioSource.VOICE_DOWNLINK -> "VOICE_DOWNLINK"
        MediaRecorder.AudioSource.VOICE_UPLINK -> "VOICE_UPLINK"
        else -> "SRC_$src"
    }

    /**
     * Context wrapper attributing AudioRecord to `com.android.shell` (UID 2000),
     * matching the real shell process UID so AudioFlinger grants CAPTURE_AUDIO_OUTPUT.
     */
    private class ShellAttributionContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = "com.android.shell"

        override fun getOpPackageName(): String = "com.android.shell"

        override fun getApplicationContext(): Context = this

        override fun getAttributionSource(): AttributionSource {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AttributionSource.Builder(Process.myUid())
                    .setPackageName("com.android.shell")
                    .build()
            } else {
                super.getAttributionSource()
            }
        }

        override fun createAttributionContext(attributionTag: String?): Context = this
    }
}
