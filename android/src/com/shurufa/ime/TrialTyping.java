package com.shurufa.ime;

import android.content.Context;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 尺寸页的一次临时试打。仅在自己的串行工作线程访问，完全不连接编辑器和个人记录。 */
final class TrialTyping {
    // Bound prediction work independently of the editable spelling.
    private static final int SEARCH_KEYS = 64, DRAFT_KEYS = 4 * SEARCH_KEYS;
    private final Context context;
    private final boolean correction;
    private Engine engine;
    private SpellingRules bundled;
    private WordPack installed;
    private InterestCatalog.Selection interests;
    private java.util.Set<String> suppressed;
    private String text = "", raw = "", mode = "qwerty";
    private String prefix="";
    private CompositionExit.Pick<Void> lastPick;
    private int cursor, position;
    private String closing="";
    private boolean pairs;
    private boolean chinese = true;
    private final JamoKeys.Taps taps=new JamoKeys.Taps();
    private boolean autoSpace;
    private final ArrayList<String> dialog = new ArrayList<>();
    private List<float[]> ink = Collections.emptyList();
    private Result shown = new Result();
    private List<Engine.Group> expanded;
    private int englishStart=-1, englishEnd;
    private EnglishEngine english;
    private String englishVersion;
    private Undo undo;
    void expireUndo() {
        if (undo!=null && android.os.SystemClock.uptimeMillis()-undo.time>=DeleteSwipe.RECOVER_MS) undo=null;
    }

    private final class Undo {
        final String committed=text, pending=raw, pair=closing;
        final String chosen=prefix;
        final CompositionExit.Pick<Void> picks=lastPick;
        final int at=position, draft=cursor, suffix=englishStart, end=englishEnd;
        final List<float[]> strokes=ink;
        final long time=android.os.SystemClock.uptimeMillis();
        DeletePreview.Frame preview(LanguageProfile profile) {
            if (!strokes.isEmpty()) return new DeletePreview.Frame(null,1,false);
            if (pending.isEmpty()) return DeletePreview.line(committed,at,1);
            if (profile!=null) return DeletePreview.line(ScriptInput.compose(profile.code,pending),draft,1);
            return DeletePreview.restoredDraft(mode,codes(),chosen,pending,draft);
        }
        void restore() {
            text=committed; raw=pending; closing=pair;
            prefix=chosen; lastPick=picks;
            position=at; cursor=draft; englishStart=suffix; englishEnd=end; ink=strokes;
        }
    }

    /** 发回界面后不再修改，防止连按或切换布局时点选上一批候选。 */
    static final class Result {
        String text = "", composing = "", pinyinInput = "", prefix="";
        boolean t9;
        String englishSuffix="";
        LanguageEngine.Result language;
        float[] prior;
        int caret = -1, textCaret;
        boolean draft;
        long undoAt=-1;
        DeletePreview.Frame recovery;
        String keys="";
        String mode="";
        boolean unmatchedStroke;
        boolean shape() { return mode.equals("stroke") || mode.equals("wubi"); }
        LanguageProfile profile;
        int draftAt, limit, strokeCount;
        CodeKeys codes;
        DeletePreview.Source preview(boolean restore) {
            if (restore) return DeletePreview.recovery(preview(false),recovery);
            if (strokeCount>0) return DeletePreview.ink(strokeCount);
            if (keys.isEmpty()) return DeletePreview.text("",text,textCaret,limit);
            if (profile!=null) return DeletePreview.language(profile,keys,draftAt);
            return DeletePreview.draft(mode,codes,prefix,keys,draftAt);
        }
        List<float[]> restoreInk;
        final ArrayList<String> labels = new ArrayList<>(), hints = new ArrayList<>();
        List<String> syllables = Collections.emptyList();
        List<Engine.Candidate> words = Collections.emptyList();

        // Keep the actual text separate from hints such as "是 · s".
        List<String> displayLabels() {
            return words.isEmpty() ? labels : ShurufaIME.candidateLabels(words, pinyinInput);
        }
    }

    // Only the worker accesses this cache. A new draw or an edit invalidates
    // both the group indices and the number of keys consumed by a tap.
    List<Engine.Group> expand(Result visible) {
        if (visible != shown || engine == null || shown.pinyinInput.isEmpty()) return Collections.emptyList();
        if (expanded == null) expanded = engine.expandPrefixes(queryKeys(), shown.words);
        return expanded;
    }

    TrialTyping(Context context, boolean correction) {
        this.context = context;
        this.correction = correction;
    }

    private CodeKeys codes() {
        return chinese && CodeKeys.coded(mode)
                ? CodeKeys.of(mode,context.getSharedPreferences("settings",Context.MODE_PRIVATE)) : null;
    }

    /** The keys in front of a caret as the input line shows them. */
    private String shown(String keys,int caret) {
        CodeKeys codes=codes();
        if (codes!=null) return codes.show(keys.substring(0,CodeKeys.snap(keys,caret)));
        String left=keys.substring(0,Math.max(0,Math.min(caret,keys.length())));
        return chinese && mode.equals("stroke") ? StrokeTable.faces(left) : left;
    }

    private boolean pinyinLayout() {
        return mode.equals("qwerty") || mode.equals("t9");
    }

    private String queryKeys() {
        String code=CodeKeys.query(mode,raw);
        if (!pinyinLayout() || code.length()<=SEARCH_KEYS) return code;
        int boundary=code.lastIndexOf('\'',SEARCH_KEYS);
        return code.substring(0,boundary>=SEARCH_KEYS/2 ? boundary : SEARCH_KEYS);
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
            try (InputStream in = BundledData.open(context.getAssets().open("lexicon.tsv"));
                 InputStream usage = ShurufaIME.openFrequency(context)) {
                engine = Engine.forTrial(in, correction, bundled, selected.merge(WordPack.EMPTY,current), usage);
            }
            ShurufaIME.attachExact(context, engine);
            try (InputStream in = context.getAssets().open("rare-characters.tsv")) {
                engine.loadRare(in);
            } catch (java.io.IOException ignored) { } // Older bundles retain the compact dictionary.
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
            if (englishStart>=0) { englishStart-=left; englishEnd-=left; }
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
        taps.reset();
        prefix="";
        lastPick=null;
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

    private void pickEnglish(String value) {
        if (englishStart<0 || shown.englishSuffix.isEmpty()
                || !text.startsWith(shown.englishSuffix,englishStart)) return;
        text=text.substring(0,englishStart)+text.substring(englishEnd);
        position=englishStart;
        englishStart=-1;
        autoSpace=!shown.language.literal(value);
        if (autoSpace) append(value+" ");
        else typeSymbol(value);
    }

    // A private dictionary for this trial. Never attach the user's history.
    private void englishPreview(Result result) throws java.io.IOException {
        if (englishStart<0 || englishEnd-englishStart>64) return;
        android.content.SharedPreferences prefs=context.getSharedPreferences("settings",Context.MODE_PRIVATE);
        if (prefs.getBoolean("privacy",false) || !InputChoices.uses(prefs,"en",InputChoices.DICTIONARY)) return;
        String version=LanguagePacks.englishToken(context);
        if (english==null || !version.equals(englishVersion)) {
            try {
                english=version.isEmpty() ? null : LanguagePacks.readEnglish(context,version).open(false);
            } catch (java.io.IOException unavailable) { english=null; }
            if (english==null) english=new EnglishArchive(LanguagePacks.assets(context)).open(false);
            englishVersion=version;
        }
        english.correction=PredictionPrefs.enabled(prefs,"en","correction");
        boolean emoji=PredictionPrefs.enabled(prefs,"en","emoji_cand");
        if (emoji && !Emoji.hasEnglishIndex()) Emoji.loadEnglish(context.getAssets().open("emoji-en.tsv"));
        String word=text.substring(englishStart,englishEnd);
        LanguageEngine.Result matches=EnglishCandidates.build(english,word,null,prefs.getBoolean("en_autocorrect",true),false,
                PredictionPrefs.enabled(prefs,"en","symbol_cand"),emoji,Collections.<String>emptyList(),
                PredictionUpdates.interests(context).forLanguage("en"));
        result.englishSuffix=word;
        if (position<englishEnd) result.caret=position-englishStart;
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
        int used = index < shown.words.size() ? shown.words.get(index).consumed : raw.length();
        pick(shown.labels.get(index), used);
    }

    private void pick(String value, int used) {
        String remaining=raw.substring(used).replaceFirst("^'+", "");
        if (remaining.isEmpty()) {
            if (!prefix.isEmpty()) append(prefix);
            typeSymbol(value);
            reset();
            return;
        }
        lastPick=new CompositionExit.Pick<>(lastPick,raw,remaining,prefix,null);
        prefix+=value;
        raw=remaining;
        cursor = raw.length();
        ink = Collections.emptyList();
    }

    private void finishWord() {
        if (!chinese) { reset(); return; }
        LanguageProfile ext = LanguageProfile.get(mode);
        if (ext != null) append(ScriptInput.compose(ext.code,raw));
        else if (shown.labels.isEmpty()) {
            // A disabled layout still previews literal keys. An enabled
            // stroke board with no match clears them on space or punctuation.
            if (!shown.unmatchedStroke) append(prefix+CodeKeys.literal(mode,raw));
        }
        else {
            pick(0);
            if (!raw.isEmpty()) append(prefix+CodeKeys.literal(mode,raw));
        }
        reset();
    }

    private void erase(CodeKeys codes) {
        CodeKeys.Edit edit=codes.erase(raw,cursor);
        raw=edit.text; cursor=edit.caret;
    }

    private void settle(int action) {
        // Direct English practice has already inserted its letters. Only
        // this trial's own conversion buffer may be changed at a boundary.
        if (chinese && (!raw.isEmpty() || !ink.isEmpty())) {
            if (action==CompositionExit.FIRST && LanguageProfile.get(mode)==null && !shown.unmatchedStroke) finishWord();
            else {
                String keys=mode.equals("t9") ? Engine.toT9(raw.replace("'","")) : CodeKeys.coded(mode) || mode.equals("stroke")
                        ? CodeKeys.literal(mode,raw) : raw;
                String first=!shown.labels.isEmpty() ? shown.labels.get(0) : LanguageProfile.get(mode)==null
                        ? keys : ScriptInput.compose(LanguageProfile.get(mode).code,raw);
                append(CompositionExit.resolve(action,prefix,keys,first));
            }
        }
        reset();
        boundary();
    }

    Result input(String code, Result visible, List<float[]> strokes) throws Exception {
        return input(code,visible,strokes,android.os.SystemClock.uptimeMillis());
    }

    Result input(String code,Result visible,List<float[]> strokes,long pressedAt) throws Exception {
        android.content.SharedPreferences prefs=context.getSharedPreferences("settings",Context.MODE_PRIVATE);
        pairs=prefs.getBoolean(TextEditing.PAIRS,true) && !prefs.getBoolean("privacy",false);
        if (!pairs) closing="";
        LanguageProfile profile = chinese ? LanguageProfile.get(mode) : null;
        boolean swipe=DeleteSwipe.gesture(code);
        boolean backspace=code.equals("DEL") || code.equals("DEL_REPEAT");
        boolean unpick=backspace && lastPick!=null && prefs.getBoolean(CompositionExit.UNDO_PICK,true);
        boolean recovery=DeleteSwipe.allowed(prefs,DeleteSwipe.RESTORE) && !prefs.getBoolean("privacy",false);
        if (swipe && !DeleteSwipe.allowed(prefs,code)) return shown;
        if (!recovery) undo=null;
        else expireUndo();
        if (unpick) undo=null;
        else if (backspace || swipe && !DeleteSwipe.RESTORE.equals(code)) {
            if (recovery && (undo==null || !code.equals("DEL_REPEAT"))) undo=new Undo();
        } else if (!swipe) {
            undo=null;
            if (!chinese && code.length()==1 && (Character.isLetter(code.charAt(0))
                    || code.equals("'") && englishStart>=0)
                    && InputChoices.enabled(prefs,"english") && InputChoices.uses(prefs,"en",InputChoices.DICTIONARY)
                    && !prefs.getBoolean("privacy",false)) {
                if (englishStart<0) englishStart=englishEnd=position;
                englishEnd++;
            } else if (!code.startsWith("TEXT_AT:") && !code.startsWith("MOVE:") && !code.startsWith("CARET:")
                    && !code.startsWith("PICK:") && !code.startsWith("PICK_EMO:")) englishStart=-1;
        }
        if ("LIT:'".equals(code) && profile!=null && profile.japanese() && raw.endsWith("n")) code="'";
        boolean script=profile!=null && ScriptInput.canType(profile,code);
        if (!script) taps.reset();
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
            int split=code.indexOf(':',5);
            if (split < 0) pick(Integer.parseInt(code.substring(5)));
            else {
                int group=Integer.parseInt(code.substring(5,split))-1;
                int index=Integer.parseInt(code.substring(split+1));
                if (expanded==null || group<0 || group>=expanded.size()) return shown;
                List<Engine.Candidate> items=expanded.get(group).items;
                if (index<0 || index>=items.size()) return shown;
                Engine.Candidate candidate=items.get(index);
                if (!engine.current(candidate) || candidate.consumed<=0 || candidate.consumed>raw.length()) return shown;
                pick(candidate.text, candidate.consumed);
            }
        } else if (code.startsWith("TEXT_AT:")) {
            int tap=Math.max(0,Math.min(text.length(),Integer.parseInt(code.substring(8))));
            int action=CompositionExit.read(prefs,CompositionExit.MOVE);
            if (tap!=position && action!=CompositionExit.KEEP && (!raw.isEmpty() || !ink.isEmpty())) {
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
            } else cursor=codes()!=null ? CodeKeys.step(raw,cursor,delta) : Math.max(0,Math.min(draftLength,cursor+delta));
        } else if (code.startsWith("CARET:")) {
            if (visible!=shown) return shown;
            int index=Integer.parseInt(code.substring(6));
            if (!chinese && !shown.englishSuffix.isEmpty())
                position=englishStart+Math.max(0,Math.min(index,shown.englishSuffix.length()));
            else if (codes()!=null) cursor=codes().input(raw,Math.max(0,index));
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
                } else if (codes()!=null) {
                    for (int i=0;i<n && cursor>0;i++) erase(codes());
                    if (raw.isEmpty()) reset();
                } else {
                    int left=TextEditing.move(raw,cursor,-n);
                    raw=raw.substring(0,left)+raw.substring(cursor);
                    cursor=left;
                    if (raw.isEmpty()) reset();
                }
            } else {
                int limit=Math.max(0,englishStart);
                int left=all ? limit : Math.max(limit,TextEditing.move(text,position,-n));
                int right=all ? englishStart<0 ? text.length() : englishEnd : position;
                text=text.substring(0,left)+text.substring(right);
                englishEnd-=right-left;
                position=left;
                closing=""; boundary();
            }
        } else if (unpick) {
            prefix=prefix.substring(0,lastPick.prefixLength);
            raw=lastPick.keys+raw;
            cursor+=lastPick.keys.length();
            lastPick=lastPick.previous;
        } else if (backspace) {
            if (mode.equals("t9") && cursor==raw.length() && raw.endsWith("'") && cursor >= 2 && Character.isLetter(raw.charAt(cursor-2))) {
                int start = cursor-1;
                while (start > 0 && Character.isLetter(raw.charAt(start-1))) start--;
                raw = raw.substring(0, start) + Engine.toT9(raw.substring(start, cursor-1));
                cursor = raw.length();
            } else if (codes()!=null && cursor>0) {
                erase(codes());
                if (raw.isEmpty()) reset();
            } else if (profile!=null && cursor>0) {
                ScriptInput.Edit edit=ScriptInput.edit(profile,raw,cursor,null);
                raw=edit.raw; cursor=edit.caret;
            } else if (cursor > 0) {
                raw = raw.substring(0, cursor-1) + raw.substring(cursor);
                cursor--;
                if (raw.isEmpty()) reset();
            } else if (raw.isEmpty() && position>0) {
                boundary();
                int left=TextEditing.move(text,position,-1);
                if (left<englishStart) englishStart=-1;
                englishEnd-=position-left;
                text=text.substring(0,left)+text.substring(position);
                position=left;
            }
        } else if (code.startsWith("PY:") && mode.equals("stroke")) {
            String part=StrokeTable.part(code.substring(3));
            if (raw.length()+part.length()>48) return shown;
            raw=raw.substring(0,cursor)+part+raw.substring(cursor);
            cursor+=part.length();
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
        } else if (script) {
            if (raw.length() >= 64) finishWord();
            autoSpace=false;
            ScriptInput.Edit edit=ScriptInput.edit(profile,raw,cursor,code,taps.again(profile.style,code,pressedAt));
            raw=edit.raw; cursor=edit.caret;
        } else if (code.equals("SPACE")) {
            if (raw.isEmpty() && ink.isEmpty()) { append(" "); autoSpace=false; }
            else finishWord();
        } else if (code.equals("ENTER")) {
            if (!raw.isEmpty()) { append(prefix+CodeKeys.literal(mode,raw)); reset(); }
            else if (!ink.isEmpty()) finishWord();
            else append("\n");
        } else if (chinese && mode.equals("stroke") && KeyboardSymbols.stroke(code)) {
            if (raw.length()>=48) return shown;
            raw=raw.substring(0,cursor)+StrokeTable.KEYS.charAt(code.charAt(1)-'1')+raw.substring(cursor);
            cursor++;
        } else if (codes()!=null && codes().accepts(code) && !(raw.isEmpty() && code.equals(";"))) {
            if (raw.length()>=40) finishWord();
            CodeKeys.Edit edit=codes().type(raw,cursor,code);
            raw=edit.text; cursor=edit.caret;
        } else if (codes()!=null && !raw.isEmpty() && (code.equals("SEP") || code.equals("'"))) {
            return shown;
        } else if (profile == null && chinese && (code.matches("[a-z]") || code.matches("T[1-9]") || code.equals("SEP") || code.equals("'"))) {
            String letter = code.equals("T1") || code.equals("SEP") ? "'" : code.startsWith("T") ? code.substring(1) : code;
            if (letter.equals("'") && (cursor == 0 || raw.charAt(cursor-1) == '\''
                    || cursor<raw.length() && raw.charAt(cursor)=='\'')) return shown;
            if (mode.equals("wubi") && cursor==raw.length() && InputChoices.enabled(prefs,mode)) {
                WubiTable codes = ShurufaIME.loadWubi(context);
                if (raw.length() >= 4 || !codes.hasPrefix(raw + letter)) finishWord();
                if (!codes.hasPrefix(raw + letter)) letter = "";
            } else if (mode.equals("wubi") && raw.length()>=4) return shown;
            else if (raw.length() >= (pinyinLayout() ? DRAFT_KEYS : 32))
                finishWord();
            raw = raw.substring(0, cursor) + letter + raw.substring(cursor);
            cursor += letter.length();
        } else {
            finishWord();
            if (profile!=null || !chinese) {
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
        result.mode=chinese ? mode : "english";
        if (position<englishStart || position>englishEnd || englishEnd<=englishStart || englishEnd>text.length()) englishStart=-1;
        result.draft=!raw.isEmpty() || englishStart>=0 || !ink.isEmpty();
        if (undo!=null) { result.undoAt=undo.time; result.recovery=undo.preview(profile); }
        if ((swipe || code.startsWith("TEXT_AT:")) && (mode.equals("hand") || mode.equals("fullhand"))) result.restoreInk=ink;
        result.text = text;
        result.prefix=prefix;
        result.textCaret=position;
        result.composing = shown(raw,raw.length());
        result.codes=codes();
        shown = result;
        expanded = null;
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
        if (!chinese) englishPreview(result);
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
            HwCnn net = ShurufaIME.loadHandModel(context);
            for (HwCnn.Result item : net.classify(ink, 20)) result.labels.add(item.ch);
            net.suggestRepeated(ink, ShurufaIME.readings().repeats, result.labels);
            result.hints.addAll(ShurufaIME.readings().hints(result.labels));
        } else if (!raw.isEmpty() && mode.equals("stroke")) {
            for (StrokeTable.Item item : ShurufaIME.loadStrokes(context).lookup(raw, StrokeTable.LIMIT)) {
                result.labels.add(item.text);
                result.hints.add(item.rest.length()<=4 ? item.rest : "");
            }
            result.unmatchedStroke=result.labels.isEmpty();
        } else if (!raw.isEmpty() && mode.equals("wubi")) {
            boolean hints=prefs.getBoolean("wubi_hint",true);
            for (WubiTable.Item item : ShurufaIME.loadWubi(context).lookup(raw, 40)) {
                result.labels.add(item.text);
                if (hints) result.hints.add(item.rest);
            }
        } else if (!raw.isEmpty()) {
            Engine e = dictionary();
            e.setContext(prefix);
            e.t9 = mode.equals("t9");
            e.preferChat = prefs.getBoolean("prefer_chat", true);
            e.offerSymbols = prefs.getBoolean("symbol_cand", true);
            result.pinyinInput = raw;
            result.t9 = e.t9;
            String query=queryKeys();
            result.words = e.query(query, false);
            if (pinyinLayout() && raw.length()>SEARCH_KEYS && raw.charAt(query.length())!='\'') {
                // The last syllable may cross the window. Only offer
                // explicit cuts that leave those keys for the next query.
                ArrayList<Engine.Candidate> pieces=new ArrayList<>();
                for (Engine.Candidate c : result.words)
                    if (c.consumed>0 && c.consumed<query.length() && !c.completion && !c.isSymbol()) pieces.add(c);
                result.words=pieces;
            }
            if (codes()==null) result.composing = ShurufaIME.displayOf(e, result.words, raw, e.t9);
            if (e.t9) result.syllables = e.t9Syllables(raw, new int[2]);
            for (Engine.Candidate c : result.words) result.labels.add(c.text);
        }
        if (chinese && !result.labels.isEmpty() && (result.shape() || !ink.isEmpty()) && !prefs.getBoolean("privacy",false)) {
            String first=result.labels.get(0);
            EmojiSuggestions emoji=new EmojiSuggestions();
            if (result.shape() && prefs.getBoolean("emoji_cand",true)) emoji.simple(first);
            String symbol=SymbolNames.find("zh",first);
            if (symbol!=null && prefs.getBoolean("symbol_cand",true) && !result.labels.contains(symbol)) {
                result.labels.add(1,symbol);
                if (!result.hints.isEmpty()) result.hints.add(1,"");
                emoji.reserveSymbol(symbol,1);
            }
            if (!emoji.empty()) {
                // Preview the same slots without consulting personal history.
                EmojiSuggestions.Ranked matches=emoji.rank(Collections.<String>emptyList(),result.labels.size(),2);
                for (int i=0;i<matches.inline.size();i++) {
                    result.labels.add(matches.positions[i],matches.inline.get(i));
                    if (!result.hints.isEmpty()) result.hints.add(matches.positions[i],"");
                }
            }
        }
        if (cursor<(current==null ? raw.length() : result.composing.length())) {
            if (current==null) result.composing=shown(raw,raw.length());
            result.caret=current==null ? shown(raw,cursor).length() : cursor;
        }
        return result;
    }
}
