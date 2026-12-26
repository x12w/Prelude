package com.shurufa.ime;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;

/** The device microphone in the format of SpeechEngine. The caller has checked the permission. */
final class MicSource implements VoiceInput.Source {
    private final AudioManager audio;
    private AudioFocusRequest focus;
    private AudioRecord record;

    MicSource(Context context) { audio=(AudioManager)context.getSystemService(Context.AUDIO_SERVICE); }

    static boolean allowed(Context context) {
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("MissingPermission")
    public boolean open() {
        int least=AudioRecord.getMinBufferSize(SpeechEngine.SAMPLE_RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
        if (least<=0) return false;
        AudioRecord next=new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,SpeechEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(least,SpeechEngine.BLOCK*2*5));
        if (next.getState()==AudioRecord.STATE_INITIALIZED) {
            next.startRecording();
            if (next.getRecordingState()==AudioRecord.RECORDSTATE_RECORDING) {
                record=next;
                // Music pauses while someone is speaking.
                focus=new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE).build();
                if (audio!=null) audio.requestAudioFocus(focus);
                return true;
            }
        }
        next.release();
        return false;
    }

    public int read(short[] into) { return record.read(into,0,into.length); }

    public void close() {
        AudioRecord old=record;
        record=null;
        if (old==null) return;
        try { old.stop(); } catch (IllegalStateException ignored) { }
        old.release();
        if (audio!=null) audio.abandonAudioFocusRequest(focus);
    }
}
