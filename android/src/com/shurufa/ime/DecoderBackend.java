package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/** One backend per process, one immutable vocabulary per loaded snapshot.
 * Neither the editable profile nor the word pack knows about JNI. */
final class DecoderBackend {
    private DecoderBackend() {}

    static final boolean SHARED = RustDecoder.loadLibrary();
    static final SpellingMatcher SPELLING = SHARED ? new RustDecoder.Spelling() : JavaSpelling.INSTANCE;
    static final LearningPolicy LEARNING = SHARED ? new RustDecoder.Learning() : new JavaLearning();

    static ExactWords open(InputStream source) throws IOException {
        return SHARED ? new RustDecoder(source) : new JavaWords(source, LEARNING);
    }

    static ExactWords open(byte[] snapshot) throws IOException {
        return SHARED ? new RustDecoder(snapshot) : new JavaWords(new ByteArrayInputStream(snapshot), LEARNING);
    }
}
