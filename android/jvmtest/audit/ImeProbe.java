package com.shurufa.ime;
import android.content.ClipData;
import android.os.Handler;
import android.view.inputmethod.*;
import java.io.*;
import java.nio.file.*;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.*;
import static android.text.InputType.*;

/**
 * 仅在合成编辑器里驱动原版 ShurufaIME。测试词、剪贴板、磁盘路径均为隔离数据。
 * 主线程队列显式推进，后台线程保留原版 Executor。阻塞只用于固定操作顺序。
 */
public final class ImeProbe {
    static final ShurufaIME ime=new ShurufaIME();
    static final int PASSWORD=TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_PASSWORD;
    static final int EMAIL=TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_EMAIL_ADDRESS;
    static ExecutorService worker;
    static KeyboardView view;
    static void flush() throws Exception {
        for(int i=0;i<4;i++) {
            worker.submit(()->{}).get(20,TimeUnit.SECONDS);
            Handler.drain();
        }
    }
    static CountDownLatch pause() throws Exception {
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        worker.submit(()->{entered.countDown();release.await(15,TimeUnit.SECONDS);return null;});
        if(!entered.await(10,TimeUnit.SECONDS))throw new IllegalStateException("executor not ready");
        return release;
    }
    static void start(int type,int flags) {
        EditorInfo info=new EditorInfo();info.inputType=type;info.imeOptions=flags;
        ime.editor=new InputConnection();
        ime.onStartInputView(info,false);
    }
    static void type(String text){for(char c:text.toCharArray()) ime.onKey(String.valueOf(c));}
    static List<String> savedEnglish() throws Exception {
        Path p=ShurufaIME.enUserFile(ime).toPath();
        return Files.exists(p)?Files.readAllLines(p):Collections.emptyList();
    }
    static void test() throws Exception {
        ime.onCreate();view=(KeyboardView)ime.onCreateInputView();flush();
        if(ShurufaIME.engine()==null||ShurufaIME.engine().neural==null||ShurufaIME.english()==null)
            throw new IllegalStateException("missing engine");
        System.out.println("models loaded; neural=true");
        start(PASSWORD,0);flush();type("teh");
        System.out.println("password settled: privacy="+view.privacy+" candidates="+view.candidates+" composing=["+view.composing+"] secure="+view.secure);
        ime.onKey("!");
        ime.onFinishInput();flush();
        System.out.println("password settled: resulting text="+ime.editor.fixed+" savedEnglishRows="+savedEnglish().size());

        start(TYPE_CLASS_TEXT,0);flush();
        CountDownLatch gate=pause();
        start(PASSWORD,0);type("zebra");ime.onKey("!");ime.onFinishInput();
        gate.countDown();flush();
        System.out.println("password transition, previous worker busy: stored synthetic word="+savedEnglish().stream().anyMatch(x->x.startsWith("U\tzebra\t")));

        start(EMAIL,0);flush();gate=pause();
        start(EMAIL,0x01000000);type("orbit");ime.onKey("SPACE");ime.onFinishInput();
        gate.countDown();flush();
        System.out.println("no-learning flag transition, previous worker busy: stored synthetic word="+savedEnglish().stream().anyMatch(x->x.startsWith("U\torbit\t")));

        start(EMAIL,0);flush();ShurufaIME.english().clearUser();
        type("hello");ime.onKey("SPACE");type("world");ime.onKey("SPACE");ime.onFinishInput();flush();
        System.out.println("English context: "+ime.editor.fixed+" bigrams="+
                Arrays.toString(savedEnglish().stream().filter(x->x.startsWith("B\t")).toArray()));

        // 输入行始终是实际按键；纠错只体现在候选
        start(TYPE_CLASS_TEXT,0);flush();type("nihap");flush();Handler.expire();
        System.out.println("typo composing=["+view.composing+"] first="+view.candidates.get(0));
        ime.onKey("CLEAR");flush();type("nihao");flush();Handler.expire();
        System.out.println("clean composing=["+view.composing+"] first="+view.candidates.get(0));
        ime.onKey("CLEAR");flush();
        // 点输入行编辑：wpmen 显示为 w'p'men → 点在 p 后（显示位置 3），删 p，补 o → women
        type("wpmen");flush();Handler.expire();System.out.println("wpmen display=["+view.composing+"]");ime.onComposeTap(3);ime.onKey("DEL");type("o");flush();
        System.out.println("edit composing=["+view.composing+"] cursor="+view.composeCursor+" first="+view.candidates.get(0));
        ime.onKey("SPACE");flush();System.out.println("edit committed="+ime.editor.fixed+" cursor="+view.composeCursor);
        start(EMAIL,0);flush();type("helo");flush();
        System.out.println("en composing view=["+view.composing+"] editor=["+ime.editor.composing+"]");
        ime.onComposeTap(3);type("l");flush();
        System.out.println("en edited view=["+view.composing+"] editor=["+ime.editor.composing+"] cursor="+view.composeCursor+" cands="+view.candidates.subList(0,Math.min(3,view.candidates.size())));
        ime.onKey("SPACE");flush();System.out.println("en committed=["+ime.editor.fixed+"]");

        // 输入框已有文字：一进来就按光标前文字出联想
        EditorInfo pre=new EditorInfo();pre.inputType=TYPE_CLASS_TEXT;ime.editor=new InputConnection();ime.editor.fixed="今天我们";
        ime.onStartInputView(pre,false);Handler.expire();flush();
        System.out.println("existing text predictions="+view.candidates.subList(0,Math.min(5,view.candidates.size())));
        // emoji 候选：哈哈 → 😂 在第 3 位，点选后替换整段输入
        start(TYPE_CLASS_TEXT,0);flush();type("haha");flush();
        System.out.println("emoji cands="+view.candidates.subList(0,Math.min(4,view.candidates.size())));
        int ei=view.candidates.indexOf("\uD83D\uDE02");
        if(ei>=0){ime.onCandidate(ei);flush();}
        System.out.println("emoji picked text=["+ime.editor.fixed+"] composing=["+view.composing+"]");
        ime.onKey("EMO:\uD83D\uDC4D");flush();
        System.out.println("emoji panel text=["+ime.editor.fixed+"]");
        // 快速输入：组合中点选，先上屏首选再接上常用文本
        ime.editor=new InputConnection();start(TYPE_CLASS_TEXT,0);flush();
        QuickText.save(ime, java.util.Arrays.asList("me@example.com","13800000000"));
        type("nihao");flush();ime.onTool("quick:0");flush();
        System.out.println("quick text=["+ime.editor.fixed+"] composing=["+view.composing+"]");
        // 提示文字像密码：自动隐私但仍出候选
        EditorInfo pin=new EditorInfo();pin.inputType=TYPE_CLASS_TEXT;pin.hintText="请输入支付密码";ime.editor=new InputConnection();
        ime.onStartInputView(pin,false);Handler.expire();flush();type("nihao");flush();
        System.out.println("hint password: privacy="+view.privacy+" candidates="+(view.candidates.isEmpty()?"[]":view.candidates.get(0)));
        ime.onKey("CLEAR");flush();
        // 刚上屏就删：撤回学习
        start(TYPE_CLASS_TEXT,0);flush();type("women");flush();ime.onKey("SPACE");flush();
        System.out.println("committed="+ime.editor.fixed+" learned 我们="+ShurufaIME.engine().user.wordsByCount().stream().filter(w->"我们".equals(w[0])).map(w->String.format("%.2f",(Double)w[1])).findFirst().orElse("0"));
        ime.onKey("DEL");flush();
        System.out.println("after quick delete 我们 learned="+ShurufaIME.engine().user.wordsByCount().stream().filter(w->"我们".equals(w[0])).map(w->String.format("%.2f",(Double)w[1])).findFirst().orElse("0"));
        start(EMAIL,0);flush();type("koala");ime.onKey("SPACE");ime.onFinishInput();flush();
        System.out.println("en control koala stored="+savedEnglish().stream().anyMatch(x->x.startsWith("U\tkoala\t")));
        start(EMAIL,0);flush();type("zebra");ime.onKey("SPACE");flush();ime.onKey("DEL");ime.onFinishInput();flush();
        System.out.println("en quick delete zebra stored="+savedEnglish().stream().anyMatch(x->x.startsWith("U\tzebra\t")));
        start(TYPE_CLASS_TEXT,0);flush();
        type("nihao");flush();ime.onKey("，");flush();type("ma");flush();ime.onKey("SPACE");flush();
        System.out.println("slow sequence: "+ime.editor.fixed);
        start(TYPE_CLASS_TEXT,0);flush();gate=pause();
        type("nihao");ime.onKey("，");type("ma");ime.onKey("SPACE");
        gate.countDown();flush();
        System.out.println("fast sequence: "+ime.editor.fixed);
        start(TYPE_CLASS_TEXT,0);flush();gate=pause();
        type("nihao");ime.onKey("，");ime.onKey("！");
        gate.countDown();flush();
        System.out.println("two punctuation marks, blocked worker: "+ime.editor.fixed);
        start(TYPE_CLASS_TEXT,0);flush();gate=pause();type("nihao");ime.onKey("LANG");gate.countDown();flush();
        System.out.println("language change before result: ["+ime.editor.fixed+"] composing=["+view.composing+"]");
        start(TYPE_CLASS_TEXT,0);flush();
        ime.onTool("mode:hand");flush();gate=pause();
        ime.onStrokes(Collections.singletonList(new float[]{100,521,300,510,550,505,800,500}),1024);
        ime.onStrokes(Collections.<float[]>emptyList(),1024);
        gate.countDown();flush();Handler.expire();flush();
        System.out.println("undo final stroke before result, after timer: ["+ime.editor.fixed+"]");
        ime.onTool("mode:qwerty");flush();
        start(TYPE_CLASS_TEXT,0);flush();
        System.out.println("clip_record default="+ime.prefs.getBoolean("clip_record",false));
        ime.prefs.putBoolean("clip_record",true);
        ime.clipboardService.simulate(new ClipData("fixture_clip",true));flush();
        Path clips=ime.getFilesDir().toPath().resolve("clips.txt");
        System.out.println("clipboard marker stored as plain text="+
            (Files.exists(clips)&&Files.readAllLines(clips).contains("fixture_clip")));
        ime.clipboardService.simulate(new ClipData("normal_clip",false));flush();
        System.out.println("normal clip stored="+(Files.exists(clips)&&Files.readAllLines(clips).stream().anyMatch(x->x.endsWith("\tnormal_clip"))));
        start(PASSWORD,0);flush();ime.onTool("clipboard");
        System.out.println("past clip visible to panel in private field="+view.clips.contains("normal_clip"));
        // 双向切换：密码框 → 普通框，后台忙时提交，学习应按普通框
        start(TYPE_CLASS_TEXT,0);flush();ime.onTool("clipboard");
        System.out.println("clip visible in normal field="+view.clips.contains("normal_clip"));
    }
    public static void main(String[] args) throws Exception {
        Field f=ShurufaIME.class.getDeclaredField("worker");f.setAccessible(true);
        worker=(ExecutorService)f.get(ime);
        try{test();}finally{ime.onDestroy();worker.shutdownNow();}
    }
}
