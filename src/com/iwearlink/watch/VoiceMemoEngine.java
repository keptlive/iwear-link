package com.iwearlink.watch;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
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
 * <p>Records mono AAC audio to an isolated {@code <name>.m4a.part} staging file inside
 * {@code filesDir/memos/} and atomically renames to {@code <name>.m4a} only after
 * {@link MediaRecorder#stop()} succeeds with a valid clip duration (&ge; 500 ms) and size
 * (&ge; 1024 bytes), preventing corrupt stub MP4 files and hiding unfinished clips from Safari.
 */
public final class VoiceMemoEngine {

    public interface Listener {
        void onMemoStateChanged();
    }

    public static final int AUDIO_SAMPLE_RATE_HZ     = 44100;
    public static final int AUDIO_BITRATE_BPS        = 96000;
    public static final long METER_POLL_MS           = 150L;
    public static final String PART_SUFFIX           = ".part";
    public static final long MIN_RECORDING_DURATION_MS = 500L;
    public static final long MIN_RECORDING_SIZE_BYTES  = 1024L;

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
    private final AudioManager audioManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private MediaRecorder recorder;
    private File activePartFile;
    private File activeFinalFile;
    private String activeFilename;
    private long recordingStartElapsedMs = 0L;
    private long recordingStartedWallMs = 0L;
    private boolean stopping = false;

    private MediaPlayer player;
    private AudioFocusRequest recordFocusRequest;
    private AudioFocusRequest playbackFocusRequest;

    // Live observable state
    public volatile boolean isRecording = false;
    public volatile float liveLevel = 0f;
    public volatile long recordingElapsedMs = 0L;
    public volatile String playingMemoId = null;
    public volatile String lastError = "";

    private final AudioManager.OnAudioFocusChangeListener playbackFocusListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS
                || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            stopPlayback();
        }
    };

    private final Runnable meterPollTask = new Runnable() {
        @Override
        public void run() {
            boolean active;
            synchronized (VoiceMemoEngine.this) {
                if (!isRecording || recorder == null || stopping) {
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
        this.audioManager = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
        this.store = new MemoStore(memosDir);
        cleanupOrphanPartFiles();
        this.store.load();
    }

    private void cleanupOrphanPartFiles() {
        if (!memosDir.isDirectory()) return;
        File[] files = memosDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(PART_SUFFIX)) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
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

    /** Returns true while the microphone recorder is actively capturing audio. */
    public boolean isRecordingActive() {
        synchronized (this) {
            return isRecording || recorder != null;
        }
    }

    /** Gracefully stops and saves an active recording if one is running (e.g. from Activity.onStop). */
    public void stopRecordingIfActive() {
        if (isRecordingActive()) {
            stopRecording();
        }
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
     * Starts recording a new mono AAC clip into {@code filesDir/memos/<name>.m4a.part}.
     *
     * @return {@code true} if recording started cleanly; {@code false} if permission is missing,
     *         the recorder is busy/stopping, or the audio hardware refused capture.
     */
    public boolean startRecording() {
        if (!hasMicPermission()) {
            lastError = "Microphone permission required";
            notifyListeners();
            return false;
        }

        boolean started = false;
        synchronized (this) {
            if (stopping) {
                lastError = "Finishing previous recording…";
            } else if (isRecording || recorder != null) {
                lastError = "Recorder already active";
            } else {
                // Stop speaker playback cleanly before opening the microphone
                releasePlayerLocked(false);

                if (!memosDir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    memosDir.mkdirs();
                }

                long nowWall = System.currentTimeMillis();
                String filename = nextMemoFilename(nowWall);
                File finalFile = new File(memosDir, filename);
                File partFile = new File(memosDir, filename + PART_SUFFIX);

                requestRecordAudioFocus();

                MediaRecorder rec = null;
                try {
                    rec = createMediaRecorder();
                    rec.setAudioSource(MediaRecorder.AudioSource.MIC);
                    rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                    rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                    rec.setAudioSamplingRate(AUDIO_SAMPLE_RATE_HZ);
                    rec.setAudioEncodingBitRate(AUDIO_BITRATE_BPS);
                    rec.setAudioChannels(1);
                    rec.setOutputFile(partFile.getAbsolutePath());
                    rec.setOnErrorListener((mr, what, extra) -> handleRecorderHardwareError(what, extra));
                    rec.prepare();
                    rec.start();

                    recorder = rec;
                    activePartFile = partFile;
                    activeFinalFile = finalFile;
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
                    safeDeleteFile(partFile);
                    abandonRecordAudioFocus();
                    lastError = "Microphone permission required";
                } catch (Exception e) {
                    safeReleaseRecorder(rec);
                    safeDeleteFile(partFile);
                    abandonRecordAudioFocus();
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
     * Stops an active recording, serializes native {@link MediaRecorder} teardown with
     * {@link #stopping}, atomically promotes valid clips from {@code .m4a.part} to {@code .m4a},
     * and indexes them in {@link MemoStore}.
     *
     * @return the newly stored {@link MemoStore.VoiceMemoItem}, or {@code null} if not recording
     *         or if the clip was too short (&lt; 500 ms) or too small (&lt; 1024 bytes).
     */
    public MemoStore.VoiceMemoItem stopRecording() {
        mainHandler.removeCallbacks(meterPollTask);

        MediaRecorder rec;
        File partFile;
        File finalFile;
        String filename;
        long wallMs;
        long elapsedMs;

        synchronized (this) {
            if (stopping || (!isRecording && recorder == null)) {
                return null;
            }
            stopping = true;
            rec = recorder;
            partFile = activePartFile;
            finalFile = activeFinalFile;
            filename = activeFilename;
            wallMs = recordingStartedWallMs;
            elapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - recordingStartElapsedMs);

            recorder = null;
            activePartFile = null;
            activeFinalFile = null;
            activeFilename = null;
            isRecording = false;
            liveLevel = 0f;
            recordingElapsedMs = 0L;
        }

        boolean stopOk = false;
        try {
            if (rec != null) {
                try {
                    rec.stop();
                    stopOk = true;
                } catch (RuntimeException e) {
                    // Common on Android if Stop is tapped before first AAC frame writes
                    stopOk = false;
                } finally {
                    safeReleaseRecorder(rec);
                }
            }
            abandonRecordAudioFocus();
        } finally {
            synchronized (this) {
                stopping = false;
            }
        }

        MemoStore.VoiceMemoItem saved = null;
        if (stopOk && partFile != null && finalFile != null && filename != null
                && partFile.isFile()
                && elapsedMs >= MIN_RECORDING_DURATION_MS
                && partFile.length() >= MIN_RECORDING_SIZE_BYTES) {
            boolean renamed = partFile.renameTo(finalFile);
            if (renamed && finalFile.isFile() && finalFile.length() >= MIN_RECORDING_SIZE_BYTES) {
                String title = defaultMemoTitle(wallMs);
                saved = store.addVoiceMemo(filename, title, wallMs, elapsedMs, finalFile.length());
                lastError = "";
            } else {
                safeDeleteFile(partFile);
                safeDeleteFile(finalFile);
                lastError = "Unable to save recording";
            }
        } else {
            safeDeleteFile(partFile);
            lastError = (!stopOk || elapsedMs < MIN_RECORDING_DURATION_MS)
                    ? "Recording too short"
                    : "Empty recording discarded";
        }

        notifyListeners();
        return saved;
    }

    private void handleRecorderHardwareError(int what, int extra) {
        mainHandler.removeCallbacks(meterPollTask);
        MediaRecorder rec;
        File partFile;
        synchronized (this) {
            if (stopping || (!isRecording && recorder == null)) {
                return;
            }
            stopping = true;
            rec = recorder;
            partFile = activePartFile;
            recorder = null;
            activePartFile = null;
            activeFinalFile = null;
            activeFilename = null;
            isRecording = false;
            liveLevel = 0f;
            recordingElapsedMs = 0L;
            lastError = "Recorder interrupted (" + what + ")";
        }
        try {
            safeReleaseRecorder(rec);
            safeDeleteFile(partFile);
            abandonRecordAudioFocus();
        } finally {
            synchronized (this) {
                stopping = false;
            }
        }
        notifyListeners();
    }

    // ------------------------------------------------------------------ Playback

    /**
     * Plays a stored voice memo on the watch speaker via non-blocking {@link MediaPlayer#prepareAsync()}.
     */
    public boolean playMemo(String id) {
        if (id == null || id.isEmpty()) return false;

        boolean started = false;
        synchronized (this) {
            if (isRecording || stopping) {
                lastError = "Stop recording before playback";
            } else {
                releasePlayerLocked(false);

                MemoStore.VoiceMemoItem item = store.findVoiceMemo(id);
                File audioFile = (item != null) ? store.getMemoFile(item.filename) : null;
                if (item == null || audioFile == null || !audioFile.isFile()) {
                    lastError = "Audio clip not found";
                } else if (!requestPlaybackAudioFocus()) {
                    lastError = "Audio focus unavailable";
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
                        mp.setOnPreparedListener(prepared -> {
                            boolean notify = false;
                            synchronized (VoiceMemoEngine.this) {
                                if (player == boundMp) {
                                    try {
                                        prepared.start();
                                        notify = true;
                                    } catch (RuntimeException e) {
                                        releasePlayerLocked(true);
                                        lastError = "Unable to play clip";
                                        notify = true;
                                    }
                                }
                            }
                            if (notify) {
                                notifyListeners();
                            }
                        });
                        mp.setOnCompletionListener(completed -> {
                            boolean notify = false;
                            synchronized (VoiceMemoEngine.this) {
                                if (player == boundMp) {
                                    releasePlayerLocked(false);
                                    notify = true;
                                }
                            }
                            if (notify) {
                                notifyListeners();
                            }
                        });
                        mp.setOnErrorListener((errMp, what, extra) -> {
                            boolean notify = false;
                            synchronized (VoiceMemoEngine.this) {
                                if (player == boundMp) {
                                    releasePlayerLocked(true);
                                    lastError = "Playback error (" + what + ")";
                                    notify = true;
                                }
                            }
                            if (notify) {
                                notifyListeners();
                            }
                            return true;
                        });
                        player = mp;
                        playingMemoId = item.id;
                        lastError = "";
                        mp.prepareAsync();
                        started = true;
                    } catch (Exception e) {
                        player = null;
                        playingMemoId = null;
                        abandonPlaybackAudioFocus();
                        safeReleasePlayer(mp, true);
                        lastError = "Unable to play clip";
                    }
                }
            }
        }

        notifyListeners();
        return started;
    }

    /**
     * Stops active watch speaker playback, releases {@link MediaPlayer}, and abandons audio focus.
     */
    public void stopPlayback() {
        boolean changed;
        synchronized (this) {
            changed = (player != null || playingMemoId != null);
            releasePlayerLocked(false);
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
        if (isRecordingActive()) {
            stopRecording();
        }
        stopPlayback();
    }

    // ------------------------------------------------------------------ Audio Focus

    private void requestRecordAudioFocus() {
        abandonRecordAudioFocus();
        if (audioManager == null) return;
        try {
            AudioFocusRequest req = new AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .build();
            int res = audioManager.requestAudioFocus(req);
            if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                recordFocusRequest = req;
            }
        } catch (Exception ignored) {
        }
    }

    private void abandonRecordAudioFocus() {
        AudioFocusRequest req = recordFocusRequest;
        recordFocusRequest = null;
        if (req != null && audioManager != null) {
            try {
                audioManager.abandonAudioFocusRequest(req);
            } catch (Exception ignored) {
            }
        }
    }

    private boolean requestPlaybackAudioFocus() {
        abandonPlaybackAudioFocus();
        if (audioManager == null) return true;
        try {
            AudioFocusRequest req = new AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setOnAudioFocusChangeListener(playbackFocusListener, mainHandler)
                    .build();
            int res = audioManager.requestAudioFocus(req);
            if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                playbackFocusRequest = req;
                return true;
            }
            return false;
        } catch (Exception ignored) {
            return true;
        }
    }

    private void abandonPlaybackAudioFocus() {
        AudioFocusRequest req = playbackFocusRequest;
        playbackFocusRequest = null;
        if (req != null && audioManager != null) {
            try {
                audioManager.abandonAudioFocusRequest(req);
            } catch (Exception ignored) {
            }
        }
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
        if (!memoFileExists(candidate)) {
            return candidate;
        }
        for (int n = 2; n < 100; n++) {
            String alt = "memo_" + stamp + "_" + n + ".m4a";
            if (!memoFileExists(alt)) {
                return alt;
            }
        }
        return "memo_" + stamp + "_" + (System.nanoTime() & 0xFFFFL) + ".m4a";
    }

    private boolean memoFileExists(String filename) {
        return new File(memosDir, filename).exists()
                || new File(memosDir, filename + PART_SUFFIX).exists();
    }

    private static String defaultMemoTitle(long wallMs) {
        return "Voice Memo " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(wallMs));
    }

    private void releasePlayerLocked(boolean inErrorState) {
        MediaPlayer mp = player;
        player = null;
        playingMemoId = null;
        abandonPlaybackAudioFocus();
        safeReleasePlayer(mp, inErrorState);
    }

    private static void safeReleaseRecorder(MediaRecorder rec) {
        if (rec == null) return;
        try { rec.reset(); } catch (RuntimeException ignored) {}
        try { rec.release(); } catch (RuntimeException ignored) {}
    }

    private static void safeReleasePlayer(MediaPlayer mp, boolean inErrorState) {
        if (mp == null) return;
        if (!inErrorState) {
            try {
                if (mp.isPlaying()) mp.stop();
            } catch (RuntimeException ignored) {}
        }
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
