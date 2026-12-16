package com.shurufa.ime;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Compiled exclusively into the offline, separate-ID multi-language preview. */
final class LanguageSource {
    static final boolean BUNDLED=true;
    static final String[][] KEYS=PreviewCatalog.KEYS;

    static byte[] read(Context context,String name,int limit,OfficialWords.Progress callback) throws IOException {
        if (!Endpoints.BASE.isEmpty() || !"com.shurufa.ime.prediction".equals(context.getPackageName())
                || !("manifest.json".equals(name) || name.matches("[0-9a-f]{64}[.]plp")))
            throw new IOException("preview only");
        try (InputStream in=context.getAssets().open("languages/"+name)) {
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            byte[] block=new byte[16384];
            int n;
            while ((n=in.read(block))!=-1) {
                if (out.size()+n>limit) throw new IOException("asset too large");
                out.write(block,0,n);
                if (callback!=null) callback.received(out.size(),limit);
            }
            return out.toByteArray();
        }
    }
}
