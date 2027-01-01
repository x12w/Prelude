package com.shurufa.ime;

import java.io.IOException;
import java.util.concurrent.Executor;

/** 只确认成功保存的那次请求。较新的编辑和失败的写入留给下一次保存。 */
final class PendingSave {
    interface Write { void save() throws IOException; }
    private long revision, saved;

    synchronized void changed() { revision++; }
    synchronized void discard() { saved=revision; }
    synchronized boolean pending() { return saved<revision; }
    private synchronized boolean savedThrough(long target) { return saved>=target; }
    private synchronized void acknowledge(long target) { saved=Math.max(saved,target); }

    // All writes run on the existing serial decoder queue. Never hold this
    // object's lock across disk I/O or block a new edit on a previous save.
    void enqueue(Executor worker,Write write) {
        final long target;
        synchronized (this) {
            if (saved==revision) return;
            target=revision;
        }
        worker.execute(new Runnable() { public void run() {
            if (savedThrough(target)) return;
            try { write.save(); }
            catch (IOException | SecurityException failed) { return; }
            acknowledge(target);
        } });
    }
}
