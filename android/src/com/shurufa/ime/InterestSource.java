package com.shurufa.ime;

import android.content.Context;
import java.io.IOException;

/** The app's build channel, independent of the official words subscription. */
final class InterestSource {
    static final String[][] KEYS=OfficialWords.KEYS;
    static boolean available() { return !Endpoints.BASE.isEmpty(); }

    static byte[] read(Context context,String name,int limit) throws IOException {
        if (!available()) throw new IOException("offline");
        String base=Endpoints.BASE+"/prelude/interests/v1/"+Endpoints.LANGUAGE_CHANNEL+"/";
        OfficialWords.Http response=OfficialWords.get(base+name,null,limit);
        if (response.code!=200 || response.body==null) throw new IOException("HTTP "+response.code);
        return response.body;
    }
}
