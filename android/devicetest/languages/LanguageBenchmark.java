package com.shurufa.ime;

import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.URLStreamHandlerFactory;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Disposable preview only. Offline by default. An explicit live run pins the staged signed manifest. */
public final class LanguageBenchmark extends Instrumentation {
    private static final String[] INPUT = {"konnichiha", "dkssud", "espanol", "ecole", "strasse", "ola", "прив"};
    private static final String[] WANT = {"こんにちは", "안녕", "español", "école", "Straße", "olá", "привет"};
    private static final String PREVIEW="https://preview.invalid/prelude/languages/v1/"+LanguagePacks.CHANNEL+"/";

    private boolean live, incremental, bundled;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        live=args!=null && "https".equals(args.getString("transport",""));
        bundled=args!=null && "bundled".equals(args.getString("transport",""));
        incremental=args!=null && "yes".equals(args.getString("incremental",""));
        start();
    }

    private LanguagePacks.Index verifyCatalog(Context target) throws Exception {
        LanguagePacks.Index catalog=LanguagePacks.check(target);
        try (InputStream staged=getContext().getAssets().open("manifest.json")) {
            byte[] data=catalog.envelope.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            for (byte b:data) if (staged.read()!=(b&255)) throw new AssertionError("unexpected catalog");
            if (staged.read()!=-1) throw new AssertionError("incomplete catalog");
            return catalog;
        }
    }

    private void fixture() {
        if (!LanguagePacks.BASE.equals(PREVIEW)) throw new AssertionError("use server=https://preview.invalid");
        URL.setURLStreamHandlerFactory(new URLStreamHandlerFactory() {
            public URLStreamHandler createURLStreamHandler(String protocol) {
                if (!"https".equals(protocol)) return null;
                return new URLStreamHandler() {
                    protected URLConnection openConnection(final URL url) throws IOException {
                        if (!url.toString().startsWith(PREVIEW)) throw new IOException("unexpected origin");
                        final String name=url.toString().substring(PREVIEW.length());
                        if (!name.matches("manifest\\.json|[a-f0-9]{64}\\.plp")) throw new IOException("filename");
                        return new HttpURLConnection(url) {
                            public int getResponseCode() { return 200; }
                            public void connect() {}
                            public void disconnect() {}
                            public boolean usingProxy() { return false; }
                            public String getHeaderField(String key) { return null; }
                            public InputStream getInputStream() throws IOException {
                                return getContext().getAssets().open(name);
                            }
                        };
                    }
                };
            }
        });
    }

    @Override public void onStart() {
        Bundle out = new Bundle();
        try {
            Context c=getTargetContext();
            if (!c.getPackageName().equals("com.shurufa.ime.prediction")) throw new AssertionError("preview only");
            if (bundled) {
                // The test APK and target are compiled separately. Verify the
                // actual target asset instead of inlining a build-time flag.
                try (InputStream manifest=c.getAssets().open("languages/manifest.json")) {
                    if (manifest.read()==-1) throw new AssertionError("empty bundled catalog");
                }
            } else if (!live) fixture();
            else if (LanguagePacks.BASE.equals(PREVIEW) || !LanguagePacks.BASE.startsWith("https://")
                    || !LanguagePacks.BASE.endsWith("/prelude/languages/v1/"+LanguagePacks.CHANNEL+"/"))
                throw new AssertionError("use a connected preview pointing to the correct channel");
            out.putString("transport",bundled ? "bundled" : live ? "https" : "fixture");
            LanguagePacks.attach(c);
            out.putInt("prior_layouts",LanguageProfile.all().size());
            for (String existing:LanguageProfile.FIRST) {
                if (LanguagePacks.version(c,existing)==0) continue;
                LanguageArchive a=LanguagePacks.read(c,existing);
                if (LanguageProfile.forCode(existing).size()!=a.profiles.size())
                    throw new AssertionError("failed to restore "+existing);
            }
            LanguagePacks.Index catalog=verifyCatalog(c);
            out.putInt("catalog",catalog.serial);
            int downloaded=0;
            for (int i=0;i<LanguageProfile.FIRST.length;i++) {
                String code=LanguageProfile.FIRST[i];
                LanguagePacks.Item expected=catalog.packs.get(code);
                int before=LanguagePacks.version(c,code);
                if (expected==null || expected.version<before) throw new AssertionError("invalid version "+code);
                long t=System.nanoTime();
                if (!incremental || before<expected.version) {
                    LanguagePacks.install(c,code);
                    downloaded++;
                    if (live) verifyCatalog(c);
                }
                if (LanguagePacks.version(c,code)!=expected.version) throw new AssertionError("failed upgrade "+code);
                long installed=System.nanoTime();
                LanguageEngine engine=LanguagePacks.engine(c,code);
                long loaded=System.nanoTime();
                List<LanguageProfile> layouts=LanguageProfile.forCode(code);
                long[] ms=new long[80];
                String[] prev={};
                for (LanguageProfile p:layouts) {
                    String raw=p.kana() ? "こんにちは" : INPUT[i];
                    LanguageEngine.Result r=engine.predict(p,raw,prev,Collections.<String,Integer>emptyMap(),true,true,true);
                    if (!r.words.contains(WANT[i]) || r.prior==null || r.prior.length!=p.letters.length())
                        throw new AssertionError(p.mode+" "+r.words);
                }
                for (int j=-20;j<ms.length;j++) {
                    String raw=INPUT[i].substring(0,(j+20)%(INPUT[i].length()+1));
                    long begin=System.nanoTime();
                    LanguageEngine.Result r=engine.predict(layouts.get(0),raw,prev,Collections.<String,Integer>emptyMap(),true,true,true);
                    if (j>=0) ms[j]=System.nanoTime()-begin;
                    if (r.words.isEmpty()) throw new AssertionError("empty "+code+" "+raw);
                    if (j%3==0) prev=new String[]{r.words.get(0)};
                }
                Arrays.sort(ms);
                out.putString(code,String.format(Locale.ROOT,"v%d->v%d layouts=%d install=%.1f load=%.1f p50=%.2f p95=%.2f ms",
                        before,expected.version,layouts.size(),(installed-t)/1e6,(loaded-installed)/1e6,ms[40]/1e6,ms[76]/1e6));
            }
            LanguagePacks.verifyInstalled(c);
            for (String language:LanguageProfile.FIRST)
                if (LanguagePacks.action(c,language)!=LanguagePacks.Action.CHECK)
                    throw new AssertionError("unexpected resource action "+language);
            out.putInt("downloaded",downloaded);
            out.putString("result","ok");
            finish(-1,out);
        } catch (Throwable e) {
            out.putString("failure",live ? e.getClass().getSimpleName() : android.util.Log.getStackTraceString(e));
            finish(0,out);
        }
    }
}
