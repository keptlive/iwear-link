package com.iwearlink.watch;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Singleton offline wrist voice recorder, speaker playback engine, and checklist facade
 * for iWear Link.
 *
 * Records mono AAC {@code .m4a} clips (44.1 kHz, 96 kbps) into {@code filesDir/memos/} and
 * polls {@link MediaRecorder#getMaxAmplitude()} every 150 ms to drive a smooth AMOLED level meter
 * and elapsed timer on round Wear OS displays.
 */
public final class VoiceMemoEngine {

    public interface Listener {
        void onMemoStateChanged();
    }

    public static final int AUDIO_SAMPLE_RATE_HZ = 44100;
    public static final int AUDIO_BITRATE_BPS    = 96000;
    public static final long METER_POLL_MS       = 150L;

    private static volatile VoiceMemoEngine instance;

    public static VoiceMemoEngine get(Context ctx) {
        if (instance == null) {
            synchronized (VoiceMemoEngine.class) {
                if (instance == null) {
                    instance = new VoiceMemoEngine(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private final Context appCtx;
    private final File memosDir;
    private final MemoStore store;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private MediaRecorder recorder;
    private File activeFile;
    private String activeFilename;
    private long recordingStartElapsedMs = 0L;
    private long recordingStartedWallMs = 0L;

    private MediaPlayer player;

    // Live observable state
    public volatile boolean isRecording = false;
    public volatile float liveLevel = 0f;
    public volatile long recordingElapsedMs = 0L;
    public volatile String playingMemoId = null;
    public volatile String lastError = "";

    private final Runnable meterPollTask = new Runnable() {
        @Override
        public void run() {
            boolean active;
            synchronized (VoiceMemoEngine.this) {
                if (!isRecording || recorder == null) {
                    return;
                }
                int amp = 0;
                try {
                    amp = recorder.getMaxAmplitude();
                } catch (RuntimeException ignored) {
                }
                float linear = Math.min(1f, Math.max(0f, amp / 32767f));
                liveLevel = (linear <= 0.001f) ? 0f : Math.min(1f, (float) Math.pow(linear, 0.55));
                recordingElapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - recordingStartElapsedMs);
                active = true;
            }
            if (active) {
                notifyListeners();
                mainHandler.postDelayed(this, METER_POLL_MS);
            }
        }
    };

    private VoiceMemoEngine(Context appCtx) {
        this.appCtx = appCtx;
        this.memosDir = new File(appCtx.getFilesDir(), "memos");
        this.store = new MemoStore(memosDir);
        this.store.load();
    }

    // ------------------------------------------------------------------ Accessors & Listeners

    public MemoStore getStore() {
        return store;
    }

    public File getMemosDir() {
        return memosDir;
    }

    public boolean hasMicPermission() {
        return appCtx.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    public boolean isRecording() {
        return isRecording;
    }

    public float getLiveLevel() {
        return liveLevel;
    }

    public long getRecordingElapsedMs() {
        return recordingElapsedMs;
    }

    public String getPlayingMemoId() {
        return playingMemoId;
    }

    public String getLastError() {
        return lastError;
    }

    public void clearError() {
        if (!lastError.isEmpty()) {
            lastError = "";
            notifyListeners();
        }
    }

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) {
            listeners.add(l);
        }
    }

    public void removeListener(Listener l) {
        if (l != null) {
            listeners.remove(l);
        }
    }

    private void notifyListeners() {
        Runnable dispatch = () -> {
            for (Listener l : listeners) {
                try {
                    l.onMemoStateChanged();
                } catch (RuntimeException ignored) {
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch.run();
        } else {
            mainHandler.post(dispatch);
        }
    }

    // ------------------------------------------------------------------ Recording

    /**
     * Starts recording a new mono AAC {@code .m4a} clip into {@code filesDir/memos/}.
     *
     * @return {@code true} if recording started cleanly; {@code false} if permission is missing,
     *         the recorder is busy, or the audio hardware refused capture (details in {@link #lastError}).
     */
    public boolean startRecording() {
        if (!hasMicPermission()) {
            lastError = "Microphone permission required";
            notifyListeners();
            return false;
        }

        boolean started = false;
        synchronized (this) {
            if (isRecording || recorder != null) {
                lastError = "Recorder already active";
            } else {
                // Stop speaker playback cleanly before opening the microphone
                releasePlayerLocked();

                if (!memosDir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    memosDir.mkdirs();
                }

                long nowWall = System.currentTimeMillis();
                String filename = nextMemoFilename(nowWall);
                File outFile = new File(memosDir, filename);

                MediaRecorder rec = null;
                try {
                    rec = createMediaRecorder();
                    rec.setAudioSource(MediaRecorder.AudioSource.MIC);
                    rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                    rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                    rec.setAudioSamplingRate(AUDIO_SAMPLE_RATE_HZ);
                    rec.setAudioEncodingBitRate(AUDIO_BITRATE_BPS);
                    rec.setAudioChannels(1);
                    rec.setOutputFile(outFile.getAbsolutePath());
                    rec.setOnErrorListener((mr, what, extra) -> handleRecorderHardwareError(what, extra));
                    rec.prepare();
                    rec.start();

                    recorder = rec;
                    activeFile = outFile;
                    activeFilename = filename;
                    recordingStartElapsedMs = SystemClock.elapsedRealtime();
                    recordingStartedWallMs = nowWall;
                    isRecording = true;
                    liveLevel = 0f;
                    recordingElapsedMs = 0L;
                    lastError = "";
                    started = true;
                } catch (SecurityException se) {
                    safeReleaseRecorder(rec);
                    safeDeleteFile(outFile);
                    lastError = "Microphone permission required";
                } catch (Exception e) {
                    safeReleaseRecorder(rec);
                    safeDeleteFile(outFile);
                    lastError = "Mic busy or unavailable";
                }
            }
        }

        if (started) {
            mainHandler.removeCallbacks(meterPollTask);
            mainHandler.postDelayed(meterPollTask, METER_POLL_MS);
        }
        notifyListeners();
        return started;
    }

    /**
     * Stops an active recording, releases {@link MediaRecorder}, and indexes the resulting
     * {@code .m4a} clip in {@link MemoStore}.
     *
     * @return the newly stored {@link MemoStore.VoiceMemoItem}, or {@code null} if not recording
     *         or if the clip was too short / empty.
     */
    public MemoStore.VoiceMemoItem stopRecording() {
        mainHandler.removeCallbacks(meterPollTask);

        MediaRecorder rec;
        File outFile;
        String filename;
        long wallMs;
        long elapsedMs;

        synchronized (this) {
            if (!isRecording && recorder == null) {
                return null;
            }
            rec = recorder;
            outFile = activeFile;
            filename = activeFilename;
            wallMs = recordingStartedWallMs;
            elapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - recordingStartElapsedMs);

            recorder = null;
            activeFile = null;
            activeFilename = null;
            isRecording = false;
            liveLevel = 0f;
            recordingElapsedMs = 0L;
        }

        boolean stopOk = false;
        if (rec != null) {
            try {
                rec.stop();
                stopOk = true;
            } catch (RuntimeException e) {
                // Common on Android if Stop is tapped within ~250ms before first AAC frame writes
                stopOk = false;
            } finally {
                safeReleaseRecorder(rec);
            }
        }

        MemoStore.VoiceMemoItem saved = null;
        if (stopOk && outFile != null && outFile.isFile() && outFile.length() > 0L && filename != null) {
            String title = defaultMemoTitle(wallMs);
            saved = store.addVoiceMemo(filename, title, wallMs, elapsedMs, outFile.length());
            lastError = "";
        } else {
            safeDeleteFile(outFile);
            lastError = stopOk ? "Empty recording discarded" : "Recording too short";
        }

        notifyListeners();
        return saved;
    }

    private void handleRecorderHardwareError(int what, int extra) {
        mainHandler.removeCallbacks(meterPollTask);
        MediaRecorder rec;
        File outFile;
        synchronized (this) {
            rec = recorder;
            outFile = activeFile;
            recorder = null;
            activeFile = null;
            activeFilename = null;
            isRecording = false;
            liveLevel = 0f;
            recordingElapsedMs = 0L;
            lastError = "Recorder interrupted (" + what + ")";
        }
        safeReleaseRecorder(rec);
        safeDeleteFile(outFile);
        notifyListeners();
    }

    // ------------------------------------------------------------------ Playback

    /**
     * Plays a stored voice memo on the watch speaker via {@link MediaPlayer}.
     */
    public boolean playMemo(String id) {
        if (id == null || id.isEmpty()) return false;

        boolean started = false;
        synchronized (this) {
            if (isRecording) {
                lastError = "Stop recording before playback";
            } else {
                releasePlayerLocked();

                MemoStore.VoiceMemoItem item = store.findVoiceMemo(id);
                File audioFile = (item != null) ? store.getMemoFile(item.filename) : null;
                if (item == null || audioFile == null || !audioFile.isFile()) {
                    lastError = "Audio clip not found";
                } else {
                    MediaPlayer mp = null;
                    try {
                        mp = new MediaPlayer();
                        mp.setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build());
                        mp.setDataSource(audioFile.getAbsolutePath());
                        final MediaPlayer boundMp = mp;
                        mp.setOnCompletionListener(completed -> {
                            synchronized (VoiceMemoEngine.this) {
                                if (player == boundMp) {
                                    releasePlayerLocked();
                                }
                            }
                            notifyListeners();
                        });
                        mp.setOnErrorListener((errMp, what, extra) -> {
                            synchronized (VoiceMemoEngine.this) {
                                if (player == boundMp) {
                                    releasePlayerLocked();
                                }
                                lastError = "Playback error (" + what + ")";
                            }
                            notifyListeners();
                            return true;
                        });
                        mp.prepare();
                        mp.start();
                        player = mp;
                        playingMemoId = item.id;
                        lastError = "";
                        started = true;
                    } catch (Exception e) {
                        safeReleasePlayer(mp);
                        playingMemoId = null;
                        lastError = "Unable to play clip";
                    }
                }
            }
        }

        notifyListeners();
        return started;
    }

    /**
     * Stops active watch speaker playback and releases {@link MediaPlayer}.
     */
    public void stopPlayback() {
        boolean changed;
        synchronized (this) {
            changed = (player != null || playingMemoId != null);
            releasePlayerLocked();
        }
        if (changed) {
            notifyListeners();
        }
    }

    /**
     * Safely stops and releases both {@link MediaRecorder} and {@link MediaPlayer}.
     */
    public void stopAll() {
        mainHandler.removeCallbacks(meterPollTask);
        if (isRecording || recorder != null) {
            stopRecording();
        }
        stopPlayback();
    }

    // ------------------------------------------------------------------ Store Facade

    public List<MemoStore.VoiceMemoItem> listVoiceMemos() {
        return store.listVoiceMemos();
    }

    public boolean deleteVoiceMemo(String id) {
        if (id != null && id.equals(playingMemoId)) {
            stopPlayback();
        }
        boolean removed = store.deleteVoiceMemo(id);
        if (removed) {
            notifyListeners();
        }
        return removed;
    }

    public List<MemoStore.ChecklistItem> listChecklists() {
        return store.listChecklists();
    }

    public MemoStore.ChecklistItem addChecklistItem(String text) {
        MemoStore.ChecklistItem item = store.addChecklistItem(text);
        if (item != null) {
            notifyListeners();
        }
        return item;
    }

    public boolean toggleChecklistItem(String id) {
        boolean ok = store.toggleChecklistItem(id);
        if (ok) {
            notifyListeners();
        }
        return ok;
    }

    public boolean deleteChecklistItem(String id) {
        boolean ok = store.deleteChecklistItem(id);
        if (ok) {
            notifyListeners();
        }
        return ok;
    }

    public int clearCompletedChecklists() {
        int removed = store.clearCompletedChecklists();
        if (removed > 0) {
            notifyListeners();
        }
        return removed;
    }

    public String exportChecklistsMarkdown() {
        return store.exportChecklistsMarkdown();
    }

    // ------------------------------------------------------------------ Helpers

    @SuppressWarnings("deprecation")
    private MediaRecorder createMediaRecorder() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new MediaRecorder(appCtx);
        }
        return new MediaRecorder();
    }

    private String nextMemoFilename(long wallMs) {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(wallMs));
        String candidate = "memo_" + stamp + ".m4a";
        if (!new File(memosDir, candidate).exists()) {
            return candidate;
        }
        for (int n = 2; n < 100; n++) {
            String alt = "memo_" + stamp + "_" + n + ".m4a";
            if (!new File(memosDir, alt).exists()) {
                return alt;
            }
        }
        return "memo_" + stamp + "_" + (System.nanoTime() & 0xFFFFL) + ".m4a";
    }

    private static String defaultMemoTitle(long wallMs) {
        return "Voice Memo " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(wallMs));
    }

    private void releasePlayerLocked() {
        MediaPlayer mp = player;
        player = null;
        playingMemoId = null;
        safeReleasePlayer(mp);
    }

    private static void safeReleaseRecorder(MediaRecorder rec) {
        if (rec == null) return;
        try { rec.reset(); } catch (RuntimeException ignored) {}
        try { rec.release(); } catch (RuntimeException ignored) {}
    }

    private static void safeReleasePlayer(MediaPlayer mp) {
        if (mp == null) return;
        try {
            if (mp.isPlaying()) mp.stop();
        } catch (RuntimeException ignored) {}
        try { mp.reset(); } catch (RuntimeException ignored) {}
        try { mp.release(); } catch (RuntimeException ignored) {}
    }

    private static void safeDeleteFile(File f) {
        if (f != null && f.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}
