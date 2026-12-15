package com.shurufa.ime;

import android.content.ContentResolver;
import android.net.Uri;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.*;

/** The system document provider gets only the authenticated ciphertext. Keep provider
 * waits bounded and separate from the IME and training queues. No persistent URI grants. */
final class RecordDocuments {
    private static final ThreadPoolExecutor IO=new ThreadPoolExecutor(0,2,15,TimeUnit.SECONDS,new SynchronousQueue<Runnable>());
    static final class Busy extends IOException { }

    static boolean valid(Uri uri) {
        return uri!=null && "content".equals(uri.getScheme()) && uri.getAuthority()!=null
                && !uri.getAuthority().isEmpty() && uri.toString().length()<=4096;
    }

    private static <T> T run(Uri uri,Callable<T> action) throws IOException {
        if (!valid(uri)) throw new IOException();
        Future<T> future=null;
        try {
            future=IO.submit(action);
            return future.get(45,TimeUnit.SECONDS);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof IOException) throw (IOException)error.getCause();
            throw new IOException();
        } catch (RejectedExecutionException | TimeoutException unavailable) {
            throw new Busy();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Busy();
        } finally { if (future!=null) future.cancel(true); }
    }

    static RecordArchive.Sealed read(final ContentResolver resolver,final Uri uri) throws IOException {
        return run(uri,new Callable<RecordArchive.Sealed>() {
            public RecordArchive.Sealed call() throws IOException {
                try (InputStream in=resolver.openInputStream(uri)) {
                    if (in==null) throw new IOException();
                    return RecordArchive.read(in);
                }
            }
        });
    }

    static void write(final ContentResolver resolver,final Uri uri,final byte[] sealed) throws IOException {
        run(uri,new Callable<Void>() {
            public Void call() throws IOException {
                try (OutputStream out=resolver.openOutputStream(uri,"wt")) {
                    if (out==null) throw new IOException();
                    out.write(sealed); out.flush();
                }
                return null;
            }
        });
    }
}
