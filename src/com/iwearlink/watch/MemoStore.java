package com.iwearlink.watch;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pure-Java offline persistence for iWear Link voice memos and quick wrist checklists.
 *
 * Zero Android or third-party dependencies so host JVM tests run identically on any workstation.
 * Files stored under {@code baseDir}:
 * <ul>
 *   <li>{@code memos_index.json} — metadata index for recorded {@code .m4a} clips</li>
 *   <li>{@code checklists.json}  — structured checklist items</li>
 *   <li>{@code checklists.txt}   — human-readable Markdown checklist kept continuously in sync
 *       for instant iPhone Safari download/copy over the local Wi-Fi portal</li>
 * </ul>
 */
public final class MemoStore {

    public static final String MEMOS_INDEX_FILE    = "memos_index.json";
    public static final String CHECKLISTS_JSON_FILE = "checklists.json";
    public static final String CHECKLISTS_TXT_FILE  = "checklists.txt";

    private static final int MAX_TITLE_LENGTH = 120;

    public static final class VoiceMemoItem {
        public final String id;
        public final String filename;
        public final String title;
        public final long createdMs;
        public final long durationMs;
        public final long sizeBytes;

        public VoiceMemoItem(String id, String filename, String title,
                             long createdMs, long durationMs, long sizeBytes) {
            this.id = nonNull(id);
            this.filename = nonNull(filename);
            this.title = nonNull(title);
            this.createdMs = Math.max(0L, createdMs);
            this.durationMs = Math.max(0L, durationMs);
            this.sizeBytes = Math.max(0L, sizeBytes);
        }
    }

    public static final class ChecklistItem {
        public final String id;
        public final String text;
        public final boolean done;
        public final long createdMs;

        public ChecklistItem(String id, String text, boolean done, long createdMs) {
            this.id = nonNull(id);
            this.text = nonNull(text);
            this.done = done;
            this.createdMs = Math.max(0L, createdMs);
        }
    }

    private final File baseDir;
    private final Object diskLock = new Object();
    private final List<VoiceMemoItem> voiceMemos = new ArrayList<>();
    private final List<ChecklistItem> checklists = new ArrayList<>();
    private ExecutorService ioExecutor;
    private long idSeq = (System.nanoTime() & 0xFFFFL);
    private long revision = 0L;

    public MemoStore(File baseDir) {
        if (baseDir == null) {
            throw new IllegalArgumentException("baseDir must not be null");
        }
        this.baseDir = baseDir;
    }

    public File getBaseDir() {
        return baseDir;
    }

    public File getChecklistsTextFile() {
        return new File(baseDir, CHECKLISTS_TXT_FILE);
    }

    /**
     * Resolves a memo filename strictly inside {@code baseDir}, stripping any directory components
     * to guard against path traversal.
     */
    public File getMemoFile(String filename) {
        String safe = safeBasename(filename);
        if (safe.isEmpty()) return null;
        return new File(baseDir, safe);
    }

    public synchronized long getRevision() {
        return revision;
    }

    // ------------------------------------------------------------------ Load & Save

    public synchronized void load() {
        voiceMemos.clear();
        checklists.clear();
        loadMemosIndex();
        loadChecklistsJson();
        revision++;
    }

    public synchronized void save() {
        String memosJson = serializeMemosIndexLocked();
        String checklistsJson = serializeChecklistsJsonLocked();
        String checklistsMd = exportChecklistsMarkdown();
        synchronized (diskLock) {
            ensureBaseDir();
            writeUtf8FileAtomic(new File(baseDir, MEMOS_INDEX_FILE), memosJson);
            writeUtf8FileAtomic(new File(baseDir, CHECKLISTS_JSON_FILE), checklistsJson);
            writeUtf8FileAtomic(new File(baseDir, CHECKLISTS_TXT_FILE), checklistsMd);
        }
    }

    /**
     * Snapshots current in-memory state immediately and persists JSON/Markdown files atomically
     * on a serialized background daemon thread to avoid blocking the Wear OS UI thread.
     */
    public void saveAsync() {
        final String memosJson;
        final String checklistsJson;
        final String checklistsMd;
        final ExecutorService exec;
        synchronized (this) {
            memosJson = serializeMemosIndexLocked();
            checklistsJson = serializeChecklistsJsonLocked();
            checklistsMd = exportChecklistsMarkdown();
            if (ioExecutor == null || ioExecutor.isShutdown()) {
                ioExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "iWearMemoStoreIO");
                    t.setDaemon(true);
                    return t;
                });
            }
            exec = ioExecutor;
        }
        exec.execute(() -> {
            synchronized (diskLock) {
                ensureBaseDir();
                writeUtf8FileAtomic(new File(baseDir, MEMOS_INDEX_FILE), memosJson);
                writeUtf8FileAtomic(new File(baseDir, CHECKLISTS_JSON_FILE), checklistsJson);
                writeUtf8FileAtomic(new File(baseDir, CHECKLISTS_TXT_FILE), checklistsMd);
            }
        });
    }

    private void loadMemosIndex() {
        File f = new File(baseDir, MEMOS_INDEX_FILE);
        String raw = readUtf8File(f);
        if (raw == null || raw.trim().isEmpty()) return;

        Object parsed = JsonMini.parse(raw);
        List<?> arr = extractArray(parsed, "memos");
        if (arr == null) return;

        for (Object elem : arr) {
            if (!(elem instanceof Map)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) elem;
            String id = asString(m.get("id"));
            String filename = safeBasename(asString(m.get("filename")));
            String title = asString(m.get("title"));
            long createdMs = asLong(m.get("createdMs"), 0L);
            long durationMs = asLong(m.get("durationMs"), 0L);
            long sizeBytes = asLong(m.get("sizeBytes"), 0L);
            if (id.isEmpty() || filename.isEmpty() || isTemporaryFilename(filename)) continue;
            voiceMemos.add(new VoiceMemoItem(id, filename, title, createdMs, durationMs, sizeBytes));
        }
    }

    private void loadChecklistsJson() {
        File f = new File(baseDir, CHECKLISTS_JSON_FILE);
        String raw = readUtf8File(f);
        if (raw == null || raw.trim().isEmpty()) return;

        Object parsed = JsonMini.parse(raw);
        List<?> arr = extractArray(parsed, "items");
        if (arr == null) return;

        for (Object elem : arr) {
            if (!(elem instanceof Map)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) elem;
            String id = asString(m.get("id"));
            String text = asString(m.get("text"));
            boolean done = asBoolean(m.get("done"), false);
            long createdMs = asLong(m.get("createdMs"), 0L);
            if (id.isEmpty() || text.isEmpty()) continue;
            checklists.add(new ChecklistItem(id, text, done, createdMs));
        }
    }

    private String serializeMemosIndexLocked() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\n  \"version\": 1,\n  \"memos\": [\n");
        for (int i = 0; i < voiceMemos.size(); i++) {
            VoiceMemoItem item = voiceMemos.get(i);
            sb.append("    {");
            sb.append("\"id\":"); JsonMini.appendString(sb, item.id);
            sb.append(",\"filename\":"); JsonMini.appendString(sb, item.filename);
            sb.append(",\"title\":"); JsonMini.appendString(sb, item.title);
            sb.append(",\"createdMs\":").append(item.createdMs);
            sb.append(",\"durationMs\":").append(item.durationMs);
            sb.append(",\"sizeBytes\":").append(item.sizeBytes);
            sb.append('}');
            if (i + 1 < voiceMemos.size()) sb.append(',');
            sb.append('\n');
        }
        sb.append("  ]\n}\n");
        return sb.toString();
    }

    private String serializeChecklistsJsonLocked() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\n  \"version\": 1,\n  \"items\": [\n");
        for (int i = 0; i < checklists.size(); i++) {
            ChecklistItem item = checklists.get(i);
            sb.append("    {");
            sb.append("\"id\":"); JsonMini.appendString(sb, item.id);
            sb.append(",\"text\":"); JsonMini.appendString(sb, item.text);
            sb.append(",\"done\":").append(item.done ? "true" : "false");
            sb.append(",\"createdMs\":").append(item.createdMs);
            sb.append('}');
            if (i + 1 < checklists.size()) sb.append(',');
            sb.append('\n');
        }
        sb.append("  ]\n}\n");
        return sb.toString();
    }

    private void writeMemosIndex() {
        String json = serializeMemosIndexLocked();
        synchronized (diskLock) {
            ensureBaseDir();
            writeUtf8FileAtomic(new File(baseDir, MEMOS_INDEX_FILE), json);
        }
    }

    private void writeChecklistsFiles() {
        String json = serializeChecklistsJsonLocked();
        String md = exportChecklistsMarkdown();
        synchronized (diskLock) {
            ensureBaseDir();
            writeUtf8FileAtomic(new File(baseDir, CHECKLISTS_JSON_FILE), json);
            writeUtf8FileAtomic(new File(baseDir, CHECKLISTS_TXT_FILE), md);
        }
    }

    // ------------------------------------------------------------------ Voice Memos API

    public synchronized VoiceMemoItem addVoiceMemo(String filename, String title,
                                                   long createdMs, long durationMs, long sizeBytes) {
        String id = nextId("memo", createdMs > 0 ? createdMs : System.currentTimeMillis());
        return addVoiceMemo(new VoiceMemoItem(id, filename, title, createdMs, durationMs, sizeBytes));
    }

    public synchronized VoiceMemoItem addVoiceMemo(VoiceMemoItem item) {
        if (item == null) {
            throw new IllegalArgumentException("VoiceMemoItem must not be null");
        }
        String safeFile = safeBasename(item.filename);
        if (safeFile.isEmpty() || isTemporaryFilename(safeFile)) {
            throw new IllegalArgumentException("VoiceMemoItem filename must be a finalized audio file");
        }
        long created = item.createdMs > 0L ? item.createdMs : System.currentTimeMillis();
        String id = item.id.trim().isEmpty() ? nextId("memo", created) : item.id.trim();
        String cleanTitle = sanitizeTitle(item.title);
        if (cleanTitle.isEmpty()) {
            cleanTitle = safeFile;
        }
        VoiceMemoItem stored = new VoiceMemoItem(
                id, safeFile, cleanTitle, created, item.durationMs, item.sizeBytes);

        // Replace existing entry if same id, otherwise insert newest-first at index 0
        for (int i = 0; i < voiceMemos.size(); i++) {
            if (voiceMemos.get(i).id.equals(id)) {
                voiceMemos.remove(i);
                break;
            }
        }
        voiceMemos.add(0, stored);
        revision++;
        ensureBaseDir();
        writeMemosIndex();
        return stored;
    }

    public synchronized VoiceMemoItem findVoiceMemo(String id) {
        if (id == null) return null;
        for (VoiceMemoItem item : voiceMemos) {
            if (item.id.equals(id)) return item;
        }
        return null;
    }

    /**
     * Removes a voice memo from the index and safely deletes its backing {@code .m4a} file
     * inside {@code baseDir}.
     */
    public synchronized boolean deleteVoiceMemo(String id) {
        if (id == null || id.isEmpty()) return false;
        VoiceMemoItem removed = null;
        for (Iterator<VoiceMemoItem> it = voiceMemos.iterator(); it.hasNext(); ) {
            VoiceMemoItem item = it.next();
            if (item.id.equals(id)) {
                removed = item;
                it.remove();
                break;
            }
        }
        if (removed == null) return false;

        File audioFile = getMemoFile(removed.filename);
        if (audioFile != null && audioFile.isFile()) {
            try {
                File canonicalBase = baseDir.getCanonicalFile();
                File canonicalAudio = audioFile.getCanonicalFile();
                File parent = canonicalAudio.getParentFile();
                if (parent != null && parent.equals(canonicalBase)) {
                    //noinspection ResultOfMethodCallIgnored
                    canonicalAudio.delete();
                }
            } catch (IOException ignored) {
                // Fallback direct check when canonical resolution unavailable
                File parent = audioFile.getParentFile();
                if (parent != null && parent.equals(baseDir)) {
                    //noinspection ResultOfMethodCallIgnored
                    audioFile.delete();
                }
            }
        }

        revision++;
        ensureBaseDir();
        writeMemosIndex();
        return true;
    }

    public synchronized List<VoiceMemoItem> listVoiceMemos() {
        return Collections.unmodifiableList(new ArrayList<>(voiceMemos));
    }

    /**
     * Returns true if {@code filename} is a temporary staging file ({@code .part} in-progress
     * recording or {@code .tmp} atomic write buffer) that must never be indexed or exposed.
     */
    public static boolean isTemporaryFilename(String filename) {
        if (filename == null) return false;
        String low = filename.trim().toLowerCase(Locale.US);
        return low.endsWith(".part") || low.endsWith(".tmp");
    }

    /**
     * Lists finalized audio clip files inside {@code baseDir}, strictly excluding in-progress
     * {@code .part} recordings and {@code .tmp} staging files.
     */
    public synchronized List<File> listExposedAudioFiles() {
        List<File> out = new ArrayList<>();
        if (!baseDir.isDirectory()) return out;
        File[] files = baseDir.listFiles();
        if (files == null) return out;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (isTemporaryFilename(name)) continue;
            String low = name.toLowerCase(Locale.US);
            if (low.endsWith(".m4a") || low.endsWith(".aac") || low.endsWith(".wav")) {
                out.add(f);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ Checklists API

    public synchronized ChecklistItem addChecklistItem(String text) {
        String clean = sanitizeTitle(text);
        if (clean.isEmpty()) return null;
        long now = System.currentTimeMillis();
        String id = nextId("chk", now);
        ChecklistItem item = new ChecklistItem(id, clean, false, now);
        checklists.add(0, item);
        revision++;
        ensureBaseDir();
        writeChecklistsFiles();
        return item;
    }

    public synchronized boolean toggleChecklistItem(String id) {
        if (id == null || id.isEmpty()) return false;
        for (int i = 0; i < checklists.size(); i++) {
            ChecklistItem cur = checklists.get(i);
            if (cur.id.equals(id)) {
                checklists.set(i, new ChecklistItem(cur.id, cur.text, !cur.done, cur.createdMs));
                revision++;
                ensureBaseDir();
                writeChecklistsFiles();
                return true;
            }
        }
        return false;
    }

    public synchronized boolean deleteChecklistItem(String id) {
        if (id == null || id.isEmpty()) return false;
        boolean removed = false;
        for (Iterator<ChecklistItem> it = checklists.iterator(); it.hasNext(); ) {
            if (it.next().id.equals(id)) {
                it.remove();
                removed = true;
                break;
            }
        }
        if (!removed) return false;
        revision++;
        ensureBaseDir();
        writeChecklistsFiles();
        return true;
    }

    public synchronized int clearCompletedChecklists() {
        int removed = 0;
        for (Iterator<ChecklistItem> it = checklists.iterator(); it.hasNext(); ) {
            if (it.next().done) {
                it.remove();
                removed++;
            }
        }
        if (removed > 0) {
            revision++;
            ensureBaseDir();
            writeChecklistsFiles();
        }
        return removed;
    }

    public synchronized List<ChecklistItem> listChecklists() {
        return Collections.unmodifiableList(new ArrayList<>(checklists));
    }

    /**
     * Generates a clean, human-readable Markdown checklist suitable for viewing, copying,
     * or downloading on iPhone Safari / Apple Notes.
     */
    public synchronized String exportChecklistsMarkdown() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("# iWear Link Checklists\n\n");

        List<ChecklistItem> open = new ArrayList<>();
        List<ChecklistItem> done = new ArrayList<>();
        for (ChecklistItem item : checklists) {
            if (item.done) done.add(item);
            else open.add(item);
        }

        if (open.isEmpty() && done.isEmpty()) {
            sb.append("_No checklist items yet._\n");
            return sb.toString();
        }

        if (!open.isEmpty()) {
            sb.append("## Open (").append(open.size()).append(")\n");
            for (ChecklistItem item : open) {
                sb.append("- [ ] ").append(item.text).append('\n');
            }
            sb.append('\n');
        }

        if (!done.isEmpty()) {
            sb.append("## Completed (").append(done.size()).append(")\n");
            for (ChecklistItem item : done) {
                sb.append("- [x] ").append(item.text).append('\n');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ Sanitization & Helpers

    /**
     * Cleans user-entered titles and checklist entries: replaces control/newline characters with
     * spaces, collapses repeated whitespace, trims ends, and caps length safely while keeping
     * punctuation, quotes, slashes, and UTF-8 emoji intact.
     */
    public static String sanitizeTitle(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_TITLE_LENGTH));
        boolean prevSpace = true; // trims leading whitespace automatically
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
            if (sb.length() >= MAX_TITLE_LENGTH) {
                break;
            }
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') {
            end--;
        }
        // Avoid splitting a trailing UTF-16 high surrogate when clamped at MAX_TITLE_LENGTH
        if (end > 0 && Character.isHighSurrogate(sb.charAt(end - 1))) {
            end--;
        }
        return sb.substring(0, end);
    }

    private synchronized String nextId(String prefix, long tsMs) {
        idSeq++;
        return prefix + "_" + tsMs + "_" + idSeq;
    }

    private static String safeBasename(String filename) {
        if (filename == null) return "";
        String s = filename.trim().replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        if (s.isEmpty() || ".".equals(s) || "..".equals(s)) return "";
        return s;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private void ensureBaseDir() {
        if (!baseDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            baseDir.mkdirs();
        }
    }

    private static String readUtf8File(File file) {
        if (file == null || !file.isFile()) return null;
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static void writeUtf8FileAtomic(File target, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        } catch (IOException e) {
            // Remove partial or failed staging .tmp file before direct fallback write
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(bytes);
            } catch (IOException ignored) {
            }
            return;
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(bytes);
            } catch (IOException ignored) {
            } finally {
                if (tmp.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        }
    }

    private static List<?> extractArray(Object parsed, String key) {
        if (parsed instanceof List) {
            return (List<?>) parsed;
        }
        if (parsed instanceof Map) {
            Object v = ((Map<?, ?>) parsed).get(key);
            if (v instanceof List) return (List<?>) v;
        }
        return null;
    }

    private static String asString(Object o) {
        return (o instanceof String) ? (String) o : "";
    }

    private static long asLong(Object o, long def) {
        if (o instanceof Number) return ((Number) o).longValue();
        if (o instanceof String) {
            try { return Long.parseLong(((String) o).trim()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static boolean asBoolean(Object o, boolean def) {
        if (o instanceof Boolean) return (Boolean) o;
        return def;
    }

    // ------------------------------------------------------------------ Minimal RFC-8259 JSON

    /**
     * Zero-dependency JSON string escaper & recursive-descent parser supporting objects, arrays,
     * strings (with full escape + Unicode hex escape decoding), numbers, booleans, and null.
     */
    private static final class JsonMini {
        private static final char[] HEX = "0123456789abcdef".toCharArray();
        private final String src;
        private int pos;

        private JsonMini(String src) {
            this.src = src;
        }

        static void appendString(StringBuilder sb, String val) {
            sb.append('"');
            if (val != null) {
                for (int i = 0; i < val.length(); i++) {
                    char c = val.charAt(i);
                    switch (c) {
                        case '"':  sb.append("\\\""); break;
                        case '\\': sb.append("\\\\"); break;
                        case '\b': sb.append("\\b");  break;
                        case '\f': sb.append("\\f");  break;
                        case '\n': sb.append("\\n");  break;
                        case '\r': sb.append("\\r");  break;
                        case '\t': sb.append("\\t");  break;
                        default:
                            if (c < 0x20) {
                                sb.append("\\u00");
                                sb.append(HEX[(c >> 4) & 0xF]);
                                sb.append(HEX[c & 0xF]);
                            } else {
                                sb.append(c);
                            }
                            break;
                    }
                }
            }
            sb.append('"');
        }

        static Object parse(String text) {
            if (text == null) return null;
            try {
                JsonMini p = new JsonMini(text);
                p.skipWs();
                if (p.eof()) return null;
                return p.readValue();
            } catch (RuntimeException e) {
                return null;
            }
        }

        private Object readValue() {
            skipWs();
            if (eof()) throw new IllegalArgumentException("Unexpected EOF");
            char c = src.charAt(pos);
            switch (c) {
                case '{': return readObject();
                case '[': return readArray();
                case '"': return readString();
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return null;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) return readNumber();
                    throw new IllegalArgumentException("Unexpected char: " + c);
            }
        }

        private Map<String, Object> readObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (!eof() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (!eof()) {
                skipWs();
                if (eof() || src.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected string key");
                }
                String key = readString();
                skipWs();
                if (eof() || src.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':'");
                }
                pos++;
                Object val = readValue();
                map.put(key, val);
                skipWs();
                if (eof()) throw new IllegalArgumentException("Unterminated object");
                char sep = src.charAt(pos);
                if (sep == '}') {
                    pos++;
                    return map;
                }
                if (sep != ',') throw new IllegalArgumentException("Expected ',' or '}'");
                pos++;
            }
            throw new IllegalArgumentException("Unterminated object");
        }

        private List<Object> readArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (!eof() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (!eof()) {
                list.add(readValue());
                skipWs();
                if (eof()) throw new IllegalArgumentException("Unterminated array");
                char sep = src.charAt(pos);
                if (sep == ']') {
                    pos++;
                    return list;
                }
                if (sep != ',') throw new IllegalArgumentException("Expected ',' or ']'");
                pos++;
            }
            throw new IllegalArgumentException("Unterminated array");
        }

        private String readString() {
            pos++; // opening '"'
            StringBuilder sb = new StringBuilder();
            while (!eof()) {
                char c = src.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (eof()) throw new IllegalArgumentException("Unterminated escape");
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"':  sb.append('"');  break;
                        case '\\': sb.append('\\'); break;
                        case '/':  sb.append('/');  break;
                        case 'b':  sb.append('\b'); break;
                        case 'f':  sb.append('\f'); break;
                        case 'n':  sb.append('\n'); break;
                        case 'r':  sb.append('\r'); break;
                        case 't':  sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > src.length()) {
                                throw new IllegalArgumentException("Short unicode escape");
                            }
                            int code = Integer.parseInt(src.substring(pos, pos + 4), 16);
                            sb.append((char) code);
                            pos += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("Invalid escape: \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Number readNumber() {
            int start = pos;
            boolean isFloat = false;
            if (!eof() && src.charAt(pos) == '-') pos++;
            while (!eof() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
            if (!eof() && src.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (!eof() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
            }
            if (!eof() && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (!eof() && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) pos++;
                while (!eof() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
            }
            String token = src.substring(start, pos);
            return isFloat ? Double.valueOf(token) : Long.valueOf(token);
        }

        private void expect(String lit) {
            if (!src.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Expected " + lit);
            }
            pos += lit.length();
        }

        private void skipWs() {
            while (!eof()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }

        private boolean eof() {
            return pos >= src.length();
        }
    }
}
