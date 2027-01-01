package com.shurufa.ime;

import android.content.Context;
import android.net.Uri;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Restrict local file selection to content providers. A stalled source
 * must not block the decoder, the main queue or future imports indefinitely. */
final class DocumentIO {
    private DocumentIO() {}
    private static final ThreadPoolExecutor PROVIDER = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(1));
    static { PROVIDER.allowCoreThreadTimeOut(true); }

    static boolean valid(Uri uri) {
        return uri != null && "content".equals(uri.getScheme()) && uri.toString().length() <= 4096;
    }

    static byte[] read(Context context, final Uri uri, final int limit) throws IOException {
        if (!valid(uri)) throw new IOException("无法读取文件，请检查授权和文件大小");
        final Context app = context.getApplicationContext();
        return run(new Callable<byte[]>() {
            public byte[] call() throws IOException {
                try (InputStream in = app.getContentResolver().openInputStream(uri)) {
                    return ExtensionFiles.read(in, limit);
                }
            }
        }, false);
    }

    // Only this typed exception can cross the provider boundary verbatim.
    static final class MissingDocument extends IOException {
        MissingDocument(String reason) { super(reason); }
    }

    static byte[] run(Callable<byte[]> operation, boolean words) throws IOException {
        Future<byte[]> pending;
        try {
            pending = PROVIDER.submit(operation);
        } catch (RejectedExecutionException busy) {
            throw new IOException("文件来源暂时无响应，请稍后重试");
        }
        try {
            return pending.get(12, TimeUnit.SECONDS);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof MissingDocument) throw (MissingDocument) failed.getCause();
            throw new IOException("无法读取文件，请检查授权和文件大小");
        } catch (TimeoutException timeout) {
            throw new IOException(words ? "读取词库超时，请检查文件来源" : "文件来源暂时无响应，请稍后重试");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(words ? "已停止读取词库" : "操作失败，请检查文件和存储空间");
        } finally {
            pending.cancel(true);
            PROVIDER.purge();
        }
    }
}
