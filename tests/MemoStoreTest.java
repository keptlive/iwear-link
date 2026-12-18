import com.iwearlink.watch.MemoStore;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * Host JVM unit tests for MemoStore (pure Java, zero Android imports).
 *
 * Run:
 *   javac -source 17 -target 17 -d /tmp/sub4-test src/com/iwearlink/watch/MemoStore.java tests/MemoStoreTest.java
 *   java -cp /tmp/sub4-test MemoStoreTest
 */
public final class MemoStoreTest {

    private static int checks = 0;

    private static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
    }

    private static String readUtf8(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static void writeBytes(File f, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    public static void main(String[] args) throws Exception {
        File tmpRoot = Files.createTempDirectory("iwear_memostore_test_").toFile();
        File baseDir = new File(tmpRoot, "memos");
        File outsideSecret = new File(tmpRoot, "outside.m4a");

        try {
            // 1. sanitizeTitle edge cases
            check("".equals(MemoStore.sanitizeTitle(null)), "sanitizeTitle null -> empty");
            check("".equals(MemoStore.sanitizeTitle("   \t\r\n  ")), "sanitizeTitle whitespace -> empty");
            check("Hello World".equals(MemoStore.sanitizeTitle("  Hello\n\t  World\r ")),
                    "sanitizeTitle collapses whitespace & control chars");
            String tricky = "Buy \"oat\" milk \\ bread [2] {ok} \uD83C\uDF4E";
            check(tricky.equals(MemoStore.sanitizeTitle("  " + tricky + "  ")),
                    "sanitizeTitle preserves quotes, backslashes, brackets, emoji");
            StringBuilder overlong = new StringBuilder();
            for (int i = 0; i < 65; i++) overlong.append("a\uD83C\uDF55"); // 65 * 3 = 195 chars with surrogate pairs
            String clamped = MemoStore.sanitizeTitle(overlong.toString());
            check(clamped.length() <= 120 && clamped.length() >= 118, "sanitizeTitle clamps length <= 120");
            check(!Character.isHighSurrogate(clamped.charAt(clamped.length() - 1)),
                    "sanitizeTitle never leaves dangling UTF-16 high surrogate");

            // 2. Empty load on non-existent directory succeeds cleanly
            MemoStore store = new MemoStore(baseDir);
            store.load();
            check(store.listVoiceMemos().isEmpty(), "initial memos empty");
            check(store.listChecklists().isEmpty(), "initial checklists empty");

            // 3. Checklist add, blank rejection, toggle, delete, clearCompletedChecklists & checklists.txt
            check(store.addChecklistItem("   \n\t ") == null, "blank checklist item rejected");
            MemoStore.ChecklistItem c1 = store.addChecklistItem("Groceries: \"oat\" milk \\ eggs \uD83E\uDD5A");
            MemoStore.ChecklistItem c2 = store.addChecklistItem("Call back Alex");
            MemoStore.ChecklistItem c3 = store.addChecklistItem("Idea: watch QR export / notes");
            check(c1 != null && c2 != null && c3 != null, "three checklist items added");
            check(!c1.id.equals(c2.id) && !c2.id.equals(c3.id), "unique checklist IDs within same ms");
            check(store.listChecklists().size() == 3, "checklist size == 3");

            // Verify checklists.txt auto-generated immediately on disk
            File txtFile = store.getChecklistsTextFile();
            check(txtFile.isFile(), "checklists.txt auto-generated");
            String mdInitial = readUtf8(txtFile);
            check(mdInitial.contains("# iWear Link Checklists"), "markdown header present");
            check(mdInitial.contains("- [ ] Groceries: \"oat\" milk \\ eggs \uD83E\uDD5A"), "open item with quotes/slash/emoji in checklists.txt");
            check(mdInitial.contains("- [ ] Call back Alex"), "second open item in checklists.txt");

            // Toggle c2 -> done
            check(store.toggleChecklistItem(c2.id), "toggle c2 returns true");
            check(!store.toggleChecklistItem("missing_id"), "toggle missing returns false");
            String mdAfterToggle = readUtf8(txtFile);
            check(mdAfterToggle.contains("## Completed (1)"), "completed section generated");
            check(mdAfterToggle.contains("- [x] Call back Alex"), "completed item marked [x] in checklists.txt");
            check(mdAfterToggle.equals(store.exportChecklistsMarkdown()), "disk checklists.txt matches exportChecklistsMarkdown()");

            // 4. Voice memo add + JSON round-trip with special chars/quotes/backslashes/emoji
            if (!baseDir.exists()) check(baseDir.mkdirs(), "create baseDir");
            File m1File = new File(baseDir, "memo_20261218_192000.m4a");
            File m2File = new File(baseDir, "memo_20261218_192105.m4a");
            writeBytes(m1File, new byte[]{0x00, 0x01, 0x02, 0x03, 0x04});
            writeBytes(m2File, new byte[]{0x10, 0x20, 0x30});

            String memoTitle1 = "Note \"Q4\" \\ Demo: [watch] {ok} \uD83C\uDF99";
            MemoStore.VoiceMemoItem m1 = store.addVoiceMemo(
                    "memo_20261218_192000.m4a", memoTitle1, 1797621600000L, 14500L, m1File.length());
            MemoStore.VoiceMemoItem m2 = store.addVoiceMemo(
                    "memo_20261218_192105.m4a", "Quick Errand", 1797621665000L, 3200L, m2File.length());
            check(store.listVoiceMemos().size() == 2, "two voice memos stored");
            check(store.listVoiceMemos().get(0).id.equals(m2.id), "newest voice memo first");

            // Explicit save() + full fresh reload into a second MemoStore instance
            store.save();
            MemoStore reloaded = new MemoStore(baseDir);
            reloaded.load();

            List<MemoStore.VoiceMemoItem> rMemos = reloaded.listVoiceMemos();
            check(rMemos.size() == 2, "reloaded voice memos count == 2");
            MemoStore.VoiceMemoItem rm1 = reloaded.findVoiceMemo(m1.id);
            check(rm1 != null, "findVoiceMemo located m1 after reload");
            check(memoTitle1.equals(rm1.title), "JSON round-trip preserved quotes/backslashes/brackets/emoji in memo title");
            check("memo_20261218_192000.m4a".equals(rm1.filename), "memo filename round-tripped");
            check(rm1.createdMs == 1797621600000L && rm1.durationMs == 14500L && rm1.sizeBytes == 5L,
                    "memo numeric fields round-tripped");

            List<MemoStore.ChecklistItem> rChecks = reloaded.listChecklists();
            check(rChecks.size() == 3, "reloaded checklists count == 3");
            boolean foundC1 = false;
            boolean foundC2Done = false;
            for (MemoStore.ChecklistItem ci : rChecks) {
                if (ci.id.equals(c1.id)) {
                    check(c1.text.equals(ci.text) && !ci.done, "checklist quotes/backslash/emoji & done=false round-tripped");
                    foundC1 = true;
                }
                if (ci.id.equals(c2.id)) {
                    check(ci.done, "checklist done=true round-tripped");
                    foundC2Done = true;
                }
            }
            check(foundC1 && foundC2Done, "all checklist items verified after JSON reload");

            // 5. Voice memo delete removes metadata AND deletes .m4a file safely
            check(m1File.isFile(), "m1File exists before delete");
            check(reloaded.deleteVoiceMemo(m1.id), "deleteVoiceMemo(m1) returns true");
            check(!m1File.exists(), "m1File deleted from disk");
            check(m2File.isFile(), "m2File untouched when deleting m1");
            check(reloaded.listVoiceMemos().size() == 1, "one voice memo remains");
            check(!reloaded.deleteVoiceMemo("nonexistent"), "deleteVoiceMemo nonexistent returns false");

            // Verify deletion persisted to memos_index.json
            MemoStore afterDel = new MemoStore(baseDir);
            afterDel.load();
            check(afterDel.listVoiceMemos().size() == 1 && afterDel.findVoiceMemo(m1.id) == null,
                    "deleted memo absent after reload");

            // 6. Path-traversal protection: cannot delete files outside baseDir
            writeBytes(outsideSecret, new byte[]{1, 2, 3});
            MemoStore.VoiceMemoItem sneaky = afterDel.addVoiceMemo(
                    "../outside.m4a", "Traversal Test", 1797621700000L, 1000L, 3L);
            check("outside.m4a".equals(sneaky.filename), "filename sanitized to basename");
            check(afterDel.deleteVoiceMemo(sneaky.id), "sneaky memo deleted from index");
            check(outsideSecret.isFile(), "file outside baseDir NOT deleted");

            // 7. Checklist delete + clearCompletedChecklists + empty markdown
            check(reloaded.deleteChecklistItem(c3.id), "deleteChecklistItem(c3) returns true");
            check(!reloaded.deleteChecklistItem("missing"), "deleteChecklistItem missing returns false");
            check(reloaded.clearCompletedChecklists() == 1, "clearCompletedChecklists removed 1 done item");
            check(reloaded.clearCompletedChecklists() == 0, "second clearCompletedChecklists removes 0");
            check(reloaded.listChecklists().size() == 1 && reloaded.listChecklists().get(0).id.equals(c1.id),
                    "only open c1 remains after clearDone");
            String mdAfterClear = readUtf8(txtFile);
            check(!mdAfterClear.contains("Call back Alex") && mdAfterClear.contains("Groceries:"),
                    "checklists.txt updated after clearCompletedChecklists");

            check(reloaded.deleteChecklistItem(c1.id), "delete final checklist item");
            check(readUtf8(txtFile).contains("_No checklist items yet._"),
                    "empty checklists.txt renders friendly placeholder");

            // 8. RFC-8259 JSON escapes (Unicode hex escapes, surrogate pairs, forward slash, unknown extra fields)
            String handJson = "{\n"
                    + "  \"version\": 99,\n"
                    + "  \"extraMeta\": {\"nested\": [1, -2.5, true, false, null]},\n"
                    + "  \"items\": [\n"
                    + "    {\"id\": \"u1\", \"text\": \"\\u0041\\/B \\\"quoted\\\" \\uD83C\\uDF55\", \"done\": true, \"createdMs\": 123456, \"unknown\": [1,2]}\n"
                    + "  ]\n"
                    + "}\n";
            writeBytes(new File(baseDir, MemoStore.CHECKLISTS_JSON_FILE), handJson.getBytes(StandardCharsets.UTF_8));
            MemoStore unicodeLoad = new MemoStore(baseDir);
            unicodeLoad.load();
            check(unicodeLoad.listChecklists().size() == 1, "unicode/extra-field JSON loaded");
            MemoStore.ChecklistItem u1 = unicodeLoad.listChecklists().get(0);
            check("A/B \"quoted\" \uD83C\uDF55".equals(u1.text) && u1.done && u1.createdMs == 123456L,
                    "unicode escapes, surrogate pair emoji, and unknown fields parsed cleanly");

            // 9. Corrupt JSON handled safely without crashing
            writeBytes(new File(baseDir, MemoStore.MEMOS_INDEX_FILE), "{corrupt json".getBytes(StandardCharsets.UTF_8));
            writeBytes(new File(baseDir, MemoStore.CHECKLISTS_JSON_FILE), "[unterminated".getBytes(StandardCharsets.UTF_8));
            MemoStore corruptLoad = new MemoStore(baseDir);
            corruptLoad.load();
            check(corruptLoad.listVoiceMemos().isEmpty() && corruptLoad.listChecklists().isEmpty(),
                    "corrupt JSON degrades gracefully to empty lists");

            System.out.println("IWEAR_MEMOSTORE_VERIFIED checks=" + checks);
        } finally {
            deleteRecursive(tmpRoot);
        }
    }
}
