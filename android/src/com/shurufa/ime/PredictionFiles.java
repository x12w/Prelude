package com.shurufa.ime;

import android.content.Context;
import java.io.IOException;
import java.io.InputStream;

/** Whitelist of immutable local formats. Signed neural sessions and
 * subscribed word packs have their own verification and revocation rules. */
final class PredictionFiles {
    private PredictionFiles() {}

    static final LocalPrediction<SentencePrior> SENTENCE = new LocalPrediction<SentencePrior>(
            PredictionSpec.SENTENCE) {
        SentencePrior decode(InputStream in) throws IOException { return new SentencePrior(in); }
        public void apply(Engine engine, SentencePrior value) { engine.installSentencePrior(value); }
    };

    static final LocalPrediction<ExactWords> EXACT = new LocalPrediction<ExactWords>(
            PredictionSpec.EXACT) {
        ExactWords decode(InputStream in) throws IOException { return DecoderBackend.open(in); }
        @Override ExactWords decode(byte[] bytes) throws IOException {
            return DecoderBackend.open(bytes);
        }
        public void apply(Engine engine, ExactWords value) { engine.setExact(value); }
    };

    static final java.util.List<LocalPrediction<?>> ALL =
            java.util.Collections.unmodifiableList(java.util.Arrays.<LocalPrediction<?>>asList(SENTENCE, EXACT));

    static void attach(Context c, Engine target) {
        for (LocalPrediction<?> slot : ALL) slot.attach(c, target);
    }
}
