package com.shurufa.ime;

import android.content.Context;
import java.io.IOException;

/** Release builds and ordinary previews use only the publisher's signed channel. */
final class LanguageSource {
    static final boolean BUNDLED=false;
    static final String[][] KEYS=OfficialWords.KEYS;

    static byte[] read(Context context,String name,int limit,OfficialWords.Progress callback) throws IOException {
        if (Endpoints.BASE.isEmpty()) throw new IOException("offline");
        OfficialWords.Http reply = OfficialWords.get(LanguagePacks.BASE+name, null,limit,callback);
        if (reply.code!=200 || reply.body==null) throw new IOException("HTTP " + reply.code);
        return reply.body;
    }
}
