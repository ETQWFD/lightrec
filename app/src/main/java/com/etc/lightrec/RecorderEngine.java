package com.etc.lightrec;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * 轻量录屏引擎。
 *
 * 视频：MediaProjection -> VirtualDisplay -> MediaCodec(H.264 硬件编码 Surface) -> MediaMuxer
 * 音频：AudioPlaybackCapture（手机内部声音）+ AudioRecord（麦克风）-> 内存混音 -> MediaCodec(AAC)
 *
 * 全程只走硬件编码器与一个 20ms 的混音线程，不做逐帧截图、不缓存整段视频，
 * 所以内存占用稳定在 30MB 左右，长时间录制也不会越来越卡。
 */
public class RecorderEngine {

    private static final String TAG = "LightRec";
    private static final String MIME_VIDEO = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final String MIME_AUDIO = MediaFormat.MIMETYPE_AUDIO_AAC;

    private static final int SAMPLE_RATE = 48000;
    private static final int OUT_CHANNELS = 2;
    private static final int AAC_FRAME = 1024;

    public interface Callback {
        void onError(String message);
    }

    private final Context appCtx;
    private final RecConfig cfg;
    private final Callback callback;

    private MediaProjection projection;
    private VirtualDisplay display;
    private Surface inputSurface;
    private MediaCodec videoCodec;
    private MediaCodec audioCodec;
    private MediaMuxer muxer;

    private final Object muxLock = new Object();
    private MediaFormat videoFormat;
    private MediaFormat audioFormat;
    private boolean muxStarted;
    private int videoTrack = -1;
    private int audioTrack = -1;

    private volatile boolean running;
    private volatile boolean paused;
    private volatile boolean micEnabled;
    private boolean audioReady;
    private boolean surfaceDetached;

    private long startUs;
    private volatile long pausedUs;
    private long pauseStartUs;

    private Thread videoThread;
    private Thread audioThread;
    private Thread mixThread;
    private Thread micThread;
    private Thread playbackThread;

    private AudioRecord micRecord;
    private AudioRecord playbackRecord;
    private RingBuffer micBuffer;
    private RingBuffer playbackBuffer;

    private long framesQueued;
    private long lastVideoPts = -1;
    private long lastAudioPts = -1;
    private volatile boolean videoEos;
    private volatile boolean audioEos;
    private volatile boolean wroteSample;

    public RecorderEngine(Context ctx, RecConfig cfg, Callback cb) {
        this.appCtx = ctx.getApplicationContext();
        this.cfg = cfg;
        this.callback = cb;
        this.micEnabled = cfg.micEnabled;
    }

    // ---------------------------------------------------------------- 启动

    public void start(MediaProjection mp, FileDescriptor fd) throws Exception {
        projection = mp;
        startUs = SystemClock.elapsedRealtimeNanos() / 1000L;
        running = true;
        videoEos = false;
        audioEos = false;

        muxer = new MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        prepareVideo();
        audioReady = prepareAudio();

        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                Log.w(TAG, "MediaProjection stopped by system");
                if (running && callback != null) {
                    callback.onError("录屏被系统中断");
                }
            }
        }, new Handler(Looper.getMainLooper()));

        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR;
        display = projection.createVirtualDisplay("LightRec", cfg.width, cfg.height, cfg.dpi,
                flags, inputSurface, null, null);
        if (display == null) {
            throw new IllegalStateException("无法创建虚拟屏幕");
        }

        if (audioReady) {
            startPlaybackCapture();
        }
        startMicIfNeeded();

        startVideoDrain();
        if (audioReady) {
            startAudioDrain();
            startMixer();
        }
    }

    private void prepareVideo() throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat(MIME_VIDEO, cfg.width, cfg.height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, cfg.videoBitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);

        videoCodec = MediaCodec.createEncoderByType(MIME_VIDEO);
        videoCodec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        inputSurface = videoCodec.createInputSurface();
        videoCodec.start();
    }

    private boolean prepareAudio() {
        try {
            MediaFormat f = MediaFormat.createAudioFormat(MIME_AUDIO, SAMPLE_RATE, OUT_CHANNELS);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, cfg.audioBitrate);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            audioCodec = MediaCodec.createEncoderByType(MIME_AUDIO);
            audioCodec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            audioCodec.start();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "audio encoder unavailable", t);
            releaseQuietly(audioCodec);
            audioCodec = null;
            return false;
        }
    }

    /** 手机内部声音（Android 10 及以上）。 */
    private void startPlaybackCapture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return;
        }
        try {
            AudioPlaybackCaptureConfiguration apc =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build();

            AudioRecord record = null;
            try {
                record = buildPlaybackRecord(apc, AudioFormat.CHANNEL_IN_STEREO);
            } catch (Throwable t) {
                record = null;
            }
            if (record == null) {
                record = buildPlaybackRecord(apc, AudioFormat.CHANNEL_IN_MONO);
            }
            if (record == null) {
                return;
            }
            playbackRecord = record;
            playbackBuffer = new RingBuffer(SAMPLE_RATE * OUT_CHANNELS * 2);
            playbackRecord.startRecording();
            final AudioRecord r = playbackRecord;
            playbackThread = new Thread(() -> pump(r, playbackBuffer, true), "lr-pb");
            playbackThread.setPriority(Thread.MAX_PRIORITY);
            playbackThread.start();
        } catch (Throwable t) {
            Log.w(TAG, "playback capture failed", t);
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private AudioRecord buildPlaybackRecord(AudioPlaybackCaptureConfiguration apc, int channelMask) {
        try {
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelMask,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = SAMPLE_RATE / 5 * 2;
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(channelMask)
                    .build();
            AudioRecord r = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(minBuf * 2, 16384))
                    .setAudioPlaybackCaptureConfig(apc)
                    .build();
            if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                r.release();
                return null;
            }
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    @SuppressLint("MissingPermission")
    private void startMicIfNeeded() {
        if (!micEnabled) return;
        try {
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = 8192;
            AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf * 2, 8192));
            if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                r.release();
                return;
            }
            micRecord = r;
            micBuffer = new RingBuffer(SAMPLE_RATE * 2);
            r.startRecording();
            final AudioRecord rec = r;
            micThread = new Thread(() -> pump(rec, micBuffer, false), "lr-mic");
            micThread.setPriority(Thread.MAX_PRIORITY);
            micThread.start();
        } catch (Throwable t) {
            Log.w(TAG, "mic failed", t);
        }
    }

    /** 采集线程：阻塞读 -> 环形缓冲。 */
    private void pump(AudioRecord record, RingBuffer ring, boolean stereo) {
        int chunk = 2048 * (stereo ? 2 : 1);
        short[] buf = new short[chunk];
        while (running) {
            int n;
            try {
                n = record.read(buf, 0, chunk);
            } catch (Throwable t) {
                break;
            }
            if (n > 0) {
                ring.write(buf, n);
            } else if (n < 0) {
                break;
            }
        }
    }

    // ---------------------------------------------------------------- 线程

    private void startVideoDrain() {
        videoThread = new Thread(this::drainVideo, "lr-video");
        videoThread.setPriority(Thread.MAX_PRIORITY);
        videoThread.start();
    }

    private void startAudioDrain() {
        audioThread = new Thread(this::drainAudio, "lr-audio");
        audioThread.start();
    }

    private void startMixer() {
        mixThread = new Thread(this::mixLoop, "lr-mix");
        mixThread.start();
    }

    private void drainVideo() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int index;
            try {
                index = videoCodec.dequeueOutputBuffer(info, 10000);
            } catch (Throwable t) {
                break;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                videoFormat = videoCodec.getOutputFormat();
                tryStartMuxer(false);
            } else if (index >= 0) {
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    info.size = 0;
                }
                if (info.size > 0) {
                    tryStartMuxer(true);
                    if (muxStarted && videoTrack >= 0) {
                        long pts = info.presentationTimeUs - startUs - pausedUs;
                        if (pts < 0) pts = 0;
                        if (pts <= lastVideoPts) pts = lastVideoPts + 1;
                        info.presentationTimeUs = pts;
                        lastVideoPts = pts;
                        wroteSample = true;
                        try {
                            ByteBuffer buf = videoCodec.getOutputBuffer(index);
                            if (buf != null) {
                                buf.position(info.offset);
                                buf.limit(info.offset + info.size);
                                synchronized (muxLock) {
                                    muxer.writeSampleData(videoTrack, buf, info);
                                }
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "video write failed", t);
                        }
                    }
                }
                try {
                    videoCodec.releaseOutputBuffer(index, false);
                } catch (Throwable ignored) {
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    videoEos = true;
                    break;
                }
            }
        }
    }

    private void drainAudio() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int index;
            try {
                index = audioCodec.dequeueOutputBuffer(info, 15000);
            } catch (Throwable t) {
                break;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                audioFormat = audioCodec.getOutputFormat();
                tryStartMuxer(false);
            } else if (index >= 0) {
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    info.size = 0;
                }
                if (info.size > 0 && muxStarted && audioTrack >= 0) {
                    long pts = info.presentationTimeUs;
                    if (pts <= lastAudioPts) pts = lastAudioPts + 1;
                    info.presentationTimeUs = pts;
                    lastAudioPts = pts;
                    try {
                        ByteBuffer buf = audioCodec.getOutputBuffer(index);
                        if (buf != null) {
                            buf.position(info.offset);
                            buf.limit(info.offset + info.size);
                            synchronized (muxLock) {
                                muxer.writeSampleData(audioTrack, buf, info);
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "audio write failed", t);
                    }
                }
                try {
                    audioCodec.releaseOutputBuffer(index, false);
                } catch (Throwable ignored) {
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    audioEos = true;
                    break;
                }
            }
        }
    }

    private void mixLoop() {
        short[] mixed = new short[AAC_FRAME * OUT_CHANNELS];
        short[] pbTmp = new short[AAC_FRAME * OUT_CHANNELS];
        short[] micTmp = new short[AAC_FRAME];

        while (running) {
            if (paused) {
                sleepQuietly(10);
                continue;
            }
            long want = clockUs() * SAMPLE_RATE / 1_000_000L;
            if (want > framesQueued + SAMPLE_RATE * 2L) {
                // 息屏/卡顿导致严重落后时直接跳帧，避免瞬间生成大量静音
                framesQueued = want;
            }
            if (framesQueued + AAC_FRAME > want) {
                sleepQuietly(4);
                continue;
            }
            Arrays.fill(mixed, (short) 0);
            int stereoCount = 0;
            if (playbackBuffer != null) {
                stereoCount = playbackBuffer.read(pbTmp, pbTmp.length);
                if (stereoCount > 0) {
                    System.arraycopy(pbTmp, 0, mixed, 0, stereoCount);
                }
            }
            if (micEnabled && micBuffer != null) {
                int mono = micBuffer.read(micTmp, micTmp.length);
                for (int i = 0; i < mono; i++) {
                    int v = mixed[i * 2] + micTmp[i];
                    if (v > 32767) v = 32767;
                    if (v < -32768) v = -32768;
                    mixed[i * 2] = (short) v;
                    mixed[i * 2 + 1] = (short) v;
                }
            }
            long pts = framesQueued * 1_000_000L / SAMPLE_RATE;
            if (!queueAudio(mixed, pts)) {
                // 编码器暂时没有空 buffer，丢掉这一帧但保留时间轴
            }
            framesQueued += AAC_FRAME;
        }
    }

    private boolean queueAudio(short[] pcm, long ptsUs) {
        if (audioCodec == null) return false;
        try {
            int index = audioCodec.dequeueInputBuffer(10000);
            if (index < 0) return false;
            ByteBuffer buf = audioCodec.getInputBuffer(index);
            if (buf == null) return false;
            buf.clear();
            buf.order(java.nio.ByteOrder.nativeOrder());
            buf.asShortBuffer().put(pcm);
            audioCodec.queueInputBuffer(index, 0, pcm.length * 2, ptsUs, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------------------------------------------------------- 复用器

    private void tryStartMuxer(boolean force) {
        synchronized (muxLock) {
            if (muxStarted || muxer == null) return;
            if (videoFormat == null) return;
            if (audioReady && audioFormat == null && !force) return;
            if (force && audioReady && audioFormat == null && clockUs() < 3_000_000L) return;

            try {
                videoTrack = muxer.addTrack(videoFormat);
                if (audioFormat != null) {
                    audioTrack = muxer.addTrack(audioFormat);
                }
                muxer.start();
                muxStarted = true;
            } catch (Throwable t) {
                Log.e(TAG, "muxer start failed", t);
                if (callback != null) callback.onError("封装失败：" + t.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- 控制

    public void pause() {
        if (!running || paused) return;
        paused = true;
        pauseStartUs = SystemClock.elapsedRealtimeNanos() / 1000L;
        try {
            if (display != null) {
                display.setSurface(null);
                surfaceDetached = true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "detach surface failed", t);
        }
        RecState.setPaused(true);
    }

    public void resume() {
        if (!running || !paused) return;
        if (pauseStartUs > 0) {
            pausedUs += SystemClock.elapsedRealtimeNanos() / 1000L - pauseStartUs;
            pauseStartUs = 0;
        }
        paused = false;
        try {
            if (display != null && surfaceDetached) {
                display.setSurface(inputSurface);
                surfaceDetached = false;
            }
        } catch (Throwable t) {
            Log.w(TAG, "attach surface failed", t);
        }
        RecState.setPaused(false);
    }

    public void setMicEnabled(boolean on) {
        if (micEnabled == on) return;
        micEnabled = on;
        RecState.setMic(on);
        if (on) {
            startMicIfNeeded();
        } else {
            stopMic();
        }
    }

    public boolean isMicEnabled() {
        return micEnabled;
    }

    private void stopMic() {
        AudioRecord r = micRecord;
        micRecord = null;
        Thread t = micThread;
        micThread = null;
        if (r != null) {
            try {
                r.stop();
            } catch (Throwable ignored) {
            }
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
        if (t != null) {
            try {
                t.join(300);
            } catch (InterruptedException ignored) {
            }
        }
        if (micBuffer != null) micBuffer.clear();
    }

    private long clockUs() {
        long now = SystemClock.elapsedRealtimeNanos() / 1000L;
        long p = pausedUs;
        if (paused && pauseStartUs > 0) {
            p += now - pauseStartUs;
        }
        return Math.max(0, now - startUs - p);
    }

    public boolean hasData() {
        return muxStarted && wroteSample;
    }

    public void stop() {
        running = false;
        stopMic();
        stopPlayback();
        if (mixThread != null) {
            joinQuietly(mixThread, 500);
            mixThread = null;
        }
        if (paused && display != null && surfaceDetached) {
            try {
                display.setSurface(inputSurface);
                surfaceDetached = false;
            } catch (Throwable ignored) {
            }
        }
        if (videoCodec != null) {
            try {
                videoCodec.signalEndOfInputStream();
            } catch (Throwable ignored) {
            }
        }
        if (videoThread != null) {
            joinQuietly(videoThread, 2500);
            videoThread = null;
        }
        if (audioCodec != null) {
            try {
                int index = audioCodec.dequeueInputBuffer(60000);
                if (index >= 0) {
                    audioCodec.queueInputBuffer(index, 0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
            } catch (Throwable ignored) {
            }
        }
        if (audioThread != null) {
            joinQuietly(audioThread, 2500);
            audioThread = null;
        }
        releaseAll();
    }

    private void stopPlayback() {
        AudioRecord r = playbackRecord;
        playbackRecord = null;
        Thread t = playbackThread;
        playbackThread = null;
        if (r != null) {
            try {
                r.stop();
            } catch (Throwable ignored) {
            }
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
        if (t != null) {
            joinQuietly(t, 300);
        }
    }

    private void releaseAll() {
        if (display != null) {
            try {
                display.release();
            } catch (Throwable ignored) {
            }
            display = null;
        }
        if (muxer != null) {
            try {
                if (muxStarted) muxer.stop();
            } catch (Throwable ignored) {
            }
            try {
                muxer.release();
            } catch (Throwable ignored) {
            }
            muxer = null;
        }
        releaseQuietly(videoCodec);
        videoCodec = null;
        releaseQuietly(audioCodec);
        audioCodec = null;
        if (inputSurface != null) {
            try {
                inputSurface.release();
            } catch (Throwable ignored) {
            }
            inputSurface = null;
        }
        if (projection != null) {
            try {
                projection.stop();
            } catch (Throwable ignored) {
            }
            projection = null;
        }
    }

    private static void releaseQuietly(MediaCodec codec) {
        if (codec == null) return;
        try {
            codec.stop();
        } catch (Throwable ignored) {
        }
        try {
            codec.release();
        } catch (Throwable ignored) {
        }
    }

    private static void joinQuietly(Thread t, long ms) {
        try {
            t.join(ms);
        } catch (Throwable ignored) {
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /** 简易环形缓冲：生产/消费两侧都是同一个 16bit PCM 采样流。 */
    private static final class RingBuffer {
        private final short[] data;
        private int head;
        private int size;

        RingBuffer(int capacity) {
            data = new short[Math.max(capacity, 4096)];
        }

        synchronized void write(short[] src, int count) {
            if (count >= data.length) {
                System.arraycopy(src, count - data.length, data, 0, data.length);
                head = 0;
                size = data.length;
                return;
            }
            int overflow = size + count - data.length;
            if (overflow > 0) {
                head = (head + overflow) % data.length;
                size -= overflow;
            }
            int tail = (head + size) % data.length;
            int first = Math.min(count, data.length - tail);
            System.arraycopy(src, 0, data, tail, first);
            if (first < count) {
                System.arraycopy(src, first, data, 0, count - first);
            }
            size += count;
        }

        synchronized int read(short[] dst, int max) {
            int n = Math.min(max, size);
            if (n <= 0) return 0;
            int first = Math.min(n, data.length - head);
            System.arraycopy(data, head, dst, 0, first);
            if (first < n) {
                System.arraycopy(data, 0, dst, first, n - first);
            }
            head = (head + n) % data.length;
            size -= n;
            return n;
        }

        synchronized void clear() {
            head = 0;
            size = 0;
        }
    }
}
