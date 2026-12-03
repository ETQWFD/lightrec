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
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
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
    private static final String MIME_HEVC = "video/hevc";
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

    private String activeMime = MIME_VIDEO;
    private long framesQueued;
    private long lastVideoPts = -1;
    private long accumPts = 0;
    private long cumRaw = 0;
    private long cumWall = 0;
    private volatile boolean videoReanchor = true;
    private long prevRawPts = -1;
    private long prevWallUs = 0;
    private double videoScale = 0;
    private int scaleSamples = 0;
    private long lastAudioPts = -1;
    private volatile boolean videoEos;
    private volatile boolean audioEos;
    private volatile boolean wroteSample;
    private volatile int maxPeak;
    /** 麦克风软件自动增益（0.5x~8x），把很小的外放声音救回来。 */
    private float micGain = 1f;
    /** 停止时是否保留 MediaProjection（下次免授权直接开录）。 */
    private boolean keepProjection;
    private MediaProjection.Callback projectionCb;
    private NoiseSuppressor nsRef;
    private AcousticEchoCanceler aecRef;
    private AutomaticGainControl agcRef;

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

        projectionCb = new MediaProjection.Callback() {
            @Override
            public void onStop() {
                Log.w(TAG, "MediaProjection stopped by system");
                if (running && callback != null) {
                    callback.onError("录屏被系统中断");
                }
            }
        };
        projection.registerCallback(projectionCb, new Handler(Looper.getMainLooper()));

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

    /** 逐级降级：分辨率/帧率过高导致硬件编码器不支持时自动回退，避免直接录不了。 */
    private void prepareVideo() throws Exception {
        int w = cfg.width;
        int h = cfg.height;
        int[][] candidates = {
                {w, h, cfg.fps},
                {w, h, 30},
                {align(w / 2), align(h / 2), cfg.fps},
                {align(w / 2), align(h / 2), 30},
                {align(w / 2), align(h / 2), 24}
        };
        // 自动档优先 H.265：同画质体积约小 35%，且码率低所以编码压力更小
        String[] mimes = Prefs.codec(appCtx) == 1
                ? new String[]{MIME_VIDEO}
                : new String[]{MIME_HEVC, MIME_VIDEO};
        Throwable last = null;
        for (String mime : mimes) {
            for (int[] c : candidates) {
                try {
                    prepareVideo(mime, c[0], c[1], c[2]);
                    activeMime = mime;
                    cfg.width = c[0];
                    cfg.height = c[1];
                    cfg.fps = c[2];
                    Log.i(TAG, "video " + mime + " " + c[0] + "x" + c[1] + "@" + c[2]);
                    return;
                } catch (Throwable t) {
                    last = t;
                    Log.w(TAG, mime + " " + c[0] + "x" + c[1] + "@" + c[2] + " failed", t);
                    releaseQuietly(videoCodec);
                    videoCodec = null;
                    if (inputSurface != null) {
                        try {
                            inputSurface.release();
                        } catch (Throwable ignored) {
                        }
                        inputSurface = null;
                    }
                }
            }
        }
        throw new IllegalStateException("无法初始化视频编码器", last);
    }

    private void prepareVideo(String mime, int width, int height, int fps) throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat(mime, width, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        int bitrate = cfg.videoBitrate;
        if (MIME_HEVC.equals(mime)) {
            // H.265 同画质只需约 62% 码率
            bitrate = Math.max(800_000, (int) (cfg.videoBitrate * 0.62f));
        }
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);

        videoCodec = createVideoEncoder(mime, !MIME_VIDEO.equals(mime));
        videoCodec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        inputSurface = videoCodec.createInputSurface();
        videoCodec.start();
    }

    /** 优先选硬件编码器；低端机若落到软编会严重掉帧。 */
    private MediaCodec createVideoEncoder(String mime, boolean requireHardware) throws java.io.IOException {
        String chosen = null;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info == null || !info.isEncoder()) continue;
                boolean hw = true;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    hw = info.isHardwareAccelerated();
                } else {
                    String n = info.getName().toLowerCase();
                    hw = !(n.startsWith("omx.google") || n.startsWith("c2.android"));
                }
                if (!hw) continue;
                for (String type : info.getSupportedTypes()) {
                    if (type.equalsIgnoreCase(mime)) {
                        chosen = info.getName();
                        break;
                    }
                }
                if (chosen != null) break;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (chosen != null) {
                Log.i(TAG, "video encoder: " + chosen);
                return MediaCodec.createByCodecName(chosen);
            }
        } catch (Throwable ignored) {
        }
        if (requireHardware) {
            // 没有硬件 H.265 就绝不退到软编，否则录起来会卡成幻灯片
            throw new java.io.IOException("no hardware encoder for " + mime);
        }
        return MediaCodec.createEncoderByType(mime);
    }

    private static int align(int v) {
        int a = (v / 16) * 16;
        return a < 16 ? 16 : a;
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
        if (!micEnabled || micRecord != null) return;
        // UNPROCESSED：完全不做降噪/AGC，最适合把外放的游戏声音录进来；
        // 不支持时退回 MIC，最后才是 VOICE_RECOGNITION。
        AudioRecord r = null;
        int[] sources = {
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.VOICE_RECOGNITION
        };
        for (int src : sources) {
            r = buildMic(src);
            if (r != null) {
                Log.i(TAG, "mic source " + src);
                break;
            }
        }
        if (r == null) {
            Log.w(TAG, "mic unavailable");
            if (callback != null) callback.onError("麦克风不可用，本次只录内部声音");
            return;
        }
        try {
            disableMicEffects(r);
            micRecord = r;
            micGain = 1f;
            if (micBuffer == null) micBuffer = new RingBuffer(SAMPLE_RATE * 2);
            r.startRecording();
            final AudioRecord rec = r;
            micThread = new Thread(() -> pump(rec, micBuffer, false), "lr-mic");
            micThread.setPriority(Thread.MAX_PRIORITY);
            micThread.start();
        } catch (Throwable t) {
            Log.w(TAG, "mic start failed", t);
            micRecord = null;
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 主动关掉系统自带的降噪/回音消除/自动增益：它们会把外放的音乐当成噪声压掉。 */
    private void disableMicEffects(AudioRecord r) {
        int session = r.getAudioSessionId();
        try {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor ns = NoiseSuppressor.create(session);
                if (ns != null) {
                    ns.setEnabled(false);
                    nsRef = ns;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler aec = AcousticEchoCanceler.create(session);
                if (aec != null) {
                    aec.setEnabled(false);
                    aecRef = aec;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl agc = AutomaticGainControl.create(session);
                if (agc != null) {
                    agc.setEnabled(false);
                    agcRef = agc;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressLint("MissingPermission")
    private AudioRecord buildMic(int source) {
        try {
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = 8192;
            AudioRecord r = new AudioRecord(source, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf * 2, 8192));
            if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                r.release();
                return null;
            }
            return r;
        } catch (Throwable t) {
            return null;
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
                        // 部分机型（如本机 Android 10）MediaCodec 输出的时间戳比真实时间小 1000 倍，
                        // 直接写进 MP4 会导致整段视频被压成 0.4 秒。这里用“真实到达时间/编码器时间”
                        // 的比值做自适应校正，正常机型比值≈1，不受影响。
                        long pts = nextVideoPts(info.presentationTimeUs, clockUs());
                        info.presentationTimeUs = pts;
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

    // ---- 视频时间轴校正 -------------------------------------------------

    /**
     * 部分机型（例如本机 Android 10）MediaCodec 输出的 presentationTimeUs 比真实时间小 1000 倍，
     * 直接写进 MP4 会把整段视频压成零点几秒。这里用「真实经过时间 / 编码器时间」的比值做自适应校正：
     * 正常机型比值≈1，结果与原行为一致；异常机型自动还原成真实时间轴。
     */
    private long nextVideoPts(long rawPts, long wallUs) {
        if (videoReanchor || prevRawPts < 0) {
            prevRawPts = rawPts;
            prevWallUs = wallUs;
            videoReanchor = false;
            return accumPts;
        }
        long dRaw = rawPts - prevRawPts;
        long dWall = wallUs - prevWallUs;
        prevRawPts = rawPts;
        prevWallUs = wallUs;

        if (dRaw <= 0 || dWall < 0) {
            accumPts += Math.max(1000, dWall);
            return accumPts;
        }

        cumRaw += dRaw;
        cumWall += dWall;

        // 至少攒够 0.7 秒真实时间再估比例，避开编码器启动瞬间的突发帧
        if (cumWall > 700_000L && cumRaw > 0) {
            double inst = (double) cumWall / (double) cumRaw;
            if (inst > 0.0002 && inst < 200000) {
                videoScale = videoScale <= 0 ? inst : videoScale * 0.85 + inst * 0.15;
            }
        }

        long delta = videoScale > 0 ? Math.round(dRaw * videoScale)
                : Math.max(1000, dWall);
        if (delta <= 0) delta = 1000;
        if (delta > 2_000_000L) delta = 2_000_000L;
        accumPts += delta;
        return accumPts;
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
            long due = clockUs() * SAMPLE_RATE / 1_000_000L;
            if (due > framesQueued + SAMPLE_RATE * 2L) {
                // 息屏/卡顿导致严重落后时直接跳帧，避免瞬间生成大量静音
                framesQueued = due;
            }
            if (framesQueued + AAC_FRAME > due) {
                // 睡到下一帧该出的时候再醒，避免 4ms 空转把 CPU 抢走
                long waitUs = (framesQueued + AAC_FRAME - due) * 1_000_000L / SAMPLE_RATE;
                sleepQuietly(Math.max(4, Math.min(20, waitUs / 1000)));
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
                if (mono > 0) {
                    int blockPeak = 0;
                    for (int i = 0; i < mono; i++) {
                        int a = micTmp[i];
                        if (a < 0) a = -a;
                        if (a > blockPeak) blockPeak = a;
                    }
                    // 软件自动增益：目标峰值约 -6dBFS，最大 8 倍（+18dB），
                    // 手机外放的游戏声音本来很小，不放大就等于没录到。
                    if (blockPeak > 24) {
                        float want = Math.min(8f, Math.max(1f, 16000f / blockPeak));
                        micGain = micGain * 0.92f + want * 0.08f;
                    }
                    for (int i = 0; i < mono; i++) {
                        int m = (int) (micTmp[i] * micGain);
                        if (m > 32767) m = 32767;
                        if (m < -32768) m = -32768;
                        int v = mixed[i * 2] + m;
                        if (v > 32767) v = 32767;
                        if (v < -32768) v = -32768;
                        mixed[i * 2] = (short) v;
                        mixed[i * 2 + 1] = (short) v;
                    }
                }
            }
            int peak = 0;
            for (int i = 0; i < mixed.length; i++) {
                int v = mixed[i];
                if (v < 0) v = -v;
                if (v > peak) peak = v;
            }
            if (peak > maxPeak) maxPeak = peak;
            RecState.audioPeak = Math.min(100, peak * 100 / 32768);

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
        videoReanchor = true;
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
        videoReanchor = true;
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

    /** 停止时保留录屏授权，下次免确认直接开录。 */
    public void setKeepProjection(boolean keep) {
        keepProjection = keep;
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
        releaseEffect(nsRef);
        nsRef = null;
        releaseEffect(aecRef);
        aecRef = null;
        releaseEffect(agcRef);
        agcRef = null;
    }

    private static void releaseEffect(Object effect) {
        if (effect == null) return;
        try {
            if (effect instanceof NoiseSuppressor) ((NoiseSuppressor) effect).release();
            else if (effect instanceof AcousticEchoCanceler) ((AcousticEchoCanceler) effect).release();
            else if (effect instanceof AutomaticGainControl) ((AutomaticGainControl) effect).release();
        } catch (Throwable ignored) {
        }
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

    /** 整段录制里最大的音频峰值（0..32767），用于判断到底有没有录到声音。 */
    public int maxAudioPeak() {
        return maxPeak;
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
            if (projectionCb != null) {
                try {
                    projection.unregisterCallback(projectionCb);
                } catch (Throwable ignored) {
                }
                projectionCb = null;
            }
            if (keepProjection) {
                // 把授权留在进程里，下次点快捷开关直接开录，不再弹系统授权框
                WarmProjection.put(projection);
            } else {
                try {
                    projection.stop();
                } catch (Throwable ignored) {
                }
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
