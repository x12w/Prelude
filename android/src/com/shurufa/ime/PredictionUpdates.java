package com.shurufa.ime;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.content.UriPermission;
import android.database.Cursor;
import android.provider.DocumentsContract;
import android.util.AtomicFile;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** IME, settings and JobService share one process. Only this queue changes the active pack.
 * The serialized on-device copy includes the subscription, so a crash can't attach a new
 * document to the previous version. The document itself is always opened read-only. */
final class PredictionUpdates {
    static final ExecutorService IO = Executors.newSingleThreadExecutor();
    // A slow cloud-backed document must never delay revoking local history grants.
    static final ExecutorService REVIEW = Executors.newSingleThreadExecutor();
    private static final ThreadPoolExecutor PROVIDER = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(1));
    static { PROVIDER.allowCoreThreadTimeOut(true); }
    static final int JOB = 27121;
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int FORMAT = 0x50575731;
    private static final int DIRECTORY_FORMAT = 0x50575732;
    private static final String FILENAME = "Prelude.tsv";
    private static final String GRANT = "word_grant_";
    static final String MODEL_DAYS = "model_days", WORD_DAYS = "word_days";
    private static final Pack NONE = new Pack("", null, WordPack.EMPTY);
    private static volatile Pack active;
    private static volatile boolean damaged;

    static final class Pack {
        final String source;
        final byte[] bytes;
        final WordPack words;
        final boolean directory;
        Pack(String source, byte[] bytes, WordPack words) { this(source, bytes, words, false); }
        Pack(String source, byte[] bytes, WordPack words, boolean directory) {
            this.source = source;
            this.directory = directory;
            this.bytes = bytes;
            this.words = words;
        }
        boolean followed() { return !source.isEmpty(); }
    }

    static Pack current() { return active == null ? NONE : active; }
    static boolean damaged() { return damaged; }

    static SharedPreferences status(Context c) {
        return c.getSharedPreferences("prediction_status", Context.MODE_PRIVATE);
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    private static AtomicFile file(Context c) {
        return new AtomicFile(new File(c.getFilesDir(), "words.bin"));
    }

    // Initial load may race the IME, but it never blocks on a document provider.
    private static synchronized void loadLocal(Context c) {
        if (active == null) {
            active = NONE;
            try (DataInputStream in = new DataInputStream(file(c).openRead())) {
                int format = in.readInt();
                if (format != FORMAT && format != DIRECTORY_FORMAT) throw new IOException();
                String source = in.readUTF();
                if (!source.isEmpty() && !"content".equals(Uri.parse(source).getScheme())) throw new IOException();
                byte[] bytes = WordPack.readBytes(in);
                active = new Pack(source, bytes, WordPack.parse(bytes), format == DIRECTORY_FORMAT);
            } catch (FileNotFoundException empty) {
                damaged = file(c).getBaseFile().exists();
            } catch (IOException | RuntimeException invalid) {
                damaged = true;
            }
            releaseUnusedGrants(c);
        }
    }

    static void attach(Context c, Engine engine) {
        loadLocal(c);
        OfficialWords.attach(c);
        if (engine != null) {
            interests(c);
            engine.install(merged());
        }
    }

    private static final String INTERESTS="zh_interest_packs";
    private static InterestCatalog.Selection interestWords,mergedInterests;
    private static volatile boolean interestError;

    static Set<String> chosenInterests(Context c) {
        String ids=prefs(c).getString(INTERESTS,"");
        Set<String> chosen=new LinkedHashSet<>();
        if (!ids.isEmpty()) java.util.Collections.addAll(chosen,ids.split(" "));
        return chosen;
    }

    static boolean interestError() { return interestError; }

    static InterestCatalog.Assets interestAssets(final Context c) {
        return new InterestCatalog.Assets() {
            public InputStream open(String name) throws IOException { return c.getAssets().open(name); }
        };
    }

    // Only the Chinese decoder and the isolated Pinyin trial need these assets at startup.
    static synchronized InterestCatalog.Selection interests(Context c) {
        if (interestWords==null) {
            try {
                Set<String> ids=chosenInterests(c);
                interestWords=InterestCatalog.loadSelected(interestAssets(c),ids);
                interestError=interestWords.packCount!=ids.size();
            } catch (IOException | RuntimeException damagedAsset) {
                interestError=true;
                interestWords=InterestCatalog.Selection.NONE;
            }
        }
        return interestWords;
    }

    /** Called on IO. Selection IDs survive APK updates, independently of words.bin and its grants. */
    static void saveInterests(Context c, InterestCatalog catalog, Set<String> expected,
                              Set<String> chosen) throws IOException {
        if (!catalog.packs.keySet().containsAll(chosen)) throw new IOException("Unknown dictionary");
        attach(c,null);
        InterestCatalog.Selection next=catalog.selection(chosen);
        Set<String> ordered=new LinkedHashSet<>(catalog.packs.keySet());
        ordered.retainAll(chosen);
        synchronized (PredictionUpdates.class) {
            if (!expected.equals(chosenInterests(c))) throw new IOException("Selection changed");
            SharedPreferences p=prefs(c);
            String old=p.getString(INTERESTS,"");
            if (!p.edit().putString(INTERESTS,String.join(" ",ordered)).commit()) {
                // SharedPreferences updates memory before reporting a failed disk write.
                p.edit().putString(INTERESTS,old).apply();
                throw new IOException("Cannot save interest dictionaries");
            }
            interestWords=next;
            interestError=false;
        }
        reinstall(c,false);
    }

    private static volatile WordPack mergedCache = WordPack.EMPTY;
    private static WordPack mergedLocal, mergedOfficial;
    private static java.util.Set<String> mergedSuppression;

    /** 同形词依次采用个人词库、主动选择的兴趣词库、官方新词。 */
    static synchronized WordPack merged() {
        WordPack l = current().words, o = OfficialWords.words();
        InterestCatalog.Selection selected=interestWords==null ? InterestCatalog.Selection.NONE : interestWords;
        java.util.Set<String> suppression = WordPack.suppressed;
        if (l != mergedLocal || o != mergedOfficial || selected != mergedInterests || suppression != mergedSuppression) {
            mergedCache = selected.merge(l, o);
            mergedInterests=selected;
            mergedLocal = l; mergedOfficial = o;
            mergedSuppression = suppression;
        }
        return mergedCache;
    }

    /** 官方新词变了：重新装入引擎 */
    static void reinstall(Context c, boolean urgent) {
        if (ShurufaIME.engine() != null) ShurufaIME.installUpdate(merged(), null, -1, urgent);
    }

    private static final class MissingWordFile extends IOException {
        MissingWordFile() { super("请确认所选文件夹顶层只有一个名为 Prelude.tsv 的词库文件"); }
    }

    // A sync client may replace the file and its document ID. In the explicitly
    // chosen directory, resolve one fixed child by name on every check. Never
    // descend into subdirectories or open a different file.
    private static Uri wordFile(Context c, Uri tree) throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, DocumentsContract.getTreeDocumentId(tree));
        String[] fields = {DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_MIME_TYPE};
        String id = null;
        try (Cursor rows = c.getContentResolver().query(children, fields, null, null, null)) {
            if (rows == null) throw new IOException("无法读取更新文件夹");
            while (rows.moveToNext()) {
                if (!FILENAME.equals(rows.getString(0))) continue;
                if (id != null || rows.isNull(1) || rows.getString(1).isEmpty() ||
                        DocumentsContract.Document.MIME_TYPE_DIR.equals(rows.getString(2)))
                    throw new MissingWordFile();
                id = rows.getString(1);
            }
        }
        if (id == null) throw new MissingWordFile();
        return DocumentsContract.buildDocumentUriUsingTree(tree, id);
    }

    private static boolean hasReadGrant(Context c, Uri source) {
        for (UriPermission p : c.getContentResolver().getPersistedUriPermissions())
            if (p.isReadPermission() && source.equals(p.getUri())) return true;
        return false;
    }

    static Pack read(Context c, Uri uri, boolean directory) throws IOException {
        if (uri == null || !"content".equals(uri.getScheme()) || uri.toString().length() > 4096)
            throw new IOException("请选择系统文件管理器中的词库");
        final Context app = c.getApplicationContext();
        Future<byte[]> pending;
        try {
            pending = PROVIDER.submit(new Callable<byte[]>() {
                public byte[] call() throws IOException {
                    Uri document = directory ? wordFile(app, uri) : uri;
                    try (InputStream in = app.getContentResolver().openInputStream(document)) {
                        return WordPack.readBytes(in);
                    }
                }
            });
        } catch (RejectedExecutionException busy) {
            throw new IOException("文件来源暂时无响应，请稍后重试");
        }
        byte[] bytes;
        try {
            bytes = pending.get(12, TimeUnit.SECONDS);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof MissingWordFile) throw (MissingWordFile) failed.getCause();
            throw new IOException("无法读取文件，请检查授权和文件大小");
        } catch (TimeoutException timeout) {
            throw new IOException("读取词库超时，请检查文件来源");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("已停止读取词库");
        } finally {
            pending.cancel(true);
            PROVIDER.purge();
        }
        return new Pack(uri.toString(), bytes, WordPack.parse(bytes), directory);
    }

    private static String grantKey(String source) {
        return GRANT + WordPack.sha256(source.getBytes(StandardCharsets.UTF_8));
    }

    // A killed process may not get to release the old permission, and an unreadable
    // local pack no longer has a trustworthy source URI. Journal only a fingerprint
    // before taking our grant. Never touch grants belonging to other features.
    private static void releaseUnusedGrants(Context c) {
        SharedPreferences s = status(c);
        HashSet<String> unused = new HashSet<>();
        String keep = grantKey(current().source);
        for (String key : s.getAll().keySet())
            if (key.startsWith(GRANT) && !key.equals(keep)) unused.add(key);
        if (unused.isEmpty()) return;
        try {
            for (UriPermission p : c.getContentResolver().getPersistedUriPermissions()) {
                String source = p.getUri().toString();
                if (p.isReadPermission() && unused.remove(grantKey(source))) release(c, source);
            }
            SharedPreferences.Editor edit = s.edit();
            for (String key : unused) edit.remove(key);
            edit.apply();
        } catch (RuntimeException unavailable) { /* retry on the next cold start */ }
    }

    private static void release(Context c, String uri) {
        if (uri.isEmpty()) return;
        try {
            Uri source = Uri.parse(uri);
            if (hasReadGrant(c, source)) c.getContentResolver().releasePersistableUriPermission(source, READ);
            status(c).edit().remove(grantKey(uri)).apply();
        } catch (RuntimeException unavailable) { /* keep marker for a retry */ }
    }

    private static void publish(Context c, Pack next) throws IOException {
        AtomicFile f = file(c);
        if (next == NONE) {
            f.delete();
            if (f.getBaseFile().exists()) throw new IOException("无法移除词库");
        } else {
            FileOutputStream stream = f.startWrite();
            try {
                DataOutputStream out = new DataOutputStream(stream);
                out.writeInt(next.directory ? DIRECTORY_FORMAT : FORMAT);
                out.writeUTF(next.source);
                out.write(next.bytes);
                out.flush();
                stream.getFD().sync();
                f.finishWrite(stream);
            } catch (IOException | RuntimeException failed) {
                f.failWrite(stream);
                throw new IOException("无法保存词库，已保留当前版本");
            }
        }
        Pack previous = current();
        active = next;
        damaged = false;
        reinstall(c, next == NONE);
        if (!previous.source.equals(next.source)) release(c, previous.source);
    }

    // User confirmation is bound to the exact preview bytes. A different file at the same
    // URI cannot silently replace those bytes during import.
    static void install(Context c, Pack preview, boolean follow) throws IOException {
        attach(c, null);
        preview.words.replaces(current().words);
        try {
            if (follow) {
                if (!status(c).edit().putBoolean(grantKey(preview.source), true).commit())
                    throw new IOException("无法保存跟踪信息，已保留原词库");
                try {
                    Uri source = Uri.parse(preview.source);
                    c.getContentResolver().takePersistableUriPermission(source, READ);
                    if (!hasReadGrant(c, source)) throw new SecurityException();
                } catch (RuntimeException e) { throw new IOException("此来源无法长期授权，可重新选择并仅导入一次"); }
            }
            publish(c, follow ? preview : new Pack("", preview.bytes, preview.words));
        } finally {
            if (follow && !preview.source.equals(current().source)) release(c, preview.source);
        }
        status(c).edit().putLong("checked", System.currentTimeMillis()).remove("issue").apply();
        schedule(c);
    }

    static void remove(Context c, boolean keepWords) throws IOException {
        attach(c, null);
        Pack p = current();
        publish(c, keepWords && p != NONE ? new Pack("", p.bytes, p.words) : NONE);
        status(c).edit().remove("checked").remove("issue").apply();
        schedule(c);
    }

    static String check(Context c, boolean force, Stop stop) {
        Pack old = current();
        if (!old.followed()) return "尚未跟踪词库文件";
        long now = System.currentTimeMillis();
        SharedPreferences s = status(c);
        if (!force && !ReviewHistory.due(s.getLong("checked", 0L), prefs(c).getInt(WORD_DAYS, 7), now)) return "";
        String result;
        try {
            Uri uri = Uri.parse(old.source);
            if (!hasReadGrant(c, uri)) {
                result = "读取授权已失效，已保留原词库。请重新选择文件或更新文件夹并确认跟踪";
                s.edit().putLong("checked", now).putString("issue", result).apply();
                return result;
            }
            Pack next = read(c, uri, old.directory);
            if (stop.cancelled || current() != old) return "";
            if (next.words.replaces(old.words)) {
                publish(c, next);
                result = "已更新到版本 " + next.words.version;
            } else result = "词库已是当前版本";
            s.edit().putLong("checked", now).remove("issue").apply();
        } catch (IOException | RuntimeException failed) {
            if (stop.cancelled) return "";
            result = "更新失败，保留原词库。请检查" + (old.directory ? "文件夹内的 Prelude.tsv" : "原文件") + "和版本号";
            s.edit().putLong("checked", now).putString("issue", result).apply();
        }
        return result;
    }

    static final class Stop { volatile boolean cancelled; }

    static void onUse(Context context) {
        final Context c = context.getApplicationContext();
        IO.execute(new Runnable() {
            public void run() {
                maintain(c, new Stop());
                schedule(c);
            }
        });
    }

    static void maintain(Context c, Stop stop) {
        if (stop.cancelled || !InputChoices.uses(prefs(c),"zh",InputChoices.DICTIONARY)) return;
        attach(c, null);
        UserModel u = ShurufaIME.userStore(c);
        int days = prefs(c).getInt(MODEL_DAYS, 7);
        long now = System.currentTimeMillis();
        if (!stop.cancelled && !u.reviewed().selected.isEmpty() && ReviewHistory.due(u.reviewed().trainedAt, days, now)) {
            try {
                // Changing trainedAt invalidates the live index. Only the decoder thread
                // materializes it, so maintenance never races a query or loads a second LM.
                u.updateReviewed(ShurufaIME.userFile(c), null, false, days, now);
                status(c).edit().remove("history_error").apply();
            } catch (IOException failed) {
                status(c).edit().putBoolean("history_error", true).apply();
            }
        }
        if (!stop.cancelled) check(c, false, stop);
        if (!stop.cancelled && OfficialWords.enabled(c)) OfficialWords.check(c, false);
        if (!stop.cancelled && ModelUpdates.enabled(c)) ModelUpdates.check(c, false);
    }

    static synchronized void schedule(Context c) {
        boolean wanted = InputChoices.uses(prefs(c),"zh",InputChoices.DICTIONARY) && ((prefs(c).getInt(MODEL_DAYS, 7) > 0 && !ShurufaIME.userStore(c).reviewed().selected.isEmpty())
                || (prefs(c).getInt(WORD_DAYS, 7) > 0 && current().followed())
                || (OfficialWords.enabled(c) && prefs(c).getInt(OfficialWords.DAYS, 7) > 0)
                || (ModelUpdates.enabled(c) && prefs(c).getInt(ModelUpdates.DAYS, 7) > 0));
        boolean success = true;
        try {
            JobScheduler scheduler = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            boolean pending = false;
            for (JobInfo job : scheduler.getAllPendingJobs()) if (job.getId() == JOB) pending = true;
            if (!wanted && pending) scheduler.cancel(JOB);
            if (wanted && !pending) {
                JobInfo job = new JobInfo.Builder(JOB, new ComponentName(c, PredictionJob.class))
                        .setPeriodic(ReviewHistory.DAY).build();
                success = scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS;
            }
        } catch (RuntimeException denied) { success = !wanted; }
        status(c).edit().putBoolean("job_unavailable", !success).apply();
    }
}
