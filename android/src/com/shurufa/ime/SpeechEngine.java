package com.shurufa.ime;

/**
 * On-device speech recognition as seen by the voice keyboard. The keyboard owns
 * the microphone, the recognition thread and the editor. An engine only turns
 * samples into text: no permission, no network and no file writes.
 *
 * All methods except cancel() run on one recognition thread, in this order:
 * open, then any number of (start, accept*, finish), then close.
 */
interface SpeechEngine {
    int SAMPLE_RATE = 16000;
    /** Samples in one accept() call: 100 ms, mono, signed 16 bit. The last block may be shorter. */
    int BLOCK = SAMPLE_RATE / 10;

    /** @return false if this language is not covered by the opened model. */
    boolean start(String language, String hint) throws Exception;

    /**
     * @return the whole text of the current utterance so far, not only what is new. It may
     * rewrite earlier words. An offline model returns "" until finish().
     */
    String accept(short[] samples, int count) throws Exception;

    /** Flushes the look-ahead and returns the final text, including punctuation when the model has it. */
    String finish() throws Exception;

    /** May be called from another thread, at any time. accept() and finish() then return "" soon. */
    void cancel();

    void close();
}
