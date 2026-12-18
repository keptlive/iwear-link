package com.iwearlink.watch;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Round-AMOLED Wear OS UI builder for Module 4: Offline Wrist Voice Recorder & Quick Checklists.
 *
 * Designed to embed cleanly inside {@code MainActivity}'s circular-safe tab host with zero direct
 * dependency on the Wi-Fi transfer or QR modules — transfer actions delegate via
 * {@code onOpenWifiTransfer}.
 */
public final class MemoPaneBuilder implements VoiceMemoEngine.Listener {

    private static final int BG      = 0xFF000000;
    private static final int CARD    = 0xFF121821;
    private static final int CARD_HI = 0xFF1C2736;
    private static final int LINE    = 0xFF263547;
    private static final int WHITE   = 0xFFF2F6FA;
    private static final int MUTED   = 0xFF8EA1B5;
    private static final int CYAN    = 0xFF38BDF8;
    private static final int EMERALD = 0xFF34D399;
    private static final int CORAL   = 0xFFEF4444;
    private static final int AMBER   = 0xFFF59E0B;
    private static final int INK     = 0xFF061018;

    private static final int MODE_VOICE     = 0;
    private static final int MODE_CHECKLIST = 1;

    private static final String[][] PRESET_ROWS = {
            {"Groceries", "Call back"},
            {"Idea", "Errand"},
            {"Follow up"}
    };

    private final Activity activity;
    private final Runnable onRequestMicPerm;
    private final Runnable onOpenWifiTransfer;
    private final VoiceMemoEngine engine;

    private int activeMode = MODE_VOICE;
    private boolean destroyed = false;

    // Root views
    private ScrollView rootScroll;
    private Button voiceTabBtn;
    private Button checklistTabBtn;
    private TextView errorBanner;

    // Voice mode views
    private LinearLayout voiceSection;
    private LinearLayout recorderCard;
    private Button recordBtn;
    private TextView timerTxt;
    private TextView recorderHintTxt;
    private LevelMeterView levelMeter;
    private TextView memosHeaderTxt;
    private LinearLayout memosListContainer;

    // Checklist mode views
    private LinearLayout checklistSection;
    private EditText checklistInput;
    private TextView checklistHeaderTxt;
    private LinearLayout checklistItemsContainer;
    private Button clearDoneBtn;

    // Change tracking so 150ms level ticks never churn drawables, list rows, or drop EditText focus
    private int lastStyledMode = -1;
    private Boolean lastStyledRecording = null;
    private Boolean lastStyledMicPerm = null;
    private String lastErrorShown = null;
    private long lastVoiceRevision = -1L;
    private String lastPlayingId = null;
    private boolean lastRecordingStateForList = false;
    private long lastChecklistRevision = -1L;

    public MemoPaneBuilder(Activity activity, Runnable onRequestMicPerm, Runnable onOpenWifiTransfer) {
        if (activity == null) {
            throw new IllegalArgumentException("activity must not be null");
        }
        this.activity = activity;
        this.onRequestMicPerm = onRequestMicPerm;
        this.onOpenWifiTransfer = onOpenWifiTransfer;
        this.engine = VoiceMemoEngine.get(activity);
    }

    public View build() {
        destroyed = false;
        lastStyledMode = -1;
        lastStyledRecording = null;
        lastStyledMicPerm = null;
        lastErrorShown = null;
        lastVoiceRevision = -1L;
        lastPlayingId = null;
        lastRecordingStateForList = false;
        lastChecklistRevision = -1L;
        engine.addListener(this);

        rootScroll = new ScrollView(activity);
        rootScroll.setBackgroundColor(BG);
        rootScroll.setVerticalScrollBarEnabled(false);
        rootScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        rootScroll.setFocusable(true);
        rootScroll.setFocusableInTouchMode(true);

        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(4), dp(2), dp(4), dp(38));

        // 1. Segmented sub-toggle: Voice | Checklist
        col.addView(buildSegmentedToggle(), fullWidthLp(dp(8)));

        // 2. Dismissible error banner (shown only when engine.lastError is non-empty)
        errorBanner = new TextView(activity);
        errorBanner.setTextColor(AMBER);
        errorBanner.setTextSize(10.5f);
        errorBanner.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        errorBanner.setGravity(Gravity.CENTER);
        errorBanner.setPadding(dp(10), dp(6), dp(10), dp(6));
        styleRounded(errorBanner, CARD, dp(12), AMBER);
        errorBanner.setVisibility(View.GONE);
        errorBanner.setOnClickListener(v -> engine.clearError());
        col.addView(errorBanner, fullWidthLp(dp(8)));

        // 3. Voice recorder pane
        voiceSection = buildVoiceSection();
        col.addView(voiceSection, fullWidthLp(0));

        // 4. Checklist pane
        checklistSection = buildChecklistSection();
        col.addView(checklistSection, fullWidthLp(0));

        rootScroll.addView(col);
        refresh();
        return rootScroll;
    }

    public void refresh() {
        if (destroyed || rootScroll == null || activity.isFinishing() || activity.isDestroyed()) return;

        // Segmented toggle styling — restyle backgrounds only when activeMode changes
        boolean voiceActive = (activeMode == MODE_VOICE);
        if (lastStyledMode != activeMode) {
            lastStyledMode = activeMode;
            styleRounded(voiceTabBtn, voiceActive ? CARD_HI : CARD, dp(12), voiceActive ? CYAN : LINE);
            voiceTabBtn.setTextColor(voiceActive ? WHITE : MUTED);
            styleRounded(checklistTabBtn, !voiceActive ? CARD_HI : CARD, dp(12), !voiceActive ? EMERALD : LINE);
            checklistTabBtn.setTextColor(!voiceActive ? WHITE : MUTED);

            voiceSection.setVisibility(voiceActive ? View.VISIBLE : View.GONE);
            checklistSection.setVisibility(!voiceActive ? View.VISIBLE : View.GONE);
        }

        // Error banner — update only when error text changes
        String err = engine.getLastError();
        String normErr = (err != null) ? err : "";
        if (!Objects.equals(lastErrorShown, normErr)) {
            lastErrorShown = normErr;
            if (!normErr.isEmpty()) {
                errorBanner.setText("⚠ " + normErr);
                errorBanner.setVisibility(View.VISIBLE);
            } else {
                errorBanner.setVisibility(View.GONE);
            }
        }

        // Update live voice recorder chrome (zero drawable allocations during 150ms ticks)
        updateLiveRecorderChrome();

        long rev = engine.getStore().getRevision();
        String playId = engine.getPlayingMemoId();
        boolean recNow = engine.isRecording();

        if (voiceActive) {
            if (lastVoiceRevision != rev
                    || !Objects.equals(lastPlayingId, playId)
                    || lastRecordingStateForList != recNow) {
                rebuildVoiceList(playId, recNow);
                lastVoiceRevision = rev;
                lastPlayingId = playId;
                lastRecordingStateForList = recNow;
            }
        } else {
            if (lastChecklistRevision != rev) {
                rebuildChecklistList();
                lastChecklistRevision = rev;
            }
        }
    }

    /** Called from Activity.onResume(): attaches listener and syncs live UI state. */
    public void onResume() {
        if (destroyed || activity.isFinishing() || activity.isDestroyed()) return;
        engine.addListener(this);
        refresh();
    }

    /** Called from Activity.onPause(): detaches listener and hides the checklist IME cleanly. */
    public void onPause() {
        engine.removeListener(this);
        hideKeyboard();
    }

    public void onDestroy() {
        if (destroyed) return;
        destroyed = true;
        engine.removeListener(this);
        hideKeyboard();
        if (!activity.isChangingConfigurations()) {
            engine.stopAll();
        }
    }

    @Override
    public void onMemoStateChanged() {
        if (destroyed || activity.isFinishing() || activity.isDestroyed()) return;
        activity.runOnUiThread(() -> {
            if (destroyed || activity.isFinishing() || activity.isDestroyed()) return;
            refresh();
        });
    }

    // ------------------------------------------------------------------ Segmented Toggle

    private View buildSegmentedToggle() {
        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(dp(2), dp(2), dp(2), dp(2));
        styleRounded(bar, CARD, dp(14), LINE);

        voiceTabBtn = makePillButton("🎙 Voice", CARD_HI, WHITE, 11f);
        voiceTabBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        voiceTabBtn.setOnClickListener(v -> {
            activeMode = MODE_VOICE;
            hideKeyboard();
            refresh();
        });

        checklistTabBtn = makePillButton("☑ Checklist", CARD, MUTED, 11f);
        checklistTabBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        checklistTabBtn.setOnClickListener(v -> {
            activeMode = MODE_CHECKLIST;
            refresh();
        });

        bar.addView(voiceTabBtn, weightMarginLp(1f, dp(2)));
        bar.addView(checklistTabBtn, weightMarginLp(1f, dp(2)));
        return bar;
    }

    // ------------------------------------------------------------------ Voice Section

    private LinearLayout buildVoiceSection() {
        LinearLayout sec = new LinearLayout(activity);
        sec.setOrientation(LinearLayout.VERTICAL);

        // Recorder hero card
        recorderCard = new LinearLayout(activity);
        recorderCard.setOrientation(LinearLayout.VERTICAL);
        recorderCard.setGravity(Gravity.CENTER_HORIZONTAL);
        recorderCard.setPadding(dp(12), dp(12), dp(12), dp(12));
        styleRounded(recorderCard, CARD, dp(16), LINE);

        recordBtn = makeCircleButton("● REC", EMERALD, INK, 66);
        recordBtn.setTextSize(12.5f);
        recordBtn.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        recordBtn.setOnClickListener(v -> onRecordToggleTapped());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(dp(66), dp(66));
        btnLp.setMargins(0, dp(2), 0, dp(8));
        recorderCard.addView(recordBtn, btnLp);

        timerTxt = new TextView(activity);
        timerTxt.setText("00:00");
        timerTxt.setTextColor(WHITE);
        timerTxt.setTextSize(17f);
        timerTxt.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        timerTxt.setGravity(Gravity.CENTER);
        recorderCard.addView(timerTxt);

        recorderHintTxt = new TextView(activity);
        recorderHintTxt.setText("Offline AAC · Tap to record");
        recorderHintTxt.setTextColor(MUTED);
        recorderHintTxt.setTextSize(10f);
        recorderHintTxt.setGravity(Gravity.CENTER);
        recorderHintTxt.setPadding(0, dp(2), 0, dp(8));
        recorderCard.addView(recorderHintTxt);

        levelMeter = new LevelMeterView(activity);
        LinearLayout.LayoutParams meterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(18));
        meterLp.setMargins(dp(4), 0, dp(4), dp(2));
        recorderCard.addView(levelMeter, meterLp);

        sec.addView(recorderCard, fullWidthLp(dp(8)));

        // Prominent Wi-Fi QR transfer button
        Button transferBtn = makePillButton("Transfer to iPhone (Wi-Fi QR)", CYAN, INK, 11.5f);
        transferBtn.setOnClickListener(v -> triggerWifiTransfer());
        sec.addView(transferBtn, fullWidthLp(dp(10)));

        // Recorded clips header + dynamic list
        memosHeaderTxt = makeSectionHeader("Recorded Clips");
        sec.addView(memosHeaderTxt, fullWidthLp(dp(4)));

        memosListContainer = new LinearLayout(activity);
        memosListContainer.setOrientation(LinearLayout.VERTICAL);
        sec.addView(memosListContainer, fullWidthLp(0));

        return sec;
    }

    private void onRecordToggleTapped() {
        if (engine.isRecording()) {
            MemoStore.VoiceMemoItem saved = engine.stopRecording();
            if (saved != null) {
                toast("Saved " + formatDuration(saved.durationMs));
            }
            return;
        }
        if (!engine.hasMicPermission()) {
            if (onRequestMicPerm != null) {
                onRequestMicPerm.run();
            } else {
                toast("Grant microphone permission");
            }
            return;
        }
        engine.startRecording();
    }

    private void updateLiveRecorderChrome() {
        boolean rec = engine.isRecording();
        boolean hasPerm = engine.hasMicPermission();
        if (lastStyledRecording == null || lastStyledRecording != rec
                || (!rec && (lastStyledMicPerm == null || lastStyledMicPerm != hasPerm))) {
            lastStyledRecording = rec;
            lastStyledMicPerm = hasPerm;
            if (rec) {
                recordBtn.setText("■ STOP");
                recordBtn.setTextColor(WHITE);
                styleRounded(recordBtn, CORAL, dp(33), CORAL);
                styleRounded(recorderCard, CARD, dp(16), CORAL);
                timerTxt.setTextColor(CORAL);
                recorderHintTxt.setText("Recording mono .m4a…");
                recorderHintTxt.setTextColor(WHITE);
            } else {
                recordBtn.setText("● REC");
                recordBtn.setTextColor(INK);
                styleRounded(recordBtn, EMERALD, dp(33), EMERALD);
                styleRounded(recorderCard, CARD, dp(16), LINE);
                timerTxt.setText("00:00");
                timerTxt.setTextColor(WHITE);
                recorderHintTxt.setText(hasPerm
                        ? "Offline AAC · Tap to record"
                        : "Mic permission needed");
                recorderHintTxt.setTextColor(MUTED);
            }
        }

        if (rec) {
            timerTxt.setText("● " + formatDuration(engine.getRecordingElapsedMs()));
            levelMeter.setState(true, engine.getLiveLevel());
        } else {
            levelMeter.setState(false, 0f);
        }
    }

    private void rebuildVoiceList(String playingId, boolean recordingNow) {
        memosListContainer.removeAllViews();
        List<MemoStore.VoiceMemoItem> memos = engine.listVoiceMemos();
        memosHeaderTxt.setText("Recorded Clips (" + memos.size() + ")");

        if (memos.isEmpty()) {
            TextView empty = makeEmptyCard("No voice memos yet.\nTap REC above to record offline.");
            memosListContainer.addView(empty, fullWidthLp(dp(6)));
            return;
        }

        for (final MemoStore.VoiceMemoItem item : memos) {
            boolean isPlaying = item.id.equals(playingId);

            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(10), dp(8), dp(10), dp(8));
            styleRounded(card, isPlaying ? CARD_HI : CARD, dp(14), isPlaying ? CYAN : LINE);

            TextView title = new TextView(activity);
            title.setText(item.title.isEmpty() ? item.filename : item.title);
            title.setTextColor(WHITE);
            title.setTextSize(12f);
            title.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(title);

            TextView meta = new TextView(activity);
            meta.setText(formatDuration(item.durationMs) + " · " + formatBytes(item.sizeBytes)
                    + (isPlaying ? " · Playing" : ""));
            meta.setTextColor(isPlaying ? CYAN : MUTED);
            meta.setTextSize(10f);
            meta.setPadding(0, dp(2), 0, dp(6));
            card.addView(meta);

            LinearLayout actions = new LinearLayout(activity);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setGravity(Gravity.CENTER_VERTICAL);

            Button playStopBtn = makePillButton(
                    isPlaying ? "■ Stop" : "▶ Play",
                    isPlaying ? AMBER : CARD_HI,
                    isPlaying ? INK : EMERALD,
                    11f);
            playStopBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
            playStopBtn.setEnabled(!recordingNow);
            playStopBtn.setAlpha(recordingNow ? 0.45f : 1f);
            playStopBtn.setOnClickListener(v -> {
                if (item.id.equals(engine.getPlayingMemoId())) {
                    engine.stopPlayback();
                } else {
                    engine.playMemo(item.id);
                }
            });

            Button delBtn = makePillButton("✕", CARD_HI, CORAL, 11.5f);
            delBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
            delBtn.setOnClickListener(v -> {
                if (engine.deleteVoiceMemo(item.id)) {
                    toast("Memo deleted");
                }
            });

            actions.addView(playStopBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(
                    dp(40), ViewGroup.LayoutParams.WRAP_CONTENT);
            delLp.setMargins(dp(6), 0, 0, 0);
            actions.addView(delBtn, delLp);

            card.addView(actions);
            memosListContainer.addView(card, fullWidthLp(dp(6)));
        }
    }

    // ------------------------------------------------------------------ Checklist Section

    private LinearLayout buildChecklistSection() {
        LinearLayout sec = new LinearLayout(activity);
        sec.setOrientation(LinearLayout.VERTICAL);

        // Quick-add preset chips (2 chips per row to prevent 40mm Wear OS truncation)
        sec.addView(makeSectionHeader("Quick Add"), fullWidthLp(dp(4)));
        for (int i = 0; i < PRESET_ROWS.length; i++) {
            int bottomMargin = (i == PRESET_ROWS.length - 1) ? dp(8) : dp(5);
            sec.addView(buildChipRow(PRESET_ROWS[i]), fullWidthLp(bottomMargin));
        }

        // Interactive EditText (supports Wear OS voice-to-text IME) + Add button
        LinearLayout inputRow = new LinearLayout(activity);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);

        checklistInput = new EditText(activity);
        checklistInput.setHint("Voice or type item…");
        checklistInput.setHintTextColor(MUTED);
        checklistInput.setTextColor(WHITE);
        checklistInput.setTextSize(11.5f);
        checklistInput.setSingleLine(true);
        checklistInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        checklistInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        checklistInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        styleRounded(checklistInput, CARD, dp(12), LINE);
        checklistInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_SEND
                    || actionId == EditorInfo.IME_ACTION_NEXT) {
                submitChecklistInput();
                return true;
            }
            if (actionId == EditorInfo.IME_NULL) {
                if (event == null) {
                    submitChecklistInput();
                    return true;
                }
                if (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        submitChecklistInput();
                    }
                    return true;
                }
            }
            if (event != null && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    submitChecklistInput();
                }
                return true;
            }
            return false;
        });

        Button addBtn = makePillButton("+", EMERALD, INK, 14f);
        addBtn.setPadding(dp(12), dp(7), dp(12), dp(7));
        addBtn.setOnClickListener(v -> submitChecklistInput());

        inputRow.addView(checklistInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(
                dp(40), ViewGroup.LayoutParams.WRAP_CONTENT);
        addLp.setMargins(dp(6), 0, 0, 0);
        inputRow.addView(addBtn, addLp);
        sec.addView(inputRow, fullWidthLp(dp(10)));

        // Checklist items header + container
        checklistHeaderTxt = makeSectionHeader("Items");
        sec.addView(checklistHeaderTxt, fullWidthLp(dp(4)));

        checklistItemsContainer = new LinearLayout(activity);
        checklistItemsContainer.setOrientation(LinearLayout.VERTICAL);
        sec.addView(checklistItemsContainer, fullWidthLp(dp(6)));

        // Clear Done button
        clearDoneBtn = makePillButton("Clear Done", CARD_HI, AMBER, 11f);
        clearDoneBtn.setOnClickListener(v -> {
            int n = engine.clearCompletedChecklists();
            if (n > 0) toast("Cleared " + n + " done");
        });
        sec.addView(clearDoneBtn, fullWidthLp(dp(8)));

        // Export to iPhone Wi-Fi QR button
        Button exportBtn = makePillButton("Export to iPhone (Wi-Fi QR)", CYAN, INK, 11.5f);
        exportBtn.setOnClickListener(v -> triggerWifiTransfer());
        sec.addView(exportBtn, fullWidthLp(dp(4)));

        return sec;
    }

    private LinearLayout buildChipRow(String[] labels) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        for (final String preset : labels) {
            Button chip = makePillButton("+ " + preset, CARD_HI, WHITE, 10f);
            chip.setPadding(dp(7), dp(6), dp(7), dp(6));
            chip.setSingleLine(true);
            chip.setEllipsize(TextUtils.TruncateAt.END);
            chip.setOnClickListener(v -> {
                MemoStore.ChecklistItem added = engine.addChecklistItem(preset);
                if (added != null) {
                    toast("Added: " + added.text);
                }
            });
            row.addView(chip, weightMarginLp(1f, dp(2)));
        }
        return row;
    }

    private void submitChecklistInput() {
        String raw = checklistInput.getText() != null ? checklistInput.getText().toString() : "";
        MemoStore.ChecklistItem added = engine.addChecklistItem(raw);
        if (added != null) {
            checklistInput.setText("");
            hideKeyboard();
            toast("Added: " + added.text);
        } else {
            toast("Enter an item first");
        }
    }

    private void rebuildChecklistList() {
        checklistItemsContainer.removeAllViews();
        List<MemoStore.ChecklistItem> items = engine.listChecklists();

        int openCount = 0;
        int doneCount = 0;
        for (MemoStore.ChecklistItem it : items) {
            if (it.done) doneCount++;
            else openCount++;
        }

        checklistHeaderTxt.setText("Items (" + openCount + " open · " + doneCount + " done)");
        clearDoneBtn.setVisibility(doneCount > 0 ? View.VISIBLE : View.GONE);
        clearDoneBtn.setText("Clear Done (" + doneCount + ")");

        if (items.isEmpty()) {
            TextView empty = makeEmptyCard("Tap a preset chip above or dictate a quick checklist item.");
            checklistItemsContainer.addView(empty, fullWidthLp(dp(4)));
            return;
        }

        for (final MemoStore.ChecklistItem item : items) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(10), dp(8), dp(8), dp(8));
            styleRounded(row, item.done ? CARD : CARD_HI, dp(13), item.done ? LINE : CYAN);

            TextView check = new TextView(activity);
            check.setText(item.done ? "☑" : "☐");
            check.setTextColor(item.done ? EMERALD : CYAN);
            check.setTextSize(15f);
            check.setPadding(0, 0, dp(8), 0);

            TextView label = new TextView(activity);
            label.setText(item.text);
            label.setTextColor(item.done ? MUTED : WHITE);
            label.setTextSize(12f);
            label.setTypeface(Typeface.SANS_SERIF, item.done ? Typeface.NORMAL : Typeface.BOLD);
            label.setMaxLines(2);
            label.setEllipsize(TextUtils.TruncateAt.END);
            if (item.done) {
                label.setPaintFlags(label.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
            }

            View.OnClickListener toggleAction = v -> engine.toggleChecklistItem(item.id);
            row.setOnClickListener(toggleAction);
            check.setOnClickListener(toggleAction);
            label.setOnClickListener(toggleAction);

            Button del = makePillButton("✕", CARD, CORAL, 10.5f);
            del.setPadding(dp(8), dp(5), dp(8), dp(5));
            del.setOnClickListener(v -> engine.deleteChecklistItem(item.id));

            row.addView(check);
            row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(
                    dp(32), ViewGroup.LayoutParams.WRAP_CONTENT);
            delLp.setMargins(dp(6), 0, 0, 0);
            row.addView(del, delLp);

            checklistItemsContainer.addView(row, fullWidthLp(dp(6)));
        }
    }

    // ------------------------------------------------------------------ Actions & Helpers

    private void triggerWifiTransfer() {
        if (onOpenWifiTransfer != null) {
            onOpenWifiTransfer.run();
        } else {
            toast("Wi-Fi transfer unavailable");
        }
    }

    /** Dismisses the Wear OS soft keyboard and restores rotary focus to the ScrollView. */
    public void hideKeyboard() {
        if (checklistInput != null) {
            checklistInput.clearFocus();
            try {
                InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null && checklistInput.getWindowToken() != null) {
                    imm.hideSoftInputFromWindow(checklistInput.getWindowToken(), 0);
                }
            } catch (Exception ignored) {}
        }
        if (rootScroll != null) {
            rootScroll.requestFocus();
        }
    }

    private TextView makeSectionHeader(String title) {
        TextView tv = new TextView(activity);
        tv.setText(title);
        tv.setTextColor(MUTED);
        tv.setTextSize(10.5f);
        tv.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        tv.setPadding(dp(4), dp(2), dp(4), dp(2));
        return tv;
    }

    private TextView makeEmptyCard(String message) {
        TextView tv = new TextView(activity);
        tv.setText(message);
        tv.setTextColor(MUTED);
        tv.setTextSize(11f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(12), dp(12), dp(12), dp(12));
        styleRounded(tv, CARD, dp(14), LINE);
        return tv;
    }

    private Button makePillButton(String text, int bg, int fg, float textSp) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(textSp);
        b.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(10), dp(9), dp(10), dp(9));
        styleRounded(b, bg, dp(15), bg == CARD || bg == CARD_HI ? LINE : bg);
        return b;
    }

    private Button makeCircleButton(String text, int bg, int fg, int sizeDp) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setPadding(0, 0, 0, 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        styleRounded(b, bg, dp(sizeDp / 2f), bg);
        return b;
    }

    private void styleRounded(View v, int fill, int radiusPx, int strokeCol) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokeCol != fill) d.setStroke(dp(1), strokeCol);
        v.setBackground(d);
    }

    private LinearLayout.LayoutParams fullWidthLp(int bottomMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, bottomMarginPx);
        return lp;
    }

    private LinearLayout.LayoutParams weightMarginLp(float w, int sidePx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        lp.setMargins(sidePx, 0, sidePx, 0);
        return lp;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, activity.getResources().getDisplayMetrics()));
    }

    private void toast(String msg) {
        if (destroyed || activity.isFinishing() || activity.isDestroyed()) return;
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
    }

    private static String formatDuration(long ms) {
        long totalSec = Math.max(0L, ms / 1000L);
        long min = totalSec / 60L;
        long sec = totalSec % 60L;
        return String.format(Locale.US, "%02d:%02d", min, sec);
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        long kb = (bytes + 512L) / 1024L;
        if (kb < 1024L) return kb + " KB";
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    // ------------------------------------------------------------------ Live AMOLED Level Meter

    /**
     * Compact 14-segment AMOLED level meter bar (Emerald -> Amber -> Coral) reacting to
     * {@link VoiceMemoEngine#liveLevel} during recording.
     */
    private static final class LevelMeterView extends View {
        private static final int SEGMENTS = 14;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private boolean active = false;
        private float level = 0f;

        LevelMeterView(Context ctx) {
            super(ctx);
            paint.setStyle(Paint.Style.FILL);
        }

        void setState(boolean active, float level) {
            float clamped = Math.max(0f, Math.min(1f, level));
            if (this.active == active && Math.abs(this.level - clamped) < 0.01f) {
                return;
            }
            this.active = active;
            this.level = clamped;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            float gap = Math.max(2f, w * 0.016f);
            float segW = (w - gap * (SEGMENTS - 1)) / SEGMENTS;
            float radius = Math.min(segW * 0.45f, h * 0.35f);
            int litCount = active ? Math.max(1, Math.round(level * SEGMENTS)) : 0;

            for (int i = 0; i < SEGMENTS; i++) {
                float left = i * (segW + gap);
                float right = left + segW;
                boolean lit = active && (i < litCount);

                float barHeight = lit
                        ? h * (0.55f + 0.45f * ((i + 1f) / SEGMENTS))
                        : h * 0.34f;
                float top = (h - barHeight) * 0.5f;
                float bottom = top + barHeight;

                if (!lit) {
                    paint.setColor(CARD_HI);
                } else if (i >= 11) {
                    paint.setColor(CORAL);
                } else if (i >= 8) {
                    paint.setColor(AMBER);
                } else {
                    paint.setColor(EMERALD);
                }

                rect.set(left, top, right, bottom);
                canvas.drawRoundRect(rect, radius, radius, paint);
            }
        }
    }
}
