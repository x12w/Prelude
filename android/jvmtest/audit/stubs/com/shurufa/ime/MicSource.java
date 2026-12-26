package com.shurufa.ime;
/** Plays whole seconds of silence without waiting. */
final class MicSource implements VoiceInput.Source {
    static boolean allowed=true, busy;
    MicSource(android.content.Context context) { }
    static boolean allowed(android.content.Context context) { return allowed; }
    public boolean open() { return !busy; }
    public int read(short[] into) { try { Thread.sleep(2); } catch (InterruptedException e) { return -1; } return into.length; }
    public void close() { }
}
