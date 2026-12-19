package com.shurufa.ime;

import android.content.Context;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 尺寸页的一次临时试打。仅在自己的串行工作线程访问，完全不连接编辑器和个人记录。 */
final class TrialTyping {
    private final Context context;
    private final boolean correction;
    private Engine engine;
    private SpellingRules bundled;
    private WordPack installed;
    private InterestCatalog.Selection interests;
    private java.util.Set<String> suppressed;
    private String text = "", raw = "", mode = "qwerty";
    private int cursor, position;
    private String closing="";
    private boolean pairs;
    private boolean chinese = true;
    private boolean autoSpace;
    private final ArrayList<String> dialog = new ArrayList<>();
    private List<float[]> ink = Collections.emptyList();
    private Result shown = new Result();
    private int englishStart=-1;
    private Undo undo;
    void expireUndo() {
        if (undo!=null && android.os.SystemClock.uptimeMillis()-undo.time>=DeleteSwipe.RECOVER_MS) undo=null;
    }

    private final class Undo {
        final String committed=text, pending=raw, pair=closing;
        final int at=position, draft=cursor, suffix=englishStart;
        final List<float[]> strokes=ink;
        final long time=android.os.SystemClock.uptimeMillis();
        DeletePreview.Frame preview(LanguageProfile profile) {
            if (!strokes.isEmpty()) return new DeletePreview.Frame(null,1,false);
            if (pending.isEmpty()) return DeletePreview.line(committed,at,1);
            return DeletePreview.line(profile==null ? pending : ScriptInput.compose(profile.code,pending),draft,1);
        }
        void restore() {
            text=committed; raw=pending; closing=pair;
            position=at; cursor=draft; englishStart=suffix; ink=strokes;
        }
    }

    /** 发回界面后不再修改，防止连按或切换布局时点选上一批候选。 */
    static final class Result {
        String text = "", composing = "", pinyinInput = "";
        boolean t9;
        String englishSuffix="";
        LanguageEngine.Result language;
        float[] prior;
        int caret = -1, textCaret;
        boolean draft;
        long undoAt=-1;
        DeletePreview.Frame recovery;
        String keys="";
        LanguageProfile profile;
        int draftAt, limit, strokeCount;
        DeletePreview.Source preview(boolean restore) {
            if (restore) return DeletePreview.recovery(preview(false),recovery);
            if (strokeCount>0) return DeletePreview.ink(strokeCount);
            if (keys.isEmpty()) return DeletePreview.text("",text,textCaret,limit);
            if (profile!=null) return DeletePreview.language(profile,keys,draftAt);
            return DeletePreview.text("",keys,draftAt,0);
        }
        List<float[]> restoreInk;
        final ArrayList<String> labels = new ArrayList<>(), hints = new ArrayList<>();
        List<String> syllables = Collections.emptyList();
        List<Engine.Candidate> words = Collections.emptyList();
    }

    TrialTyping(Context context, boolean correction) {
        this.context = context;
        this.correction = correction;
    }

    private Engine dictionary() throws java.io.IOException {
        if (engine == null) {
            OfficialWords.attach(context);
            try (InputStream in = context.getAssets().open("spellings.tsv")) { bundled = SpellingRules.read(in); }
            catch (java.io.IOException ignored) { }
        }
        WordPack current = OfficialWords.words();
        InterestCatalog.Selection selected = PredictionUpdates.interests(context);
        java.util.Set<String> hidden = WordPack.suppressed;
        if (engine == null || installed != current || interests != selected || suppressed != hidden) {
            try (InputStream in = context.getAssets().open("lexicon.tsv")) {
                engine = Engine.forTrial(in, correction, bundled, selected.merge(WordPack.EMPTY,current));
            }
            interests = selected;
            installed = current;
            suppressed = hidden;
        }
        return engine;
    }

    private void append(String s) {
        text=text.substring(0,position)+s+text.substring(position);
        position+=s.length();
        if (text.length()>512) {
            int left=TextEditing.move(text,position,-128), right=TextEditing.move(text,position,128);
            text=text.substring(left,right);
            position-=left;
        }
    }

    private void typeSymbol(String s) {
        if (!pairs || !TextEditing.punctuation(s)) { append(s); return; }
        if (closing.startsWith(s) && text.startsWith(s,position)) {
            position+=s.length();
            closing=closing.substring(s.length());
            return;
        }
        String right=TextEditing.closing(s,text.substring(0,position),text.substring(position));
        append(s);
        if (!right.isEmpty()) {
            text=text.substring(0,position)+right+text.substring(position);
            closing=right+closing.substring(0,Math.min(15,closing.length()));
        }
    }

    private void reset() {
        raw = "";
        cursor = 0;
        ink = Collections.emptyList();
    }

    private void accept(String word, boolean emoji, boolean space) {
        append(word + (space ? " " : ""));
        autoSpace = space;
        if (!emoji && !word.isEmpty()) {
            if (dialog.size() >= WordContext.LIMIT) dialog.remove(0);
            dialog.add(word);
        }
        reset();
    }

    private void boundary() {
        dialog.clear();
        autoSpace = false;
    }

    // English practice displays letters directly to keep the onboarding tests
    // instant. Replace just the current suffix when a literal was explicitly picked.
    private void pickEnglish(String value) {
        int start=position-shown.englishSuffix.length();
        if (shown.englishSuffix.isEmpty() || !text.startsWith(shown.englishSuffix,start)) return;
        text=text.substring(0,start)+text.substring(position);
        position=start;
        typeSymbol(value);
    }

    private void englishPreview(Result result,String code) throws java.io.IOException {
        if (!code.equals("DEL") && !code.equals("DEL_REPEAT") && !DeleteSwipe.gesture(code)
                && !(code.length()==1 && Character.isLetter(code.charAt(0)))) return;
        int start=position;
        while (start>0) {
            char c=text.charAt(start-1);
            if (!(c>='a' && c<='z' || c>='A' && c<='Z' || c=='\'')) break;
            if (position-start>=40) return;
            start--;
        }
        if (position-start<2) return;
        android.content.SharedPreferences prefs=context.getSharedPreferences("settings",Context.MODE_PRIVATE);
        if (prefs.getBoolean("privacy",false) || !InputChoices.uses(prefs,"en",InputChoices.DICTIONARY)) return;
        boolean emoji=PredictionPrefs.enabled(prefs,"en","emoji_cand");
        if (emoji && !Emoji.hasEnglishIndex()) Emoji.loadEnglish(context.getAssets().open("emoji-en.tsv"));
        String word=text.substring(start,position);
        LanguageEngine.Result matches=EnglishCandidates.build(null,word,null,false,false,
                PredictionPrefs.enabled(prefs,"en","symbol_cand"),emoji,Collections.<String>emptyList(),
                PredictionUpdates.interests(context).forLanguage("en"));
        if (matches.words.size()<2) return;
        result.englishSuffix=word;
        result.language=matches;
        result.labels.addAll(matches.words);
    }

    private void pick(int index) {
        if (index < 0 || index >= shown.labels.size()) return;
        if (!shown.englishSuffix.isEmpty()) { pickEnglish(shown.labels.get(index)); return; }
        if (shown.language != null) {
            String word = shown.labels.get(index);
            boolean literal = shown.language.literal(word);
            if (literal) { typeSymbol(word); reset(); boundary(); }
            else accept(word,false,!mode.startsWith("ext.ja."));
            return;
        }
        typeSymbol(shown.labels.get(index));
        int used = index < shown.words.size() ? shown.words.get(index).consumed : raw.length();
        raw = raw.substring(used).replaceFirst("^'+", "");
        cursor = raw.length();
        ink = Collections.emptyList();
    }

    private void finishWord() {
        if (!chinese) { reset(); return; }
        LanguageProfile ext = LanguageProfile.get(mode);
        if (ext != null) append(ScriptInput.compose(ext.code,raw));
        else if (shown.labels.isEmpty()) append(raw);
        else {
            pick(0);
            if (!raw.isEmpty()) append(raw);
        }
        reset();
    }

    private void settle(int action) {
        // Direct English practice has already inserted its letters. Only
        // this trial's own conversion buffer may be changed at a boundary.
        if (chinese && (!raw.isEmpty() || !ink.isEmpty())) {
            if (action==CompositionExit.FIRST && LanguageProfile.get(mode)==null) finishWord();
            else {
                String keys=mode.equals("t9") ? Engine.toT9(raw.replace("'","")) : raw;
                String first=!shown.labels.isEmpty() ? shown.labels.get(0) : LanguageProfile.get(mode)==null
                        ? keys : ScriptInput.compose(LanguageProfile.get(mode).code,raw);
                append(CompositionExit.resolve(action,"",keys,first));
            }
        }
        reset();
        boundary();
    }

    Result input(String code, Result visible, List<float[]> strokes) throws Exception {
        android.content.SharedPreferences prefs=context.getSharedPreferences("settings",Context.MODE_PRIVATE);
        pairs=prefs.getBoolean(TextEditing.PAIRS,true) && !prefs.getBoolean("privacy",false);
        if (!pairs) closing="";
        LanguageProfile profile = chinese ? LanguageProfile.get(mode) : null;
        boolean swipe=DeleteSwipe.gesture(code);
        boolean backspace=code.equals("DEL") || code.equals("DEL_REPEAT");
        boolean recovery=DeleteSwipe.allowed(prefs,DeleteSwipe.RESTORE) && !prefs.getBoolean("privacy",false);
        if (swipe && !DeleteSwipe.allowed(prefs,code)) return shown;
        if (!recovery) undo=null;
        else expireUndo();
        if (backspace || swipe && !DeleteSwipe.RESTORE.equals(code)) {
            if (recovery && (undo==null || !code.equals("DEL_REPEAT"))) undo=new Undo();
        } else if (!swipe) {
            undo=null;
            if (!chinese && code.length()==1 && Character.isLetter(code.charAt(0))
                    && InputChoices.uses(prefs,"en",InputChoices.DICTIONARY)) {
                if (englishStart<0) englishStart=position;
            } else if (!code.startsWith("TEXT_AT:")) englishStart=-1;
        }
        if ("LIT:'".equals(code) && profile!=null && profile.japanese() && raw.endsWith("n")) code="'";
        int draftLength=profile==null ? raw.length() : ScriptInput.compose(profile.code,raw).length();
        if ("RESET".equals(code)) { text = ""; position=0; closing=""; reset(); boundary(); }
        else if ("HIDE".equals(code)) settle(CompositionExit.read(prefs,CompositionExit.HIDE));
        else if (code.startsWith("MODE:")) {
            settle(CompositionExit.read(prefs,CompositionExit.SWITCH));
            mode = code.substring(5);
            chinese = !mode.equals("english");
        } else if ("LANG".equals(code)) {
            settle(CompositionExit.read(prefs,CompositionExit.SWITCH));
            chinese = !chinese;
        } else if ("CLEAR".equals(code)) reset();
        else if (code.startsWith("PICK_EMO:")) {
            if (visible!=shown || shown.language==null) return shown;
            int index=Integer.parseInt(code.substring(9));
            if (index<0 || index>=shown.language.emojis.size()) return shown;
            if (!shown.englishSuffix.isEmpty()) pickEnglish(shown.language.emojis.get(index));
            else accept(shown.language.emojis.get(index),true,false);
        } else if (code.startsWith("PICK:")) {
            if (visible != shown) return shown;
            pick(Integer.parseInt(code.substring(5)));
        } else if (code.startsWith("TEXT_AT:")) {
            int tap=Math.max(0,Math.min(text.length(),Integer.parseInt(code.substring(8))));
            int action=CompositionExit.read(prefs,CompositionExit.MOVE);
            if (tap!=position && englishStart>=0) {
                int start=englishStart, end=position;
                String word=text.substring(start,end);
                englishStart=-1;
                if (action==CompositionExit.DISCARD || action==CompositionExit.KEEP && (tap<start || tap>end)) {
                    text=text.substring(0,start)+text.substring(end);
                    tap=CompositionExit.target(tap,start,end,0);
                    if (action==CompositionExit.KEEP) {
                        position=englishStart=tap;
                        append(word);
                        tap=position;
                    }
                }
            } else if (tap!=position && action!=CompositionExit.KEEP && (!raw.isEmpty() || !ink.isEmpty())) {
                int at=position;
                settle(action);
                tap=CompositionExit.target(tap,at,at,position-at);
            }
            position=Math.max(0,Math.min(text.length(),tap));
            boundary();
            closing="";
        } else if (code.startsWith("MOVE:")) {
            int delta=Integer.parseInt(code.substring(5));
            if (raw.isEmpty()) {
                position=TextEditing.move(text,position,delta);
                boundary();
                closing="";
            } else cursor=Math.max(0,Math.min(draftLength,cursor+delta));
        } else if (code.startsWith("CARET:")) {
            if (visible!=shown) return shown;
            int index=Integer.parseInt(code.substring(6));
            if (!chinese && !shown.englishSuffix.isEmpty())
                position=Math.max(0,position-shown.englishSuffix.length()+Math.min(index,shown.englishSuffix.length()));
            else cursor=Math.max(0,Math.min(draftLength,index));
        } else if (code.equals("INK")) ink = strokes;
        else if (DeleteSwipe.RESTORE.equals(code)) {
            if (undo==null) return shown;
            undo.restore();
            undo=null;
        } else if (swipe) {
            int n=DeleteSwipe.steps(code);
            boolean all=DeleteSwipe.ALL.equals(code);
            if (!all && n==0) return shown;
            if (!ink.isEmpty()) {
                ink=all ? Collections.<float[]>emptyList()
                        : new ArrayList<>(ink.subList(0,Math.max(0,ink.size()-n)));
            } else if (!raw.isEmpty()) {
                if (all) reset();
                else if (profile!=null) {
                    ScriptInput.Edit edit=ScriptInput.erase(profile,raw,cursor,n);
                    raw=edit.raw; cursor=edit.caret;
                } else {
                    int left=TextEditing.move(raw,cursor,-n);
                    raw=raw.substring(0,left)+raw.substring(cursor);
                    cursor=left;
                }
            } else {
                int limit=Math.max(0,englishStart);
                int left=all ? limit : Math.max(limit,TextEditing.move(text,position,-n));
                text=text.substring(0,left)+text.substring(all && englishStart<0 ? text.length() : position);
                position=left;
                if (position<=englishStart) englishStart=-1;
                closing=""; boundary();
            }
        } else if (backspace) {
            if (mode.equals("t9") && cursor==raw.length() && raw.endsWith("'") && cursor >= 2 && Character.isLetter(raw.charAt(cursor-2))) {
                int start = cursor-1;
                while (start > 0 && Character.isLetter(raw.charAt(start-1))) start--;
                raw = raw.substring(0, start) + Engine.toT9(raw.substring(start, cursor-1));
                cursor = raw.length();
            } else if (profile!=null && cursor>0) {
                ScriptInput.Edit edit=ScriptInput.edit(profile,raw,cursor,null);
                raw=edit.raw; cursor=edit.caret;
            } else if (cursor > 0) {
                raw = raw.substring(0, cursor-1) + raw.substring(cursor);
                cursor--;
            } else if (raw.isEmpty() && position>0) {
                boundary();
                int left=TextEditing.move(text,position,-1);
                text=text.substring(0,left)+text.substring(position);
                position=left;
            }
        } else if (code.startsWith("PY:")) {
            if (visible != shown) return shown;
            String syllable = code.substring(3);
            int start = 0;
            while (start < raw.length() && !Character.isDigit(raw.charAt(start))) start++;
            if (start == raw.length()) return shown;
            int end = Math.min(raw.length(), start + syllable.length());
            raw = raw.substring(0, start) + syllable + "'" + raw.substring(end).replaceFirst("^'+", "");
            cursor = raw.length();
        } else if (profile != null && code.equals("SPACE")) {
            if (raw.isEmpty()) { append(" "); autoSpace=false; }
            else {
                String word = profile.japanese() && shown.language!=null ? shown.language.conversion
                        : ScriptInput.compose(profile.code,raw);
                accept(word,false,!profile.japanese());
            }
        } else if (profile != null && code.equals("ENTER")) {
            if (raw.isEmpty()) { append("\n"); boundary(); }
            else accept(ScriptInput.compose(profile.code,raw),false,false);
        } else if (profile != null && ScriptInput.canType(profile,code)) {
            if (raw.length() >= 64) finishWord();
            autoSpace=false;
            ScriptInput.Edit edit=ScriptInput.edit(profile,raw,cursor,code);
            raw=edit.raw; cursor=edit.caret;
        } else if (code.equals("SPACE")) {
            if (raw.isEmpty() && ink.isEmpty()) append(" ");
            else finishWord();
        } else if (code.equals("ENTER")) {
            if (!raw.isEmpty()) { append(raw); reset(); }
            else if (!ink.isEmpty()) finishWord();
            else append("\n");
        } else if (profile == null && chinese && (code.matches("[a-z]") || code.matches("T[1-9]") || code.equals("SEP") || code.equals("'"))) {
            String letter = code.equals("T1") || code.equals("SEP") ? "'" : code.startsWith("T") ? code.substring(1) : code;
            if (letter.equals("'") && (cursor == 0 || raw.charAt(cursor-1) == '\''
                    || cursor<raw.length() && raw.charAt(cursor)=='\'')) return shown;
            if (mode.equals("wubi") && cursor==raw.length() && InputChoices.enabled(prefs,mode)) {
                WubiTable codes = ShurufaIME.loadWubi(context);
                if (raw.length() >= 4 || !codes.hasPrefix(raw + letter)) finishWord();
                if (!codes.hasPrefix(raw + letter)) letter = "";
            } else if (mode.equals("wubi") && raw.length()>=4) return shown;
            else if (raw.length() >= 32) finishWord();
            raw = raw.substring(0, cursor) + letter + raw.substring(cursor);
            cursor += letter.length();
        } else {
            finishWord();
            if (profile!=null) {
                if (autoSpace && ".,?!;:".contains(code) && position>0 && text.charAt(position-1)==' ') {
                    text=text.substring(0,position-1)+text.substring(position);
                    position--;
                }
                boundary();
            }
            if (code.startsWith("EMO:") || code.startsWith("KAO:")) append(code.substring(4));
            else typeSymbol(code.equals("LIT:'") ? "'" : code);
        }
        Result result = new Result();
        if (position<=englishStart) englishStart=-1;
        result.draft=!raw.isEmpty() || englishStart>=0 || !ink.isEmpty();
        if (undo!=null) { result.undoAt=undo.time; result.recovery=undo.preview(profile); }
        if ((swipe || code.startsWith("TEXT_AT:")) && (mode.equals("hand") || mode.equals("fullhand"))) result.restoreInk=ink;
        result.text = text;
        result.textCaret=position;
        result.composing = raw;
        shown = result;
        LanguageProfile current = chinese ? LanguageProfile.get(mode) : null;
        result.profile=current; result.keys=raw; result.draftAt=cursor;
        result.strokeCount=ink.size(); result.limit=Math.max(0,englishStart);
        // A disabled page can be edited and tested for key placement. Do not
        // start a dictionary, recognition model or predictor until it is enabled.
        if (!InputChoices.enabled(prefs,chinese ? mode : "english")) {
            if (current!=null) result.composing=ScriptInput.compose(current.code,raw);
            if (cursor<result.composing.length()) result.caret=cursor;
            return result;
        }
        if (!chinese) englishPreview(result,code);
        else if (current != null) {
            boolean personal = !prefs.getBoolean("privacy",false);
            boolean dict=InputChoices.option(prefs,current.code,InputChoices.DICTIONARY);
            boolean model=InputChoices.option(prefs,current.code,InputChoices.CANDIDATES);
            boolean predict = dict && (!raw.isEmpty() || personal && (dialog.isEmpty()
                    ? text.isEmpty() && !code.equals("CLEAR") && PredictionPrefs.enabled(prefs,current.code,"predict_empty")
                    : PredictionPrefs.enabled(prefs,current.code,"predict_next")));
            boolean touch = personal && InputChoices.option(prefs,current.code,InputChoices.KEYS);
            result.composing = ScriptInput.compose(current.code,raw);
            if (predict || touch) {
                LanguageEngine e = LanguagePacks.engine(context,current.code);
                result.language=e.predict(current,raw,personal ? dialog.toArray(new String[0]) : new String[0],
                        Collections.<String,Integer>emptyMap(),PredictionPrefs.enabled(prefs,current.code,"correction"),
                        personal && PredictionPrefs.enabled(prefs,current.code,"emoji_cand"),
                        touch,PredictionPrefs.enabled(prefs,current.code,LanguageSession.COMPLETE),dict,model,
                        dict && personal ? PredictionUpdates.interests(context).forLanguage(current.code) : InterestLexicon.EMPTY);
                if (dict) LanguageSession.decorate(result.language,current.code,raw,
                        personal && PredictionPrefs.enabled(prefs,current.code,"symbol_cand"));
                if (predict) result.labels.addAll(result.language.words);
                if (cursor==result.composing.length()) result.prior=result.language.prior;
            }
        } else if (!ink.isEmpty()) {
            for (HwCnn.Result item : ShurufaIME.loadHandModel(context).classify(ink, 20))
                result.labels.add(item.ch);
        } else if (!raw.isEmpty() && mode.equals("wubi")) {
            for (WubiTable.Item item : ShurufaIME.loadWubi(context).lookup(raw, 30)) {
                result.labels.add(item.text);
                result.hints.add(item.rest);
            }
        } else if (!raw.isEmpty()) {
            Engine e = dictionary();
            e.t9 = mode.equals("t9");
            e.offerSymbols = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("symbol_cand", true);
            result.pinyinInput = raw;
            result.t9 = e.t9;
            result.words = e.query(raw, false);
            result.composing = ShurufaIME.displayOf(e, result.words, raw, e.t9);
            if (e.t9) result.syllables = e.t9Syllables(raw, new int[2]);
            for (Engine.Candidate c : result.words) result.labels.add(c.text);
        }
        if (chinese && !result.labels.isEmpty() && (mode.equals("wubi") || !ink.isEmpty())) {
            String symbol=SymbolNames.find("zh",result.labels.get(0));
            if (symbol!=null && !prefs.getBoolean("privacy",false) && prefs.getBoolean("symbol_cand",true)
                    && !result.labels.contains(symbol)) {
                result.labels.add(1,symbol);
                if (!result.hints.isEmpty()) result.hints.add(1,"");
            }
        }
        if (cursor<(current==null ? raw.length() : result.composing.length())) {
            if (current==null) result.composing=raw;
            result.caret=cursor;
        }
        return result;
    }
}
