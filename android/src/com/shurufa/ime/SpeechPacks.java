package com.shurufa.ime;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Installed voice packages: no_backup/speech/&lt;id&gt;/ with model.json and its files. Whoever installs
 * a package checks its signature and digests, moves the finished directory here and calls refresh().
 */
final class SpeechPacks implements SpeechModels.Provider {
    private static final SpeechPacks ONLY=new SpeechPacks();

    private static final class Pack {
        final File directory;
        final SpeechModel.Info info;
        Pack(File directory,SpeechModel.Info info) { this.directory=directory; this.info=info; }
    }

    private List<Pack> packs;

    static void attach() { SpeechModels.provider=ONLY; }
    static void refresh() { synchronized (ONLY) { ONLY.packs=null; } }
    static File root(Context context) { return new File(context.getNoBackupFilesDir(),"speech"); }

    private synchronized List<Pack> available(Context context) {
        if (packs==null) {
            packs=new ArrayList<>();
            File[] found=root(context).listFiles();
            if (found!=null) for (File directory:found) try {
                File manifest=new File(directory,"model.json");
                if (!manifest.isFile() || manifest.length()>64*1024) continue;
                SpeechModel.Info info=new SpeechModel.Info(OfficialWords.Json.parse(
                        new String(Files.readAllBytes(manifest.toPath()),StandardCharsets.UTF_8)));
                File model=new File(directory,info.model), tokens=new File(directory,info.tokens);
                if (info.id.equals(directory.getName()) && model.isFile() && model.length()>0
                        && tokens.isFile() && tokens.length()>0) packs.add(new Pack(directory,info));
            } catch (IOException | RuntimeException unusable) { }
            // Directory enumeration has no stable order. Prefer a dedicated
            // pack and break ties by ID, independent of installation order.
            packs.sort(new Comparator<Pack>() {
                @Override public int compare(Pack a,Pack b) {
                    int n=Integer.compare(a.info.languages.size(),b.info.languages.size());
                    return n!=0 ? n : a.info.id.compareTo(b.info.id);
                }
            });
        }
        return packs;
    }

    @Override public boolean installed(Context context,String language) {
        for (Pack pack:available(context)) if (pack.info.languages.contains(language)) return true;
        return false;
    }

    @Override public SpeechEngine open(Context context,String language) throws Exception {
        // Loading an ONNX session may fail even with a well-formed manifest.
        // Do this outside the cache lock so installed() stays cheap on the UI.
        Exception failure=null;
        for (Pack pack:available(context)) {
            if (!pack.info.languages.contains(language)) continue;
            try { return new SpeechPhrases(new SpeechModel(pack.directory,pack.info)); }
            catch (Exception e) { if (failure==null) failure=e; }
        }
        if (failure!=null) throw failure;
        return null;
    }
}
