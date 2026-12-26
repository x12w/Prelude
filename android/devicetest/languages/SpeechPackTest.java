package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Run the same WAV checks as the host audit with the APK's own ONNX Runtime.
 * Use a throwaway package root, never the installed voice packs or a microphone. */
public final class SpeechPackTest extends Instrumentation {
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        if (args!=null && "yes".equals(args.getString("disposable"))) start();
        else finish(Activity.RESULT_CANCELED,new Bundle());
    }

    private void copy(String path,File destination) throws IOException {
        try (InputStream in=getContext().getAssets().open("speech/"+path)) {
            Files.copy(in,destination.toPath());
        }
    }

    private static void clean(File dir) {
        File[] files=dir.listFiles();
        if (files!=null) for (File file:files) clean(file);
        dir.delete();
    }

    private void overlappingPacks(Context local,File pack,SpeechModel.Info info) throws Exception {
        String first=info.languages.get(0), second=info.languages.get(1);
        File single=new File(SpeechPacks.root(local),"zz-test-single");
        if (!single.mkdir()) throw new IOException("create additional package");
        // Reuse the weights with a narrower language declaration. The
        // independent token table can be damaged without affecting the source.
        org.json.JSONObject meta=new org.json.JSONObject(new String(
                Files.readAllBytes(new File(pack,"model.json").toPath()),StandardCharsets.UTF_8));
        meta.put("id",single.getName()).put("languages",new org.json.JSONArray().put(first));
        Files.write(new File(single,"model.json").toPath(),meta.toString().getBytes(StandardCharsets.UTF_8));
        copy(info.model,new File(single,info.model));
        File tokens=new File(single,info.tokens);
        copy(info.tokens,tokens);
        for (boolean damaged:new boolean[]{false,true}) {
            if (damaged) Files.write(tokens.toPath(),new byte[]{'?'});
            SpeechPacks.refresh();
            SpeechEngine engine=SpeechModels.open(local,first);
            if (engine==null) throw new AssertionError("missing shared language");
            try {
                if (!engine.start(first,"") || engine.start(second,"")!=damaged)
                    throw new AssertionError("single-language preference or fallback");
                engine.cancel();
            } finally { engine.close(); }
        }
        if (SpeechModels.open(local,"zz")!=null) throw new AssertionError("unrelated language fallback");
        clean(single);
        SpeechPacks.refresh();
    }

    @Override public void onStart() {
        Bundle out=new Bundle();
        int result=Activity.RESULT_CANCELED;
        File temp=null;
        SpeechModels.Provider previous=SpeechModels.provider;
        try {
            Context target=getTargetContext();
            if (!"com.shurufa.ime.prediction".equals(target.getPackageName())
                    || target.checkSelfPermission("android.permission.INTERNET")==PackageManager.PERMISSION_GRANTED
                    || target.checkSelfPermission("android.permission.RECORD_AUDIO")==PackageManager.PERMISSION_GRANTED)
                throw new AssertionError("offline preview without microphone access required");
            final File scratch=Files.createTempDirectory(target.getCacheDir().toPath(),"speech-test").toFile();
            temp=scratch;
            Context local=new ContextWrapper(target) {
                @Override public File getNoBackupFilesDir() { return scratch; }
            };
            SpeechPacks.attach();
            SpeechPacks.refresh();
            if (SpeechModels.any(local)) throw new AssertionError("expected empty test root");
            File metadata=new File(scratch,"model.json");
            copy("model.json",metadata);
            SpeechModel.Info info=new SpeechModel.Info(OfficialWords.Json.parse(
                    new String(Files.readAllBytes(metadata.toPath()),StandardCharsets.UTF_8)));
            File pack=new File(SpeechPacks.root(local),info.id);
            if (!new File(pack,"samples").mkdirs()) throw new IOException("create fixture");
            Files.move(metadata.toPath(),new File(pack,"model.json").toPath());
            copy(info.model,new File(pack,info.model));
            SpeechPacks.refresh();
            if (SpeechModels.any(local)) throw new AssertionError("incomplete pack visible");
            copy(info.tokens,new File(pack,info.tokens));
            for (String name:getContext().getAssets().list("speech/samples")) {
                copy("samples/"+name,new File(pack,"samples/"+name));
            }
            SpeechPacks.refresh();
            for (String code:SpeechModels.LANGUAGES) {
                if (SpeechModels.installed(local,code)!=info.languages.contains(code))
                    throw new AssertionError("coverage "+code);
            }
            String first=info.languages.get(0);
            SpeechEngine engine=SpeechModels.open(local,first);
            if (engine==null) throw new AssertionError("provider failed to open "+info.id);
            try {
                if (engine.start("xx","") || !engine.start(first,"")) throw new AssertionError("language check");
                engine.cancel();
            } finally { engine.close(); }
            if (info.languages.size()>1) {
                overlappingPacks(local,pack,info);
                out.putString("overlap","preferred dedicated pack, recovered with multilingual pack");
            }
            out.putString("coverage",SpeechTests.pack(pack));
            out.putString("result",info.id+" "+info.languages.size()+" languages, decoder checks passed");
            result=Activity.RESULT_OK;
        } catch (Throwable error) {
            out.putString("failure",Log.getStackTraceString(error));
        } finally {
            SpeechPacks.refresh();
            SpeechModels.provider=previous;
            if (temp!=null) clean(temp);
            finish(result,out);
        }
    }
}
