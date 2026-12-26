package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Android 中文引擎。与 Rust 共享基础词典和模型词表，Android 另用对话微调的权重。
 * 支持九键、确认式学习、可替换的本地扩展词库及成语古诗文索引。
 */
public final class Engine {
    // —— 配置（与 Rust Config 默认值一致）——
    public volatile double alpha = 0.3;
    // Typed syllables constrain decoding more strongly than empty input.
    private static final double TYPED_NEURAL_SCALE = .42;
    private static final double TYPED_BACKOFF = 1000;
    double learnCap = 1.0;
    double uncoveredPenalty = Double.parseDouble(System.getProperty("prelude.uncovered", "0.8"));
    double wUserUni = 0.15, wUserBi = 0.35, wScene = 0.1, evidenceHalf = 20;
    public double abbrevPenalty = 2; double tailPenalty = 1, partialPenalty = 2.5, lmK = 100;
    int beam = 8, maxWordSyl = 6, rerankTop = 16, nbest = 6, nnContextChars = 10, maxCandidates = 40;
    // Independent of the short character reranker. Nothing upstream of
    // the word model (including reviewed phrases) needs to be clipped here.
    int wordContextChars = CONTEXT_CHARS;
    public volatile boolean privacy = false;
    /** 九键模式：输入为数字串（2-9），1 或 ' 为分隔，字母段为已选定的拼音 */
    public boolean t9 = false;
    /** false：选词即时适度调频（默认，设置里可关）；true：只用逐条确认过的记录学习 */
    public volatile boolean reviewFirst = false;
    public volatile boolean recordHistory = true;
    final ConversationWindow conversation=new ConversationWindow();
    private ConversationWindow.Evidence recent=ConversationWindow.Evidence.EMPTY;
    public volatile boolean offerCompletions = true, offerClassics = true;
    public volatile boolean offerSymbols = true;
    public volatile boolean offerEmpty = true, offerStarters = true;
    public volatile boolean offerNext = true;
    private PredictionModel general = PredictionModel.EMPTY, personal = PredictionModel.EMPTY;
    private ReviewHistory.Snapshot trained;
    private volatile WordPack installed = WordPack.EMPTY;
    private volatile long installRevision;
    private WordPack queryPack = WordPack.EMPTY;
    private volatile long contextRevision;

    // A background vocabulary refresh can happen while a keyboard row is visible.
    // Bind one query to one model, including the deferred neural pass.
    private static final class Origin {
        final WordPack pack;
        final ReviewHistory.Snapshot rows;
        final long context, revision;
        final boolean privacy;
        final IncompleteRanker.Input incomplete;
        final LastInitial last;
        final String pending;
        final float[] keyMass;
        final List<Candidate> direct;
        final PendingPick picked;
        Prefixes prefixes;
        Pieces pieces;
        final boolean enhanced, chatEnabled, corrections, completions, classics, nine, next, starters, paths;
        Origin(Engine e, IncompleteRanker.Input incomplete, String pending, LastInitial last,
               boolean paths, float[] keys, List<Candidate> direct) {
            this.direct=direct;
            picked = e.pendingPick;
            keyMass=keys;
            this.paths = paths;
            this.last = last;
            this.incomplete = incomplete;
            this.pending = pending;
            nine = e.t9;
            enhanced = e.enhanceIncomplete;
            chatEnabled = e.preferChat;
            corrections = e.correction;
            completions = e.offerCompletions;
            next = e.offerNext;
            starters = e.offerStarters;
            classics = e.offerClassics;
            pack = e.queryPack; rows = e.trained;
            context = e.contextRevision; privacy = e.privacy; revision = e.installRevision;
        }
    }

    private boolean sameSource(Origin o) {
        return o!=null && o.privacy==privacy && o.revision==installRevision
                && (privacy || o.pack==installed && o.rows==user.reviewed());
    }

    boolean current(Candidate c) {
        Origin o = c.origin;
        return sameSource(o) && (!(c.partialPick || c.continued)
                || o.context == contextRevision && o.nine == t9 && o.picked == pendingPick)
                && (!c.chatRank || o.context==contextRevision && o.nine==t9
                && o.chatEnabled==preferChat && o.enhanced==enhanceIncomplete
                && o.next==offerNext && o.starters==offerStarters) && (!c.classic || offerClassics) && (!c.prediction || o.classics == offerClassics)
                && (!c.completion || offerCompletions && o.context==contextRevision && o.nine==t9
                    && o.next==offerNext && o.chatEnabled==preferChat && o.enhanced==enhanceIncomplete)
                && (c.nineInput==null || nineInitials!=null && smartInput())
                && (!c.isSymbol() || offerSymbols)
                && (!c.prediction || (!privacy && o.context == contextRevision));
    }

    private List<Candidate> stamp(List<Candidate> result) {
        return stamp(result, null, null, null, false, null, null);
    }

    float[] keyMass(Candidate first,boolean nine) {
        Origin o=first.origin;
        if (o==null || o.keyMass==null || o.context!=contextRevision || o.nine!=nine || !o.next || !offerNext
                || privacy || !preferChat || o.enhanced!=enhanceIncomplete || !current(first)) return null;
        return o.keyMass;
    }

    private List<Candidate> stamp(List<Candidate> result, IncompleteRanker.Input incomplete, String pending,
                                  LastInitial last, boolean paths, float[] keys, List<Candidate> direct) {
        Origin o = new Origin(this, incomplete, pending, last, paths, keys, direct);
        if (direct!=null) for (Candidate c:direct) c.origin=o;
        for (Candidate c : result) { c.origin = o; c.alternative = c != result.get(0); }
        return result;
    }
    private final HashMap<String, Double> hints = new HashMap<>();
    private DailyWords daily;
    private AlignedInitials aligned, nineInitials;
    private NineOrder nineOrder;
    private KeySegments segments;
    private ContinuationModel continuations;

    void loadContinuations(InputStream data) throws IOException {
        continuations=data==null ? null : new ContinuationModel(data);
        installRevision++;
    }

    void loadSegments(InputStream data) throws IOException {
        KeySegments old=segments;
        segments=data==null ? null : new KeySegments(data);
        if (old!=null) old.close();
        installRevision++;
    }
    private int[][] dailyReadings;

    void loadDaily(InputStream data) throws IOException {
        DailyWords old=daily;
        daily = data == null ? null : new DailyWords(data, true);
        dailyReadings=daily==null ? null : completionReadings(daily);
        if (daily!=null) daily.readings(this);
        if (old!=null) old.close();
        if (data==null) {
            loadAligned(null);
            loadSegments(null);
            loadContinuations(null);
            loadNineInitials(null);
        }
    }

    void loadAligned(InputStream data) throws IOException {
        AlignedInitials old=aligned;
        aligned=data==null ? null : new AlignedInitials(data,words,syls,sylNames,baseEntries);
        if (old!=null) old.close();
        installRevision++;
    }

    void loadNineInitials(InputStream data) throws IOException {
        AlignedInitials old=nineInitials;
        nineInitials=data==null ? null : new AlignedInitials(data,words,syls,sylNames,baseEntries,true);
        nineOrder=null;
        if (old!=null) { old.close(); installRevision++; }
    }

    void loadNineOrder(InputStream data) throws IOException {
        nineOrder=nineInitials==null || data==null ? null : new NineOrder(data);
    }

    void loadDailyLinks(InputStream data) throws IOException {
        if (daily != null) daily.loadLinks(data);
    }
    private final HashMap<String, Double> starters = new HashMap<>();
    // 只影响确实与声母对齐的整段候选，取值 0..1。基础词边缓存与个人习惯无关。
    volatile double initialPreference, initialKeyPreference, ninePreference;
    volatile boolean enhanceIncomplete = true, preferChat = true;
    IncompleteRanker incompleteRanker;
    private ChatPrior chat = ChatPrior.EMPTY;
    private DialogueModel phrases, fields;
    void loadFields(InputStream in) throws IOException {
        fields=in==null ? null : new DialogueModel(in,words,baseEntries,syls,sylNames,true);
        installRevision++;
    }

    void loadDialogue(InputStream in) throws IOException {
        phrases=in==null ? null : new DialogueModel(in,words,baseEntries,syls,sylNames);
        installRevision++;
    }
    private SpokenModel spoken;
    void loadSpoken(InputStream in) throws IOException {
        spoken=in==null ? null : new SpokenModel(in,words,baseEntries,syls,sylNames);
    }
    private ChatSpellings chatSpellings;

    void loadChatSpellings(InputStream in) throws IOException {
        chatSpellings=in==null ? null : new ChatSpellings(in,baseEntries,syls,sylNames);
    }
    private PredictionModel dialogue = PredictionModel.EMPTY;
    private Classics classics;

    void loadClassics(InputStream in) throws IOException { classics = Classics.read(in, chat); }

    void loadLinks(InputStream in) throws IOException {
        dialogue = PredictionModel.readLinks(in, words, baseEntries);
    }
    private WordRepair repairs;
    private SentencePrior sentence;
    void loadSentencePrior(InputStream in) throws IOException {
        sentence = new SentencePrior(in);
        initialCharacters.clear();
    }
    private static final double SENTENCE = .63;
    // A mixed spelling can be much shorter than its reading. Avoid biasing
    // towards deleting a syllable just because every log probability is negative.
    private static final double MIXED_CHAR = 1.65, FULL_CHAR = .18;

    void loadChat(InputStream in) throws IOException {
        bridgeCache.clear();
        chat = ChatPrior.EMPTY;
        if (repairs == null) repairs = new WordRepair(syls, sylNames, baseEntries);
        chat = ChatPrior.read(in, words, baseEntries, syls, sylNames);
    }

    private boolean smartInput() {
        return !privacy && enhanceIncomplete && incompleteRanker != null && neural != null && alpha > 0;
    }

    private boolean assistTyping() { return !t9 && smartInput(); }
    private final HashMap<String, ArrayList<Integer>> byFirstSyllable = new HashMap<>();
    private final HashMap<String, String> singleReading = new HashMap<>();
    private final HashMap<String, Integer> exceptionalReading = new HashMap<>();
    private String queryPrevious;
    private boolean hasLiveCounts;

    public void loadPrediction(InputStream links, InputStream words) throws IOException {
        general = PredictionModel.read(links, words);
        if (daily!=null) daily.readings(this);
        starters.clear();
        general.hints("", starters, false, false);
    }

    void install(WordPack pack) { installed = pack; installRevision++; }

    /** Only the decoder thread may publish a new model and its matching term weights. */
    void install(WordPack pack, Neural replacement, int baseline) {
        if (baseline >= 0) {
            Neural old = neural;
            neural = replacement;
            WordPack.modelBaseline = baseline;
            if (old != null && old != replacement) old.close();
        }
        install(pack);
    }

    void syncReviewed() {
        ReviewHistory.Snapshot current = user.reviewed();
        if (current != trained) {
            personal = PredictionModel.train(current, this);
            trained = current;
            gainMemo.clear();
        }
    }

    private DailyWords.Scores prepareHints(String code) {
        boolean next = code == null;
        hints.clear();
        queryPack = privacy ? WordPack.EMPTY : installed;
        queryPrevious = prevWord();
        hasLiveCounts = !privacy && !reviewFirst && user.wordCount() > 0;
        recent=ConversationWindow.Evidence.EMPTY;
        if (privacy) return null;
        syncReviewed();
        String text = fullContext();
        boolean initial = PredictionModel.atStart(text);
        if (hasLiveCounts && recordHistory)
            recent=conversation.read(queryPrevious,initial,System.nanoTime());
        if (initial && !next) return null;
        // Respect the incomplete-input switch without changing the ranking
        // of complete syllables when only that switch is toggled.
        boolean enabled = next || smartInput() || !t9 && (INITIALS.contains(code) || !mayBeIncomplete(code));
        DailyWords.Scores scores = enabled && !initial && daily != null && preferChat && alpha > 0 && offerNext
                ? daily.next(text.substring(Math.max(0,text.length()-wordContextChars)),next) : null;
        general.hints(text, hints, false, next);
        if (next && scores != null && scores.length > 4) {
            // General corpus suffixes can come from an unrelated topic.
            // Apply the discount before adding reviewed and classical matches.
            for (Map.Entry<String,Double> item : hints.entrySet()) item.setValue(.02*item.getValue());
        }
        if (!next && scores != null) {
            // Only change ranking among valid spellings. Never inject a word
            // whose reading does not match the keys being composed.
            for (String word : scores.top)
                PredictionModel.boost(hints, word, .28 * scores.weight(word));
        }
        if (next && preferChat && smartInput()) dialogue.dialogue(text, hints);
        if (next && offerClassics && offerNext && classics != null) classics.predict(text,hints);
        personal.hints(text, hints, true, next);
        if (next) recent.suggest(hints);
        if (next && !initial) {
            PredictionModel.addEndings(general.terms, text, hints, false);
            PredictionModel.addEndings(queryPack, text, hints, true);
        }
        return scores;
    }

    // Recover pinyin for legacy records or user edits. Never guess an unknown character.
    String inferReading(String text) {
        StringBuilder result = new StringBuilder();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + 4);
            while (end > start + 1 && (frequency(text.substring(start, end)) == 0
                    || userWords.contains(text.substring(start, end)))) end--;
            if (result.length() > 0) result.append('/');
            String part = text.substring(start, end);
            WordPack.Term curated = general.terms.byWord(part);
            Integer id = exceptionalReading.get(part);
            if (curated != null) result.append(curated.reading);
            else if (id != null) appendReading(result, id);
            else for (int i = start; i < end; i++) {
                String py = singleReading.get(text.substring(i,i+1));
                if (py == null) return "";
                if (i != start) result.append(' ');
                result.append(py);
            }
            start = end;
        }
        return result.toString();
    }

    // 同音词在主列表截断后补入，不占用重排的预测名额。
    private enum ExactTail { HOMOPHONE, UNIQUE_TERM }

    public static final class Candidate {
        public final String text;
        public final int consumed;
        double score;
        final String evalText;
        final int[] entries;
        final double lmPart;
        public final boolean prediction;
        private Origin origin;
        private boolean alternative;
        public boolean corrected = false;
        boolean finalInitial, classic, reserveThird;
        // Only generated replies are removed and regenerated during the second
        // pass. Existing words promoted by the chat model remain ordinary paths.
        private boolean generatedReply, chatRank;
        private boolean partialPick, continued;
        private Sentence sentence;
        private String nineInput, phraseInput;
        int omitted; // 正数为省略的韵母数，-1 仅表示未输完的尾音，0 不参与专用排序。
        public boolean completion = false;
        private boolean piece; // 逐段选词用的开头字词，接在排好的候选之后，不参与重排。
        private boolean rare; // 展开分组中的补充词，选中时才为它分配词条。
        private ExactTail exactTail;
        String symbolInput; // 精确匹配的原输入，仅点选生效，不进入字词学习或神经重排。
        public boolean isSymbol() { return symbolInput != null; }
        String extra; // selected spelling, with / between words, when a path includes an overlay
        String entered; // 仅用于显示。选词、学习和导出始终通过词典条目取规范读音。

        Candidate(String text, String evalText, int consumed, double score, int[] entries, double lmPart, boolean prediction) {
            this.text = text; this.evalText = evalText; this.consumed = consumed; this.score = score;
            this.entries = entries; this.lmPart = lmPart; this.prediction = prediction;
        }
    }

    public static final class SelectResult {
        public final String commit;
        public final String remaining;
        private Receipt receipt;
        Learned learned;
        SelectResult(String c, String r) { commit = c; remaining = r; }
    }

    // —— 音节 ——
    private final HashMap<String, Short> sylId = new HashMap<>();
    private final ArrayList<String> sylNames = new ArrayList<>();
    private final HashSet<String> prefixes = new HashSet<>();
    private int maxSylLen = 6;
    private static final HashSet<String> INITIALS = new HashSet<>();
    static {
        for (String s : "b p m f d t n l g k h j q x zh ch sh r z c s y w".split(" ")) INITIALS.add(s);
    }

    /** 输入行显示用的自动分词：只在用户按下的字母之间插入分隔，不改字母。
     *  动态规划取代价最小的切分：完整音节 1，单独声母（简拼）1.5，其他单个字母 3；用户自己打的分隔保留。 */
    public String segmentRaw(String raw) {
        StringBuilder out = new StringBuilder();
        String[] parts = raw.split("'", -1);
        for (int pi = 0; pi < parts.length; pi++) {
            if (pi > 0) out.append('\'');
            String s = parts[pi];
            String keys = foldUmlaut(s);
            int n = s.length();
            if (n == 0) continue;
            double[] best = new double[n + 1];
            int[] from = new int[n + 1];
            java.util.Arrays.fill(best, Double.MAX_VALUE);
            best[0] = 0;
            for (int i = 0; i < n; i++) {
                if (best[i] == Double.MAX_VALUE) continue;
                for (int j = i + 1; j <= Math.min(n, i + maxSylLen); j++) {
                    String t = keys.substring(i, j);
                    double c = sylId.containsKey(t) ? 1 : INITIALS.contains(t) ? 1.5 : j == i + 1 ? 3 : -1;
                    if (c < 0) continue;
                    // 同代价时偏向前一个音节更长（xian 不拆成 xi'an，fangan → fang'an）
                    if (best[i] + c <= best[j] + 1e-9) { best[j] = best[i] + c; from[j] = i; }
                }
            }
            ArrayList<String> segs = new ArrayList<>();
            for (int j = n; j > 0; j = from[j]) segs.add(0, s.substring(from[j], j));
            for (int k = 0; k < segs.size(); k++) { if (k > 0) out.append('\''); out.append(segs.get(k)); }
        }
        return out.toString();
    }

    // —— 词典 ——
    private final ArrayList<String> words = new ArrayList<>();
    private final ArrayList<short[]> syls = new ArrayList<>();
    private long[] freq = new long[1 << 18];
    private final HashMap<String, int[]> byInit = new HashMap<>();
    // A negative test is exact. Hash collisions only cost an extra dictionary lookup.
    private final java.util.BitSet longerPrefix = new java.util.BitSet(1<<20);
    private static int prefixBit(int h) { return (h * 0x9e3779b9) >>> 12; }
    // The lexicon is append-only. Keep just id+1 in the index instead of a
    // second copy of every word concatenated with its complete spelling.
    // Forgotten entries remain addressable so restoring a word reuses its ID.
    private int[] wordSlots = new int[1024];

    private static int firstSlot(String word, int mask) {
        int h = word.hashCode() * 0x9e3779b9;
        return (h ^ h >>> 16) & mask;
    }

    private void indexEntry(int id) {
        if (id >= wordSlots.length * 2 / 3) {
            int[] old = wordSlots;
            wordSlots = new int[old.length * 2];
            for (int item : old) if (item != 0) putEntry(item - 1);
        }
        putEntry(id);
    }

    private void putEntry(int id) {
        int mask = wordSlots.length - 1;
        int slot = firstSlot(words.get(id), mask);
        while (wordSlots[slot] != 0) slot = (slot + 1) & mask;
        wordSlots[slot] = id + 1;
    }

    // Unigram probability uses the most frequent reading. Read it from
    // the same slots as the spelling lookup. Clearing an entry must also
    // remove its contribution when another pronunciation remains active.
    private int mostFrequent(String word) {
        if (word == null) return -1;
        int mask = wordSlots.length - 1;
        int best = -1;
        for (int i = firstSlot(word, mask); wordSlots[i] != 0; i = (i + 1) & mask) {
            int id = wordSlots[i] - 1;
            if ((best < 0 || freq[id] > freq[best]) && words.get(id).equals(word) && !dead.get(id)) best = id;
        }
        return best;
    }

    private long frequency(String word) {
        int id = mostFrequent(word);
        return id < 0 ? 0 : freq[id];
    }

    private int findEntry(String word, String... py) {
        int mask = wordSlots.length - 1;
        next:
        for (int i = firstSlot(word, mask); wordSlots[i] != 0; i = (i + 1) & mask) {
            int id = wordSlots[i] - 1;
            if (!words.get(id).equals(word)) continue;
            short[] s = syls.get(id);
            if (s.length != py.length) continue;
            for (int j = 0; j < s.length; j++)
                if (!sylNames.get(s[j]).equals(py[j])) continue next;
            return id;
        }
        return -1;
    }
    private long totalFreq = 0;

    // —— n-gram ——
    private final HashMap<String, HashMap<String, Integer>> bigram = new HashMap<>();
    private final HashMap<String, Integer> leftTotal = new HashMap<>();
    private final HashMap<String, ArrayList<String>> followers = new HashMap<>();

    public final UserModel user;

    public Engine() { this(new UserModel()); }

    Engine(UserModel model) {
        user = model;
        user.listener = new UserModel.Listener() {
            public void forgot(String w) { forgetUserEntry(w); }
            public void cleared() { clearUserEntries(); }
            public void restored() { ops.add(new Runnable() { public void run() { restorePhrases(); } }); }
        };
    }
    public volatile Neural neural;

    static final int CONTEXT_CHARS = 64;
    private String context = "";
    private String lastWord = null;
    // 只有本输入框里刚上屏的词才能作为学习用的前词；编辑框原有文字只用于本轮推理，不落盘
    private String sessionWord = null;
    private boolean prevLearnable = false;
    private String learnPrev() { return prevLearnable ? lastWord : null; }
    /** 敏感字样（密码、证件、地址等）不进入任何个人数据 */
    private static boolean learnable(String w) { return w != null && !ReviewHistory.sensitive(w); }
    private String scene = "";
    private final ArrayList<Integer> pending = new ArrayList<>();
    // Local to this composition. Never retain the candidate row (or its
    // neural scores) just to follow a sentence after choosing its first word.
    private static final class Sentence {
        final String text;
        final String[] syllables, entered;
        Sentence(String text, String[] syllables, String[] entered) {
            this.text = text;
            this.syllables = syllables;
            this.entered = entered;
        }
    }
    // One selection can contribute several dictionary entries. Keep its
    // undo boundary and its verified suffix together, including in previews.
    private static final class PendingPick {
        final PendingPick previous;
        final int start, size;
        final String remaining;
        final Sentence sentence;
        final boolean nine, privacy;
        final long revision;
        PendingPick(Engine e, int start, Candidate c, String remaining) {
            previous = e.pendingPick;
            this.start = start;
            this.remaining = remaining;
            size = c.text.length();
            sentence = c.sentence;
            nine = e.t9;
            privacy = e.privacy;
            revision = e.installRevision;
        }
    }
    private volatile PendingPick pendingPick;

    // ================= 加载 =================

    // PFQ1 contains one signed log-frequency delta per original dictionary
    // row. Never reinterpret an index from another dictionary as a new word.
    private byte[] usage = new byte[0];
    private static final class Frequency {
        final int dictionary;
        final byte[] delta;
        Frequency(InputStream source) throws IOException {
            java.io.DataInputStream in = new java.io.DataInputStream(source);
            if (in.readInt() != 0x50465131) throw new IOException("PFQ1");
            int count = in.readInt();
            if (count < 1 || count > 1000000) throw new IOException("PFQ1 length");
            dictionary = in.readInt();
            int checksum = in.readInt();
            delta = new byte[count];
            in.readFully(delta);
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update(delta);
            if ((int)crc.getValue() != checksum || in.read() != -1) throw new IOException("PFQ1 data");
            for (byte d : delta) if (d < -96 || d > 32) throw new IOException("PFQ1 range");
        }
    }

    public void load(InputStream lexicon, InputStream bigramIn) throws IOException {
        load(lexicon, bigramIn, null);
    }

    void load(InputStream lexicon, InputStream bigramIn, InputStream weights) throws IOException {
        load(lexicon, bigramIn, weights, null);
    }

    /** common：次常用词的补充和最低词频，缺失时只使用基础词典。 */
    void load(InputStream lexicon, InputStream bigramIn, InputStream weights, InputStream common) throws IOException {
        everyday = common;
        try { load(lexicon, bigramIn, (HashSet<String>) null, weights); } finally { everyday = null; }
    }
    private InputStream everyday;

    /** 试打独占一个小词典，不借用正在输入的会话，也不载入用户数据和第二份神经模型。 */
    static Engine forTrial(InputStream lexicon, boolean correction, SpellingRules bundled, WordPack official) throws IOException {
        return forTrial(lexicon, correction, bundled, official, null);
    }

    static Engine forTrial(InputStream lexicon, boolean correction, SpellingRules bundled,
                           WordPack official, InputStream weights) throws IOException {
        SpellingRules update = official.spellings;
        Engine trial = new Engine();
        trial.privacy = true;
        trial.recordHistory = false;
        trial.general = new PredictionModel();
        trial.general.terms = WordPack.merge(WordPack.EMPTY, official);
        trial.correction = correction;
        trial.builtInSpellings = update == null ? bundled : update;
        // 热更新删除适配后，原拼写的正常词条（如“神魔”）仍应保留。
        HashSet<String> keep = new HashSet<>();
        if (bundled != null) bundled.retainReadings(keep);
        if (update != null) update.retainReadings(keep);
        trial.load(lexicon, null, keep, weights);
        return trial;
    }

    private void load(InputStream lexicon, InputStream bigramIn, HashSet<String> keep,
                      InputStream weights) throws IOException {
        Frequency prior = null;
        if (weights != null) try { prior = new Frequency(weights); }
        catch (IOException ignored) { /* Old or damaged optional asset: retain dictionary frequencies. */ }
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        if (prior != null) lexicon = new java.util.zip.CheckedInputStream(lexicon, crc);
        BufferedReader r = new BufferedReader(new InputStreamReader(lexicon, "UTF-8"), 1 << 16);
        String line;
        int rows = 0;
        while ((line = r.readLine()) != null) {
            int row = rows++;
            int a = line.indexOf('\t'), b = line.indexOf('\t', a + 1);
            if (a < 0 || b < 0) continue;
            // 内置词表按频次降序。保留常用词、单字和拼写适配涉及的读音，避免与输入法并存时翻倍占用堆内存。
            String py = line.substring(a + 1, b);
            if (keep != null && words.size() >= 20000 && a > 1 && !keep.contains(py)
                    && !py.contains("nve") && !py.contains("lve")) continue;
            boolean ok = true;
            for (int i = 0; i < py.length(); i++) {
                char c = py.charAt(i);
                if (!((c >= 'a' && c <= 'z') || c == ' ')) { ok = false; break; }
            }
            if (!ok) continue;
            long f;
            try { f = Long.parseLong(line.substring(b + 1).trim()); } catch (NumberFormatException e) { f = 1; }
            int id = addEntry(line.substring(0, a), py.split(" "), f);
            // The trial keeps a subsequence of the same file. Compact in place.
            if (prior != null && id <= row && row < prior.delta.length) prior.delta[id] = prior.delta[row];
        }
        baseEntries = words.size();
        if (prior != null && rows == prior.delta.length && (int)crc.getValue() == prior.dictionary)
            usage = keep == null ? prior.delta : java.util.Arrays.copyOf(prior.delta, baseEntries);
        if (everyday != null) loadCommon(everyday);
        if (daily!=null) dailyReadings=completionReadings(daily);
        // 较旧的主表混用了 nu/nv、lu/lv。即便试打小词表没有独立的 v 音节也能正常分词。
        if (sylId.containsKey("nu")) syl("nv");
        if (sylId.containsKey("lu")) syl("lv");
        // 一个读音只有一个编号。保留 nu + er、lu + e 等原有路径，不改写原始按键。
        alias("nue","nve");
        alias("lue","lve");
        finishIndex();
        for (String s : sylId.keySet()) {
            for (int k = 1; k < s.length(); k++) prefixes.add(s.substring(0, k));
            maxSylLen = Math.max(maxSylLen, s.length());
        }
        buildSylPrefixFreq();
        buildT9();
        indexCompletions();
        if (keep != null) return;
        r = new BufferedReader(new InputStreamReader(bigramIn, "UTF-8"), 1 << 16);
        while ((line = r.readLine()) != null) {
            String[] p = line.split("\t");
            if (p.length < 3) continue;
            int c = Integer.parseInt(p[2].trim());
            HashMap<String, Integer> m = bigram.get(p[0]);
            if (m == null) { m = new HashMap<>(); bigram.put(p[0], m); }
            m.put(p[1], c);
            Integer t = leftTotal.get(p[0]);
            leftTotal.put(p[0], (t == null ? 0 : t) + c);
            ArrayList<String> fl = followers.get(p[0]);
            if (fl == null) { fl = new ArrayList<>(); followers.put(p[0], fl); }
            if (fl.size() < 64) fl.add(p[1]); // 文件已按次数降序
        }
    }

    // The numbered rows of the base dictionary stay in place. New words follow
    // them, and the corpus total is unchanged so that no other word is rescaled.
    private void loadCommon(InputStream in) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"), 1 << 16);
        long total = totalFreq;
        String line;
        while ((line = r.readLine()) != null) {
            int a = line.indexOf('\t'), b = line.indexOf('\t', a + 1);
            if (a < 2 || b < 0) continue;
            long f;
            try { f = Long.parseLong(line.substring(b + 1).trim()); } catch (NumberFormatException e) { continue; }
            String[] py = line.substring(a + 1, b).split(" ");
            if (f < 1 || py.length != a || py.length > maxWordSyl) continue;
            String word = line.substring(0, a);
            int id = findEntry(word, py);
            if (id < 0) addEntry(word, py, f);
            else if (freq[id] < f) freq[id] = f;
        }
        totalFreq = total;
        cachedEntries = 0;
    }

    private void indexCompletions() {
        // Lexicon rows are frequency ordered. Keep a small fixed budget for each key.
        for (int id = 0; id < words.size(); id++) {
            short[] sy = syls.get(id);
            String word = words.get(id);
            if (sy.length == 1 && !singleReading.containsKey(word)) singleReading.put(word, sylNames.get(sy[0]));
        }
        for (int id = 0; id < words.size(); id++) {
            short[] sy = syls.get(id);
            String word = words.get(id);
            if (sy.length < 2 || sy.length > 5 || word.length() != sy.length) continue;
            String first = sylNames.get(sy[0]);
            // Retain a word-level reading only where concatenating single characters
            // would change it (e.g. 银行). This also works for legacy history rows.
            if (sy.length <= 4 && freq[id] == frequency(word)) {
                for (int i = 0; i < sy.length; ++i)
                    if (!sylNames.get(sy[i]).equals(singleReading.get(word.substring(i, i+1)))) {
                        exceptionalReading.put(word, id);
                        break;
                    }
            }
            addPrefix(first, id);
            String alias = ueSpelling(first);
            if (!alias.equals(first)) addPrefix(alias, id);
            addPrefix(toT9(first), id);
        }
    }

    private void addPrefix(String prefix, int id) {
        ArrayList<Integer> ids = byFirstSyllable.get(prefix);
        if (ids == null) { ids = new ArrayList<>(); byFirstSyllable.put(prefix, ids); }
        if (ids.size() < 80) ids.add(id);
    }

    private void alias(String spelling, String reading) {
        Short id = sylId.get(reading);
        if (id != null) sylId.putIfAbsent(spelling, id);
    }

    private short syl(String s) {
        Short id = sylId.get(s);
        if (id == null) {
            id = (short) sylNames.size();
            sylNames.add(s);
            sylId.put(s, id);
        }
        return id;
    }

    // 加载期先收集，结束时转成 int[] 索引
    private final HashMap<String, ArrayList<Integer>> initTmp = new HashMap<>();

    // —— 用户层：自造词单独标记，不改动系统词频；隐私模式下不可见，忘词/清空后失效 ——
    private final java.util.BitSet userOnly = new java.util.BitSet();   // 只存在于用户层的词条
    private final java.util.BitSet dead = new java.util.BitSet();       // 已被忘掉的用户词条
    private final HashSet<String> userWords = new HashSet<>();          // 系统词表里没有、由用户造出的词

    /** 隐私模式或已删除时不参与候选 */
    private boolean hidden(int id) { return dead.get(id) || ((privacy || reviewFirst) && userOnly.get(id)); }

    /** 系统词表或（非隐私模式下）用户层里的词 */
    private boolean known(String w) {
        if (frequency(w) == 0) return false;
        return !userWords.contains(w) || (!privacy && !reviewFirst);
    }

    /** 加入用户造词：已有的系统词条不改动（个人偏好由用户模型加权），新词条进用户层 */
    private void addUserEntry(String word, String[] py) {
        int old = findEntry(word, py);
        if (old >= 0) {
            if (dead.get(old)) { dead.clear(old); edgeCache.clear(); if (userOnly.get(old)) userWords.add(word); }
            return;
        }
        boolean newWord = frequency(word) == 0;
        long tf = totalFreq;
        int id = addEntry(word, py, 1);
        totalFreq = tf;          // 用户词不改变系统总词频，清除后与全新引擎一致
        userOnly.set(id);
        if (newWord) userWords.add(word);
    }

    // 设置页等其他线程的修改先入队，由引擎线程在下次查询前执行，避免与查询并发改索引
    private final java.util.concurrent.ConcurrentLinkedQueue<Runnable> ops = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private void drainOps() { Runnable r; while ((r = ops.poll()) != null) r.run(); }

    /** 忘掉用户造词（忘词/清空学习数据时调用，可在任意线程） */
    public void forgetUserEntry(final String word) { ops.add(new Runnable() { public void run() { forgetUserEntryNow(word); } }); }
    public void clearUserEntries() { ops.add(new Runnable() { public void run() { clearUserEntriesNow(); } }); }

    private void forgetUserEntryNow(String word) {
        conversation.forget(word);
        boolean any = false;
        for (int id = userOnly.nextSetBit(0); id >= 0; id = userOnly.nextSetBit(id + 1)) {
            if (words.get(id).equals(word) && !dead.get(id)) { dead.set(id); any = true; }
        }
        userWords.remove(word);
        if (any) { edgeCache.clear(); cachedEntries = 0; }
    }

    private void clearUserEntriesNow() {
        conversation.clear();
        if (userOnly.isEmpty() && userWords.isEmpty()) return;
        for (int id = userOnly.nextSetBit(0); id >= 0; id = userOnly.nextSetBit(id + 1)) dead.set(id);
        userWords.clear();
        edgeCache.clear(); cachedEntries = 0;
    }

    /** 用户层里仍有效的词条数（测试用） */
    public int userEntryCount() { drainOps(); int c = 0; for (int id = userOnly.nextSetBit(0); id >= 0; id = userOnly.nextSetBit(id + 1)) if (!dead.get(id)) c++; return c; }

    private int addEntry(String word, String[] py, long f) {
        edgeCache.clear();
        long cur = frequency(word);
        int id = findEntry(word, py);
        if (id >= 0) {
            freq[id] += f;
            cachedEntries = 0;
        } else {
            id = words.size();
            short[] s = new short[py.length];
            StringBuilder ik = new StringBuilder();
            for (int i = 0; i < py.length; i++) { s[i] = syl(py[i]); ik.append(py[i].charAt(0)); }
            int fullHash=1, initialsHash=7;
            for (int j=0; j+1<s.length; j++) {
                fullHash=fullHash*521+s[j];
                initialsHash=initialsHash*31+ik.charAt(j);
                longerPrefix.set(prefixBit(fullHash));
                longerPrefix.set(prefixBit(initialsHash));
            }
            words.add(word);
            syls.add(s);
            if (id >= freq.length) freq = java.util.Arrays.copyOf(freq, freq.length * 2);
            freq[id] = f;
            indexEntry(id);
            // 运行期只追加词条。选中一个补充词或新造词时不必重建整个全拼索引。
            if (byFullIdx != null) {
                int slot = fullSlot(s);
                int[] ids = byFullIdx[slot];
                int[] next = ids == null ? new int[1] : java.util.Arrays.copyOf(ids, ids.length + 1);
                next[next.length - 1] = id;
                byFullIdx[slot] = next;
            }
            String k = ik.toString();
            if (initTmp != null && byInit.isEmpty()) {
                ArrayList<Integer> l = initTmp.get(k);
                if (l == null) { l = new ArrayList<>(); initTmp.put(k, l); }
                l.add(id);
            } else {
                int[] arr = byInit.get(k);
                int[] na = arr == null ? new int[1] : java.util.Arrays.copyOf(arr, arr.length + 1);
                na[na.length - 1] = id;
                byInit.put(k, na);
                if (!byInitT9.isEmpty()) {
                    String ck = codeKey(s);
                    int[] ca = byCodeT9.get(ck);
                    int[] cn = ca == null ? new int[1] : java.util.Arrays.copyOf(ca, ca.length + 1);
                    cn[cn.length - 1] = id;
                    byCodeT9.put(ck, cn);
                    String tk = toT9(k);
                    int[] ta = byInitT9.get(tk);
                    int[] tn = ta == null ? new int[1] : java.util.Arrays.copyOf(ta, ta.length + 1);
                    tn[tn.length - 1] = id;
                    byInitT9.put(tk, tn);
                }
            }
        }
        if (freq[id] > cur) totalFreq += freq[id] - cur;
        return id;
    }

    private void finishIndex() {
        for (java.util.Map.Entry<String, ArrayList<Integer>> e : initTmp.entrySet()) {
            ArrayList<Integer> l = e.getValue();
            int[] a = new int[l.size()];
            for (int i = 0; i < a.length; i++) a[i] = l.get(i);
            byInit.put(e.getKey(), a);
        }
        initTmp.clear();
    }

    public int entryCount() { return words.size(); }

    // ================= 语言模型 =================

    // The incomplete-input model and conditional lift were trained with
    // the original distribution as their denominator. Updating that feature
    // as well as the prior would cancel cues such as 谢谢 + n -> 你.
    double unigram(String w) {
        return Math.log(Math.max(1, frequency(w)) / (double) Math.max(1, totalFreq));
    }

    private double defaultPrior(String w) {
        int id = mostFrequent(w);
        return Math.log(Math.max(1, id < 0 ? 1 : freq[id]) / (double) Math.max(1, totalFreq))
                + defaultGain(id);
    }

    private double logp(String prev, String w) {
        double pu = Math.exp(defaultPrior(w));
        if (prev == null) return Math.log(pu);
        Integer ca = leftTotal.get(prev);
        if (ca == null || ca == 0) return Math.log(pu);
        HashMap<String, Integer> m = bigram.get(prev);
        Integer cab = m == null ? null : m.get(w);
        double lam = ca / (ca + lmK);
        return Math.log(lam * (cab == null ? 0 : cab) / ca + (1 - lam) * pu);
    }

    private final HashMap<String, double[][]> gainMemo = new HashMap<>();

    private double userGain(String prev, String w, double lm, long now) {
        return userGain(prev, w, lm, now, false);
    }

    private double userGain(String prev, String w, double lm, long now, boolean unresolvedTail) {
        return userGain(prev,w,lm,now,unresolvedTail,0);
    }

    private double userGain(String prev, String w, double lm, long now, boolean unresolvedTail,
                            double wordMass) {
        if (!hasLiveCounts || privacy) return 0;
        // 同一次查询里 (前词, 词) 会被反复打分：缓存用户模型概率，避免每条边都加锁查表
        String mk = prev == null ? w : prev + "\u0001" + w;
        double[][] p = gainMemo.get(mk);
        if (p == null) { p = user.probs(prev, w, scene, now); gainMemo.put(mk, p); }
        // A selection in a different sentence is weak evidence here. Compare
        // it to the current prediction, not a tiny unrelated bigram score.
        // Half the contextual mass allows for the two-character bonus in
        // DailyWords. Keep the existing gain for a learned exact transition.
        if (wordMass>0 && p[1][0]==0) lm=Math.log(.5*wordMass);
        double[] ws = {wUserUni, wUserBi, wScene};
        double mix = 0, rest = 1;
        for (int i = 0; i < 3; i++) {
            double lam = ws[i] * p[i][1] / (p[i][1] + evidenceHalf);
            mix += lam * p[i][0];
            rest -= lam;
        }
        double gain = Math.log(rest * Math.exp(lm) + mix) - lm;
        // 选一次只适度加权，不直接顶到首选：上限随该词被选次数线性增长（次数按时间衰减）
        double used = p[0][0] * p[0][1];
        gain = Math.min(gain, learnCap * used);
        // A frequent standalone character is weak evidence for the missing
        // final syllable of a phrase. Preserve confirmed transitions and the
        // separate, whole-candidate boost from an explicit user choice.
        if (unresolvedTail && gain > 0 && p[1][0] == 0) gain = Math.min(.32, .12 * gain);
        return gain + recent.gain(w,unresolvedTail);
    }

    // ================= 切分与词边 =================

    private static final class Seg {
        final int end; final String text; final boolean full;
        final boolean digits;
        final double cost;          // 容错代价（0 表示原样匹配）
        Seg(int e, String t, boolean f) { this(e, t, f, false, 0); }
        Seg(int e, String t, boolean f, boolean d) { this(e, t, f, d, 0); }
        short sid = -1;             // 完整音节的 id（字母段）
        short legacyU = -1;         // 仅 nv/lv 接受指定汉字的旧读音
        boolean[] match;            // 未打完/简拼：哪些音节以它开头
        Seg(int e, String t, boolean f, boolean d, double c) { end = e; text = t; full = f; digits = d; cost = c; }
    }

    private static final class Edge {
        final int end, entry, nAbbrev; final boolean tail; final double cost;
        final SpellingRules.Rule alternate;
        final WordPack.Term overlay;
        final boolean personal;
        Edge(int e, int en, int a, boolean t, double c) {
            end = e; entry = en; nAbbrev = a; tail = t; cost = c;
            overlay = null; personal = false; alternate = null;
        }
        Edge(int end, int id, SpellingRules.Rule spelling) {
            this.end = end; alternate = spelling; entry = id;
            overlay = null; personal = false; nAbbrev = 0; tail = false; cost = 0;
        }
        Edge(int end, WordPack.Term overlay, boolean personal) {
            this.end = end; this.overlay = overlay; this.personal = personal;
            entry = -1; nAbbrev = 0; tail = false; cost = 0; alternate = null;
        }
    }

    private ArrayList<Seg>[] lattice(String in) {
        int n = in.length();
        boolean bounce=!t9 && !curPure && correction && fuzzyLattice && n>maxSylLen
                && ChatSpellings.hasRepeat(in);
        @SuppressWarnings("unchecked") ArrayList<Seg>[] lat = new ArrayList[n + 1];
        for (int i = 0; i <= n; i++) lat[i] = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (in.charAt(i) == '\'') { lat[i].add(new Seg(i + 1, "", false)); continue; }
            boolean dg = isDigit(in.charAt(i));
            int limit=Math.min(n,i+maxSylLen+(bounce && !dg ? 1 : 0));
            for (int j = i + 1; j <= limit; j++) {
                String piece = in.substring(i, j);
                char lastc = piece.charAt(piece.length() - 1);
                if (lastc == '\'' || isDigit(lastc) != dg) break;
                // The longest valid syllable plus one bounced key is one
                // letter longer than the ordinary lattice window.
                if (j-i>maxSylLen) {
                    for (int k=1;k<piece.length();k++) {
                        if (piece.charAt(k)==piece.charAt(k-1) && (k<2 || piece.charAt(k)!=piece.charAt(k-2))) {
                            String py=piece.substring(0,k)+piece.substring(k+1);
                            if (sylId.containsKey(py)) lat[i].add(prep(new Seg(j,py,true,false,.6)));
                        }
                    }
                    continue;
                }
                boolean atEnd = j == n || in.charAt(j) == '\'' || isDigit(in.charAt(j)) != dg;
                if (dg) {
                    if (t9Codes.contains(piece)) lat[i].add(new Seg(j, piece, true, true));
                    // 九键只在末尾允许未打完的音节（中间的简拼会让切分组合爆炸）
                    // 6 同时对应 o、m、n。已经匹配完整音节也必须保留更长的读音。
                    if (j == n && t9Prefixes.contains(piece))
                        lat[i].add(new Seg(j, piece, false, true));
                    continue;
                }
                if (sylId.containsKey(piece)) {
                    lat[i].add(prep(new Seg(j, piece, true)));
                    // n、m 这类既是声母又是叹词音节：也按声母简拼解读（nh → 你好，而不只是 嗯…）
                    if (isVowelless(piece) && INITIALS.contains(piece)) lat[i].add(prep(new Seg(j, piece, false)));
                } else {
                    if (INITIALS.contains(piece) || (atEnd && prefixes.contains(piece))) lat[i].add(prep(new Seg(j, piece, false)));
                    // 音节级容错：每个音节允许一处错误，整串可以有多处
                    if (correction && fuzzyLattice && !curPure && piece.length() >= 2)
                        for (Object[] fz : fuzzy(piece)) lat[i].add(prep(new Seg(j, (String) fz[0], true, false, (Double) fz[1])));
                }
            }
        }
        return lat;
    }

    private final HashMap<String, boolean[]> prefixMatch = new HashMap<>();

    /** 给字母段预先算好匹配表，dfs 里只做数组查询（原来逐个字符串比较是长串卡顿的主要来源） */
    private Seg prep(Seg g) {
        if (g.digits || g.text.isEmpty()) return g;
        if (g.full) {
            Short id = sylId.get(g.text);
            g.sid = id == null ? -1 : id;
            if (g.text.equals("nv") || g.text.equals("lv")) {
                Short old = sylId.get(g.text.equals("nv") ? "nu" : "lu");
                if (old != null) g.legacyU = old;
            }
        }
        else {
            boolean[] m = prefixMatch.get(g.text);
            if (m == null) {
                m = new boolean[sylNames.size()];
                for (int i = 0; i < m.length; i++) m[i] = sylNames.get(i).startsWith(g.text);
                prefixMatch.put(g.text, m);
            }
            g.match = m;
        }
        return g;
    }

    // 只兼容主表确实以 u 标注的 ü 字。不能全局替换，否则 lv 会误命中“路”，nv 会误命中“怒”。
    static boolean usesUmlaut(char ch, char initial) {
        if (initial == 'n') return "女衄钕釹籹恧朒衂".indexOf(ch) >= 0;
        return initial == 'l' && "率旅律绿虑吕滤履侣铝氯屡驴捋缕榈闾褛葎閭垏嵂膂箻繂櫚鋁菉慺馿侶梠呂屢慮濾稆絽綠緑縷藘褸郘鑢驢".indexOf(ch) >= 0;
    }

    private boolean segMatches(Seg s, short sid) {
        if (!s.digits) return s.full ? s.sid == sid : (sid < s.match.length && s.match[sid]);
        String name = sylDigits.get(sid);
        return s.full ? name.equals(s.text) : name.length() > s.text.length() && name.startsWith(s.text);
    }

    private void dfs(ArrayList<Seg>[] lat, int pos, int n, ArrayList<Seg> segs, ArrayList<Edge> out) {
        if (segs.size() >= maxWordSyl) return;
        for (Seg seg : lat[pos]) {
            if (seg.text.isEmpty()) {
                if (seg.end < n && !segs.isEmpty()) dfs(lat, seg.end, n, segs, out);
                continue;
            }
            segs.add(seg);
            StringBuilder key = new StringBuilder();
            int nAbbrev = 0;
            for (Seg s : segs) {
                key.append(t9 ? t9Digit(s.text.charAt(0)) : s.text.charAt(0));
                if (!s.full && s.end != n) nAbbrev++;
            }
            boolean tail = seg.end == n && !seg.full;
            double cost = 0;
            for (Seg s : segs) cost += s.cost;
            if (cost > 2.5) { segs.remove(segs.size() - 1); continue; } // 一个词里最多约两处错误
            int[] ids;
            if (t9) {
                boolean allFull = true;
                StringBuilder ck = new StringBuilder();
                for (Seg s : segs) {
                    if (!s.full) { allFull = false; break; }
                    if (ck.length() > 0) ck.append('\'');
                    ck.append(s.digits ? s.text : toT9(s.text));
                }
                ids = allFull ? byCodeT9.get(ck.toString()) : byInitT9.get(key.toString());
            } else {
                // 全是完整音节时按音节序列直接查（最常见），否则按首字母索引过滤
                boolean allFull = true;
                int hash = 1;
                for (Seg s : segs) {
                    if (!s.full || s.sid < 0 || s.legacyU >= 0) { allFull = false; break; }
                    hash = hash * 521 + s.sid;
                }
                ids = allFull ? byFull()[fullSlot(hash)] : byInit.get(key.toString());
            }
            if (ids != null) {
                for (int id : ids) {
                    short[] sy = syls.get(id);
                    if (sy.length != segs.size()) continue;
                    boolean ok = true;
                    for (int k = 0; k < sy.length && ok; k++) {
                        Seg part = segs.get(k);
                        ok = segMatches(part, sy[k]) || (part.legacyU == sy[k] && id < baseEntries
                                && words.get(id).length() == sy.length
                                && usesUmlaut(words.get(id).charAt(k), part.text.charAt(0)));
                    }
                    if (ok && !hidden(id)) out.add(new Edge(seg.end, id, nAbbrev, tail, cost));
                }
            }
            if (seg.end < n && (t9 || canExtend(segs))) dfs(lat, seg.end, n, segs, out);
            segs.remove(segs.size() - 1);
        }
    }

    private boolean canExtend(ArrayList<Seg> segs) {
        boolean full=true;
        int fullHash=1, initialsHash=7;
        for (int i=0; i<segs.size(); i++) {
            Seg s=segs.get(i);
            full &= s.full && s.sid>=0 && s.legacyU<0;
            fullHash=fullHash*521+s.sid;
            initialsHash=initialsHash*31+s.text.charAt(0);
        }
        return longerPrefix.get(prefixBit(full ? fullHash : initialsHash));
    }

    // —— 词边缓存：从位置 s 出发的词只取决于 in[s, s+窗口)，以及窗口是否到达串尾。
    // 长串每多打一个字母，前面绝大部分起点都能直接复用，解码近似增量。
    private final HashMap<String, ArrayList<Edge>> edgeCache = new HashMap<>();
    private static final int EDGE_WINDOW = 40;

    private ArrayList<Edge> edgesFrom(String in, int s, ArrayList<Seg>[] lat, ArrayList<Seg> segs) {
        return edgesFrom(in,s,lat,segs,false);
    }

    private ArrayList<Edge> edgesFrom(String in, int s, ArrayList<Seg>[] lat, ArrayList<Seg> segs, boolean widened) {
        int n = in.length();
        int e = Math.min(n, s + EDGE_WINDOW);
        if (curPure && !t9 && n-s>maxWordSyl && in.indexOf('\'',s)<0) {
            // A continuation beyond the longest possible word cannot change
            // its edges. Count actual lattice steps, not letters (zh/ch/sh,
            // ng, etc.). Include the end marker below for unfinished tails.
            int at=s, reach=s;
            for (int depth=0;depth<maxWordSyl && reach<e && at<=reach;depth++) {
                int end=reach;
                for (;at<=end;at++) for (Seg seg:lat[at]) reach=Math.max(reach,seg.end);
            }
            e=Math.min(e,reach);
        }
        String key = (t9 ? "9" : "a") + (preferChat ? "" : "l") + (privacy || reviewFirst ? "p" : "") + (curPure ? "j" : "") + (correction && fuzzyLattice ? "f" : "-") + (e == n ? "$" : "") + in.substring(s, e);
        if (widened) key="+"+key; // Store only spelling alternatives, never the editor prefix.
        ArrayList<Edge> rel = edgeCache.get(key);
        if (rel == null) {
            ArrayList<Edge> abs = pruneEdges(dfsEdges(lat,s,n,segs),t9 ? 96 : widened ? 64 : keepApprox);
            rel = new ArrayList<>(abs.size());
            for (Edge x : abs) rel.add(new Edge(x.end - s, x.entry, x.nAbbrev, x.tail, x.cost));
            if (edgeCache.size() > (widened ? 1200 : 4000)) edgeCache.clear();
            edgeCache.put(key, rel);
        }
        ArrayList<Edge> out = new ArrayList<>(rel.size());
        for (Edge x : rel) {
            int end = x.end + s;
            // A complete syllable immediately before a manual break must not
            // turn into an abbreviated prefix (shun'en -> shu+n, leaving en).
            // Leave deliberate initials such as nh' and locked T9 codes alone.
            if (!t9 && x.nAbbrev > 0 && end < n && in.charAt(end) == '\''
                    && x.end <= maxSylLen && sylId.containsKey(in.substring(s, end))) continue;
            out.add(new Edge(end, x.entry, x.nAbbrev, x.tail, x.cost));
        }
        return out;
    }

    private String word(Edge edge) {
        return edge.overlay == null ? words.get(edge.entry) : edge.overlay.word;
    }

    // 口语拼写仅增加一条指向原词的路径。原按键数用于编辑、分段，词频、训练和上屏仍使用词典读音。
    private SpellingRules builtInSpellings;
    private int baseEntries;

    void loadSpellings(InputStream in) throws IOException {
        builtInSpellings = SpellingRules.read(in);
    }

    private void addSpellingEdges(String in, int start, String head, List<Edge> out) {
        SpellingRules rules = queryPack.spellings == null ? builtInSpellings : queryPack.spellings;
        if (rules == null) return;
        for (SpellingRules.Rule alt : rules.starting(head)) {
            if (alt.form.full.length() > in.length() - start) continue;
            int end = alt.form.matchFull(in, start, t9);
            if (end < 0) continue;
            if (alt.whole) {
                // 独立的 en 可读作“嗯”，但不截取“感恩”“恩情”或 ren 的一部分。
                if (start > 0 && in.charAt(start-1) != '\'') continue;
                if (end != in.length() && in.charAt(end-1) != '\''
                        && !(start == 0 && alt.startsReply(in, end))) continue;
            }
            int id = findEntry(alt.form.word, alt.canonical);
            if (id >= 0 && id < baseEntries && !hidden(id)) out.add(new Edge(end, id, alt));
        }
    }

    // Keep transient words out of the system edge cache and counts. No stale indices
    // survive a pack replacement, a revocation or a change of privacy mode.
    private void addOverlayEdges(String in, int start, List<Edge> out, WordPack[] packs) {
        if (in.length()-start < 2) return;
        String head = in.substring(start, start+2);
        if (head.charAt(1) == '\'' && start+2 < in.length())
            head = in.substring(start, start+1) + in.charAt(start+2);
        if (t9) head = toT9(head);
        if (correction) addSpellingEdges(in, start, head, out);
        for (WordPack pack : packs) {
            List<WordPack.Term> bucket = pack.starting(head);
            int[] perEnd = bucket.size() > WordPack.MATCH_LIMIT ? new int[Math.min(WordPack.MAX_CODE, in.length()-start) + 1] : null;
            for (WordPack.Term t : bucket) {
                int end = t.matchFull(in, start, t9);
                if (end < 0 || (start == 0 && end == in.length() && in.indexOf('\'') < 0)) continue;
                if (perEnd != null && perEnd[end-start]++ >= WordPack.MATCH_LIMIT) continue;
                out.add(new Edge(end, t, pack == personal.terms));
            }
        }
    }

    private ArrayList<Edge> dfsEdges(ArrayList<Seg>[] lat, int s, int n, ArrayList<Seg> segs) {
        ArrayList<Edge> abs = new ArrayList<>();
        dfs(lat, s, n, segs, abs);
        return abs;
    }

    /** 每个终点上，简拼/容错得到的词只保留先验最高的若干个（长串里它们占词边的九成，几乎从不胜出） */
    static int keepApprox = 20;
    private ArrayList<Edge> pruneEdges(ArrayList<Edge> all,int limit) {
        ensureCaches();
        HashMap<Integer, ArrayList<Edge>> approx = new HashMap<>();
        ArrayList<Edge> out = new ArrayList<>();
        for (Edge e : all) {
            if (e.nAbbrev == 0 && e.cost == 0 && !(t9 && e.tail)) { out.add(e); continue; }
            ArrayList<Edge> l = approx.get(e.end);
            if (l == null) { l = new ArrayList<>(); approx.put(e.end, l); }
            l.add(e);
        }
        for (ArrayList<Edge> l : approx.values()) {
            if (l.size() > limit) {
                // Compute the lexical prior once per reading, preserving
                // dictionary order for equal scores, including at the cutoff.
                class Ranked {
                    final Edge edge;
                    final double value;
                    Ranked(Edge e) { edge=e; value=prior(e); }
                }
                Ranked[] order=new Ranked[l.size()];
                for (int i=0;i<order.length;i++) order[i]=new Ranked(l.get(i));
                java.util.Arrays.sort(order,new Comparator<Ranked>() {
                    public int compare(Ranked a,Ranked b) { return Double.compare(b.value,a.value); }
                });
                for (int i=0;i<limit;i++) out.add(order[i].edge);
            } else out.addAll(l);
        }
        return out;
    }

    // The calibration includes conversational counts. Keep the original
    // general distribution when the user opts out, even for negative gains.
    private double defaultGain(int id) {
        return preferChat && id >= 0 && id < usage.length ? usage[id] / 16.0 : 0;
    }

    private double spellingPrior(Edge e, boolean shortPart) {
        int id = e.entry;
        double base = uniCache[id];
        double gain = defaultGain(id);
        if (gain == 0) return base;
        if (gain <= -1) return base + gain;
        // Incomplete inputs have their own chat and habit scores. Avoid
        // stacking standalone priors on fragments of a single syllable or
        // short numeric code (e.g. ru + a should not get two boosts for rua).
        if (shortPart || e.nAbbrev != 0
                || e.tail && words.get(id).length() == 1) return base;
        // Ambiguous numeric words have another whole-spelling prior.
        if (t9 && words.get(id).length() > 1) gain = .30 * Math.max(0, gain);
        return base + gain;
    }

    private double prior(Edge e) {
        return spellingPrior(e, false) + readCache[e.entry] - curAbbrevPenalty * e.nAbbrev - curFuzzyPenalty * e.cost;
    }

    // 选中的补充词和用户造词按频次 1 追加，系统总词频保持不变，已有词条的分数可复用。
    private double[] uniCache = new double[0], readCache = new double[0];
    private int cachedEntries;

    private void ensureCaches() {
        int n = words.size();
        if (cachedEntries == n) return;
        bridgeCache.clear();
        pairBuckets.clear();
        initialCharacters.clear();
        if (uniCache.length < n) {
            uniCache = java.util.Arrays.copyOf(uniCache, n + 256);
            readCache = java.util.Arrays.copyOf(readCache, n + 256);
        }
        for (int i = cachedEntries; i < n; i++) {
            String w = words.get(i);
            long wf = Math.max(1, frequency(w));
            uniCache[i] = Math.log(wf / (double) Math.max(1, totalFreq));
            readCache[i] = Math.log(freq[i] / (double) wf);
            for (short sy : syls.get(i)) if (isVowelless(sylNames.get(sy))) { readCache[i] -= interjPenalty; break; }
        }
        cachedEntries = n;
    }

    // A bucket is only a shortlist. dfs checks the length and every
    // syllable before emitting an edge, including on a hash collision.
    // Within a bucket keep dictionary order for deterministic tie breaks.
    private static final int FULL_BITS = 17;
    private int[][] byFullIdx;

    private static int fullSlot(int hash) {
        return (hash * 0x9e3779b9) >>> (32 - FULL_BITS);
    }

    private static int fullSlot(short[] syllables) {
        int hash = 1;
        for (short id : syllables) hash = hash * 521 + id;
        return fullSlot(hash);
    }

    private int[][] byFull() {
        if (byFullIdx != null) return byFullIdx;
        int[] counts = new int[1 << FULL_BITS];
        for (short[] s : syls) counts[fullSlot(s)]++;
        int[][] index = new int[counts.length][];
        for (int i = 0; i < counts.length; i++)
            if (counts[i] != 0) index[i] = new int[counts[i]];
        for (int id = syls.size() - 1; id >= 0; --id) {
            int slot = fullSlot(syls.get(id));
            index[slot][--counts[slot]] = id;
        }
        return byFullIdx = index;
    }

    private double logpId(String prev, int id) {
        return logpId(prev, id, uniCache[id] + defaultGain(id));
    }
    private double logpId(String prev, int id, double lu) {
        if (prev == null) return lu;
        Integer ca = leftTotal.get(prev);
        if (ca == null || ca == 0) return lu;
        HashMap<String, Integer> m = bigram.get(prev);
        Integer cab = m == null ? null : m.get(words.get(id));
        if (cab == null) return Math.log(1 - ca / (ca + TYPED_BACKOFF)) + lu;
        double lam = ca / (ca + TYPED_BACKOFF);
        return Math.log(lam * cab / ca + (1 - lam) * Math.exp(lu));
    }

    private static double overlayPrior(WordPack.Term t) {
        return -10.0 - 1.75 * (t.word.length()-2) + Math.log(t.weight / 30.0) - WordPack.officialCost(t);
    }

    // Reuse the left side of the bigram lookup over every outgoing edge.
    // A beam row holds at most one of these per distinct state.
    private final class Left {
        HashMap<String,Integer> counts;
        double total, lambda, backoff;

        void reset(String prev) {
            Integer ca=prev==null ? null : leftTotal.get(prev);
            total=ca==null ? 0 : ca;
            counts=total==0 ? null : bigram.get(prev);
            lambda=total/(total+TYPED_BACKOFF);
            backoff=total==0 ? 0 : Math.log(1-lambda);
        }

        double score(String word,double base) {
            Integer n=counts==null ? null : counts.get(word);
            return n==null ? backoff+base : Math.log(lambda*n/total+(1-lambda)*Math.exp(base));
        }
    }

    private double[] wordScore(String prev, Edge e, long now) {
        return wordScore(prev,e,now,false);
    }

    private double[] wordScore(String prev, Edge e, long now, boolean shortPart) {
        double[] ws=new double[2];
        ensureCaches();
        wordScore(prev,e,now,null,ws,e.overlay==null ? spellingPrior(e,shortPart) : 0);
        return ws;
    }

    private void wordScore(String prev,Edge e,long now,Left left,double[] ws,double base) {
        if (e.overlay != null) {
            double prior = overlayPrior(e.overlay);
            double score = prior + (e.personal ? 4.8 : 0);
            if (prev == null ? queryPrevious == null : prev.equals(queryPrevious)) score += contextBonus(e.overlay.word, prior);
            ws[0]=score;
            ws[1]=prior;
            return;
        }
        String w = words.get(e.entry);
        double lm = left==null ? logpId(prev,e.entry,base) : left.score(w,base);
        double reading = readCache[e.entry];
        double s = lm + reading - curAbbrevPenalty * e.nAbbrev - curFuzzyPenalty * e.cost;
        if (e.alternate != null) {
            s += e.alternate.adjustment;
            // Keep intentionally promoted whole-code replies ahead of the many
            // incomplete homophones on nine keys, including the offline trial.
            if (t9 && e.alternate.whole && e.alternate.adjustment>0) s+=.55;
            // 明确拼出语气词时抵消 n、ng 等兼作简拼所受的惩罚。
            for (short sy : syls.get(e.entry)) if (isVowelless(sylNames.get(sy))) { s += interjPenalty; break; }
        }
        if (e.tail) s -= tailPenalty + (t9 ? 1.95 - (privacy || !enhanceIncomplete ? 0 : 1.5*ninePreference) : 0);
        if (multiWordBonus != 0 && curFullSpelled && !curPure && w.length() >= 2 && e.nAbbrev == 0 && e.cost == 0) s += multiWordBonus;   // 完整拼出的多字词优先于单字拼凑
        if (curPure) s -= pureWordPenalty;   // 简拼：每多切一个词扣分，偏向完整的多字词
        boolean unresolvedTail = e.tail && w.length() == 1 && prev != null && !prev.equals(queryPrevious);
        s += userGain(prev, w, lm, now, unresolvedTail);
        if (prev != null && prev.equals(queryPrevious)) s += contextBonus(w, lm);
        else if (prev != null) s += 1.6 * general.transition(prev, w, lm);
        ws[0]=s;
        ws[1]=lm;
    }

    double contextBonus(String w, double lm) {
        Double prob = hints.get(w);
        if (prob == null) return 0;
        return Math.min(5, .68 * Math.log1p(prob / Math.max(.00001, Math.exp(lm))));
    }

    static String join(String[] a) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < a.length; i++) { if (i > 0) b.append(' '); b.append(a[i]); }
        return b.toString();
    }

    public static String normalize(String raw) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || c == '\'') b.append(c);
            else if (c >= 'A' && c <= 'Z') b.append(Character.toLowerCase(c));
            else if (c == 'ü' || c == 'Ü') b.append('v');
        }
        return b.toString();
    }

    private static String foldUmlaut(String s) {
        return s.replace('ü','v').replace('Ü','v');
    }

    // 只转换分好音节的读音，不在连续输入中替换（例如 nu + er）。
    static String ueSpelling(String reading) {
        if (reading.indexOf("ve") < 0) return reading;
        return reading.replace("nve","nue").replace("lve","lue");
    }

    private static String dictionaryReading(String reading) {
        String folded = foldUmlaut(reading);
        return folded.indexOf("ue") < 0 ? folded : folded.replace("nue","nve").replace("lue","lve");
    }

    private static boolean matchesUmlaut(String reading, int at, char key) {
        if (key=='ü' || key=='Ü') return true;
        return key=='u' && at>0 && (reading.startsWith("nve",at-1) || reading.startsWith("lve",at-1));
    }

    // 纠错和成语表以词典读音建索引，别把合法的 ue 当成一次错键。主解码仍保留所有切分。
    private String indexedSpelling(String in) {
        if (t9 || in.indexOf('\'')>=0 || !in.contains("nue") && !in.contains("lue")) return in;
        String code = dictionaryReading(segmentRaw(in)).replace("'", "");
        return !fullParse(code,false,false) && fullParse(in,false,false) ? in : code;
    }

    private String prevWord() {
        if (!pending.isEmpty()) return words.get(pending.get(pending.size() - 1));
        return lastWord;
    }

    private String fullContext() {
        StringBuilder b = new StringBuilder(context);
        for (int id : pending) b.append(words.get(id));
        return b.toString();
    }

    public String pendingText() {
        StringBuilder b = new StringBuilder();
        for (int id : pending) b.append(words.get(id));
        return b.toString();
    }

    private static final class St {
        final double score, lm; final int bi, bk; final Edge via;
        int history;
        St(double s, double l, int bi, int bk, Edge e) { score = s; lm = l; this.bi = bi; this.bk = bk; via = e; }
    }

    private static final Comparator<St> BY_ST = new Comparator<St>() {
        public int compare(St a, St b) { return Double.compare(b.score, a.score); }
    };
    private static final Comparator<Candidate> BY_CAND = new Comparator<Candidate>() {
        public int compare(Candidate a, Candidate b) {
            int score = Double.compare(b.score, a.score);
            return score != 0 ? score : a.text.compareTo(b.text);
        }
    };

    // Intermediate states are only consumed after all earlier positions were visited.
    // Keep the same stable top-k while inserting, instead of sorting thousands of losers.
    private void push(int width, ArrayList<St> row, boolean end, double score, double lm, int bi, int bk, Edge via) {
        if (end) { row.add(new St(score,lm,bi,bk,via)); return; }
        int n=row.size();
        if (n>=width && score<=row.get(n-1).score) return;
        int at=n;
        while (at>0 && row.get(at-1).score<score) at--;
        row.add(at,new St(score,lm,bi,bk,via));
        if (n>=width) row.remove(n);
    }

    // ================= 主查询 =================

    // Keep only short, selectable paths. The lattice and its backpointers
    // are local to queryCore and must never escape to a view or worker.
    private static final class Prefixes {
        final String code;
        final Candidate[] best;
        PrefixOrder first;
        List<Candidate> original;
        Openings openings;
        Prefixes(String code) {
            this.code = code;
            best = new Candidate[Math.min(code.length(), 5 * 7 + 1)];
        }
    }

    // A sentence can be wrong from its very first character. Rank a small
    // set of real dictionary entries without the score of its guessed tail.
    // Reuse this shortlist on the deferred pass only while the cuts agree.
    private static final class Openings {
        static final int KEEP=6;
        static final double MIN_SCORE=-13.2, CHAT_WEIGHT=.65;
        final int[] ends;
        final ArrayList<Candidate> singles=new ArrayList<>(), words=new ArrayList<>();

        Openings(int[] cuts) {
            ends=java.util.Arrays.copyOf(cuts,Math.min(3,cuts.length-1));
        }

        boolean matches(int[] cuts) {
            if (ends.length!=Math.min(3,cuts.length-1)) return false;
            for (int i=0;i<ends.length;i++) if (ends[i]!=cuts[i]) return false;
            return true;
        }

        void offer(String text,int end,int id,double score,double lm) {
            ArrayList<Candidate> bucket=text.length()==1 ? singles : words;
            int at=0;
            while (at<bucket.size() && bucket.get(at).score>=score) at++;
            if (at>=KEEP) return;
            for (int j=0;j<bucket.size();j++) if (text.equals(bucket.get(j).text)) {
                if (j<at) return;
                bucket.remove(j);
                break;
            }
            bucket.add(at,new Candidate(text,text,end,score,new int[]{id},lm,false));
            if (bucket.size()>KEEP) bucket.remove(KEEP);
        }
    }

    private Openings commonOpenings(Prefixes decoded,int[] cuts) {
        if (decoded.openings!=null && decoded.openings.matches(cuts)) return decoded.openings;
        Openings hits=decoded.openings=new Openings(cuts);
        String in=decoded.code;
        String[] parts=new String[hits.ends.length];
        StringBuilder key=new StringBuilder();
        StringBuilder digits=t9 ? new StringBuilder() : null;
        boolean full=true, initials=true;
        int hash=1;
        boolean opening=queryPrevious==null && offerStarters;
        double maxBonus=preferChat ? Openings.CHAT_WEIGHT*ChatPrior.CAP : 0;
        Left left=new Left();
        left.reset(queryPrevious);
        long now=System.currentTimeMillis()/1000;
        ensureCaches();
        for (int k=0,from=0;k<hits.ends.length;k++) {
            int end=hits.ends[k];
            if (end<=from || end>=in.length()) break;
            int last=in.charAt(end-1)=='\'' ? end-1 : end;
            if (last<=from) break;
            String piece=parts[k]=dictionaryReading(in.substring(from,last));
            char first=piece.charAt(0);
            key.append(t9 ? t9Digit(first) : first);
            initials &= piece.length()==1 && (!t9 || isDigit(first));
            from=end;
            // Narrow a full spelling before consulting personal counts.
            // A two-digit T9 segment may still stand for zh/ch/sh.
            if (full && t9) {
                full=piece.length()>2;
                if (k>0) digits.append('\'');
                digits.append(isDigit(first) ? piece : toT9(piece));
            } else if (full) {
                Short id=sylId.get(piece);
                full=id!=null && piece.length()>1 && !INITIALS.contains(piece);
                if (full) hash=hash*521+id;
            }
            int[] ids=full ? (t9 ? byCodeT9.get(digits.toString()) : byFull()[fullSlot(hash)])
                    : (t9 ? byInitT9 : byInit).get(key.toString());
            if (ids==null) continue;
            List<Candidate> bucket=k==0 ? hits.singles : hits.words;
            HashSet<String> known=hasLiveCounts && !privacy ? user.knownAmong(ids,words) : null;
            next: for (int id:ids) {
                short[] sy=syls.get(id);
                if (sy.length!=k+1) continue;
                for (int i=0;!initials && i<=k;i++) {
                    String part=parts[i];
                    String py=sylNames.get(sy[i]);
                    String code=t9 && isDigit(part.charAt(0)) ? sylDigits.get(sy[i]) : py;
                    // A locked letter on T9 still denotes that letter, not
                    // every initial on its numeric key.
                    if (!code.equals(part) && !(code.startsWith(part) && (part.length()==1
                            || part.length()==2 && py.length()>2 && py.charAt(1)=='h'
                            && "zcs".indexOf(py.charAt(0))>=0))) continue next;
                }
                String word=words.get(id);
                if (word.length()!=sy.length || hidden(id) || rareHidden(id)) continue;
                // readCache applies the frequency of this reading, so e.g. fou
                // cannot borrow the much higher frequency of 不 pronounced bu.
                double base=uniCache[id]+defaultGain(id);
                double lm=left.score(word,base);
                double score=base+readCache[id]+.35*(lm-base)+.5*contextBonus(word,lm);
                if (known!=null && known.contains(word)) score+=userGain(queryPrevious,word,lm,now);
                score+=.6*k;
                // T9 initials may match thousands of entries. Skip the
                // logarithmic chat score only when it cannot change the top.
                double floor=bucket.size()<Openings.KEEP ? Openings.MIN_SCORE : bucket.get(Openings.KEEP-1).score;
                if (score+maxBonus<floor) continue;
                if (preferChat) score+=Openings.CHAT_WEIGHT*chat.bonus(word,base,opening);
                if (score>=floor && !WordPack.suppressedWords.contains(word))
                    hits.offer(word,end,id,score,lm);
            }
        }
        return hits;
    }

    // Separate slot allocation from ranking. Keep verified sentence paths
    // (including their continuation) when the same word is found twice.
    private static final class PrefixOrder {
        final List<Candidate> paths;
        final int cuts;
        final Openings hits;
        final boolean pair, longInitials;
        final ArrayList<Candidate> priority=new ArrayList<>();

        PrefixOrder(List<Candidate> row,List<Candidate> sentence,List<Candidate> alternatives,Openings hits,
                    Candidate head,Candidate fragment) {
            this.hits=hits;
            pair=head.text.length()==2 && !head.continued;
            longInitials=!head.continued && head.consumed>=10 && head.text.length()==head.consumed
                    && (head.nineInput!=null || head.omitted==head.consumed);
            Candidate shortWord=null;
            for (Candidate part:sentence) if (part!=fragment && part.text.length()>=2) {
                if (shortWord==null || part.text.length()<shortWord.text.length()) shortWord=part;
            }
            // When both 我觉 and 我觉得 are entries, use their reading
            // scores instead of unconditionally preferring the shorter cut.
            for (Candidate word:hits.words) if (head.text.startsWith(word.text)) {
                shortWord=word;
                break;
            }
            if (shortWord==null && !hits.words.isEmpty()) shortWord=hits.words.get(0);
            if (shortWord!=null) priority.add(shortWord);
            // After an explicit pick, keep the user's chosen sentence easy
            // to finish one syllable at a time, even for ambiguous T9 keys.
            if (head.continued) priority.addAll(sentence);
            if (!hits.singles.isEmpty()) priority.add(hits.singles.get(0));
            // A competing decode may already have found a strong word
            // (e.g. 但是 vs 都是 on T9). Keep one before a longer cut.
            for (int i=0;i<Math.min(9,row.size());i++) {
                Candidate c=row.get(i);
                if (c.consumed<head.consumed && c.entries.length==1 && c.text.length()>=2
                        && c.text.length()<=3 && !c.corrected && !c.completion && c.extra==null
                        && !head.text.startsWith(c.text) && !WordPack.suppressedWords.contains(c.text)) {
                    priority.add(c);
                    break;
                }
            }
            // Long sentences can fill most of the row with variants of one
            // opening. Offer a common alternative before cutting further in.
            if (head.text.length()>=10) {
                for (Candidate word:hits.words) if (!head.text.startsWith(word.text)) {
                    priority.add(word);
                    break;
                }
            }
            for (Candidate part:sentence) if (part.text.length()==4) priority.add(part);
            // A different opening also supported by a competing whole
            // reading is useful even when it was pruned from the word beam.
            other: for (int i=1;i<Math.min(5,row.size());i++) {
                Candidate c=row.get(i);
                if (c.completion || c.corrected || c.isSymbol() || c.consumed!=head.consumed) continue;
                for (Candidate word:hits.words) if (c.text.startsWith(word.text)
                        && !head.text.startsWith(word.text)) {
                    priority.add(word);
                    break other;
                }
            }
            for (Candidate part:hits.words) if (shortWord==null || !part.text.equals(shortWord.text)) {
                priority.add(part);
                break;
            }
            for (Candidate part:sentence) if (part.text.length()==1) priority.add(part);
            for (Candidate part:sentence) if (part!=fragment) priority.add(part);
            paths=sentence;
            paths.addAll(alternatives);
            cuts=paths.size();
            paths.addAll(hits.words);
            paths.addAll(hits.singles);
        }

        void rank(List<Candidate> row,int from,int length) {
            int rest=Math.max(9,promote(row,from,length,priority,false));
            // A run of homophones must not evict multi-character choices.
            promote(row,rest,length,hits.words,true);
            promote(row,rest,length,hits.singles,true);
        }

        private static int promote(List<Candidate> row,int from,int length,List<Candidate> order,
                                   boolean sameGroup) {
            // Swap only partial choices. Exact readings, completions and
            // symbols keep their slots, even if a whole word also matches.
            for (Candidate wanted:order) {
                while (from<row.size()) {
                    Candidate c=row.get(from);
                    if (c.consumed<length && !c.completion && !c.isSymbol() && !c.prediction
                            && (!sameGroup || (c.text.length()==1)==(wanted.text.length()==1))) break;
                    from++;
                }
                if (from>=row.size()) break;
                for (int i=from;i<row.size();i++) {
                    Candidate item=row.get(i);
                    if (item.consumed!=wanted.consumed || !item.text.equals(wanted.text)) continue;
                    Collections.swap(row,from++,i);
                    break;
                }
            }
            return from;
        }
    }

    private void collectPrefixes(ArrayList<St>[] dp, Prefixes prefixes) {
        int[] reverse = new int[5];
        for (int end = 1; end < prefixes.best.length; end++) {
            if (dp[end].isEmpty()) continue;
            St top = dp[end].get(0);
            int count = 0, size = 0;
            for (St p = top; p.bi >= 0; p = dp[p.bi].get(p.bk)) {
                Edge e = p.via;
                if (e == null) continue; // explicit separator
                // Overlay and repair edges are only valid as complete paths.
                if (count == reverse.length || e.entry < 0 || e.alternate != null || e.tail || e.cost > 0
                        || (size += syls.get(e.entry).length) > 5) {
                    count = 0;
                    break;
                }
                reverse[count++] = e.entry;
            }
            if (count == 0) continue;
            int[] ids = new int[count];
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < count; i++) {
                ids[i] = reverse[count - 1 - i];
                text.append(words.get(ids[i]));
            }
            String word = text.toString();
            prefixes.best[end] = new Candidate(word, word, end, top.score, ids, top.lm, false);
        }
    }

    private PrefixOrder prefixPicks(List<Candidate> row, Prefixes decoded, Candidate exactTerm) {
        String in = decoded.code;
        ArrayList<Candidate> picks = new ArrayList<>(), alternatives = new ArrayList<>();
        int start=0;
        // Prefer cuts of the fully spelled term over those of a stitched
        // sentence. A matching tap can then continue with its verified suffix.
        if (exactTerm != null && row.get(0).entries.length > 1 && !row.get(0).continued
                && !protectChoice(row.get(0))) start = Math.max(0, row.indexOf(exactTerm));
        // A contextual nine-key reply can follow a shorter mixed reading.
        // Take its one-key-per-character cuts without changing the Space key.
        if (t9 && !context.isEmpty()) {
            for (int i=0;i<Math.min(5,row.size());i++) if (row.get(i).nineInput!=null) {
                start=i;
                break;
            }
        }
        for (int rank = start; rank < Math.min(start+4, row.size()); rank++) {
            Candidate head = row.get(rank);
            if (head.isSymbol() || head.prediction || head.completion || head.consumed != in.length()) continue;
            if (head.text.length()<2) break;
            boolean pair=head.text.length()==2 && !head.continued;
            if (pair && (rank!=0 || head.corrected || (t9 ? hasExactNineReading(in) : sylId.containsKey(in)))) break;
            String reading = pinyinOf(head);
            String[] syllables = reading.split("'");
            if (syllables.length != head.text.length()) continue;
            String surface = head.entered != null ? head.entered : alignLegacyReading(reading, head.text, in);
            String[] entered = surface.equals(reading) ? syllables : surface.split("'");
            if (entered.length != syllables.length) continue;
            int[] ends = WordPack.syllableEnds(in, entered, t9);
            Sentence sentence = ends == null ? null : new Sentence(head.text, syllables, entered);
            if (ends == null) {
                if (pair) break;
                ends = WordPack.literalPrefixEnds(in, entered, t9);
                if (ends[0] == 0) continue;
            }
            int length = syllables.length;
            boolean[] boundary = new boolean[length+1];
            int at = 0;
            for (int id : head.entries) {
                at += syls.get(id).length;
                if (at <= length) boundary[at] = true;
            }
            int first = head.entries.length == 0 ? 0 : syls.get(head.entries[0]).length;
            int word = first >= 2 && first <= 5 && first < length ? first : 2;
            int middle = length >= 6 ? 4 : 3;
            int used = 0;
            Candidate fragment = null;
            for (int size : new int[]{word, 2, middle, 1, 3, 5}) {
                if (size >= length || (used & 1 << size) != 0) continue;
                if (size == 5 && !boundary[size]) continue;
                used |= 1 << size;
                int end = ends[size-1];
                if (end <= 0 || end >= in.length() || end >= decoded.best.length) continue;
                Candidate independent = decoded.best[end];
                if (independent != null && independent.text.length() != size) independent = null;
                String text = head.text.substring(0, size);
                int[] ids = alignedEntries(text, "", syllables, false);
                // Avoid cutting into the next word just to fill a slot.
                boolean inside = size > 1 && !boundary[size] && (ids == null || ids.length > 1
                        && syls.get(ids[ids.length - 1]).length < 2);
                if (inside
                        && (independent == null || independent.entries.length > 1)
                        && !(size == 2 && first!=1)) continue;
                if (ids != null && !WordPack.suppressedWords.contains(text)) {
                    Candidate item = new Candidate(text, text, end, head.score, ids, head.lmPart, false);
                    item.sentence = sentence;
                    if (entered != syllables) item.entered = String.join("'", java.util.Arrays.copyOf(entered,size));
                    // A different independent word can validate the same cut,
                    // but does not make 为什 in 为什么 a strong two-letter word.
                    if (inside && size==2 && (first!=length || length==3)) fragment=item;
                    picks.add(item);
                }
                if (independent != null && (ids == null || !independent.text.equals(text))
                        && !WordPack.suppressedWords.contains(independent.text))
                    alternatives.add(independent);
                if (picks.size() >= 4) break;
            }
            return new PrefixOrder(row,picks,alternatives,commonOpenings(decoded,ends),head,fragment);
        }
        return null;
    }

    private List<Candidate> mixPrefixes(List<Candidate> row, PrefixOrder picks, Origin origin, String code) {
        if (picks==null || picks.paths.isEmpty() || row.isEmpty()) return row;
        int length = code.length();
        // Keep all five leading choices, including tap-only continuations.
        // Interleave distinct cuts instead of grouping every short homophone.
        int extra = 0;
        for (Candidate c : row) if (c.isSymbol()) { extra = 1; break; }
        // Two-syllable spellings often have many genuine homophones.
        // Start their extra single characters after the first nine.
        int slot = (picks.pair ? 20 : 5) + extra;
        int limit = maxCandidates + extra;
        ArrayList<Candidate> out = new ArrayList<>(row);
        for (int rank=0;rank<picks.paths.size();rank++) {
            Candidate c=picks.paths.get(rank);
            // New homophones compete for existing partial positions. Avoid
            // pushing whole phrases down just to expand the shortlist.
            if (rank==picks.cuts) slot=Math.max(slot,20+extra);
            int old = -1;
            for (int i = 0; i < out.size(); i++) {
                if (out.get(i).text.equals(c.text)) { old = i; break; }
            }
            // A full reading (or a tap-only completion) keeps its own
            // consumption. After a pick, a truncated final syllable can
            // compete with the next initial (饭 = fa... vs 饭吧 = f b).
            if (old >= 0) {
                Candidate existing = out.get(old);
                if (rank>=picks.cuts || existing.completion || existing.isSymbol()
                        || existing.consumed == length && (!row.get(0).continued || c.sentence == null
                        || WordPack.initialCount(code, pinyinOf(existing).split("'"), false, t9) == 0)
                        || old < slot && existing.consumed == c.consumed && c.sentence == null) continue;
                out.remove(old);
            } else if (out.size() >= limit) {
                int drop = Math.min(limit, out.size()) - 1;
                while (drop >= slot && (out.get(drop).completion || out.get(drop).isSymbol()
                        || out.get(drop).consumed == length && out.get(drop).text.length() == 1)) drop--;
                if (drop < slot) continue;
                out.remove(drop);
            }
            Candidate pick = copyPath(c);
            pick.origin = origin;
            pick.phraseInput = code;
            pick.partialPick = true;
            pick.alternative = old != 0;
            // An earlier short spelling can have the same surface form but
            // consume a different number of digits (e.g. 我 = 9 or 96).
            if (old >= 0 && old < slot) {
                out.add(old, pick);
                continue;
            }
            out.add(Math.min(slot, out.size()), pick);
            slot += 2;
        }
        // At the page boundary only, trade a shorter mixed guess for
        // the adjacent selectable cut of a one-key-per-character sentence.
        // Keep dictionary entries, chosen terms and tap-only actions in place.
        if (picks.longInitials && extra==0 && out.size()>9) {
            Candidate mixed=out.get(8), next=out.get(9);
            if (mixed.consumed==length && mixed.text.length()<length && mixed.entries.length>1
                    && !mixed.completion && !mixed.corrected && !mixed.classic && !mixed.prediction
                    && mixed.extra==null && !protectChoice(mixed)
                    && next.consumed<length && !next.completion && !next.prediction)
                Collections.swap(out,8,9);
        }
        picks.rank(out,(picks.pair ? 9 : 5)+extra,length);
        return out;
    }

    // Ordinary paths can be rescored or promoted independently of the first frame.
    private static Candidate copyPath(Candidate c) {
        Candidate d = new Candidate(c.text, c.evalText, c.consumed, c.score, c.entries, c.lmPart, c.prediction);
        d.corrected = c.corrected; d.extra = c.extra; d.entered = c.entered; d.origin = c.origin;
        d.omitted = c.omitted; d.finalInitial = c.finalInitial; d.classic = c.classic; d.rare = c.rare;
        d.exactTail = c.exactTail;
        d.reserveThird = c.reserveThird; d.generatedReply=c.generatedReply; d.chatRank=c.chatRank;
        d.nineInput=c.nineInput; d.phraseInput=c.phraseInput;
        d.piece=c.piece; d.partialPick=c.partialPick; d.continued=c.continued; d.sentence=c.sentence;
        return d;
    }

    /** 主查询：原输入 + 纠错变体，合并后神经重排 */
    public List<Candidate> query(String raw) { return query(raw, true); }

    /** 神经重排的副本（不改动传入的列表，便于界面先显示 n-gram 结果） */
    public List<Candidate> rerankCopy(List<Candidate> src) {
        if (neural == null || alpha <= 0 || src.isEmpty() || src.get(0).prediction) return null;
        Origin origin = src.get(0).origin;
        // 设置在首屏和重排之间改变时，旧列表中可能已经混入了新词。只为这一次切换重新解码。
        if (origin != null && origin.pending != null && origin.context == contextRevision && origin.nine==t9
                && sameSource(origin) && (origin.enhanced != enhanceIncomplete
                || origin.chatEnabled != preferChat || origin.corrections != correction || origin.completions != offerCompletions
                || origin.classics != offerClassics || origin.next != offerNext || origin.starters != offerStarters))
            return query(origin.pending);
        ArrayList<Candidate> out = new ArrayList<>(), completions = new ArrayList<>();
        Candidate symbol = null;
        boolean refresh=origin!=null && origin.pending!=null && origin.context==contextRevision
                && origin.nine==t9 && current(src.get(0));
        // Only an otherwise empty first frame runs the cold-start encoder.
        // In that case there is no general beam left to rerank.
        if (src.get(0).continued || refresh && src.get(0).nineInput!=null) return null;
        Prefixes prefixes = origin == null ? null : origin.prefixes;
        List<Candidate> original = prefixes != null && prefixes.original != null ? prefixes.original : src;
        List<Candidate> beam=refresh && origin.direct!=null ? origin.direct : original;
        ArrayList<Candidate> exact = null;
        int symbolIndex = 0, opened = 0;
        for (Candidate c : beam) {
            if (c.piece) { opened++; continue; }
            if (c.exactTail != null) {
                if (exact == null) exact = new ArrayList<>();
                exact.add(copyPath(c));
                continue;
            }
            // A model-only path is reinserted once after the background pass.
            if (c.generatedReply && refresh) continue;
            if (c.isSymbol()) { symbol = c; symbolIndex = out.size() + completions.size(); continue; }
            if (c.completion) {
                // A caller can drop tap-only extensions from the first frame.
                // Restoring the direct paths must respect that selection.
                if (beam==src || src.contains(c)) completions.add(c);
                continue;
            }
            out.add(copyPath(c));
        }
        boolean currentContext = origin != null && origin.context == contextRevision;
        boolean alignedResult = currentContext && origin.nine==t9 && origin.pending!=null
                && current(src.get(0)) && rankAligned(norm(origin.pending),out,false);
        if (!alignedResult)
            rerank(out, currentContext ? origin.incomplete : null, currentContext ? origin.last : null,
                    currentContext && origin.paths && origin.nine==t9);
        // Keep a whole aligned path in preference to its tap-only completion.
        if (refresh && !alignedResult && rankAligned(norm(origin.pending),out,true)) alignedResult=true;
        if (alignedResult) {
            for (int i=completions.size()-1;i>=0;i--) {
                for (int j=0;j<Math.min(5,out.size());j++) {
                    if (completions.get(i).text.equals(out.get(j).text)) { completions.remove(i); break; }
                }
            }
        }
        insertCompletions(out, completions);
        if (currentContext && origin.nine==t9 && !privacy && offerCompletions && offerNext) keepContinuation(out);
        if (t9 && origin!=null && origin.pending!=null) keepSpelling(out,norm(origin.pending));
        if (refresh) {
            String code=norm(origin.pending);
            if (!code.equals(origin.pending) || !mixedAlternatives(code,out,origin))
                phoneticAlternative(code,out,origin);
            spokenReplies(out,code,origin);
            boolean openings=t9 && code.equals(origin.pending) && nineSentences(out,code,origin);
            if (code.equals(origin.pending)) dialogueChoices(out,code,origin,true);
            if (openings) nineOpenings(out,code,origin);
        }
        // Match query(): cap the predictions before restoring exact spellings.
        if (refresh && t9 && preferChat && origin.pending.length() <= maxSylLen) {
            // A newly inserted prediction can shift the last exact character
            // beyond the first frame's length. Trim guesses, not homophones.
            trimCandidates(out, norm(origin.pending));
        } else {
            if (original != beam) {
                opened = 0;
                for (Candidate c : original) if (c.piece) opened++;
            }
            int slots = original.size() - opened - (symbol == null ? 0 : 1) - (exact == null ? 0 : exact.size());
            int keep = Math.max(maxCandidates, slots);
            if (out.size()>keep) out.subList(keep,out.size()).clear();
        }
        Candidate exactTerm = null;
        if (exact != null) {
            HashSet<String> seen = new HashSet<>();
            for (Candidate c : out) seen.add(c.text);
            for (Candidate c : exact) if (seen.add(c.text)) out.add(c);
            exactTerm = promoteExactTerm(out);
        }
        if (exactTerm == null && !t9 && prefixes != null) exactTerm = promoteEverydayTerm(out, prefixes.code);
        demoteSuppressed(out);
        if (symbol != null && offerSymbols) {
            // Literal symbols use the last text score. A tap-only extension
            // may have displaced that text during the deferred pass.
            if (refresh && !out.isEmpty() && symbol.score!=out.get(out.size()-1).score) {
                Candidate copy=new Candidate(symbol.text,symbol.evalText,symbol.consumed,
                        out.get(out.size()-1).score,symbol.entries,symbol.lmPart,false);
                copy.origin=origin;
                copy.symbolInput=symbol.symbolInput;
                copy.entered=symbol.entered;
                symbol=copy;
            }
            out.add(Math.min(symbolIndex, out.size()), symbol);
        }
        for (Candidate c : out) if (!c.isSymbol() && !c.completion) c.alternative = c != out.get(0);
        if (prefixes != null && currentContext && origin.nine == t9 && current(src.get(0))) {
            PrefixOrder picks = refresh ? prefixPicks(out, prefixes, exactTerm) : prefixes.first;
            out = new ArrayList<>(mixPrefixes(out, picks, origin, prefixes.code));
        }
        if (currentContext && origin.pieces != null && origin.nine == t9 && current(src.get(0)))
            spellOut(out, origin.pieces.code, origin);
        return out;
    }

    // The cold-start sentence encoder is intentionally disabled with pending
    // text. On T9 the remaining digits can then have no lexical path at all.
    // Carry only a still-aligned suffix, resolving its real dictionary IDs
    // again so a hidden word or a changed reading cannot be committed.
    private Candidate pendingSuffix(String code) {
        PendingPick pick = pendingPick;
        if (pick == null || pick.sentence == null || pick.nine != t9 || pick.privacy != privacy
                || pick.revision != installRevision || !pick.remaining.equals(code)) return null;
        Sentence s = pick.sentence;
        String text = s.text.substring(pick.size);
        if (text.isEmpty() || WordPack.suppressedWords.contains(text)) return null;
        String[] reading = java.util.Arrays.copyOfRange(s.syllables, pick.size, s.syllables.length);
        int[] ids = alignedEntries(text, "", reading, false);
        if (ids == null) return null;
        Candidate c = new Candidate(text, text, code.length(), 0, ids, 0, false);
        if (s.entered != s.syllables)
            c.entered = String.join("'", java.util.Arrays.copyOfRange(s.entered, pick.size, s.entered.length));
        c.continued = true;
        c.phraseInput = code;
        return c;
    }

    // Private fields, context gates and an edited remainder can all leave
    // a digit sequence without a full path. The empty row hides the expand
    // button. Offer selectable cuts without enabling any gated predictors.
    private void emptyNinePrefixes(String code, List<Candidate> row) {
        for (int i = 0; i < code.length(); i++)
            if (code.charAt(i) < '2' || code.charAt(i) > '9') return;
        HashSet<String> seen = new HashSet<>();
        for (int size = Math.min(2, code.length() - 1); size > 0; size--) {
            String part = code.substring(0, size);
            List<Candidate> words = queryCore(part, null, null, null, false, null);
            recallNine(part, words);
            int count = 0;
            for (Candidate word : words) {
                if (word.consumed != size || word.extra != null || word.entries.length == 0
                        || WordPack.suppressedWords.contains(word.text) || !seen.add(word.text)) continue;
                word.phraseInput = code;
                word.partialPick = true;
                row.add(word);
                if (++count >= 5) break;
            }
        }
    }

    public List<Candidate> query(String raw, boolean doRerank) {
        drainOps();
        if (raw.isEmpty()) return predictNext(Math.min(maxCandidates, 12));
        String in = norm(raw);
        DailyWords.Scores scores = prepareHints(in);
        LastInitial last = lastInitial(in);
        boolean pathModel=daily!=null && daily.canScorePaths();
        boolean opening=pathModel && !privacy && preferChat && offerNext && offerStarters
                && fullContext().isEmpty();
        boolean abbreviatedOpening=opening && assistTyping() && in.length()>=3 && isPureInitials(in)
                && !hasWholeReading(in);
        String spelling = indexedSpelling(in);
        WordRepair.Query edits=correction && fuzzyLattice && repairs!=null && assistTyping()
                && in.length()>=3 && in.length()<=WordRepair.MAX_LENGTH ? repairs.new Query(spelling) : null;
        Candidate suffix = in.length() == raw.length() ? pendingSuffix(in) : null;
        Prefixes prefixes = in.length() >= (suffix == null ? 3 : 2) && in.length() == raw.length()
                ? new Prefixes(in) : null;
        ArrayList<Candidate> result = queryCore(in, last, scores, edits, abbreviatedOpening, prefixes);
        if (in.isEmpty()) return result;
        if (correction && !t9 && !fuzzyLattice) {
            HashMap<String, Candidate> best = new HashMap<>();
            for (Candidate c : result) best.put(c.text, c);
            for (String[] v : correctionVariants(spelling)) {
                String var = v[0];
                double cost = Double.parseDouble(v[1]);
                int taken = 0;
                for (Candidate c : queryCore(var, null, scores, null, false, null)) {
                    if (c.consumed != var.length()) continue; // 只要覆盖整段输入的候选
                    Candidate cc = new Candidate(c.text, c.evalText, in.length(), c.score - editPenalty * cost, c.entries, c.lmPart, false);
                    cc.corrected = true; cc.extra = c.extra;
                    Candidate o = best.get(cc.text);
                    if (o == null || o.score < cc.score) best.put(cc.text, cc);
                    if (++taken >= 4) break;
                }
            }
            result = new ArrayList<>(best.values());
            Collections.sort(result, BY_CAND);
        }
        // 先保护可以完整切分的普通全拼。n/m/ng 是独立叹词，也可能是简拼的一部分。
        boolean initials = mayBeIncomplete(in);
        if (in.length() >= 2 && (initials || in.indexOf('\'') < 0)) {
            extraCandidates(result, in, general.terms, false, initials);
            if (!privacy) {
                extraCandidates(result, in, queryPack, false, initials);
                extraCandidates(result, in, personal.terms, true, initials);
            }
        }
        if (t9) {
            recallNine(in,result);
            if (preferChat && smartInput()) {
                promoteNineChat(in,result);
                if (offerStarters && PredictionModel.atStart(fullContext()) && isDigit(in.charAt(0)))
                    recallReplies(in,result);
            }
        }
        if (initials) preferInitials(in, result);
        if (assistTyping()) repairWords(spelling, result, initials, edits);
        recallChatSpellings(in,result);
        if (last != null) {
            protectLastInitial(last, result);
            if (last.retro != null) protectLastInitial(last.retro, result);
        }
        else if (!t9 && !initials && in.length() >= 4 && "ng".indexOf(in.charAt(in.length()-1)) >= 0)
            protectAmbiguousEnding(in, result);
        boolean mayComplete = offerCompletions && !privacy && in.length() >= 2 && in.indexOf('\'') < 0;
        List<Candidate> passages = new ArrayList<>();
        if (offerClassics && classics != null) classics.typed(spelling,t9,privacy || !offerNext ? "" : fullContext(),mayComplete,
                !t9 && !initials,result,passages);
        preferChoices(choiceKind(in, initials), in.length(), result, false);
        IncompleteRanker.Input profile = initials && assistTyping() ? incompleteInput(in, result) : null;
        boolean paths=pathModel && scores!=null && scores.length>=3 || abbreviatedOpening
                || opening && in.length()>=6 && (smartInput() || !t9 && !initials);
        if (doRerank && !rankAligned(in,result,false)) {
            rerank(result, profile, last, paths);
            rankAligned(in,result,true);
        }
        demoteSuppressed(result);
        // A single key may expose one tap-only continuation.
        boolean firstKey=in.length()==1 && offerCompletions && scores!=null && scores.length>=5
                && smartInput() && completionBin(in.charAt(0))>=0;
        if ((mayComplete || firstKey) && !result.isEmpty()) {
            List<Candidate> more = completions(in, result, scores);
            for (Candidate c : passages) Classics.offer(more,c,Integer.MAX_VALUE);
            insertCompletions(result, more);
            if (doRerank || neural==null) keepContinuation(result);
        }
        if (t9) keepSpelling(result,in);
        if ((doRerank || result.isEmpty()) && (!in.equals(raw) || !mixedAlternatives(in,result,null)))
            phoneticAlternative(in,result,null);
        spokenReplies(result,in,null);
        boolean openings=t9 && (doRerank || result.isEmpty()) && in.equals(raw) && nineSentences(result,in,null);
        // A complete numeric syllable often doubles as initials. Reordering
        // the visible row can otherwise change both the neural shortlist and
        // which paths are kept alongside the exact homophone appendix.
        List<Candidate> direct=null;
        if (!doRerank && t9 && preferChat && !privacy && neural!=null && alpha>0
                && phrases!=null && in.equals(raw) && !result.isEmpty() && hasExactNineReading(in)) {
            direct=new ArrayList<>(result);
            trimCandidates(direct,in);
            demoteSuppressed(direct);
            if (offerSymbols) SymbolCandidates.insert(direct,in,true);
        }
        if (in.equals(raw)) dialogueChoices(result,in,null,doRerank);
        if (openings) nineOpenings(result,in,null);
        if (suffix != null) {
            for (int i = result.size() - 1; i >= 0; i--)
                if (result.get(i).text.equals(suffix.text)) result.remove(i);
            result.add(0, suffix);
        } else if (t9 && result.isEmpty() && in.equals(raw) && (enhanceIncomplete || !pending.isEmpty()))
            emptyNinePrefixes(in, result);
        trimCandidates(result, in);
        Candidate exactTerm = t9 ? null : appendExact(result, in);
        demoteSuppressed(result);
        if (offerSymbols && in.length() == raw.length()) SymbolCandidates.insert(result, in, t9);
        stamp(result, profile, doRerank || privacy ? null : raw, last, paths,
                scores==null ? null : scores.keyMass(this,in,t9),direct);
        if (result.isEmpty()) return result;
        Origin origin = result.get(0).origin;
        if (prefixes == null) {
            if (in.length() == raw.length()) spellOut(result, in, origin);
            return result;
        }
        prefixes.first = prefixPicks(result, prefixes, exactTerm);
        List<Candidate> shown = mixPrefixes(result, prefixes.first, origin, in);
        if (!doRerank && neural != null && alpha > 0) {
            // Keep the exact old shortlist for neural reranking. The extra
            // display slots must not compete with sentences for model scores.
            if (shown != result) prefixes.original = result;
            else shown = new ArrayList<>(prefixes.original = result);
            origin.prefixes = prefixes;
        }
        spellOut(shown, in, origin);
        return shown;
    }

    // ================= 逐段选词 =================
    // 任何一句话都可能含有词典和模型都猜不到的人名或生僻词。在排好的候选之后，列出能作为开头的词和
    // 第一个音节的全部常用字，保证整串总能一段一段选完。完整字表（含生僻字）在展开后的读音分组里。
    private static final int PIECE_WORDS = 9, PIECE_CHARS = 45, PIECE_LIMIT = 240;

    private static final class Pieces {
        final String code;
        final int first;
        final boolean spelled;
        int fullCuts;
        final ArrayList<Candidate> words = new ArrayList<>();
        final ArrayList<List<Candidate>> characters = new ArrayList<>();
        Pieces(String code, int first, boolean spelled) { this.code = code; this.first = first; this.spelled = spelled; }
    }

    /** 首选候选的第一个音节在原始按键中的终点，无法对齐时为 0。 */
    private int firstEnd(List<Candidate> row, String in) {
        for (int i = 0; i < Math.min(3, row.size()); i++) {
            Candidate c = row.get(i);
            if (c.isSymbol() || c.completion || c.prediction || c.piece) continue;
            String reading = pinyinOf(c);
            if (reading.isEmpty()) continue;
            String code = in.substring(0, Math.min(c.consumed, in.length()));
            String[] syllables = (c.entered != null ? c.entered : alignLegacyReading(reading, c.text, in)).split("'");
            int[] ends = WordPack.syllableEnds(code, syllables, t9);
            if (ends == null) ends = WordPack.literalPrefixEnds(code, syllables, t9);
            if (ends[0] > 0) return ends[0];
        }
        return 0;
    }

    /** Positions from which every remaining key can still be read. */
    private boolean[] readable(String in) {
        int n = in.length();
        boolean[] ok = new boolean[n + 1];
        ok[n] = true;
        for (int i = n - 1; i >= 0; i--) {
            char key = in.charAt(i);
            if (key == '\'') { ok[i] = ok[i + 1]; continue; }
            boolean digit = isDigit(key);
            ok[i] = !digit && ok[i + 1];
            for (int j = i + 1; j <= Math.min(n, i + maxSylLen) && !ok[i]; j++) {
                if (in.charAt(j - 1) == '\'' || isDigit(in.charAt(j - 1)) != digit) break;
                String part = in.substring(i, j);
                ok[i] = ok[j] && (digit ? t9Codes.contains(part) : sylId.containsKey(part) || INITIALS.contains(part))
                        || j == n && (digit ? t9Prefixes : prefixes).contains(part);
            }
        }
        return ok;
    }

    private boolean completeSyllable(String part) {
        return part.length() > 1 && (isDigit(part.charAt(0)) ? t9Codes.contains(part) : sylId.containsKey(part));
    }

    /** 第一个音节的各种切法，首选候选的切法在前。完整音节以外，声母也可以独立成段。 */
    private List<Integer> openingCuts(String in, int first) {
        int n = in.length(), limit = in.indexOf('\'');
        if (limit < 0) limit = n;
        boolean[] ok = readable(in);
        final ArrayList<Integer> cuts = new ArrayList<>(), initials = new ArrayList<>();
        // One complete syllable (lv) is not an initial and a stray letter.
        boolean digit = isDigit(in.charAt(0)), whole = !digit && completeSyllable(in);
        for (int i = Math.min(limit, maxSylLen); i > 0; i--) {
            if (isDigit(in.charAt(i - 1)) != digit) continue;
            int end = i < n && in.charAt(i) == '\'' ? i + 1 : i;
            String part = in.substring(0, i);
            // A lone initial, e.g. the last key of a sentence, is a cut by itself.
            if (end >= n && (i > 1 && (digit || !INITIALS.contains(part)))) continue;
            // Numeric keys inside a sentence can be initials the lattice omits.
            if (!ok[i] && end != first && (i > 1 || !digit)) continue;
            if (completeSyllable(part)) cuts.add(end);
            else if ((i == 1 || !digit && INITIALS.contains(part)) && (!whole || end == first)) initials.add(end);
        }
        Integer wanted = first;
        if (cuts.remove(wanted)) cuts.add(0, wanted);
        if (initials.remove(wanted)) {
            // Its first letters may still turn out to be a complete syllable.
            initials.addAll(0, cuts.subList(0, Math.min(1, cuts.size())));
            initials.add(0, wanted);
            for (Integer c : cuts) if (!initials.contains(c)) initials.add(c);
            return initials;
        }
        cuts.addAll(initials);
        return cuts;
    }

    private static String cutPart(String in, int end) {
        return in.substring(0, in.charAt(end - 1) == '\'' ? end - 1 : end);
    }

    private Pieces pieces(String in, int first) {
        List<Integer> cuts = openingCuts(in, first);
        if (cuts.isEmpty()) return null;
        ensureCaches();
        final int main = cuts.get(0), n = in.length();
        boolean spelled = completeSyllable(cutPart(in, main));
        boolean clean = spelled && (t9 || fullParse(in, true, false));
        Pieces out = new Pieces(in, first, spelled);
        List<Edge> edges = edgesFrom(in, 0, lattice(in), new ArrayList<Seg>());
        ArrayList<Edge> multi = new ArrayList<>();
        for (Edge e : edges) {
            if (e.end >= n || e.entry < 0 || e.alternate != null || e.tail || e.cost > 0 || clean && e.nAbbrev > 0
                    || syls.get(e.entry).length < 2 || hidden(e.entry) || rareHidden(e.entry)) continue;
            multi.add(e);
        }
        Collections.sort(multi, new Comparator<Edge>() {
            double score(Edge e) { return prior(e) + .8 * syls.get(e.entry).length; }
            public int compare(Edge a, Edge b) { return Double.compare(score(b), score(a)); }
        });
        for (Edge e : multi) out.words.add(piece(e.entry, e.end));
        if (spelled && !t9) spelledRare(in, main, dictionaryReading(cutPart(in, main)), 1, out.words);
        for (int end : cuts) {
            if (spelled && completeSyllable(cutPart(in, end))) out.fullCuts++;
            out.characters.add(openingCharacters(in, end, edges));
        }
        return out;
    }

    private Candidate piece(int id, int end) {
        String w = words.get(id);
        Candidate c = new Candidate(w, w, end, 0, new int[]{id}, 0, false);
        c.piece = true;
        return c;
    }

    private void rarePieces(String reading, int syllables, int end, List<Candidate> out) {
        String row = rareLookup(reading);
        if (row == null) return;
        for (String w : row.split(" ")) {
            if (w.length() != syllables) continue;
            Candidate c = new Candidate(w, w, end, 0, new int[0], 0, false);
            c.extra = reading;
            c.rare = c.piece = true;
            out.add(c);
        }
    }

    // The larger dictionary has no prefix index. Up to four complete syllables
    // from the start give only a handful of exact lookups.
    private void spelledRare(String in, int at, String reading, int depth, List<Candidate> out) {
        if (depth > 1) rarePieces(reading, depth, at, out);
        if (depth == 4) return;
        for (int end = Math.min(in.length() - 1, at + maxSylLen); end > at; end--) {
            String part = in.substring(at, end);
            if (!sylId.containsKey(part) || isVowelless(part)) continue;
            spelledRare(in, in.charAt(end) == '\'' && end + 1 < in.length() ? end + 1 : end,
                    reading + ' ' + dictionaryReading(part), depth + 1, out);
        }
    }

    // With no preceding text, each following key asks for the same
    // hundreds of first-character scores. Retain only ordered dictionary
    // IDs and scores, never a mutable pick, origin or section boundary.
    private static final class InitialCharacters {
        final int[] ids;
        final double[] scores;
        InitialCharacters(List<Candidate> sorted) {
            ids = new int[sorted.size()];
            scores = new double[ids.length];
            for (int i = 0; i < ids.length; i++) {
                ids[i] = sorted.get(i).entries[0];
                scores[i] = sorted.get(i).score;
            }
        }
    }
    private final HashMap<String,InitialCharacters> initialCharacters = new HashMap<>();

    private List<Candidate> openingCharacters(String in, final int end, List<Edge> edges) {
        final String part = cutPart(in, end);
        boolean digit = isDigit(part.charAt(0)), full = completeSyllable(part);
        boolean cache = !full && !privacy && preferChat && sentence != null
                && pending.isEmpty() && context.isEmpty();
        if (cache) {
            final InitialCharacters row = initialCharacters.get(part);
            if (row != null) return new java.util.AbstractList<Candidate>() {
                @Override public int size() { return row.ids.length; }
                @Override public Candidate get(int i) {
                    Candidate c = piece(row.ids[i], end);
                    c.score = row.scores[i];
                    return c;
                }
            };
        }
        ArrayList<Candidate> out = new ArrayList<>();
        if (full && !digit) {
            for (Edge e : edges) if (e.end == end && e.entry >= 0 && e.alternate == null && e.nAbbrev == 0
                    && e.cost == 0 && !e.tail) character(e.entry, end, 0, out);
        } else {
            String key = part.substring(0, 1);
            int[] ids = (full ? byCodeT9 : digit ? byInitT9 : byInit).get(full ? part : key);
            // An initial stands for hundreds of characters. The text before
            // it is the only clue to the intended one.
            int history = full || sentence == null || privacy ? -1 : sentence.advance(0, fullContext());
            if (ids != null) for (int id : ids) {
                short[] sy = syls.get(id);
                if (sy.length != 1) continue;
                // Supplemental and user entries may be hidden or reactivated.
                if (id >= baseEntries) cache = false;
                if (full) { character(id, end, 0, out); continue; }
                String name = (digit ? sylDigits : sylNames).get(sy[0]);
                if (!name.startsWith(part)) continue;
                double bonus = history < 0 ? 0 : initialContextBonus(history, id);
                character(id, end, bonus - (name.equals(part) ? 0 : 1), out);
            }
        }
        Collections.sort(out, BY_CAND);
        if (cache && !out.isEmpty() && !privacy && preferChat) {
            initialCharacters.put(part, new InitialCharacters(out));
        }
        if (full) {
            List<String> names = digit ? t9SylByCode.get(part) : Collections.singletonList(part);
            if (names != null) for (String name : names) rarePieces(dictionaryReading(name), 1, end, out);
        }
        return out;
    }

    private double charPrior(int id) { return uniCache[id] + defaultGain(id) + readCache[id]; }

    // Use the same character prior in the main list and its prefix group.
    // State zero represents the beginning of a sentence.
    private double initialContextBonus(int history, int id) {
        return .5 * (sentence.score(history, words.get(id)) - charPrior(id));
    }

    private void character(int id, int end, double extra, List<Candidate> out) {
        if (words.get(id).length() != 1 || syls.get(id).length != 1 || hidden(id) || rareHidden(id)) return;
        Candidate c = piece(id, end);
        c.score = charPrior(id) + extra;
        out.add(c);
    }

    private void spellOut(List<Candidate> row, String in, Origin origin) {
        if (origin == null || row.isEmpty() || row.get(0).prediction) return;
        int first = firstEnd(row, in);
        Pieces p = origin.pieces;
        if (p == null || p.first != first || !p.code.equals(in)) p = origin.pieces = pieces(in, first);
        if (p == null) return;
        boolean spelled = p.spelled && (t9 || fullParse(in, true, false));
        if (spelled && !t9) alignOpeningCharacters(row, p, origin);
        liftPieces(row, in, origin, spelled);
        // A long input leaves many readings which differ by one homophone.
        // Keep them reachable, but below the pieces which can replace it.
        ArrayList<Candidate> later = new ArrayList<>();
        int openings = 0;
        boolean nineAligned = false;
        if (syllableCount(in) >= 4) {
            int whole = 0, kept = 0;
            for (int i = 0; i < row.size(); i++) {
                Candidate c = row.get(i);
                boolean fixed = c.completion || c.isSymbol() || c.exactTail != null;
                boolean full = !fixed && c.consumed == in.length();
                if (full) whole++;
                // Only the aligned digit model sets nineInput, and it skips
                // every code with a complete spelling.
                if (c.nineInput != null) nineAligned = true;
                // Preserve the decoder's partial readings, including repairs. An
                // initial with the same glyph can consume fewer keys and leave
                // the next syllable unusable. Only defer whole-sentence variants.
                if (kept < 9 || fixed || !full || whole <= 6) {
                    if (kept >= 9 && !fixed && !full && c.text.length() > 1) openings++;
                    row.set(kept++, c);
                } else later.add(c);
            }
            row.subList(kept, row.size()).clear();
            groupOpeningRepair(row, in.length());
        }
        HashSet<String> seen = new HashSet<>();
        // A repaired reading of the whole input (ed -> er) must not hide the
        // same character as the first part of what was actually typed.
        for (Candidate c : row) if (!c.corrected || c.text.length() > 1) seen.add(c.text);
        int limit = row.size() + PIECE_LIMIT;
        int words = take(row, p.words, 0, Math.max(0, PIECE_WORDS - openings), limit, seen, origin);
        int[] at = new int[p.characters.size()];
        if (at.length > 0) {
            at[0] = take(row, p.characters.get(0), 0, p.spelled ? PIECE_CHARS : PIECE_CHARS * 3 / 5, limit, seen, origin);
            if (!p.spelled && at.length > 1)
                at[1] = take(row, p.characters.get(1), 0, PIECE_CHARS * 2 / 5, limit, seen, origin);
        }
        take(row, p.words, words, PIECE_WORDS, limit, seen, origin);
        // xi + an and xian may both fit. Give common characters of each
        // complete reading a turn before filling in rarer homophones of xi.
        if (!t9) for (int k = 1; k < p.fullCuts; k++)
            at[k] = take(row, p.characters.get(k), 0, 24, limit - (at.length - 1 - k) * 24, seen, origin);
        // Every cut keeps some room. The expanded groups hold the full lists.
        for (int k = 0; k < at.length; k++)
            take(row, p.characters.get(k), at[k], Integer.MAX_VALUE,
                    limit - (at.length - 1 - k) * 24, seen, origin);
        // Don't bury all other aligned sentences below up to 240 partial
        // spellings. Leave page one and the relative order of cuts intact.
        // At most four whole alternatives share page two with those cuts.
        boolean alternate = nineAligned && context.isEmpty() && pending.isEmpty();
        int slot = 10;
        for (Candidate c : later) if (seen.add(c.text)) {
            if (alternate && slot < 18 && !c.corrected && c.text.length() == in.length()) {
                row.add(Math.min(slot, row.size()), c);
                slot += 2;
            } else row.add(c);
        }
    }

    // A user who accepts a single character may leave a typo the remaining
    // input cannot repair on its own. Keep the best matching repair close
    // to its opening character without disturbing the first page.
    private static void groupOpeningRepair(List<Candidate> row, int length) {
        for (int i = 9; i < row.size(); i++) {
            Candidate phrase = row.get(i);
            if (!phrase.corrected || phrase.text.length() < 2 || phrase.consumed >= length
                    || phrase.completion || phrase.isSymbol() || phrase.exactTail != null) continue;
            for (int j = 0; j < i; j++) {
                Candidate head = row.get(j);
                if (head.text.length() != 1 || head.corrected || head.isSymbol() || head.completion
                        || head.consumed >= phrase.consumed || !phrase.text.startsWith(head.text)) continue;
                int slot = Math.max(9, j + 1);
                if (slot < i) row.add(slot, row.remove(i));
                return;
            }
        }
    }

    // A beam path for a single initial can hide the same glyph spelled out
    // in the current segmentation. Keep its rank but select the whole syllable.
    // Don't mutate the beam shared by the immediate and reranked queries.
    private static void alignOpeningCharacters(List<Candidate> row, Pieces p, Origin origin) {
        if (p.first <= 1 || p.first >= p.code.length()) return;
        List<Candidate> exact = p.characters.get(0);
        for (int i = 1; i < row.size(); i++) {
            Candidate c = row.get(i);
            if (c.text.length() != 1 || c.consumed <= 0 || c.consumed >= p.first
                    || c.isSymbol() || c.completion || c.corrected || c.exactTail != null
                    || !INITIALS.contains(p.code.substring(0, c.consumed))) continue;
            for (Candidate literal : exact) if (literal.consumed == p.first && literal.text.equals(c.text)) {
                literal.origin = origin;
                literal.alternative = true;
                row.set(i, literal);
                break;
            }
        }
    }

    private static int take(List<Candidate> row, List<Candidate> from, int at, int count, int limit,
                            HashSet<String> seen, Origin origin) {
        for (; at < from.size() && count > 0 && row.size() < limit; at++) {
            Candidate c = from.get(at);
            if (WordPack.suppressedWords.contains(c.text) || !seen.add(c.text)) continue;
            c.origin = origin;
            c.alternative = true;
            row.add(c);
            count--;
        }
        return at;
    }

    /** Fewest syllables that cover the keys. */
    private int syllableCount(String in) {
        int n = in.length();
        int[] best = new int[n + 1];
        for (int i = n - 1; i >= 0; i--) {
            if (in.charAt(i) == '\'') { best[i] = best[i + 1]; continue; }
            best[i] = best[i + 1] + 1;
            for (int j = i + 2; j <= Math.min(n, i + maxSylLen); j++) {
                if (in.charAt(j - 1) == '\'') break;
                String part = in.substring(i, j);
                if (completeSyllable(part)) best[i] = Math.min(best[i], best[j] + 1);
                else if (j == n && (isDigit(part.charAt(0)) ? t9Prefixes : prefixes).contains(part)) best[i] = 1;
            }
        }
        return best[0];
    }

    /** 用字模型找出整句中把握较小的位置，给用户保留按前缀选词的入口。 */
    private void liftPieces(List<Candidate> row, String in, Origin origin, boolean spelled) {
        Candidate top = row.get(0);
        int n = in.length(), count = top.text.length();
        if (sentence == null || count < 4 || top.consumed != n || top.isSymbol() || top.completion || top.continued) return;
        int history = privacy ? 0 : sentence.advance(0, fullContext());
        int weak = 0, unlikely = 0;
        double total = 0;
        for (int i = 0; i < count; i++) {
            String ch = top.text.substring(i, i + 1);
            double lm = sentence.score(history, ch);
            history = sentence.advance(history, ch);
            total += lm;
            if (i > 0 && weak == 0 && lm < -6) weak = i;
            if (i > 0 && unlikely == 0 && lm < -8.5) unlikely = i;
        }
        double mean = total / count;
        int whole = mean >= -3.6 ? 5 : mean >= -4.4 ? 3 : 2;
        // Tap-only extensions and symbols keep the slot they were given.
        java.util.TreeMap<Integer,Candidate> fixed = new java.util.TreeMap<>();
        for (int i = Math.min(9, row.size()) - 1; i >= 0; i--)
            if (row.get(i).completion || row.get(i).isSymbol()) fixed.put(i, row.remove(i));
        int first = 0;
        if (spelled || count == n) {
            // Protect the full and initial readings already in the top five.
            // The rest of the first page can still offer up to four cuts.
            for (int i = 0; i < Math.min(5, row.size()); i++)
                if (row.get(i).consumed == n) first = i + 1;
        } else {
            while (first < Math.min(whole, row.size()) && row.get(first).consumed >= n) first++;
        }
        ArrayList<Candidate> pieces = new ArrayList<>();
        // A cut inside an abbreviated sentence is a guess about its spelling as well.
        Candidate before = spelled ? opening(top, in, weak) : null;
        Candidate second = !spelled || unlikely == weak ? null : opening(top, in, unlikely);
        if (before != null) pieces.add(before);
        for (int i = first; i < Math.min(9, row.size()); i++) {
            Candidate c = row.get(i);
            if (c.consumed < n && !c.completion && !c.isSymbol()) pieces.add(c);
        }
        // One word and one character stay ahead of a longer second guess.
        if (second != null) pieces.add(Math.min(before == null ? 2 : 3, pieces.size()), second);
        int at = first;
        for (Candidate c : pieces) {
            if (at == first + 4) break;   // 首屏仍留有被越过的整句
            int old = -1;
            for (int i = 0; i < row.size() && old < 0; i++) if (row.get(i).text.equals(c.text)) old = i;
            if (old >= 0 && (old < at || row.get(old).consumed != c.consumed)) continue;
            if (old >= 0) c = row.remove(old);
            else { c.origin = origin; c.alternative = true; }
            row.add(at++, c);
        }
        for (java.util.Map.Entry<Integer,Candidate> e : fixed.entrySet()) row.add(Math.min(e.getKey(), row.size()), e.getValue());
    }

    /** 首选整句的前 size 个字，在这里断开后继续选词。 */
    private Candidate opening(Candidate top, String in, int size) {
        if (size < 2 || top.extra != null) return null;
        String reading = pinyinOf(top);
        String[] syllables = reading.split("'");
        if (syllables.length != top.text.length()) return null;
        String surface = top.entered != null ? top.entered : alignLegacyReading(reading, top.text, in);
        String[] entered = surface.split("'");
        int[] ends = entered.length == syllables.length ? WordPack.syllableEnds(in, entered, t9) : null;
        if (ends == null || ends[size - 1] <= 0 || ends[size - 1] >= in.length()) return null;
        String text = top.text.substring(0, size);
        int[] ids = alignedEntries(text, "", syllables, false);
        if (ids == null || WordPack.suppressedWords.contains(text)) return null;
        Candidate c = new Candidate(text, text, ends[size - 1], top.score, ids, top.lmPart, false);
        if (!surface.equals(reading)) c.entered = String.join("'", java.util.Arrays.copyOf(entered, size));
        c.piece = true;
        return c;
    }

    // Interior initials have no edges in the ordinary T9 word lattice.
    // Try one learned split, then restore each character from real readings.
    private boolean mixedAlternatives(String code,List<Candidate> list,Origin origin) {
        if (segments==null || aligned==null || !aligned.supportsPhonetic() || sentence==null
                || privacy || neural==null || alpha<=0 || !preferChat || !offerNext || !pending.isEmpty()
                || code.length()<4 || code.length()>40 || !t9 && isPureInitials(code)
                || repetition(code)) return false;
        String left=fullContext();
        if (left.isEmpty() && !offerStarters || ReviewHistory.sensitive(left)) return false;
        Candidate head=list.isEmpty() ? null : list.get(0);
        if (head!=null && (head.extra!=null || head.classic || head.entered!=null || protectChoice(head)
                || !t9 && head.chatRank && head.omitted==code.length())) return false;
        KeySegments.Split split=segments.split(code,t9,aligned);
        if (split==null || split.kind==1 || split.probability<.25 || split.confidence<-.7) return false;
        boolean interior=split.kind==3;
        boolean complete=t9 ? fullNineSpelling(code) : !mayBeIncomplete(code);
        if (split.kind!=0 && (!smartInput() || !t9 && complete)) return false;
        if (split.kind==0 && head!=null && head.entries.length==1 && head.consumed==code.length()) return false;
        // Leave short, fully spelled words and their last-key corrections
        // to the repeat-aware decoder, even when a final initial is plausible.
        if (!interior && (split.probability<.55 || split.confidence<-.30 || code.length()<=6
                || head!=null && head.text.length()<3))
            return false;
        if (interior && t9 && (code.length()<=6 && split.probability<.85
                || complete && split.probability<.46)) return false;
        // Keep the five cold numeric sentence slots when the digit model
        // supports an initial sequence and the boundary model is unsure.
        if (t9 && !complete && nineOrder!=null && left.isEmpty() && code.length()>=7
                && (split.probability<.78 || split.confidence<-.24)
                && nineOrder.initialsOdds(code)>=0) return false;
        AlignedInitials.Result r=aligned.mixed(left,split,t9);
        if (r==null) return false;
        int history=sentence.advance(0,left);
        ArrayList<Candidate> pool=new ArrayList<>();
        for (int i=0;i<r.text.length;i++) {
            String text=r.text[i];
            if (WordPack.suppressedWords.contains(text) || !ReviewHistory.eligible(text)) continue;
            int[] path=alignedEntries(text,code,null,false,split);
            if (path==null) continue;
            double lm=sentence.score(history,text);
            Candidate c=new Candidate(text,text,code.length(),r.score[i]+(interior ? .35 : .52)*lm,path,lm,false);
            c.omitted=Integer.bitCount(split.abbreviated);
            c.finalInitial=split.kind==2;
            c.origin=origin;
            c.phraseInput=code;
            c.generatedReply=c.chatRank=true;
            pool.add(c);
        }
        if (pool.isEmpty()) return false;
        Collections.sort(pool,BY_CAND);
        Boolean better=interior ? preferAlignedPath(pool,list,code.length(),left) : null;
        boolean strong=split.probability>=.65 && split.confidence>=-.25;
        int pos=interior && strong && !complete ? 1 : interior && complete ? 4 : 2;
        // Digits often have a second, fully spelled interpretation. A
        // strong split may offer more alternatives below the automatic one.
        if (interior && t9 && complete && strong && code.length()>=7
                && head!=null && head.score<-12 && !head.finalInitial) pos=2;
        double score=pool.get(0).score/split.parts.length;
        // A mistyped two-syllable word often looks like one full syllable
        // followed by a run of initials. Never displace that correction.
        if (head!=null && head.corrected && head.entries.length==1 && head.text.length()<=3
                && head.score>=-18) pos=3;
        else if (head==null || !t9 && interior && strong && !complete && !head.chatRank
                && head.score<-8 && score>=-3.1) pos=0;
        if (better!=null && !(head.corrected && head.entries.length==1)) {
            if (better && split.probability>=.4 && !(t9 && complete)) pos=0;
            else if (!better && pos==0) pos=1;
        }
        int limit=interior ? 5 : split.kind==2 ? 3 : 2;
        for (Candidate c:pool) {
            if (pos>=5 || limit--==0) break;
            int old=-1;
            for (int j=0;j<list.size();j++) if (list.get(j).text.equals(c.text)) { old=j; break; }
            if (old>=0) {
                Candidate item=list.get(old);
                if (old<=pos && item.consumed==code.length() && !item.completion || item.extra!=null
                        || item.classic || item.entered!=null || protectChoice(item)) {
                    if (pos==0) pos=1;
                    continue;
                }
                list.remove(old);
            }
            pos=Math.min(list.size(),pos);
            if (!list.isEmpty()) c.score=list.get(Math.max(0,pos-1)).score+(pos==0 ? .01 : -.01);
            list.add(pos++,c);
        }
        return true;
    }

    // Order aligned sentences as sequences of words, together with the leading
    // conversion. Returns whether the best one is more plausible than that
    // conversion, or null if they could not be compared.
    private Boolean preferAlignedPath(ArrayList<Candidate> pool,List<Candidate> list,int size,String left) {
        if (daily==null || !daily.canScorePaths()) return null;
        Candidate head=list.isEmpty() ? null : list.get(0);
        ArrayList<Candidate> group=new ArrayList<>(pool.subList(0,Math.min(pool.size(),6)));
        boolean compare=head!=null && head.consumed==size && !head.completion
                && head.text.length()<=DailyPaths.MAX_LENGTH;
        if (compare) group.add(0,head);
        String context=left.substring(Math.max(0,left.length()-wordContextChars));
        double[] weights=scorePaths(group,group.size(),context,16);
        // Unrelated sentences may exceed the state budget. Keep the best.
        while (weights==null && group.size()>3) {
            group.remove(group.size()-1);
            weights=scorePaths(group,group.size(),context,16);
        }
        if (weights==null) return null;
        List<Candidate> aligned=group.subList(compare ? 1 : 0,group.size());
        Candidate best=null;
        double value=0;
        for (int i=0;i<aligned.size();i++) {
            Candidate c=aligned.get(i);
            double weight=weights[i+(compare ? 1 : 0)];
            c.score+=weight-.2*c.lmPart;
            if (best==null || c.score>best.score) {
                best=c;
                value=weight+4*c.text.length();
            }
        }
        pool.clear();
        pool.addAll(aligned);
        Collections.sort(pool,BY_CAND);
        return compare ? value>weights[0]+4*head.text.length() : null;
    }

    /**
     * Use one segmentation, only after it has survived ordinary ranking.
     * Full syllables and the final initial get different embeddings. A model
     * disagreement earns one alternative, never a silent change to Space.
     */
    private void phoneticAlternative(String code,List<Candidate> list,Origin origin) {
        if (aligned==null || !aligned.supportsPhonetic() || sentence==null || privacy || !preferChat
                || !offerNext || !pending.isEmpty() || code.length()<4 || code.length()>40
                || neural==null || alpha<=0 || code.indexOf('\'')>=0) return;
        if (t9) {
            for (int i=0;i<code.length();i++) if (code.charAt(i)<'2' || code.charAt(i)>'9') return;
        }
        String left=fullContext();
        if (left.isEmpty() && !offerStarters) return;
        Candidate head=list.isEmpty() ? null : list.get(0);
        if (head!=null && (head.corrected || head.classic || head.extra!=null || protectChoice(head)
                || head.completion || head.isSymbol() || head.text.length()<3 || head.text.length()>9
                || head.score>-8 || repetition(head.text))) return;
        boolean onsets=head==null || head.consumed!=code.length() || head.text.length()==code.length();
        boolean tail=false;
        String[] reading=null;
        AlignedInitials.Result result;
        if (onsets) {
            if (!t9 || !smartInput() || code.length()>9) return;
            // Do not fill an empty frame with a mixed-input guess ahead
            // of the dedicated, calibrated digit-only encoder.
            if (head==null && nineInitials!=null && left.isEmpty() && !fullNineSpelling(code)
                    && (code.length()<=6 || nineOrder==null || nineOrder.initialsOdds(code)>=0)) return;
            result=aligned.predict(left,code,Collections.<String>emptyList());
        } else {
            if (code.length()<6 || head.entries.length<2) return;
            reading=pinyinOf(head).split("'");
            if (reading.length!=head.text.length()) return;
            StringBuilder input=new StringBuilder();
            for (String s:reading) input.append(t9 ? toT9(s) : s);
            if (!code.contentEquals(input)) {
                int last=reading[reading.length-1].length();
                if (!smartInput() || last<2 || code.length()!=input.length()-last+1
                        || input.indexOf(code)!=0) return;
                tail=true;
            }
            result=aligned.spell(left,reading,t9,tail,Collections.singletonList(head.text));
        }
        if (result==null) return;
        int history=sentence.advance(0,left);
        String best=null;
        double winner=Double.NEGATIVE_INFINITY, base=Double.NEGATIVE_INFINITY;
        for (int j=0;j<result.text.length;j++) {
            String text=result.text[j];
            double merit=result.score[j]+(onsets ? .4 : .55)*sentence.score(history,text);
            if (head!=null && head.text.equals(text)) base=Math.max(base,merit);
            if (merit>winner) { winner=merit; best=text; }
        }
        if (best==null || winner<=base || WordPack.suppressedWords.contains(best)
                || !ReviewHistory.eligible(best) || repetition(best)) return;
        // Many digit strings have hundreds of possible initial sequences.
        // Back off if neither the encoder nor the character model supports it.
        if (onsets && winner < -2.04*best.length()) return;
        int at=Math.min(list.size(),onsets || winner-base<2 ? 2 : 1);
        for (int i=0;i<list.size();i++) {
            Candidate old=list.get(i);
            if (!old.text.equals(best)) continue;
            if (i<=at || old.classic || old.extra!=null || old.completion || old.corrected
                    || old.consumed!=code.length() || protectChoice(old)) return;
            old.chatRank=true;
            list.add(at,list.remove(i));
            return;
        }
        int[] path=alignedEntries(best,code,reading,tail);
        if (path==null) return;
        double score=at>0 ? list.get(at-1).score-.02 : winner;
        Candidate c=new Candidate(best,best,code.length(),score,path,sentence.score(history,best),false);
        c.finalInitial=tail;
        c.omitted=tail ? 1 : onsets ? code.length() : 0;
        c.origin=origin;
        c.generatedReply=c.chatRank=true;
        list.add(at,c);
    }

    private boolean protectChoice(Candidate c) {
        if (c.entered!=null || c.rare || hasLiveCounts && user.knows(c.text)
                || personal.terms.byWord(c.text)!=null || queryPack.byWord(c.text)!=null) return true;
        for (int id:c.entries) if (userOnly.get(id)) return true;
        return false;
    }

    private static boolean repetition(String text) {
        if (text.length()<3) return false;
        for (int i=1;i<text.length();i++) if (text.charAt(i)!=text.charAt(0)) return false;
        return true;
    }

    private boolean preferReply(SpokenModel.Match m,String code,Candidate head,boolean opening) {
        if (head==null || head.text.equals(m.text)) return true;
        if (protectChoice(head) || repetition(head.text) || head.score>-9 && !head.corrected) return false;
        boolean pure=m.omitted==m.text.length();
        if (head.classic && !(pure && m.casual && !t9 && m.confidence>=60
                && head.score<-16 && m.text.length()>=4)) return false;
        if (t9 && (head.finalInitial || head.extra!=null && head.consumed==code.length())) return false;
        if (m.whole) return m.text.length()>2 && (m.authored || m.strength>=23);
        if (!opening || m.text.length()<3) return false;
        if (head.consumed==code.length() && !head.corrected && (head.entries.length==1
                || pinyinOf(head).replace("'","").length()==code.length())) return false;
        if (pure) {
            if (t9) return code.length()>=5 && m.confidence>=100 && m.strength>=14;
            if (!mayBeIncomplete(code)) return false;
            if (code.length()==3) return m.confidence>=110 && m.strength>=(m.authored ? 14 : 16);
            return m.confidence>=60 && (m.casual || m.strength>=14 || m.authored && m.confidence>=128);
        }
        if (t9 && code.length()<7) return false;
        // The specialist has already compared homophones for this stem.
        // Whole-phrase frequency alone cannot decide between 你好吗 and 你好美.
        if (m.tail && head.finalInitial && head.consumed==code.length()
                && head.text.length()==m.text.length()
                && head.text.regionMatches(0,m.text,0,m.text.length()-1)) return false;
        return m.tail ? m.strength>=18 : m.strength>=17 && m.omitted>1;
    }

    // Keep the neural beam intact. A reply has an exact syllable path, so it
    // can be offered even if every component was pruned by the character beam.
    private void spokenReplies(List<Candidate> out,String code,Origin origin) {
        if (spoken==null || privacy || !preferChat || code.length()<(t9 ? 3 : 2) || !pending.isEmpty()) return;
        boolean opening=PredictionModel.atStart(fullContext());
        if (opening && !offerStarters) return;
        // A complete spelling, including an explicit correction like shenmo,
        // must never be reinterpreted as several abbreviated syllables.
        if (code.equals("zh") || code.equals("ch") || code.equals("sh")) return;
        boolean abbreviated=smartInput() && (t9 || mayBeIncomplete(code))
                && !insideShortReading(code,opening);
        List<SpokenModel.Match> matches=spoken.typed(code,t9,abbreviated);
        if (matches==null) return;
        int next=0;
        for (SpokenModel.Match m:matches) {
            if (WordPack.suppressedWords.contains(m.text)) continue;
            boolean pure=m.omitted==m.text.length();
            if (next>0 && !m.authored && (t9 || m.confidence<70)) continue;
            if (t9 && !m.whole && !m.authored && (pure ? m.confidence<32 : code.length()<6)) continue;
            Candidate head=out.isEmpty() ? null : out.get(0);
            boolean lead=preferReply(m,code,head,opening);
            int target=Math.max(next,lead ? 0 : m.text.length()==2 && !m.whole ? 3
                    : pure && (t9 || m.confidence<20) ? 2 : 1);
            if (target>=4) break;
            int existing=-1;
            for (int i=0;i<out.size();i++) if (out.get(i).text.equals(m.text)) { existing=i; break; }
            Candidate c=existing<0 ? null : out.get(existing);
            if (c!=null && !c.completion && !c.corrected && c.consumed==code.length()) {
                if (existing>target && c.entered==null && !c.classic) {
                    c.chatRank=true;
                    out.remove(existing);
                    out.add(target,c);
                }
            } else {
                if (c!=null && (c.extra!=null || c.entered!=null || c.classic)) continue;
                if (existing>=0) out.remove(existing);
                int at=Math.min(out.size(),target);
                double score=out.isEmpty() ? -12.0 : out.get(Math.max(0,at-1)).score+(at==0 ? .01 : -.01);
                c=new Candidate(m.text,m.text,code.length(),score,m.ids,score,false);
                c.omitted=m.omitted;
                c.finalInitial=m.tail;
                c.origin=origin;
                c.generatedReply=c.chatRank=true;
                out.add(at,c);
            }
            next=target+1;
        }
    }

    /**
     * Recover a whole reply even when the word beam only has shorter mixed
     * readings. A digit constrains exactly one character, including the last.
     * The digit encoder sees only the keys. For long, confident initials
     * the local sentence scorer can use context to order the alternatives.
     */
    private boolean nineSentences(List<Candidate> out,String code,Origin origin) {
        int n=code.length();
        if (nineInitials==null || sentence==null || !smartInput() || !preferChat || !offerNext
                || !offerStarters || n<3 || n>AlignedInitials.MAX || !pending.isEmpty()
                || repetition(code)) return false;
        boolean contextual=!context.isEmpty();
        // The digit model has not seen the text. The word model has.
        boolean words=daily!=null && daily.canScorePaths();
        if (contextual && (n<=(words ? 2 : 9) || nineOrder==null || ReviewHistory.sensitive(context))) return false;
        for (int i=0;i<n;i++) if (code.charAt(i)<'2' || code.charAt(i)>'9') return false;
        if (fullNineSpelling(code)) return false;
        // Tap-only insertions must never change the automatic choice. Count
        // the first five regular readings, independently of their UI slots.
        int readings=0;
        for (Candidate c:out) {
            if (c.completion || c.isSymbol()) continue;
            if (c.corrected || protectChoice(c) || readings==0 && c.extra!=null && !c.classic) return false;
            if (++readings==5) break;
        }
        Candidate head=out.isEmpty() ? null : out.get(0);
        // A valid mix may have no all-full parse (e.g. jt+wanshang+yq+chifanma).
        // Protect it before running either network. If the optional transition
        // table is missing, only fill an empty list or rerank same-length text.
        boolean mixed=head!=null && head.text.length()<n;
        boolean dense=mixed && (head.finalInitial || head.text.length()*2<=n);
        double odds=nineOrder==null ? Double.NEGATIVE_INFINITY : nineOrder.initialsOdds(code);
        // Negative odds favor a regular spelling. In particular, don't
        // displace already resolved idioms or unfinished mixed readings.
        if (contextual && odds<2.25 || mixed && odds<0) return false;
        boolean fluent=mixed && explicitNineMix(head,code);
        boolean cold=!contextual && nineOrder!=null && nineOrder.hasUsage() && (!fluent || odds>=.5);
        if (dense && odds<1.25 && (!cold || n<4 || odds<.5 || fluent)) return false;
        if (head==null && n>6 && nineOrder!=null && odds<0) return false;
        AlignedInitials.Result r=nineInitials.predict("",code,Collections.<String>emptyList());
        if (r==null) return false;
        int history=sentence.advance(0,context);
        ArrayList<Candidate> pool=new ArrayList<>();
        for (int i=0;i<r.text.length;i++) {
            String text=r.text[i];
            if (ReviewHistory.sensitive(text) || WordPack.suppressedWords.contains(text)) continue;
            int[] path=alignedEntries(text,code,null,false);
            if (path==null) continue;
            double lm=sentence.score(history,text);
            Candidate c=new Candidate(text,text,n,r.score[i]+(n<=6 ? .15 : .35)*lm,path,lm,false);
            c.nineInput=code;
            c.omitted=n;
            c.chatRank=c.generatedReply=true;
            c.origin=origin;
            pool.add(c);
        }
        if (pool.isEmpty()) return false;
        Collections.sort(pool,BY_CAND);
        double evidence=pool.get(0).score;
        boolean likely=false;
        if (contextual && words) {
            likely=Boolean.TRUE.equals(preferAlignedPath(pool,out,n,context));
        } else if (n<=6) {
            if (nineOrder!=null) {
                nineOrder.apply(code,r.text,pool);
                if (cold) {
                    Candidate first=pool.get(0);
                    boolean supported=false;
                    for (int i=0;i<pool.size();i++) {
                        Candidate c=pool.get(i);
                        double usage=nineOrder.support(c.text);
                        supported|=usage>0;
                        c.score+=.72*Math.max(0,usage-1.75)+(i==0 ? 1.35 : i<4 ? .6 : 0);
                    }
                    if (supported) {
                        Collections.sort(pool,BY_CAND);
                        // Don't change an attested first reading for a near
                        // tie between two common variants of the same reply.
                        double oldUse=nineOrder.support(first.text);
                        if (pool.get(0)!=first && oldUse>0 && nineOrder.support(pool.get(0).text)<oldUse+1) {
                            pool.remove(first);
                            pool.add(0,first);
                        }
                    }
                }
            }
        } else if (!contextual && daily!=null && !out.isEmpty() && n<=DailyPaths.MAX_LENGTH && pool.size()>=2) {
            // Never run a second network on an otherwise empty first frame.
            // Share prefixes across at most eight long hypotheses.
            int k=Math.min(pool.size(),Math.min(8,(DailyPaths.MAX_STATES-1)/(n-1)));
            double[] weights=scorePaths(pool,k,"",32);
            if (weights!=null) {
                for (int j=0;j<k;j++) {
                    Candidate c=pool.get(j);
                    c.score+=.8*weights[j]-.35*c.lmPart;
                }
                Collections.sort(pool.subList(0,k),BY_CAND);
            }
        }
        // Keep fluent mixed and unfinished readings first. A short reply
        // may precede a low-priority homophone when both the digit pattern
        // and the language model support it.
        double support=cold ? nineOrder.support(pool.get(0).text) : 0;
        boolean attested=support>=3 && odds>=1.25 && (n>=4 || support>=5);
        boolean preferred=attested && support>=4 && head!=null && !head.classic && !head.chatRank
                && support>=nineOrder.support(head.text)+1.5 && !fluent;
        // A very common exact abbreviation can collide with a short
        // conversational reply. Keep the dictionary leader, but leave
        // the next slot open for the competing reply.
        boolean frequent=preferred && n<=4 && head.omitted==n && head.entries.length==1
                && frequency(head.text)>=8192;
        // Two full syllables can occur by chance inside a long sequence
        // of initials. Only displace an assembled reading when the digit
        // likelihood and the aligned sentence are both strong. Dense or
        // unfinished readings need a wider margin.
        boolean aligned=cold && mixed && n>=7 && head.entries.length>1 && !head.chatRank
                && !head.classic && head.score<-14 && odds>=.6 && evidence>=-1.5*n
                && (odds>=1.5 || head.text.length()*2>n && (!head.finalInitial || head.score<-21));
        boolean confident=cold && (n>=5 && odds>=.6 || attested) && evidence>=-(n<=6 ? 1.8 : 2.9)*n
                && head!=null && !head.chatRank && !head.classic && !fluent
                && (!dense || odds>=1.75 || !head.finalInitial && n>=7);
        boolean uncertain=mixed && (odds<1.25 || dense && odds<2.25) && !confident;
        boolean lead=head==null || confident || preferred || aligned || likely && !uncertain || !contextual && !uncertain && head.score<=-9
                && evidence>=-((n<=6 ? 1.75 : 2.85)+.3*ninePreference)*n;
        if (lead && head!=null && (head.classic || head.finalInitial && !(preferred || aligned || confident && attested))) {
            lead=odds>=1.5 && !head.chatRank && (head.classic && evidence>=-1.2*n
                    || head.score<=-18 && pool.get(0).lmPart/n>=1+sentence.score(0,head.text)/head.text.length());
        }
        // Keep curated and exact dictionary choices on page one. When
        // the digits are ambiguous, also preserve fluent mixed readings
        // that match multiple full syllables, including unfinished tails.
        Candidate[] reserved=new Candidate[Math.min(5,out.size())];
        for (int i=0;i<reserved.length;i++) {
            Candidate item=out.get(i);
            boolean common=cold && i>0 && i<=2 && item.omitted==n && nineOrder.support(item.text)>=4;
            if (i==1 && frequent && !item.classic) continue;
            if (cold && (i==0 && !frequent && (preferred || aligned) || i>0 && !item.chatRank && !common
                    && !(item.omitted==n && item.entries.length==1
                    && (frequency(item.text)>=256 || i<=2 && n<=4 && frequency(item.text)>=40)))) continue;
            if (!item.completion && !item.isSymbol() && item.consumed==n
                    && (common || item.chatRank || item.omitted==n && item.entries.length==1
                    || i==0 && n<=4 && item.omitted==n && item.score>=-16
                    || mixed && (odds<2.25 || item.finalInitial)
                    && (i==0 ? fluent : explicitNineMix(item,code)))) reserved[i]=item;
        }
        if (reserved.length>0 && reserved[0]!=null) lead=false;
        int at=lead ? 0 : uncertain ? (cold ? 1 : 4) : 1;
        // Keep space for the original spelling and for curated replies. Do
        // not compare raw word-beam scores with digit-conditioned log odds.
        int slots=out.isEmpty() ? 5 : uncertain ? (cold ? 2 : 1) : n<5 && !cold ? 3 : 4;
        for (Candidate c:pool) {
            if (slots==0 || at>=5) break;
            int old=-1;
            for (int j=0;j<out.size();j++) if (out.get(j).text.equals(c.text)) { old=j; break; }
            if (old>=0) {
                Candidate existing=out.get(old);
                if (!existing.completion && (old<=at || existing.classic || existing.corrected
                        || existing.extra!=null || protectChoice(existing))) {
                    if (at==0) at=1;
                    continue;
                }
                // Earlier insertions shift indices. Track the original
                // reservation by identity when upgrading a duplicate.
                for (int j=0;j<reserved.length;j++) if (reserved[j]==existing) reserved[j]=c;
                out.remove(old);
            }
            at=Math.min(out.size(),at);
            if (!out.isEmpty()) c.score=at==0 ? out.get(0).score+.01 : out.get(at-1).score-.01;
            out.add(at,c);
            slots--;
            at++;
            if (at==1 || n<5 && !cold && at==3) at++;
        }
        for (int i=0;i<reserved.length;i++) if (reserved[i]!=null) {
            int position=out.indexOf(reserved[i]);
            if (position>i) out.add(i,out.remove(position));
        }
        // Keep more of the computed beam available after the leading choices.
        // Prefix cuts are interleaved later and retain their own slots.
        if (cold && !uncertain && odds>=1.25 && (!fluent || odds>=2.25)) {
            int tail=Math.min(out.size(),5);
            extra: for (Candidate c:pool) {
                if (tail>=9 || tail>=maxCandidates) break;
                for (Candidate existing:out) if (existing.text.equals(c.text)) continue extra;
                if (tail>0) c.score=out.get(tail-1).score-.01;
                out.add(tail++,c);
            }
        }
        // Word combinations are inserted after merging dialogue choices
        // so an earlier, displaced suggestion can still be recovered.
        return cold && !fluent && odds>=.5 && n<=8 && daily!=null;
    }

    // A frequent combination may have fallen out of the character beam
    // altogether. Give one verified alternative space after the leaders.
    // Never dislodge a protected reading or a frequent reply to do so.
    private void nineOpenings(List<Candidate> out,String code,Origin origin) {
        int n=code.length(), at=Math.min(out.size(),4);
        if (out.size()>4) {
            Candidate fifth=out.get(4);
            if (attested(fifth,code) || fifth.corrected || fifth.extra!=null
                    || fifth.chatRank && fifth.nineInput==null
                    || nineOrder.support(fifth.text)>=3.5) at++;
        }
        if (at>=maxCandidates) return;
        for (String text:nineOrder.openings(code,daily)) {
            if (ReviewHistory.sensitive(text) || WordPack.suppressedWords.contains(text)) continue;
            int old=-1;
            for (int i=0;i<out.size();i++) if (out.get(i).text.equals(text)) { old=i; break; }
            if (old>=0 && (old<=at || out.get(old).extra!=null || protectChoice(out.get(old)))) continue;
            int[] path=alignedEntries(text,code,null,false);
            if (path==null) continue;
            if (old>=0) out.remove(old);
            double score=at==0 ? 0 : out.get(at-1).score-.01;
            Candidate c=new Candidate(text,text,n,score,path,sentence.score(0,text),false);
            c.nineInput=code;
            c.omitted=n;
            c.chatRank=c.generatedReply=true;
            c.origin=origin;
            out.add(at,c);
            break;
        }
    }

    // Reuse the candidate's specific reading, not just the length of its
    // text. An explicit syllable needs multiple keys. Do not count "a" etc.
    private boolean explicitNineMix(Candidate c,String code) {
        int n=c.text.length();
        if (n<3 || n+2>code.length() || c.consumed!=code.length()) return false;
        if (sentence.score(0,c.text)<-5.*n) return false;
        String[] syllables=pinyinOf(c).split("'");
        if (syllables.length!=n) return false;
        // Match the actual segmentation used when selecting a sentence.
        // A zero-initial syllable can be abbreviated to its first vowel.
        int[] ends=WordPack.syllableEnds(code,syllables,true);
        if (ends==null) return false;
        int full=0;
        for (int i=0;i<n;i++) {
            int typed=ends[i]-(i==0 ? 0 : ends[i-1]);
            if (typed>1 && typed==syllables[i].length()) full++;
        }
        return full>=2 && full>=n/2;
    }

    // Short, fully aligned phrases share a table with desktop and iOS. Use
    // the same pass after synchronous ranking and after the deferred rerank.
    // Inside a clause a short numeric syllable is a poor reason to append
    // an unrelated standalone reply. A matching context prefix still counts.
    private boolean insideShortReading(String code,boolean opening) {
        return !opening && t9 && code.length()<=3 && hasExactNineReading(code);
    }

    private void dialogueChoices(List<Candidate> out,String code,Origin origin,boolean reranked) {
        if (phrases==null && fields==null || privacy || !preferChat || !pending.isEmpty() || code.length()<2
                || code.length()>72 || repetition(code)
                || code.equals("zh") || code.equals("ch") || code.equals("sh")) return;
        String left=fullContext();
        boolean opening=PredictionModel.atStart(left);
        if (opening && !offerStarters || code.length()==2 && !opening && (t9 || !offerNext)
                || ReviewHistory.sensitive(left)) return;
        boolean abbreviate=smartInput() && (t9 || mayBeIncomplete(code));
        String context=offerNext && !opening ? left : "";
        List<DialogueModel.Match> choices=phrases==null ? Collections.emptyList()
                : phrases.lookup(code,t9,abbreviate,context);
        int next=0;
        for (DialogueModel.Match m:choices) {
            if (blockedPhrase(m)) continue;
            boolean full=m.omitted==0, tail=m.skip>0, edited=m.kind>=3;
            if (!tail && !full && insideShortReading(code,opening)) continue;
            boolean brief=!tail && (code.length()==2 || !full && m.text.length()==2);
            // A two-key reply shares its spelling with everyday words,
            // initials and symbols. Keep the top three and any personal terms.
            if (brief && (!opening || !abbreviate || m.frequency<70
                    || m.confidence<(t9 ? 15 : 8))) continue;
            if (!full && !tail && !edited && (t9 ? m.pure && m.confidence<16 && code.length()>3
                    || !m.pure && code.length()<7 : m.pure && m.confidence<6)) continue;
            if (!tail && !full && !edited && m.frequency<40 && m.confidence<65) continue;
            if (tail && m.ending<20 && !edited && m.frequency<56) continue;
            if (t9 && !full && !tail && code.length()==3 && m.confidence<32
                    && m.kind<4 && m.frequency<76) continue;
            Candidate head=out.isEmpty() ? null : out.get(0);
            boolean lead=head==null || head.text.equals(m.text);
            if (!lead && !head.classic && !head.corrected && !head.completion && head.extra==null
                    && !protectChoice(head) && !repetition(head.text) && head.score<-9
                    && (!head.chatRank || edited && code.length()>=4 && m.confidence>=160 && !t9)) {
                boolean compact=head.consumed==code.length() && (head.entries.length==1
                        || pinyinOf(head).replace("'","").length()==code.length());
                // A full numeric reading may also be a strong final onset
                // (e.g. sh/qi). Keep that disambiguation in the main ranker.
                if (full) lead=(!t9 || !head.finalInitial) && m.text.length()>=3
                        && (edited || m.frequency>=70 || tail && m.ending>=100);
                else if (!t9 && !compact && !head.finalInitial && (opening || tail)) {
                    if (m.pure) lead=code.length()>=4 && m.confidence>=120 && (edited || m.frequency>=65);
                    else lead=m.text.length()>=3 && (edited || m.frequency>=58 || tail && m.ending>=120);
                }
            }
            int target=Math.max(next,lead ? 0 : full || tail ? 1 : t9 || m.pure && m.confidence<50 ? 3 : 2);
            if (brief) target=Math.max(code.length()!=2 || t9 && hasExactNineReading(code) ? 4 : 3,target);
            if (target>=5) break;
            // Never push an already confirmed dictionary entry or an
            // existing conversational shortcut off page one to add a guess.
            if ((t9 || brief) && out.size()>=5) {
                Candidate last=out.get(4);
                if (t9 && exactNineCharacter(last,code)) continue;
                if ((m.pure || brief) && (last.extra!=null || last.entered!=null || protectChoice(last)
                        || last.chatRank && last.nineInput==null && !last.completion
                        && last.phraseInput==null && !last.text.equals(m.text))) continue;
                // Two keys leave very little evidence. For a crowded code,
                // only replace a general word with comparable support.
                if (brief && !last.completion && !last.corrected && last.consumed==code.length()) {
                    double votes=Math.pow(2.,m.frequency/12.)-1;
                    if (frequency(m.text)+votes*(1.5+m.confidence/64.)<frequency(last.text)) continue;
                }
            }
            next=Math.max(next,placePhrase(out,m,code,origin,reranked,target));
        }
        if (reranked && !t9 && abbreviate && !choices.isEmpty()
                && (opening || offerNext && followsHan(left)))
            preferCommonReply(out,choices.get(0),code,opening);
        if (phrases!=null && offerCompletions && !out.isEmpty()) dialogueCompletion(out,code,abbreviate,origin,reranked);
        if (fields==null || code.length()<3 && context.isEmpty()) return;
        // The field adapter may contribute one aligned conversion. Never
        // displace a personalized result or the last exact numeric character.
        for (DialogueModel.Match m:fields.lookup(code,t9,abbreviate,context)) {
            if (blockedPhrase(m)) continue;
            int slot=m.fieldSlot(t9,code.length(),context.length());
            if (slot<0 || m.skip==0 && m.omitted>0 && insideShortReading(code,opening)) continue;
            if (!out.isEmpty() && m.skip==0 && m.text.length()>=(t9 ? 5 : 4)) {
                Candidate head=out.get(0);
                // A long, distinctive alphabetic shortcut may outrank a
                // guessed string of initials, never a whole spelled word.
                boolean strong=m.omitted==0 ? !t9 || code.length()>=13
                        : !t9 && opening && head.omitted>0 && m.text.length()>=5
                        && m.confidence>=(m.pure ? 150 : 96);
                boolean assembly=!head.chatRank || m.omitted>0 && head.score<-11
                        && !head.generatedReply && head.phraseInput==null;
                if (strong && assembly && !head.classic && !head.finalInitial
                        && !head.corrected && !head.completion && !protectChoice(head)
                        && head.entries.length>1 && frequency(head.text)==0) slot=0;
            }
            slot=reservePersonal(out,slot,m.text);
            if (slot>=5 || t9 && out.size()>=5 && exactNineCharacter(out.get(4),code)) continue;
            Candidate fifth=out.size()<5 ? null : out.get(4);
            if (placePhrase(out,m,code,origin,reranked,slot)==0) continue;
            if (fifth!=null && out.size()>5 && out.get(5)==fifth && attested(fifth,code)) {
                // Keep confirmed readings on the first row. Prefer moving
                // an unsupported assembly to the next row. In an all-word
                // tie the new field suggestion itself is the sixth choice.
                int drop=4;
                while (drop>slot && attested(out.get(drop),code)) drop--;
                out.add(5,out.remove(drop));
            }
            break;
        }
    }

    private boolean attested(Candidate c,String code) {
        return c.classic || protectChoice(c) || c.consumed==code.length() && !c.corrected
                && (frequency(c.text)>0 || !c.completion
                && (c.chatRank && c.omitted==0 || c.entries.length==1));
    }

    private static boolean blockedPhrase(DialogueModel.Match m) {
        return WordPack.suppressedWords.contains(m.phrase) || WordPack.suppressedWords.contains(m.text);
    }

    private int reservePersonal(List<Candidate> out,int slot,String text) {
        for (int i=slot;i<Math.min(5,out.size());i++) {
            Candidate c=out.get(i);
            if (c.text.equals(text)) break;
            if (c.classic || protectChoice(c)) slot=i+1;
        }
        return slot;
    }

    private int placePhrase(List<Candidate> out,DialogueModel.Match m,String code,Origin origin,
                            boolean reranked,int target) {
        int existing=-1;
        for (int i=0;i<out.size();i++) if (out.get(i).text.equals(m.text)) { existing=i; break; }
        Candidate c=existing<0 ? null : out.get(existing);
        if (c!=null && !c.completion && !c.corrected && c.consumed==code.length()) {
            if (existing<=target) {
                return existing+1;
            }
            // Promotion keeps an existing official or personal entry's
            // reading. Never replace it with a generated decomposition.
            if (c.entered==null && !c.classic && !c.rare) {
                out.remove(existing);
                if (t9 && !reranked) c=copyPath(c);
                out.add(target,c);
                c.chatRank=true;
                c.phraseInput=code;
            }
        } else {
            if (c!=null && (c.extra!=null || c.entered!=null || c.classic || protectChoice(c))) return 0;
            int[] path=alignedEntries(m.text,code,m.reading(),false);
            if (path==null) return 0;
            if (existing>=0) out.remove(existing);
            int at=Math.min(out.size(),target);
            double score=out.isEmpty() ? -12 : out.get(Math.max(0,at-1)).score+(at==0 ? .01 : -.01);
            c=new Candidate(m.text,m.text,code.length(),score,path,score,false);
            c.omitted=m.omitted;
            c.phraseInput=code;
            c.origin=origin;
            c.generatedReply=c.chatRank=true;
            out.add(at,c);
        }
        return target+1;
    }

    private static boolean followsHan(String left) {
        int n=left.length();
        return n>=2 && left.charAt(n-1)>='一' && left.charAt(n-1)<='鿿'
                && left.charAt(n-2)>='一' && left.charAt(n-2)<='鿿';
    }

    // Break ties only among visible, fully aligned readings. Inside a
    // clause, an unrelated standalone reply is very often the wrong answer.
    private void preferCommonReply(List<Candidate> out,DialogueModel.Match m,String code,boolean opening) {
        int n=code.length();
        if (!m.pure || m.kind>=4 || n>6 || m.confidence<50 || m.frequency<50 || out.size()<2) return;
        Candidate head=out.get(0);
        if (head.text.equals(m.text) || head.consumed!=n || head.corrected || head.completion
                || head.finalInitial || head.classic || head.extra!=null || head.isSymbol()
                || protectChoice(head) || repetition(head.text)) return;
        long count=frequency(head.text);
        boolean assembled=head.entries.length>1 && head.text.length()==n && count==0;
        if (opening) {
            if (n<3 || m.skip!=0) return;
            boolean dominant=n>=4 && m.frequency>=80 && m.confidence>=160 && head.score<-12
                    && head.text.length()>=3 && count<=256;
            if (!assembled && !dominant) return;
        } else {
            // Either a long committed prefix or agreement on the start of
            // the same everyday expression is required. Do not override a
            // compact pinyin interpretation or an unrelated dictionary word.
            if (head.omitted!=n || head.text.length()!=n) return;
            boolean tail=m.skip>=3 && m.ending>=150;
            boolean shared=m.skip==0 && n>=4 && m.kind==3 && m.frequency>=60 && m.confidence>=112
                    && assembled && head.text.regionMatches(0,m.text,0,2);
            if (!tail && !shared) return;
        }
        for (int i=1;i<Math.min(out.size(),5);i++) {
            Candidate c=out.get(i);
            if (c.text.equals(m.text) && c.consumed==n && !c.corrected && !c.completion && !c.classic
                    && c.extra==null && c.entered==null && !c.rare) {
                out.remove(i);
                out.add(0,c);
                c.chatRank=true;
                c.phraseInput=code;
                return;
            }
        }
    }

    private void dialogueCompletion(List<Candidate> out,String code,boolean abbreviate,Origin origin,boolean reranked) {
        Candidate head=out.get(0);
        if (head.consumed!=code.length() || head.completion || head.corrected || head.classic
                || head.extra!=null || head.entered!=null || head.rare || head.isSymbol()
                || WordPack.suppressedWords.contains(head.text)) return;
        DialogueModel.Match m=phrases.completion(head.text,code,t9,abbreviate);
        String text;
        int[] path;
        if (m!=null) {
            if (WordPack.suppressedWords.contains(m.text)) return;
            text=m.text;
            path=alignedEntries(text,code,m.reading(),false);
        } else {
            // A generated suffix may extend a completely spelled result,
            // or four or more letter initials, one verified per character.
            // Full spellings are independent of the incomplete-input switch.
            if (!reranked || continuations==null || !offerNext || neural==null || alpha<=0
                    || head.text.length()<3 || head.text.length()>8 || head.entries.length==0
                    || protectChoice(head)) return;
            boolean shortForm=!t9 && abbreviate && code.length()>=4 && code.length()==head.text.length()
                    && isPureInitials(code) && head.omitted==code.length();
            if (shortForm) {
                String[] parts=pinyinOf(head).split("'");
                if (parts.length!=code.length()) return;
                for (int i=0;i<parts.length;i++)
                    if (parts[i].isEmpty() || parts[i].charAt(0)!=code.charAt(i)) return;
            } else {
                if (code.length()<6) return;
                String spelling=pinyinOf(head).replace("'","");
                if (!(t9 ? toT9(spelling) : spelling).equals(code)) return;
            }
            // Low-confidence clause boundaries, e.g. after an already
            // committed verb, can produce nonsensical glued-on replies.
            // A continuation within a clause needs explicit phrase evidence.
            if (!PredictionModel.atStart(fullContext())) return;
            ContinuationModel.Result next=continuations.next(head.text);
            if (next==null || next.mass[0]<(shortForm ? .24 : .13)) return;
            String tail=next.text[0];
            text=head.text+tail;
            if (!ReviewHistory.eligible(text) || WordPack.suppressedWords.contains(text)
                    || WordPack.suppressedWords.contains(tail)) return;
            String[] reading=inferReading(tail).split("[ /]");
            if (reading.length!=tail.length()) return;
            int[] suffix=alignedEntries(tail,"",reading,false);
            if (suffix==null) return;
            path=java.util.Arrays.copyOf(head.entries,head.entries.length+suffix.length);
            System.arraycopy(suffix,0,path,head.entries.length,suffix.length);
        }
        if (path==null) return;
        if (t9 && out.size()>=5 && exactNineCharacter(out.get(4),code)) return;
        int at=Math.min(4,out.size());
        for (int i=0;i<out.size();i++) {
            Candidate old=out.get(i);
            if (!old.text.equals(text)) continue;
            if (i<=at || !old.completion) return;
            out.remove(i);
            out.add(at,old);
            return;
        }
        double score=out.get(at-1).score-.01;
        Candidate c=new Candidate(text,text,code.length(),score,path,score,false);
        c.phraseInput=code;
        c.origin=origin;
        c.completion=c.chatRank=c.generatedReply=true;
        out.add(at,c);
    }

    private void dialogueNext(List<Candidate> out) {
        if (phrases==null || privacy || !preferChat || !offerNext) return;
        // Reserve one slot for a multi-token continuation. Short prefixes
        // have many plausible next words; keep the general model's ranking.
        String left=fullContext();
        if (ReviewHistory.sensitive(left)) return;
        for (DialogueModel.Match m:phrases.lookup("",false,false,left)) {
            if (m.skip==2 && left.length()>2 || m.skip<4 && left.length()>m.skip+2) continue;
            if (!m.recentTail && m.ending<(m.text.length()==1 ? 145 : 44) || WordPack.suppressedWords.contains(m.phrase)
                    || WordPack.suppressedWords.contains(m.text)) continue;
            if (m.skip==2 && m.kind<3 && m.ending<135 || m.kind==0 && m.frequency<55) continue;
            int target=m.recentTail ? 4 : m.skip>=3 && m.ending>=100 ? 1 : 3;
            int existing=-1;
            for (int i=0;i<out.size();i++) if (out.get(i).text.equals(m.text)) { existing=i; break; }
            if (existing>=0 && existing<=target) break;
            int at=Math.min(out.size(),target);
            double score=at==0 ? -12 : out.get(at-1).score-.01;
            Candidate c=existing<0 ? new Candidate(m.text,m.text,0,score,new int[0],score,true) : out.remove(existing);
            c.chatRank=true;
            out.add(at,c);
            break;
        }
    }

    private void fieldNext(List<Candidate> out) {
        if (fields==null || privacy || !preferChat || !offerNext) return;
        String left=fullContext();
        if (left.length()<2 || ReviewHistory.sensitive(left)) return;
        int placed=0;
        for (DialogueModel.Match m:fields.lookup("",false,false,left)) {
            if (blockedPhrase(m)) continue;
            int slot=m.fieldSlot(false,0,left.length());
            boolean pair=m.kind==3 || m.kind==4;
            if (slot<0 || placed>0 && (!pair || m.ending<100)) continue;
            // A two-character suffix often carries a different meaning in
            // a longer sentence. Let the contextual model corroborate it.
            boolean extension=left.length()>m.skip;
            if (m.kind==5 || m.kind==0 && m.ending<120 || extension && m.skip<5 && m.text.length()>1) {
                int limit=m.kind==5 ? 3 : extension ? 1 : 2;
                boolean supported=false;
                for (int i=0;i<Math.min(limit,out.size());i++)
                    if (m.text.startsWith(out.get(i).text)) { supported=true; break; }
                if (!supported || placed>0) continue;
            }
            if (m.skip==2 && out.size()>=5 && out.get(4).score>-1.2
                    && !m.text.startsWith(out.get(0).text)) continue;
            slot=reservePersonal(out,Math.max(slot,placed),m.text);
            if (slot>=5) continue;
            int existing=-1;
            for (int i=0;i<out.size();i++) if (out.get(i).text.equals(m.text)) { existing=i; break; }
            if (existing<0 || existing>slot) {
                int at=Math.min(slot,out.size());
                double score=at==0 ? -12 : out.get(at-1).score-.01;
                Candidate c=existing<0 ? new Candidate(m.text,m.text,0,score,new int[0],score,true) : out.remove(existing);
                c.chatRank=true;
                out.add(at,c);
            }
            if (placed>0 || !pair) break;
            placed=slot+1;
        }
    }

    private void spokenNext(List<Candidate> out) {
        if (spoken==null || privacy || !preferChat || !offerNext || out.isEmpty()) return;
        List<SpokenModel.Match> matches=spoken.next(fullContext());
        if (matches==null) return;
        int target=1;
        for (SpokenModel.Match m:matches) {
            if (target>3 || m.confidence<32 || WordPack.suppressedWords.contains(m.text)) continue;
            if (m.text.length()==1 && m.confidence<146) continue;
            int existing=-1;
            for (int i=0;i<out.size();i++) if (out.get(i).text.equals(m.text)) { existing=i; break; }
            if (existing>=0 && existing<=target) {
                if (existing==1) target=3;
                if (target>out.size()) return;
                continue;
            }
            double score=out.get(target-1).score-.01;
            Candidate c=existing>=0 ? out.remove(existing)
                    : new Candidate(m.text,m.text,0,score,m.ids,score,true);
            c.chatRank=true;
            out.add(target,c);
            target+=2;
            if (target>out.size()) return;
        }
    }

    /** A whole, explicitly mapped spelling must remain reachable beside the
     * many possible nine-key abbreviations, without forcing it as the default. */
    private void keepSpelling(List<Candidate> list, String input) {
        if (!correction || list.size()<=4) return;
        for (int i=0;i<list.size();i++) {
            Candidate c=list.get(i);
            if (c.corrected && c.entered!=null && c.entries.length==1 && c.consumed==input.length()
                    && !WordPack.suppressedWords.contains(c.text)) {
                if (i>4) list.add(4,list.remove(i));
                break;
            }
        }
    }

    /** 官方撤回的词条（词包 suppress）：无论来自词典、词包还是模型，都排到候选最后 */
    private static void demoteSuppressed(List<Candidate> result) {
        java.util.Set<String> sup = WordPack.suppressedWords;
        if (sup.isEmpty() || result.isEmpty()) return;
        List<Candidate> tail = new ArrayList<>();
        for (java.util.Iterator<Candidate> it = result.iterator(); it.hasNext(); ) {
            Candidate c = it.next();
            if (sup.contains(c.text)) { tail.add(c); it.remove(); }
        }
        result.addAll(tail);
    }

    /** 换重排模型：在引擎线程里替换，避免和查询并发 */
    public void setNeural(final Neural n) {
        ops.add(new Runnable() { public void run() { install(installed, n, WordPack.modelBaseline); } });
    }

    // ================= 完整拼音的全部匹配词 + 生僻词补充表 =================
    // 补充表（tools/build_rare.py 生成）：每行"拼音\t词 词 …"，按拼音排序。整份字节常驻，按行首偏移二分查找，
    // 只在完整拼音精确命中时补充候选。浏览不改词典，选中后才按学习设置处理。
    private byte[] rare;
    private int[] rareOff = new int[0];
    private final java.util.BitSet rareIds = new java.util.BitSet();   // 补充表加进来的词：不参与整句解码，只列在最后和展开表里
    /** 补充词被用户选过（有个人词频）后，像普通词一样参与解码 */
    private boolean rareHidden(int id) { return id >= 0 && rareIds.get(id) && (privacy || reviewFirst || !user.knows(words.get(id))); }
    static final int MAX_EXACT_TAIL = 300;
    // Different syllables can share a code. 94 alone has over 400 characters.
    static final int MAX_NINE_TAIL = 512;

    public void loadRare(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(1 << 22);
        byte[] buf = new byte[1 << 16]; int r;
        while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
        final byte[] b = bo.toByteArray();
        int lines = 0;
        for (byte x : b) if (x == '\n') lines++;
        final int[] off = new int[lines];
        int k = 0, start = 0;
        for (int i = 0; i < b.length; i++) if (b[i] == '\n') { if (k < lines) off[k++] = start; start = i + 1; }
        // 在引擎线程里替换，避免和查询并发
        ops.add(new Runnable() { public void run() { rare = b; rareOff = off; } });
    }

    private String rareLookup(String key) {
        byte[] b = rare;
        if (b == null) return null;
        byte[] kb = key.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        int lo = 0, hi = rareOff.length - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1, p = rareOff[mid], c = 0, i = 0;
            for (; i < kb.length; i++) {
                int bc = b[p + i] == '\t' ? -1 : b[p + i];
                if (bc != kb[i]) { c = bc < kb[i] ? -1 : 1; break; }
            }
            if (c == 0) c = b[p + i] == '\t' ? 0 : 1;   // 行里的拼音更长
            if (c == 0) {
                int e = p + i + 1, q = e;
                while (q < b.length && b[q] != '\n') q++;
                return new String(b, e, q - e, java.nio.charset.StandardCharsets.UTF_8);
            }
            if (c < 0) lo = mid + 1; else hi = mid - 1;
        }
        return null;
    }

    /** 整串能切成完整音节（如 hang、change），用于判断字母串更像拼音还是英文 */
    public boolean isFullPinyin(String in) {
        if (t9 || in.isEmpty() || in.indexOf('\'') >= 0) return false;
        for (String p : segmentRaw(foldUmlaut(in)).split("'")) if (!sylId.containsKey(p)) return false;
        return true;
    }

    /** Use the exact same spelling for the composing line and the expanded tabs.
     * The user's apostrophes are hard boundaries. A correction can change the
     * selected text but never the letters used to derive the displayed split.
     */
    String segmentation(String in, List<Candidate> ranked) {
        String prefix=null;
        for (int i=0; i<Math.min(12,ranked.size()); i++) {
            Candidate c=ranked.get(i);
            if (c.isSymbol() || c.completion || c.prediction || c.consumed<=0 || c.consumed>in.length()) continue;
            String reading=c.entered!=null ? c.entered : pinyinOf(c);
            if (reading.isEmpty()) continue;
            StringBuilder surface=null;
            int p=0;
            boolean aligned=true;
            for (int j=0; j<reading.length(); j++) {
                char ch=reading.charAt(j);
                if (ch=='\'') {
                    if (p<c.consumed && in.charAt(p)=='\'') p++;
                } else {
                    if (p>=c.consumed) { aligned=false; break; }
                    char key=in.charAt(p++);
                    if (ch==key) continue;
                    if (ch!='v' || !matchesUmlaut(reading,j,key)) {
                        aligned=false; break;
                    }
                    if (surface==null) surface=new StringBuilder(reading);
                    surface.setCharAt(j,key);
                }
            }
            if (!aligned) continue;
            if (p<c.consumed && in.charAt(p)=='\'') p++;
            if (p!=c.consumed) continue;
            if (surface!=null) reading=surface.toString();
            if (p==in.length()) return reading+(in.endsWith("'") ? "'" : "");
            if (prefix==null) {
                String tail=in.substring(p);
                prefix=reading+(tail.startsWith("'") ? "" : "'")+segmentRaw(tail);
                if (i==0) return prefix;
            }
        }
        return prefix==null ? segmentRaw(in) : prefix;
    }

    private List<String> leadingSyllables(String in, List<Candidate> ranked) {
        ArrayList<String> out = new ArrayList<>();
        if (t9 || in.isEmpty()) return out;
        for (String p : segmentation(in,ranked).split("'")) {
            if (!sylId.containsKey(p)) break;
            out.add(p);
        }
        return out;
    }

    // 补充词在浏览时只携带读音，不能批量修改词典、清空解码缓存或改变同一批候选。
    private void appendRare(List<Candidate> out, String reading, int syllables, int end,
                            HashSet<String> seen, int limit, boolean expanded) {
        if (syllables > 8 || limit <= 0) return;
        reading = dictionaryReading(reading);
        String row = rareLookup(reading);
        if (row == null) return;
        double floor = out.isEmpty() ? 0 : out.get(out.size() - 1).score;
        for (String w : row.split(" ")) {
            if (w.length() != syllables || !seen.add(w)) continue;
            Candidate c = new Candidate(w, w, end, floor - 1, new int[0], 0, false);
            c.extra = reading;
            c.rare = expanded;
            // Test uniqueness before deduplication: another homophone may
            // already be present as a sequence of shorter words.
            if (!expanded) c.exactTail = syllables >= 3 && row.equals(w)
                    ? ExactTail.UNIQUE_TERM : ExactTail.HOMOPHONE;
            out.add(c);
            if (--limit == 0) break;
            floor -= 1e-3;
        }
    }

    private int selectedRare(Candidate c) {
        String[] py = c.extra.split(" ");
        int id = findEntry(c.text, py);
        if (id >= 0) return id;
        long tf = totalFreq;
        int added = addEntry(c.text, py, 1);
        totalFreq = tf;
        rareIds.set(added);
        return added;
    }

    /** 恰好覆盖 [0, end) 的精确拼音词。所有分组复用同一批开头词边。 */
    private List<Candidate> exactCandidates(List<Edge> es, int end) {
        ArrayList<Candidate> out = new ArrayList<>();
        long now = System.currentTimeMillis() / 1000;
        String prev = prevWord();
        HashMap<String, Candidate> best = new HashMap<>();
        for (Edge e : es) {
            if (e.end != end || e.nAbbrev != 0 || e.cost != 0 || e.tail || e.entry < 0 || hidden(e.entry)) continue;
            double[] ws = wordScore(prev, e, now);
            String w = words.get(e.entry);
            Candidate o = best.get(w);
            if (o == null || o.score < ws[0]) {
                Candidate item = new Candidate(w, w, end, ws[0], new int[]{e.entry}, ws[1], false);
                item.corrected = e.alternate != null;
                if (item.corrected) item.entered = e.alternate.form.reading.replace(' ', '\'');
                best.put(w, item);
            }
        }
        out.addAll(best.values());
        Collections.sort(out, BY_CAND);
        return out;
    }

    private boolean exactNineCharacter(Candidate c, String in) {
        if (c.text.length() != 1 || c.consumed != in.length() || c.corrected || c.completion
                || c.omitted != 0 || c.entries.length != 1 || c.entries[0] < 0) return false;
        short[] sy = syls.get(c.entries[0]);
        return sy.length == 1 && (isDigit(in.charAt(0)) ? sylDigits : sylNames).get(sy[0]).equals(in);
    }

    /** 调频后仍可直接滑到同码单字。通用模式沿用原候选栏，展开后两种模式都能按读音找字。 */
    private void trimCandidates(List<Candidate> row, String in) {
        int keep = maxCandidates;
        if (row.size() <= keep) return;
        if (t9 && preferChat && hasExactNineReading(in)) {
            for (int j = keep; j < row.size() && keep < maxCandidates + MAX_NINE_TAIL; j++) {
                Candidate c = row.get(j);
                if (exactNineCharacter(c, in)) row.set(keep++, c);
            }
        }
        if (keep < row.size()) row.subList(keep, row.size()).clear();
    }

    /** 补齐精确同音词。手动分隔只能出现在音节之间，不能跨过分隔符重新切分。 */
    private Candidate appendExact(List<Candidate> result, String in) {
        List<String> syl = leadingSyllables(in,result);
        int len = 0;
        for (String p : syl) {
            if (len > 0 && len < in.length() && in.charAt(len) == '\'') len++;
            if (!in.startsWith(p, len)) return null;
            len += p.length();
        }
        if (syl.isEmpty() || len != in.length()) return null;
        HashSet<String> seen = new HashSet<>();
        for (Candidate c : result) seen.add(c.text);
        int added = 0;
        List<Edge> start = edgesFrom(in, 0, lattice(in), new ArrayList<Seg>());
        for (Candidate c : exactCandidates(start, in.length())) {
            if (!seen.add(c.text)) continue;
            c.exactTail = ExactTail.HOMOPHONE;
            result.add(c);
            if (++added >= MAX_EXACT_TAIL) return null;
        }
        appendRare(result, String.join(" ", syl), syl.size(), in.length(), seen, MAX_EXACT_TAIL - added, false);
        if (syl.size() < 3) return null;
        Candidate term = promoteExactTerm(result);
        return term != null ? term : promoteEverydayTerm(result, in);
    }

    /** 补充的常用词频次只是估计。先确认整词读音唯一，再与拆成短词的读法比较。 */
    private Candidate promoteEverydayTerm(List<Candidate> row, String in) {
        Candidate term = null;
        for (Candidate c : row) {
            if (c.consumed != in.length() || c.entries.length != 1 || c.completion || c.corrected || c.isSymbol()) continue;
            int id = c.entries[0];
            if (term != null || id < baseEntries || userOnly.get(id) || rareIds.get(id) || c.extra != null
                    || c.text.length() < 3 || c.text.length() != syls.get(id).length
                    || !pinyinOf(c).replace("'", "").equals(in.replace("'", ""))) return null;
            term = c;
        }
        if (term == null || term == row.get(0) || WordPack.suppressedWords.contains(term.text)) return null;
        return placeExactTerm(row,term);
    }

    private Candidate promoteExactTerm(List<Candidate> row) {
        Candidate term = null;
        for (Candidate c : row) if (c.exactTail == ExactTail.UNIQUE_TERM) { term = c; break; }
        if (term == null || term == row.get(0) || WordPack.suppressedWords.contains(term.text)) return null;
        for (Candidate c : row) {
            if (c != term && c.consumed == term.consumed && !c.completion && !c.corrected
                    && (c.entries.length == 1 || c.extra != null && !c.extra.contains("/"))) return null;
        }
        return placeExactTerm(row,term);
    }

    // A lone exact term can lose to an unlikely concatenation of frequent
    // fragments. Only break that tie for the same syllable boundaries at
    // a cold start, without competing with personal or contextual evidence.
    private Candidate placeExactTerm(List<Candidate> row,Candidate term) {
        Candidate head=row.get(0);
        boolean prefer=!t9 && !privacy && preferChat && sentence!=null && pending.isEmpty() && context.isEmpty()
                && term.text.length()>=3 && frequency(term.text)>=16 && head.entries.length>1
                && !head.completion && !head.corrected && !head.chatRank && !head.classic && !head.continued
                && head.omitted==0 && head.consumed==term.consumed && head.text.length()==term.text.length()
                && frequency(head.text)==0 && !protectChoice(head) && pinyinOf(term).equals(pinyinOf(head))
                && sentence.score(0,head.text)<-5.*head.text.length();
        if (!prefer && row.get(1)==term && term.exactTail!=ExactTail.UNIQUE_TERM) return null;
        row.remove(term);
        row.add(prefer ? 0 : 1,term);
        return term;
    }

    /** 展开选词表的一组：标签（"全部"或拼音）+ 候选 */
    public static final class Group {
        public final String label;
        public final List<Candidate> items;
        Group(String l, List<Candidate> i) { label = l; items = i; }
    }

    // The IME also asks from the UI thread. Only read indexes frozen by
    // buildT9(), never the word tables mutated by learning or forgetting.
    boolean hasExactNineReading(String in) {
        if (in.isEmpty() || in.length() > maxSylLen) return false;
        if (isDigit(in.charAt(0))) return t9Codes.contains(in);
        List<String> readings = t9SylByCode.get(toT9(in));
        return readings != null && readings.contains(ueSpelling(in));
    }

    /** 展开选词表：第一组"全部"同候选栏；全键按开头音节分组，九键按完整单音节读音分组。 */
    public List<Group> expand(String raw) {
        ArrayList<Group> out = new ArrayList<>();
        List<Candidate> ranked = query(raw);
        out.add(new Group("全部", ranked));
        out.addAll(expandPrefixes(raw,ranked));
        return out;
    }

    /** 界面已拿到“全部”，这里只补分组，不再做一遍整句解码或神经重排。 */
    List<Group> expandPrefixes(String raw, List<Candidate> ranked) {
        drainOps();
        List<Group> out = new ArrayList<>();
        String in = norm(raw);
        if (t9) {
            // A digit sequence can be a complete spelling of several
            // syllables. Read their exact entries only when the grid opens.
            if (!hasExactNineReading(in)) {
                addOpenings(out, in, ranked, false);
                return out;
            }
            boolean digits = isDigit(in.charAt(0));
            String code = digits ? in : toT9(in);
            int[] ids = byCodeT9.get(code);
            if (ids == null) return out;
            List<String> names = digits ? t9SylByCode.get(code)
                    : Collections.singletonList(ueSpelling(in));
            if (names == null) return out;
            prepareHints(in);
            for (String name : names) {
                String canonical = dictionaryReading(name);
                List<Edge> matches = new ArrayList<>();
                for (int id : ids) {
                    short[] sy = syls.get(id);
                    if (sy.length == 1 && sylNames.get(sy[0]).equals(canonical) && !hidden(id) && !rareHidden(id))
                        matches.add(new Edge(in.length(),id,0,false,0));
                }
                if (!matches.isEmpty()) addGroup(out,matches,ranked,name,1,in.length());
            }
            if (in.length() > 1) addOpenings(out, in, ranked, true);
            return out;
        }
        List<String> syl = leadingSyllables(in,ranked);
        boolean complete = sylId.containsKey(in);
        if (syl.isEmpty()) {
            if (!complete) {
                addOpenings(out, in, ranked, false);
                return out;
            }
            syl = Collections.singletonList(in);
        }
        String display = raw.length()==in.length() && (raw.indexOf('ü')>=0 || raw.indexOf('Ü')>=0) ? raw : in;
        prepareHints(in);
        List<Edge> edges = edgesFrom(in, 0, lattice(in), new ArrayList<Seg>());
        if (correction && in.length() >= 2) addSpellingEdges(in, 0, in.substring(0, 2), edges);
        int end = 0;
        StringBuilder label = new StringBuilder();
        for (int i=0; i<Math.min(syl.size(),8); i++) {
            if (i>0) {
                label.append(' ');
                if (end<in.length() && in.charAt(end)=='\'') end++;
            }
            if (!in.startsWith(syl.get(i),end)) break;
            label.append(display,end,end+syl.get(i).length());
            end += syl.get(i).length();
            addGroup(out,edges,ranked,label.toString(),i+1,end);
        }
        // A split can win the main ranking (e.g. chu + a). Still offer the
        // exact character tab. A typed apostrophe never passes the check.
        if (complete && !in.equals(syl.get(0))) addGroup(out,edges,ranked,display,1,in.length());
        Collections.reverse(out);
        // A new term need not exist yet. Keep other *complete* first readings
        // reachable (shu + nen / shun + en), without crossing a manual break.
        int first=in.indexOf('\'');
        int limit=first<0 ? in.length() : first;
        for (int i=Math.min(limit-1,maxSylLen); i>=1; i--) {
            String other=in.substring(0,i);
            if (other.equals(syl.get(0)) || !sylId.containsKey(other) || isVowelless(other)
                    || !fullParse(in.substring(i,limit),false,false)) continue;
            addGroup(out,edges,ranked,display.substring(0,i),1,i);
        }
        if (!fullParse(in, true, false)) addOpenings(out, in, ranked, false);
        return out;
    }

    /** 整串不是单个音节时，按第一个音节的读音或声母分组，列全可以开头的字。 */
    private void addOpenings(List<Group> groups, String in, List<Candidate> ranked, boolean initials) {
        prepareHints(in);
        Pieces p = pieces(in, firstEnd(ranked, in));
        if (p == null) return;
        Origin origin = new Origin(this,null,null,null,false,null,null);
        java.util.LinkedHashMap<String,List<Candidate>> found = new java.util.LinkedHashMap<>();
        for (List<Candidate> row : p.characters) {
            if (initials && !row.isEmpty() && completeSyllable(cutPart(in, row.get(0).consumed))) continue;
            for (Candidate c : row) {
                String part = cutPart(in, c.consumed), name = ueSpelling(pinyinOf(c));
                String label = completeSyllable(part) ? name : isDigit(part.charAt(0)) ? initialOf(name) : part;
                if (label.isEmpty()) label = name.substring(0, 1);
                List<Candidate> items = found.get(label);
                if (items == null) found.put(label, items = new ArrayList<>());
                boolean known = false;
                if (!completeSyllable(part)) for (Candidate old : items) if (old.text.equals(c.text)) { known = true; break; }
                if (known) continue;
                c.origin = origin;
                c.alternative = true;
                items.add(c);
            }
        }
        for (Group g : groups) found.remove(g.label);
        for (java.util.Map.Entry<String,List<Candidate>> e : found.entrySet()) {
            demoteSuppressed(e.getValue());
            groups.add(new Group(e.getKey(), e.getValue()));
        }
    }

    private void addGroup(List<Group> groups, List<Edge> edges, List<Candidate> ranked,
                          String reading, int syllables, int end) {
        List<Candidate> items = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        String spelling=dictionaryReading(reading).replace(' ','\'');
        // Keep the actual ranking of exact words, including installed and reviewed
        // terms. Equal key lengths alone cannot distinguish xi'an from xian.
        for (Candidate c : ranked) {
            if (c.consumed!=end || c.isSymbol() || c.prediction || c.completion
                    || c.entries.length!=1 && (c.extra==null || c.extra.contains("/"))) continue;
            if (spelling.equals(c.entered!=null ? c.entered : pinyinOf(c)) && seen.add(c.text)) items.add(c);
        }
        for (Candidate c : exactCandidates(edges,end)) {
            if (spelling.equals(c.entered!=null ? c.entered : pinyinOf(c)) && seen.add(c.text)) items.add(c);
        }
        appendRare(items,reading,syllables,end,seen,Integer.MAX_VALUE,true);
        demoteSuppressed(items);
        if (!items.isEmpty()) {
            // Some cells already belong to the live, possibly deferred query.
            // Do not mutate its selection metadata when opening a group.
            Origin origin = new Origin(this,null,null,null,false,null,null);
            for (Candidate c : items) if (c.origin==null) {
                c.origin=origin;
                c.alternative=c!=items.get(0);
            }
            groups.add(new Group(reading,items));
        }
    }

    // 先解析左侧完整音节或声母，最后一个音节允许本身也是合法拼音的前缀，如 ni ha(o)。
    // 只从原串起点查整词，复用首字母索引，不给长句里每个音节都增加分叉。
    private final class TailSearch {
        final String in;
        final String[] parts = new String[maxWordSyl];
        final char[] key = new char[maxWordSyl];
        final ArrayList<WordRepair.Match> out;
        int budget = 64;

        TailSearch(String in, ArrayList<WordRepair.Match> out) { this.in = in; this.out = out; }

        void visit(int pos, int depth) {
            if (depth >= parts.length || --budget < 0) return;
            key[depth] = in.charAt(pos);
            if (depth > 0 && in.length() - pos < maxSylLen) {
                String tail = in.substring(pos);
                if (prefixes.contains(tail) && !INITIALS.contains(tail)) match(tail, depth);
            }
            if (depth + 1 == parts.length) return;
            for (int end = Math.min(in.length() - 2, pos + maxSylLen); end > pos; end--) {
                String part = in.substring(pos, end);
                if (!sylId.containsKey(part) && !INITIALS.contains(part)) continue;
                parts[depth] = part;
                visit(end, depth + 1);
            }
        }

        void match(String tail, int depth) {
            int[] bucket = byInit.get(new String(key, 0, depth + 1));
            if (bucket == null) return;
            wordsLoop: for (int id : bucket) {
                short[] reading = syls.get(id);
                String end = sylNames.get(reading[depth]);
                if (end.length() <= tail.length() || !end.startsWith(tail)) continue;
                int omitted = 0;
                for (int j = 0; j < depth; j++) {
                    String name = sylNames.get(reading[j]);
                    if (name.equals(parts[j])) continue;
                    if (!INITIALS.contains(parts[j]) || !name.startsWith(parts[j])) continue wordsLoop;
                    omitted++;
                }
                double cost = .65 + .55 * (end.length() - tail.length()) + 1.15 * omitted;
                out.add(new WordRepair.Match(id, cost, true));
            }
        }
    }

    private void repairWords(String in, List<Candidate> result, boolean initials, WordRepair.Query edits) {
        if (in.length() < 3 || in.length() > WordRepair.MAX_LENGTH || isPureInitials(in)
                || in.indexOf('\'') >= 0 || sylId.containsKey(in)) return;
        Candidate first = result.isEmpty() ? null : result.get(0);
        boolean exact = false, spelled = false, mixed = false;
        if (first != null && first.consumed == in.length()) {
            if (first.entered != null || first.extra != null || first.isSymbol()) return;
            if (!initials && in.equals(pinyinOf(first).replace("'", ""))) {
                spelled = true;
                exact = first.entries.length == 1;
                if (!exact && first.text.length() > 1 && "呢呀嘛么吗吧啦哇啊哦喔呐撒".indexOf(
                        first.text.charAt(first.text.length() - 1)) >= 0) return;
            }
        }
        if (initials) for (int i = 0; i < Math.min(5, result.size()); i++) {
            Candidate c = result.get(i);
            if (c.omitted <= 0 || c.entries.length != 1) continue;
            short[] py = syls.get(c.entries[0]);
            if (in.endsWith(sylNames.get(py[py.length-1]))) { mixed = true; break; }
        }
        ArrayList<WordRepair.Match> matches = new ArrayList<>();
        if (offerCompletions) new TailSearch(in, matches).visit(0, 0);
        if (!exact && edits!=null) matches.addAll(edits.matches());
        if (matches.isEmpty()) return;
        boolean start = offerStarters && PredictionModel.atStart(fullContext());
        long now = System.currentTimeMillis() / 1000;
        HashMap<String, Integer> slots = new HashMap<>();
        for (int k = 0; k < result.size(); k++) slots.put(result.get(k).text, k);
        ensureCaches();
        boolean changed = false;
        for (WordRepair.Match m : matches) {
            int id = m.id;
            if (hidden(id) || rareHidden(id)) continue;
            String w = words.get(id);
            double lm = logpId(queryPrevious, id);
            double score = lm + readCache[id] + userGain(queryPrevious, w, lm, now)
                    + contextBonus(w, lm) + .8 - m.cost + (preferChat ? .70 * chat.bonus(w, lm, start) : 0);
            // 合法的混拼末音比修改过的读音更可靠。已拼对的词不能因另有一条漏键路径而变成纠错词。
            if (mixed) score -= m.tail ? 2.25 : 1.75;
            if (!initials && !m.tail) score -= 2.1;
            // 完整拼音争议很小时保留原词。弱读音和罕见尾音不抢位，niha、zaosha 等仍可匹配高频词。
            if (spelled && ((exact && first.score > -14.5) || (hasLiveCounts && user.knows(first.text))
                    || (m.tail && lm < -14 && score < first.score + 3)
                    || (!m.tail && first.score > -16 && score < first.score + .5))) {
                if (score < first.score - 3.5) continue;
                score = Math.min(score, first.score - 1.75);
            }
            Integer slot = slots.get(w);
            if (slot != null) {
                Candidate old = result.get(slot);
                if (old.score >= score || old.extra != null || old.entered != null || old.omitted > 0) continue;
            }
            Candidate c = new Candidate(w, w, in.length(), score, new int[]{id}, lm, false);
            c.corrected = !m.tail;
            if (m.tail) c.omitted = -1;
            if (slot != null) result.set(slot, c);
            else { slots.put(w, result.size()); result.add(c); }
            changed = true;
        }
        if (changed) Collections.sort(result, BY_CAND);
    }

    // 仅限句首、三个以上声母逐字对齐。按整条常用回复计分，避免每次切词都重复扣分。
    private void recallReplies(String in, List<Candidate> result) {
        if (in.length() < 3 || in.length() > 5) return;
        List<ChatPrior.Reply> matches = chat.replies(in);
        if (matches == null) return;
        boolean any = false;
        for (ChatPrior.Reply phrase : matches) {
            double prior = -12.4 - 1.65 * (in.length() - 3) + .52 * (phrase.level - 8);
            double score = prior - .92 * in.length() + .4 + .8 * (t9 ? ninePreference : initialPreference);
            // 数字串的同码词更多。整句出现的对话数和已对齐的声母数越多，越值得保留。
            if (t9) score += Math.min(2.25, .68 * (in.length()-2) + .28 * (phrase.level-7));
            // zsh 也能切成 z + sh。保留强简拼的首选，给常见逐字回复留出同屏竞争的机会。
            if (phrase.level >= 10 && !result.isEmpty() && (in.contains("zh") || in.contains("ch") || in.contains("sh")))
                score = Math.max(score, Math.min(-9.35, result.get(0).score - .42));
            int at = -1;
            for (int i = 0; i < result.size(); i++)
                if (result.get(i).text.equals(phrase.text)) { at = i; break; }
            if (at >= 0) {
                Candidate existing = result.get(at);
                if (existing.entered != null || existing.score >= score) continue;
                // 词包里已有这个短语时沿用其来源和读音。不能用另一个读音的频次给同形词提分。
                if (existing.extra != null) {
                    if (existing.consumed == in.length() && WordPack.initialCount(in,
                            pinyinOf(existing).split("'"),false,t9) == in.length()) {
                        existing.score = score;
                        any = true;
                    }
                    continue;
                }
            }
            Candidate c = new Candidate(phrase.text, phrase.text, in.length(), score, phrase.ids, prior, false);
            c.omitted = in.length();
            if (at < 0) result.add(c); else result.set(at, c);
            any = true;
        }
        if (any) Collections.sort(result, BY_CAND);
    }

    // 通用词频裁剪每个终点只留 20 个近似词。简拼还要检查同声母的口语词和已学词。
    private void recallInitials(String in, List<Candidate> result, long now) {
        if (in.length() > maxWordSyl || in.indexOf('\'') >= 0) return;
        int[] ids = byInit.get(in);
        if (ids == null || ids.length <= keepApprox || (!preferChat && !hasLiveCounts)) return;
        HashSet<String> known = hasLiveCounts ? user.knownAmong(ids, words) : null;
        HashSet<String> seen = new HashSet<>();
        for (Candidate c : result) seen.add(c.text);
        entries: for (int id : ids) {
            String w = words.get(id);
            if (!(preferChat && chat.contains(w)) && (known == null || !known.contains(w))) continue;
            if (hidden(id) || rareHidden(id) || seen.contains(w)) continue;
            int count = 0;
            for (short sid : syls.get(id)) {
                String s = sylNames.get(sid);
                if (s.length() == 1) continue;
                if ("bpmfdtnlgkhjqxzcsrwy".indexOf(s.charAt(0)) < 0) continue entries;
                count++;
            }
            if (count == 0) continue;
            seen.add(w);
            Edge edge = new Edge(in.length(), id, in.length() - 1, true, 0);
            double[] score = wordScore(queryPrevious, edge, now);
            result.add(new Candidate(w, w, in.length(), score[0], new int[]{id}, score[1], false));
        }
    }

    /** 先核对读音再加分，含末尾只输声母的情形。纠错、补全和只覆盖开头的词不借用简拼权重。 */
    private void preferInitials(String in, List<Candidate> result) {
        double habit = privacy ? 0 : initialPreference;
        boolean pure = isPureInitials(in);
        boolean start = !privacy && offerStarters && PredictionModel.atStart(fullContext());
        int letters = in.replace("'", "").length();
        boolean explicit = letters < in.length();
        long now = System.currentTimeMillis() / 1000;
        boolean assist = assistTyping() && !explicit && !INITIALS.contains(in);
        if (assist && pure) recallInitials(in, result, now);
        boolean changed = false;
        for (Candidate c : result) {
            if (c.consumed != in.length() || c.text.length() < 2 || c.corrected || c.completion) continue;
            String[] syllables = pinyinOf(c).split("'");
            int omitted = WordPack.initialCount(in, syllables);
            if (omitted <= 0) continue;
            c.omitted = omitted;
            double reward = Math.min(3.4, (0.75 + 1.5 * habit) * omitted);
            if (pure) {
                // 纯简拼里保证多字整词参与竞争，zh/ch/sh 本身就是一个声母。
                reward = 0.4 + 0.8 * habit + Math.min(1.4, 0.7 * Math.max(0, letters - syllables.length));
            }
            if (assist && preferChat && c.entries.length == 1 && c.extra == null)
                reward += (pure ? 1 : .60) * chat.bonus(c.text, c.lmPart, start);
            Double prior = start && !explicit ? starters.get(c.text) : null;
            if (prior != null) reward += Math.min(1.6, Math.log1p(30 * prior));
            if (habit > 0 && hasLiveCounts && c.entries.length == 1) {
                double gain = userGain(queryPrevious, c.text, c.lmPart, now);
                reward += habit * Math.min(1.2, Math.max(0, gain - 1) * 0.3);
            }
            c.score += reward;
            changed = true;
        }
        if (changed) Collections.sort(result, BY_CAND);
        if (assist && pure && start && preferChat) recallReplies(in, result);
    }

    // 格式写入个人模型，1 全拼，2 简拼，3 混拼/未打完，4 九键，5 空码联想。
    private int choiceKind(String code, boolean initials) {
        if (code.isEmpty()) return 5;
        if (t9) return 4;
        return !initials ? 1 : isPureInitials(code) ? 2 : 3;
    }

    private void preferChoices(int kind, int length, List<Candidate> list, boolean contextual) {
        if (!hasLiveCounts || privacy || reviewFirst || list.isEmpty()) return;
        Map<String, Double> boosts = user.choiceBoost(kind, System.currentTimeMillis()/1000);
        if (boosts.isEmpty()) return;
        boolean changed = false;
        for (Candidate c : list) {
            if (c.consumed != length || c.completion || c.isSymbol()) continue;
            Double amount = boosts.get(c.text);
            if (amount == null) continue;
            // Unlike a routine tap on the first word, choosing an alternative
            // is an explicit correction. Preserve it when ordinary frequency
            // gains are discounted by the whole-word model.
            c.score += amount * (c.prediction && !contextual ? .50 : c.corrected ? .60 : 1.0);
            changed = true;
        }
        if (changed) Collections.sort(list, BY_CAND);
    }

    private void extraCandidates(List<Candidate> result, String in, WordPack pack, boolean approved, boolean initials) {
        List<WordPack.Term> matches = initials ? pack.mixedMatches(in) : pack.matches(in);
        if (matches.isEmpty()) return;
        HashMap<String, Candidate> byWord = new HashMap<>();
        for (Candidate c : result) byWord.put(c.text, c);
        for (WordPack.Term term : matches) {
            boolean exact = in.equals(t9 ? toT9(term.full) : term.full)
                    || in.length()==term.full.length() && term.matchFull(in,0,t9)==in.length();
            int len = term.word.length();
            double prior = overlayPrior(term);
            int omitted = initials ? WordPack.initialCount(in, term.syllables) : -1;
            double abbreviated = omitted > 0 ? omitted : Math.max(1, len - Math.max(0, in.length() - len) / 2.5);
            double score = prior - (exact ? 0 : 1.15 * abbreviated) + contextBonus(term.word, prior);
            if (!exact && !approved && pack == general.terms) {
                // 通用扩展词在声母下歧义很大，保留可选，但不靠扩展词固定先验挤掉常用词。
                score -= initials && omitted == len ? 3.6 : 1.3;
            }
            if (approved) score += 4.8;
            Candidate old = byWord.get(term.word);
            if (old != null && old.score >= score) continue;
            Candidate c = new Candidate(term.word, term.word, in.length(), score, new int[0], prior, false);
            c.extra = term.reading;
            byWord.put(term.word, c);
        }
        result.clear();
        result.addAll(byWord.values());
        Collections.sort(result, BY_CAND);
    }

    // Read-only index into the base lexicon. Keep *each* reading of a
    // polyphone. Never index a user word or cache a typed prefix here.
    private int[][] completionReadings(DailyWords model) {
        int[][] table=new int[34][];
        int[] counts=new int[34];
        for (int i=0;i<baseEntries;i++) {
            String term=words.get(i);
            if (term.length()<2 || model.id(term)<2) continue;
            short[] reading=syls.get(i);
            if (reading.length!=term.length()) continue;
            String syllable=sylNames.get(reading[0]);
            if (syllable.isEmpty()) continue;
            char letter=syllable.charAt(0);
            if (letter<'a' || letter>'z') continue;
            for (int key=0;key<2;key++) {
                int bin=key==0 ? letter-'a' : 26+t9Digit(letter)-'2';
                int n=counts[bin]++;
                if (n==0) table[bin]=new int[16];
                else if (n==table[bin].length) table[bin]=java.util.Arrays.copyOf(table[bin],2*n);
                table[bin][n]=i;
            }
        }
        for (int i=0;i<table.length;i++) if (table[i]!=null)
            table[i]=java.util.Arrays.copyOf(table[i],counts[i]);
        return table;
    }

    private int completionBin(char c) {
        if (t9) return c>='2' && c<='9' ? 26+c-'2' : -1;
        return c>='a' && c<='z' ? c-'a' : -1;
    }

    private boolean continues(int entry,String code) {
        return nextLetter(entry,code,t9,false)>=0;
    }

    private int nextLetter(int entry,String code,boolean nine,boolean initials) {
        int i=0;
        for (short id:syls.get(entry)) {
            String syllable=sylNames.get(id);
            for (int j=0;j<syllable.length();j++) {
                char c=syllable.charAt(j);
                if (c<'a' || c>'z') return -1;
                if (nine) c=t9Digit(c);
                if (i==code.length()) return c-(nine ? '2' : 'a');
                if (code.charAt(i++)!=c) return -1;
                if (initials) break;
            }
        }
        return -1; // A complete spelling belongs to the normal decoder.
    }

    // For a word outside the model vocabulary, check every dictionary
    // reading against the user's prefix. Never include personal readings.
    private int baseSpelling(String word,String code,boolean nine,boolean initials) {
        int mask=wordSlots.length-1;
        for (int i=firstSlot(word,mask);wordSlots[i]!=0;i=(i+1)&mask) {
            int id=wordSlots[i]-1;
            if (id<baseEntries && words.get(id).equals(word) && !hidden(id) && !rareHidden(id)
                    && nextLetter(id,code,nine,initials)>=0) return id;
        }
        return -1;
    }

    int nextPublicKey(String word,String code,boolean nine,boolean initials) {
        int id=baseSpelling(word,code,nine,initials);
        return id<0 ? -1 : nextLetter(id,code,nine,initials);
    }

    // Apply after neural ranking as well as in the synchronous path. Never
    // change the automatic choice or the second direct choice.
    private static void keepContinuation(List<Candidate> choices) {
        if (choices.size()<4 || choices.get(2).classic) return;
        for (int j=0;j<choices.size();j++) {
            Candidate c=choices.get(j);
            if (c.completion || !c.reserveThird || WordPack.suppressedWords.contains(c.text)) continue;
            if (j>2) choices.add(2,choices.remove(j));
            break;
        }
    }

    private List<Candidate> completions(String code, List<Candidate> actual, DailyWords.Scores scores) {
        ensureCaches();
        ArrayList<Candidate> next = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        for (Candidate item : actual) seen.add(item.text);
        if (code.length()>1) for (WordPack pack : new WordPack[]{personal.terms, queryPack, general.terms}) {
            for (WordPack.Term t : pack.completions(code)) {
                if (!seen.add(t.word)) continue;
                double gain = pack == personal.terms ? Math.max(0, 5.5 + Math.log(t.weight / 64.0)) : pack == queryPack ? 1.5 : 0;
                double lm = logp(queryPrevious, t.word);
                double score = Math.max(-10.8 + Math.log(t.weight/30.0), lm) + gain + contextBonus(t.word, lm);
                Candidate c = new Candidate(t.word, t.word, code.length(), score, new int[0], lm, false);
                c.extra = t.reading;
                next.add(c);
            }
        }
        ArrayList<Integer> ids = code.length()>1 ? byFirstSyllable.get(code) : null;
        if (ids != null) for (int id : ids) {
            String word = words.get(id);
            if (rareHidden(id) || !seen.add(word)) continue;
            double lm = logpId(queryPrevious, id);
            double score = lm + readCache[id] + contextBonus(word, lm);
            next.add(new Candidate(word, word, code.length(), score, new int[]{id}, lm, false));
        }
        if (scores != null && scores.length >= 3) {
            // A word outside the first 32 predictions may become very likely
            // once a letter is known. Restrict by actual reading before ranking.
            double minimum=code.length()==1 ? .005 : .0002;
            int bin=completionBin(code.charAt(0));
            int[] entries=bin>=0 && dailyReadings!=null ? dailyReadings[bin] : null;
            if (entries!=null) for (int id:entries) {
                if (!continues(id,code)) continue;
                String word=words.get(id);
                if (seen.contains(word) || scores.weight(word)<minimum || hidden(id) || rareHidden(id)) continue;
                double lm=logpId(queryPrevious,id);
                next.add(new Candidate(word,word,code.length(),lm+readCache[id]+contextBonus(word,lm),
                        new int[]{id},lm,false));
                seen.add(word);
            }
            for (String word:scores.near.keySet()) {
                if (daily.id(word)>1 || seen.contains(word) || scores.weight(word)<minimum) continue;
                int id=baseSpelling(word,code,t9,false);
                if (id<0) continue;
                double lm=logpId(queryPrevious,id);
                next.add(new Candidate(word,word,code.length(),lm+readCache[id]+contextBonus(word,lm),
                        new int[]{id},lm,false));
            }
            // Compare the strongest matched continuation with the best
            // tap-only offer. A single key is especially ambiguous, so give
            // common single characters a chance to retain the third slot.
            double best=code.length()==1 ? minimum : .02;
            Candidate pick=null;
            for (Candidate c:actual) {
                if (c.consumed!=code.length() || c.corrected || c.rare || c.extra!=null || c.entered!=null) continue;
                if (code.length()>1 && c.text.length()<2) continue;
                double confidence=scores.weight(c.text)*(c.text.length()==1 ? 2.5 : 1);
                if (confidence<=best || baseSpelling(c.text,code,t9,false)<0) continue;
                pick=c;
                best=confidence;
            }

            for (Candidate item:next) {
                double confidence=scores.weight(item.text);
                if (confidence<minimum) continue;
                item.score=Math.max(item.score,Math.log(confidence));
                // Leave weak completions below the first three direct homophones.
                item.reserveThird=confidence>=.0015;
                // When an especially strong whole word fits the first key,
                // keep it visible even if a single character also fits.
                if (pick!=null && (confidence>=best
                        || code.length()==1 && pick.text.length()==1 && confidence>=.08)) pick=null;
            }
            if (pick!=null) pick.reserveThird=true;
        }
        Collections.sort(next, BY_CAND);
        if (code.length()==1 && next.size()>1) next.subList(1,next.size()).clear();
        return next;
    }

    // Completions must never become the automatic space/punctuation choice.
    private void insertCompletions(List<Candidate> result, List<Candidate> completions) {
        if (result.isEmpty() || completions.isEmpty()) return;
        int slot = 3;
        // Preserve close direct homophones when their scores are comparable with
        // a proposed expansion. Otherwise provide two short-tap choices in slots 4–5.
        double close = result.get(0).score - 2.5;
        // 只差一个尾音的直接匹配也可能排在第 4、5 位。若与首选接近，
        // 不让需要补出整段新音节的词把它挤出前五，首屏和重排使用同一规则。
        boolean nearTail = false;
        for (int i = 3; i < Math.min(5, result.size()); i++) {
            Candidate item = result.get(i);
            if (item.omitted == -1 && item.score > close) nearTail = true;
        }
        if (nearTail || result.size() >= 5 && result.get(4).score > close
                && result.get(4).score > completions.get(0).score - 1) slot = 5;
        else if (result.size() >= 4 && completions.size() >= 2 && result.get(3).score > close
                && result.get(3).score > completions.get(1).score - 1) slot = 4;
        if (completions.get(0).classic && completions.get(0).score > result.get(0).score + 2)
            slot = 2; // 明显匹配的半句仍须点选。
        Candidate best=completions.get(0);
        if (best.reserveThird && (!nearTail || best.score>=Math.log(.02))) slot=2;
        Candidate first = result.get(0);
        // 九键末字只敲了声母时，先展示与已拼完的词段相符的结果。
        // 比如“我想吃”与“我相此邦”同码，后者是另一个词段的补全，仍可展开选择。
        String stem = t9 && first.finalInitial && first.text.length() >= 3
                ? first.text.substring(0, first.text.length()-1) : null;
        for (int i = 0; i < Math.min(3, completions.size()); ++i) {
            Candidate c = completions.get(i);
            c.completion = true;
            int place = i == 2 ? 8 : slot + i;
            if (stem != null && c.classic && !c.text.startsWith(stem)) place = Math.max(5+i, place);
            result.add(Math.min(result.size(), place), c);
        }
    }

    /**
     * 九键同一串数字可能是整音节或多个声母。把整词简拼、前简后全的路径
     * 从词索引取出，不让每个中间数字都产生一层切分。字母段是用户已锁定
     * 的读音，不在这里重新解释。整词之外的句子仍由普通音节格解码。
     */
    private void recallNine(String in, List<Candidate> result) {
        int n=in.length();
        if (n<2 || n>maxWordSyl+maxSylLen-1 || !smartInput()) return;
        for (int i=0;i<n;i++) if (!isDigit(in.charAt(i))) return;
        boolean start = offerStarters && PredictionModel.atStart(fullContext());
        long now = System.currentTimeMillis()/1000;
        ensureCaches();
        HashSet<String> existing=new HashSet<>();
        HashMap<String,Candidate> overlay=new HashMap<>();
        for (Candidate c:result) if (c.consumed==n) {
            if (c.extra!=null && !c.corrected) overlay.put(c.text,c);
            else existing.add(c.text);
        }
        ArrayList<Candidate> pool=new ArrayList<>();
        double floor=Double.NEGATIVE_INFINITY;
        for (int last=Math.max(1,n-maxSylLen); last<n && last<maxWordSyl; ++last) {
            int[] ids=byInitT9.get(in.substring(0,last+1));
            if (ids==null) continue;
            int typed=n-last;
            String end=in.substring(last);
            HashSet<String> known=hasLiveCounts ? user.knownAmong(ids,words) : null;
            for (int id:ids) {
                short[] sy=syls.get(id);
                if (sy.length!=last+1 || hidden(id) || rareHidden(id)) continue;
                String digits=sylDigits.get(sy[last]);
                if (!digits.startsWith(end)) continue;
                String word=words.get(id);
                if (existing.contains(word)) continue;
                int omitted=0;
                for (int i=0;i<last;i++) if (sylDigits.get(sy[i]).length()>1) omitted++;
                if (omitted==0) continue;
                boolean tail=typed<digits.length();
                // Match abbreviated edges. The chat model below already favors
                // common completions over other readings of the same digits.
                double gain=defaultGain(id);
                double lm=logpId(queryPrevious,id,uniCache[id]+(gain<=-1 ? gain : 0));
                double score=lm+readCache[id]+contextBonus(word,lm);
                if (known!=null && known.contains(word)) score+=userGain(queryPrevious,word,lm,now);
                if (preferChat) score+=1.12*chat.bonus(word,lm,start);
                score-=1.45 + .30*omitted + (tail ? (typed==1 ? .75 : .48) : 0);
                if (start && starters.containsKey(word)) score+=Math.min(1.3, Math.log1p(30*starters.get(word)));
                score+=ninePreference*(1.28+.42*omitted);
                if (score<floor) continue;
                Candidate c=new Candidate(word,word,n,score,new int[]{id},lm,false);
                c.omitted=omitted+(tail?1:0);
                pool.add(c);
                if (pool.size()==48) {
                    Collections.sort(pool,BY_CAND);
                    pool.subList(24,pool.size()).clear();
                    floor=pool.get(23).score;
                }
            }
        }
        if (pool.isEmpty()) return;
        Collections.sort(pool,BY_CAND);
        int added=0;
        for (Candidate c:pool) {
            if (!existing.add(c.text)) continue;
            Candidate old=overlay.get(c.text);
            if (old!=null) {
                if (old.score<c.score && pinyinOf(old).equals(pinyinOf(c))) {
                    old.score=c.score;
                    old.omitted=c.omitted;
                }
                continue;
            }
            for (int i=result.size()-1;i>=0;i--) if (result.get(i).text.equals(c.text)) result.remove(i);
            result.add(c);
            if (++added==16) break;
        }
        Collections.sort(result,BY_CAND);
    }

    /** A whole numeric spelling and a single accidental bounce have reliable
     * word boundaries. Keep those readings alive alongside partial spellings.
     * Never reinterpret a locked syllable, explicit correction or learned word. */
    private void recallChatSpellings(String code,List<Candidate> result) {
        if (chatSpellings==null || !smartInput() || !preferChat || code.length()<4
                || code.length()>ChatSpellings.MAX || code.indexOf('\'')>=0
                || !t9 && (!correction || !fuzzyLattice || isPureInitials(code)
                    || sylId.containsKey(code) || !ChatSpellings.hasRepeat(code))) return;
        boolean start=offerStarters && PredictionModel.atStart(fullContext());
        List<ChatSpellings.Match> matches=chatSpellings.find(code,t9,start);
        if (matches.isEmpty() && (t9 || code.length()<11)) return;
        Candidate head=result.isEmpty() ? null : result.get(0);
        boolean protect=head!=null && (head.entered!=null || head.extra!=null
                || hasLiveCounts && user.knows(head.text)
                || !t9 && !head.corrected && head.consumed==code.length()
                    && code.equals(pinyinOf(head).replace("'","")));
        double limit=protect ? head.score-2.5 : Double.POSITIVE_INFINITY;
        boolean changed=false;
        if (!t9 && !protect && code.length()>=11) {
            // Reward one exact repair inside a multi-word sentence. Do not
            // lower edit costs across the lattice: that would displace legal
            // combinations of partial initials, doubled syllables and locks.
            for (Candidate c:result) {
                if (!c.corrected || c.extra!=null || c.entered!=null || c.entries.length<2
                        || c.consumed!=code.length() || c.text.length()<4 || c.omitted!=0) continue;
                if (ChatSpellings.bounced(code,pinyinOf(c).replace("'",""))) {
                    c.score+=1.8;
                    changed=true;
                }
            }
        }
        rows: for (ChatSpellings.Match m:matches) {
            StringBuilder b=new StringBuilder();
            for (int id:m.ids) {
                if (hidden(id) || rareHidden(id)) continue rows;
                b.append(words.get(id));
            }
            String word=b.toString();
            if (WordPack.suppressedWords.contains(word)) continue;
            double score=Math.min(limit,m.prior+(t9 ? 1.45 : -.15));
            Candidate old=null;
            for (Candidate c:result) if (c.text.equals(word)) { old=c; break; }
            if (old!=null) {
                if (old.extra!=null || old.entered!=null || old.score>=score || old.classic
                        || !t9 && old.omitted>0 || old.consumed<code.length()
                        || hasLiveCounts && user.knows(word)) continue;
                result.remove(old);
            }
            Candidate c=new Candidate(word,word,code.length(),score,m.ids,m.prior,false);
            c.corrected=!t9;
            result.add(c);
            changed=true;
        }
        if (changed) Collections.sort(result,BY_CAND);
    }

    private void promoteNineChat(String code, List<Candidate> result) {
        if (code.length()<2) return;
        boolean start=offerStarters && PredictionModel.atStart(fullContext());
        for (int i=0;i<Math.min(result.size(),48);i++) {
            Candidate c=result.get(i);
            if (c.consumed!=code.length() || c.omitted>0 || c.corrected || c.text.length()<2) continue;
            double weight=c.entries.length>1 ? .82 : .63;
            c.score+=weight*chat.bonus(c.text,c.lmPart,start);
        }
        Collections.sort(result,BY_CAND);
    }

    /** 完整前缀后只敲了一个声母。显式分隔和卷舌声母都按真实按键长度保留。 */
    private static final class LastInitial {
        final String code, onset, prefix;
        final int cut;
        String text;
        int[] ids;
        double score, lm;
        LastInitial retro;
        LastInitial(String in, int end) {
            code = in;
            onset = in.substring(end);
            cut = in.charAt(end - 1) == '\'' ? end - 1 : end;
            prefix = in.substring(0, cut).replace("'", "");
        }
    }

    private LastInitial lastInitial(String code) {
        int n = code.length();
        if (t9) {
            if (n < 3 || !isDigit(code.charAt(n-1)) || !smartInput()) return null;
            LastInitial one = new LastInitial(code,n-1);
            // 24 / 74 / 94 也可能对应 ch / sh / zh。前缀仍须完整切分。
            if (n >= 5 && code.charAt(n-1)=='4' && "279".indexOf(code.charAt(n-2))>=0)
                one.retro = new LastInitial(code,n-2);
            return one;
        }
        if (n < 3 || code.endsWith("'") || isPureInitials(code)
                || !INITIALS.contains(code.substring(n - 1)) || fullParse(code, false, false)) return null;
        for (int i = Math.max(2, n - 2); i < n; i++) {
            if (INITIALS.contains(code.substring(i)) && fullParse(code.substring(0, i), false, false))
                return new LastInitial(code, i);
        }
        return null;
    }

    // Reuse the exact prefix path already in the lattice. Never run a second
    // decoder over the prefix and never learn a guessed pronunciation.
    private void anchor(LastInitial last, ArrayList<St>[] dp) {
        for (St st : dp[last.cut]) {
            ArrayList<Integer> ids = new ArrayList<>();
            boolean exact = true;
            for (St at = st; at.bi >= 0; at = dp[at.bi].get(at.bk)) {
                Edge e = at.via;
                if (e == null) continue;
                if (e.entry < 0 || e.cost > 0 || e.nAbbrev > 0 || e.tail || e.alternate != null) {
                    exact = false;
                    break;
                }
                ids.add(e.entry);
            }
            if (!exact || ids.isEmpty()) continue;
            last.ids = new int[ids.size()];
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < ids.size(); i++) {
                last.ids[i] = ids.get(ids.size() - 1 - i);
                text.append(words.get(last.ids[i]));
            }
            last.text = text.toString();
            last.score = st.score;
            last.lm = st.lm;
            return;
        }
    }

    // e.g. xiexien is also parseable as xie/xi/en. Keep those full readings
    // intact, but choosing 谢谢 must leave the final n for the next character.
    private void protectAmbiguousEnding(String in, List<Candidate> list) {
        // Consecutive n/g can also be an accidental repeat. Keep the explicit
        // correction alongside ordinary full readings when correction is enabled.
        if (correction && in.charAt(in.length()-2) == in.charAt(in.length()-1)) return;
        String stem = in.substring(0, in.length()-1).replace("'", "");
        boolean changed = false;
        for (int i=0; i<list.size(); i++) {
            Candidate c = list.get(i);
            if (!c.corrected || c.consumed != in.length() || c.entries.length == 0 || c.extra != null
                    || c.entered != null || c.text.length() < 2 || !pinyinOf(c).replace("'", "").equals(stem))
                continue;
            list.set(i, new Candidate(c.text, c.text, in.length()-1, c.score-.8, c.entries, c.lmPart, false));
            changed = true;
        }
        if (changed) Collections.sort(list, BY_CAND);
    }

    private static String alignLegacyReading(String reading,String text,String input) {
        if (input.indexOf('v')<0 || reading.indexOf('u')<0) return reading;
        String[] parts=reading.split("'");
        if (parts.length!=text.length()) return reading;
        int pos=0;
        StringBuilder aligned=new StringBuilder();
        for (int i=0;i<parts.length;i++) {
            String part=parts[i];
            if (aligned.length()>0) aligned.append('\'');
            if ((part.equals("nu") || part.equals("lu")) && pos+1<input.length()
                    && input.charAt(pos+1)=='v' && usesUmlaut(text.charAt(i),part.charAt(0)))
                aligned.append(part.charAt(0)).append('v');
            else aligned.append(part);
            pos+=part.length();
        }
        return aligned.toString();
    }

    private void protectLastInitial(LastInitial last, List<Candidate> list) {
        if (last.text == null) return;
        boolean repeated = !t9 && correction && last.onset.length() == 1 && last.cut == last.code.length()-1
                && last.code.charAt(last.cut-1) == last.onset.charAt(0) && last.text.length() >= 2;
        String prefix = t9 ? toT9(last.prefix) : last.prefix;
        Candidate aligned = null, repeat = null;
        double habit = privacy ? 0 : initialPreference;
        for (int i = list.size() - 1; i >= 0; i--) {
            Candidate c = list.get(i);
            if (c.isSymbol() || c.completion) continue;
            if (!t9 && last.text.equals(c.text)) {
                if (repeated && c.corrected && c.consumed == last.code.length()) repeat = c;
                list.remove(i);
                continue;
            }
            if (c.consumed != last.code.length() || c.entered != null) continue;
            String reading = pinyinOf(c);
            if (t9) {
                if (last.onset.length()==2) {
                    int begin=reading.lastIndexOf('\'')+1;
                    if (begin==0 || begin+2>=reading.length() || "zcs".indexOf(reading.charAt(begin))<0
                            || reading.charAt(begin+1)!='h') continue;
                }
                reading = toT9(reading);
            }
            else reading=alignLegacyReading(reading,c.text,prefix);
            int split = reading.lastIndexOf('\'');
            // A word-repair or fuzzy edge may have treated the final consonant
            // as a stray key. Keep it selectable only as a partial candidate.
            if (!t9 && reading.replace("'", "").equals(prefix)) {
                // Doubled n/g also applies to other exact homophones of the
                // prefix. Preserve their correction scores (e.g. 千年 / 前年).
                if (repeated && c.corrected) {
                    c.score -= 1.35 * habit;
                    continue;
                }
                if (c.entries.length > 0 && c.extra == null)
                    list.set(i, new Candidate(c.text, c.text, last.cut, c.score - 8, c.entries, c.lmPart, false));
                else list.remove(i);
                continue;
            }
            if (split <= 0 || c.corrected || !reading.startsWith(last.onset, split+1)
                    || t9 && reading.length() == split+2
                    || !reading.substring(0, split).replace("'", "").equals(prefix)) continue;
            c.omitted = 1;
            c.finalInitial = true;
            if (t9 && last.onset.length()==2 && c.text.length()==2) {
                // 两个字同码的全拼很多，只给基础分和个人简拼偏好分。
                c.score += .20 + .8*ninePreference;
                if (aligned == null || c.score > aligned.score) aligned = c;
                continue;
            }
            c.score += t9 ? .42 : .72 + .95 * habit;
            // Score the complete prefix before the asynchronous neural pass.
            // A common suffix of a different homophone can still compete.
            if (!repeated && preferChat && smartInput() && c.text.length() >= 3) {
                String head = c.text.substring(0, c.text.length()-1);
                String ch = c.text.substring(c.text.length()-1);
                double link = dialogue.transition(head, ch, unigram(ch));
                c.score += .95 * link;
                // 卷舌声母有两个键的证据。单键也保留有接续证据的同码词，如“谢谢”和“这些”。
                if (t9 && chat.contains(head)) {
                    if (last.onset.length()==2) c.score += .32 * link;
                    else if (!head.equals(last.text)) c.score += .17 * link;
                }
            }
            if (c.text.startsWith(last.text)) {
                c.score += t9 ? .95 : .50;
                // 九键的最后一个数字可能对应三四个声母。已拼完的常用词
                // 越可信，越应保留它，尤其是新声母刚好也能拼成 o、a、e 时。
                if (t9 && preferChat && last.text.length()>1)
                    c.score+=Math.min(1.65,chat.bonus(last.text,last.lm,offerStarters && queryPrevious==null));
            }
            if (aligned == null || c.score > aligned.score) aligned = c;
        }
        // 九键同码可能是完整音节。保留原来的票选和部分词，避免重建一个同名的候选。
        if (t9) {
            if (aligned != null) Collections.sort(list,BY_CAND);
            return;
        }
        double cap = aligned != null ? aligned.score : list.isEmpty() ? last.score : list.get(0).score;
        // 点击前半段只消耗已选拼音。保留 m 后，下一次选词仍能合并上屏。
        if (repeat != null) {
            repeat.score = Math.max(cap - 1.8, Math.min(cap + 1.9, repeat.score - 1.35*habit));
            list.add(repeat);
        } else {
            double margin = last.text.length() == 1 ? 5.2 : 2.8;
            Candidate partial = new Candidate(last.text, last.text, last.cut, cap - margin, last.ids, last.lm, false);
            list.add(partial);
        }
        Collections.sort(list, BY_CAND);
    }

    /** 用同一个候选模型补回束搜索剪掉的末字。只允许读音匹配的真实词条进入候选。 */
    private void extendLastInitial(LastInitial last, List<Candidate> list, String context) {
        // A single syllable is too ambiguous to anchor a new word. Let the
        // existing dictionary homophones compete before inventing any split.
        if (last == null || last.text == null || last.text.length() < 2 || !smartInput()
                || list.isEmpty() || isDigit(last.onset.charAt(0)) != t9) return;
        double best = Double.NEGATIVE_INFINITY;
        HashSet<String> seen = new HashSet<>();
        for (Candidate c : list) {
            seen.add(c.text);
            if (c.finalInitial && c.text.startsWith(last.text)) best = Math.max(best, c.score);
        }
        if (!Double.isFinite(best) || best < list.get(0).score - 5) return;
        float[] next = neural.nextLogProbs(context + last.text);
        if (next == null) return;
        int added = 0;
        String prev = words.get(last.ids[last.ids.length - 1]);
        for (String ch : neural.topNext(next, 80)) {
            String name = singleReading.get(ch);
            if (name == null || name.length() < 2 || !(t9 ? toT9(name) : name).startsWith(last.onset)) continue;
            String text = last.text + ch;
            if (!seen.add(text) || WordPack.suppressedWords.contains(text)) continue;
            int id = findEntry(ch, name);
            if (id < 0 || hidden(id) || rareHidden(id) || unigram(ch) < -12.5) continue;
            int[] ids = java.util.Arrays.copyOf(last.ids, last.ids.length + 1);
            ids[ids.length - 1] = id;
            double lm = logpId(prev, id);
            double prior = Math.max(best - 3.2, Math.min(best - .68, last.score + lm));
            Candidate c = new Candidate(text, text, last.code.length(), prior, ids, last.lm + lm, false);
            c.omitted = 1;
            c.finalInitial = true;
            if (!list.isEmpty()) c.origin = list.get(0).origin;
            list.add(c);
            if (++added == 5) break;
        }
        if (added > 0) Collections.sort(list, BY_CAND);
    }

    // Once the six general paths fill up, keep a few attested last-syllable
    // paths as well. Use only real terminal edges, including any T9 locks.
    private boolean linkedEnding(LastInitial last, St state, String text) {
        Edge tail=state.via;
        if (tail==null || !tail.tail || tail.entry<0 || text.length()<3) return false;
        if (state.bi!=last.cut) last=last.retro;
        if (last==null || state.bi!=last.cut || last.text==null || text.length()!=last.text.length()+1
                || !text.startsWith(last.text)) return false;
        String word=words.get(tail.entry);
        return word.length()==1 && dialogue.transition(last.text,word,unigram(word))>0;
    }

    /** A four-syllable idiom may have 12 or more keystrokes. Decide by
     * the shortest uncorrected alignment before using sentence-length bonuses. */
    private boolean shortAlignment(ArrayList<Seg>[] lat) {
        int n=lat.length-1;
        if (n>maxSylLen*4+3) return false;
        int[] steps=new int[n+1];
        java.util.Arrays.fill(steps,5);
        steps[0]=0;
        for (int i=0; i<n; i++) if (steps[i]<=4)
            for (Seg part : lat[i]) if (part.cost==0)
                steps[part.end]=Math.min(steps[part.end],steps[i]+(part.text.isEmpty() ? 0 : 1));
        return steps[n]<=4;
    }

    // For each two-initial dictionary bucket index the second digit of
    // the *complete* syllable. Only static reading IDs are retained. The
    // caller still checks the entire spelling, visibility and suffix.
    private final java.util.IdentityHashMap<int[],int[][]> pairBuckets=new java.util.IdentityHashMap<>();

    private int[] pairIds(int[] bucket,int side,char digit) {
        int[][] index=pairBuckets.get(bucket);
        if (index==null) {
            index=new int[20][];
            pairBuckets.put(bucket,index);
        }
        int slot=side*10+digit-'0';
        if (index[slot]==null) {
            int[] ids=new int[bucket.length];
            int size=0;
            for (int id:bucket) {
                short[] pair=syls.get(id);
                if (pair.length!=2) continue;
                String syllable=sylDigits.get(pair[side]);
                if (syllable.length()>=2 && syllable.charAt(1)==digit) ids[size++]=id;
            }
            index[slot]=java.util.Arrays.copyOf(ids,size);
        }
        return index[slot];
    }

    // A single omitted final inside a two-syllable word often cannot
    // be recovered by guessing one isolated character (y + zhi, mei + n).
    // Match one complete reading on either side of that initial and bound
    // the fan-out for each endpoint. This path is never used by full inputs.
    private void mixedPairs(String in, int i, ArrayList<Edge> out, double[] suffix) {
        int n=in.length();
        if (i+2>=n || !isDigit(in.charAt(i))) return;
        int before=out.size();
        for (int cut=i+1; cut<=i+maxSylLen && cut<n && isDigit(in.charAt(cut)); cut++) {
            if (cut>i+1 && (!t9Codes.contains(in.substring(i,cut)) || !Double.isFinite(suffix[cut+1]))) continue;
            int[] bucket=byInitT9.get(in.substring(i,i+1)+in.charAt(cut));
            if (bucket==null) continue;
            int side=cut==i+1 ? 1 : 0;
            char second=in.charAt(i+1+side);
            if (!isDigit(second)) continue;
            for (int id : pairIds(bucket,side,second)) {
                short[] pair=syls.get(id);
                String left=sylDigits.get(pair[0]), right=sylDigits.get(pair[1]);
                int end=cut+1;
                if (cut==i+1) {
                    end=cut+right.length();
                    if (left.length()<2 || right.length()<2 || end>n || !Double.isFinite(suffix[end])
                            || !in.startsWith(right,cut)) continue;
                } else if (right.length()<2 || left.length()!=cut-i || !in.startsWith(left,i)) continue;
                if (hidden(id) || rareHidden(id)) continue;
                out.add(new Edge(end,id,1,false,0));
            }
        }
        if (out.size()-before>36) {
            List<Edge> extra=out.subList(before,out.size());
            Collections.sort(extra,new Comparator<Edge>() {
                public int compare(Edge a, Edge b) { return Double.compare(prior(b),prior(a)); }
            });
            int[] counts=new int[maxSylLen+2];
            int keep=before;
            for (int k=before;k<out.size();k++) {
                Edge e=out.get(k);
                if (counts[e.end-i]++<16) out.set(keep++,e);
            }
            out.subList(keep,out.size()).clear();
        }
    }

    // The same one- and two-digit buckets can contain thousands of entries.
    // Only cache the static shortlist. User entries and learned rare words
    // must recheck visibility on every query, including in private fields.
    private final HashMap<String,int[]> bridgeCache=new HashMap<>();

    private int[] bridgeWords(String digits,boolean opening) {
        String key=preferChat ? (opening ? "+"+digits : digits) : "-"+digits;
        int[] cached=bridgeCache.get(key);
        if (cached!=null) return cached;
        int[] ids=byInitT9.get(digits);
        if (ids==null) return null;
        int[] best=new int[24];
        double[] weight=new double[best.length];
        boolean fixed=true;
        int size=0;
        for (int id:ids) {
            if (syls.get(id).length!=digits.length()) continue;
            if (userOnly.get(id) || rareIds.get(id) || dead.get(id)) fixed=false;
            if (hidden(id) || rareHidden(id)) continue;
            double base=uniCache[id]+defaultGain(id);
            double score=base+readCache[id]+(preferChat ? chat.bonus(words.get(id),base,opening) : 0);
            if (size==best.length && score<=weight[size-1]) continue;
            int p=Math.min(best.length-1,size);
            while (p>0 && weight[p-1]<score) {
                weight[p]=weight[p-1]; best[p]=best[p-1]; p--;
            }
            weight[p]=score;
            best[p]=id;
            size=Math.min(size+1,best.length);
        }
        int[] result=java.util.Arrays.copyOf(best,size);
        if (fixed) {
            if (bridgeCache.size()>=512) bridgeCache.clear();
            bridgeCache.put(key,result);
        }
        return result;
    }

    /** A long nine-key sequence with an abbreviated word in the middle
     * can have no path through the complete syllables. Only in that case
     * bridge the gap from the word-initial index. No recursive expansion. */
    private void bridgeNine(String input, ArrayList<Edge>[] edges, double[] suffix, long now) {
        int n=input.length();
        ensureCaches();
        for (int i=n-1; i>=0; i--) {
            if (input.charAt(i)=='\'') { suffix[i]=suffix[i+1]; continue; }
            if (Double.isFinite(suffix[i])) {
                mixedPairs(input,i,edges[i],suffix);
                continue;
            }
            for (int j=i+1; j<=n && j<=i+4 && isDigit(input.charAt(j-1)); j++) {
                if (!Double.isFinite(suffix[j])) continue;
                int[] ids=bridgeWords(input.substring(i,j),i==0);
                if (ids==null) continue;
                for (int id:ids) edges[i].add(new Edge(j,id,j-i,false,0));
            }
            mixedPairs(input,i,edges[i],suffix);
            for (Edge edge : edges[i]) if (Double.isFinite(suffix[edge.end]))
                suffix[i]=Math.max(suffix[i],wordScore(null,edge,now)[0]+suffix[edge.end]);
        }
    }

    // Keep complete replies and dictionary idioms reachable at the start
    // of a message. A hidden word should not block sentence search.
    private boolean hasWholeReading(String in) {
        if (chat.replies(in)!=null || !general.terms.matches(in).isEmpty()) return true;
        int[] matches=byInit.get(in);
        if (matches!=null) for (int id:matches)
            if (!hidden(id) && !rareHidden(id)) return true;
        return false;
    }

    // Only compete with cuts from which the rest of the input still decodes.
    private static HashSet<Integer> literalPrefixes(List<Edge> edges, double[] suffix) {
        HashSet<Integer> ids = new HashSet<>();
        for (Edge e : edges) {
            if (e.entry >= 0 && e.end < suffix.length - 1 && e.cost == 0 && e.nAbbrev == 0
                    && !e.tail && e.alternate == null && Double.isFinite(suffix[e.end])) ids.add(e.entry);
        }
        return ids;
    }

    private ArrayList<Candidate> queryCore(String in, LastInitial last, DailyWords.Scores scores,
                                           WordRepair.Query edits, boolean abbreviatedOpening, Prefixes prefixes) {
        int n = in.length();
        boolean parsable = fullParse(in, true);
        curFuzzyPenalty = parsable ? fuzzyPenaltyParsable : fuzzyPenaltyBroken;
        curFullSpelled = parsable;
        // 整串只有声母（nh、bzd）：明显是有意简拼，降低简拼罚分，也不按"打错"去改
        curPure = !t9 && isPureInitials(in);
        curAbbrevPenalty = curPure ? abbrevPenaltyPure : abbrevPenalty;
        // An abbreviation can stand for a multi-word sentence. Keep enough
        // aligned words for the context to participate *before* beam pruning.
        boolean phrase = !parsable && sentence!=null && in.indexOf('\'')<0 && (abbreviatedOpening
                || scores!=null && scores.length>=3 && assistTyping() && n>=(curPure ? 4 : 5));
        // Approved and installed terms join the list after beam search.
        // Retain the ordinary score scale when one covers this spelling.
        if (phrase && (!queryPack.mixedMatches(in).isEmpty() || !personal.terms.mixedMatches(in).isEmpty()))
            phrase=false;
        // A swapped, repeated, missing or adjacent letter can look like
        // several initials. Protect the one-edit word before adding the
        // sentence length bonus. A generic extra-key guess is too weak.
        if (phrase && !curPure && edits!=null) {
            for (WordRepair.Match m:edits.matches()) {
                if (m.cost<WordRepair.EXTRA_KEY && !rareHidden(m.id) && !hidden(m.id)) {
                    phrase=false;
                    break;
                }
            }
        }
        boolean joint=phrase && daily.canScorePaths();
        // In a long composition a homophone can get evicted several words
        // before its disambiguating suffix arrives. Keep four more competing
        // paths, only where the second pass is available to compare them.
        boolean longPath=n>=(joint && curPure ? 11 : 24) && n<=64 && !privacy && preferChat
                && offerNext && alpha>0 && daily!=null && daily.canScorePaths()
                && (scores!=null && scores.length>=3 || offerStarters && fullContext().isEmpty());
        int width=longPath ? Math.max(beam,12) : beam;
        int sentenceLimit=joint ? Math.max(nbest,18) : longPath ? Math.max(nbest,12) : nbest;
        gainMemo.clear();
        ArrayList<Candidate> result = new ArrayList<>();
        if (n == 0) return result;
        long now = System.currentTimeMillis() / 1000;
        ArrayList<Seg>[] lat = lattice(in);
        @SuppressWarnings("unchecked") ArrayList<Edge>[] edges = new ArrayList[n + 1];
        for (int i = 0; i <= n; i++) edges[i] = new ArrayList<>();
        ArrayList<Seg> segs = new ArrayList<>();
        WordPack[] packs = privacy ? new WordPack[]{general.terms}
                : new WordPack[]{general.terms, queryPack, personal.terms};
        for (int s = 0; s < n; s++) if (in.charAt(s) != '\'') {
            edges[s] = edgesFrom(in, s, lat, segs, phrase);
            if (!rareIds.isEmpty()) {
                java.util.Iterator<Edge> it = edges[s].iterator();
                while (it.hasNext()) if (rareHidden(it.next().entry)) it.remove();
            }
            if (!curPure) addOverlayEdges(in, s, edges[s], packs);
        }

        boolean shortNine = t9 && n <= maxSylLen;
        boolean singleCode = shortNine || (n <= maxSylLen && sylId.containsKey(in));
        boolean openingInitial=curPure && n==1 && !singleCode && preferChat && !privacy && fullContext().isEmpty();
        double[] suf = new double[n + 1];
        java.util.Arrays.fill(suf, Double.NEGATIVE_INFINITY);
        suf[n] = 0;
        for (int i = n - 1; i >= 0; i--) {
            if (in.charAt(i) == '\'') { suf[i] = suf[i + 1]; continue; }
            for (Edge e : edges[i]) {
                if (Double.isInfinite(suf[e.end])) continue;
                suf[i] = Math.max(suf[i], wordScore(null, e, now, singleCode && (i > 0 || e.end < n))[0] + suf[e.end]);
            }
        }

        boolean mixedNine=t9 && n>maxWordSyl && n<=160 && !Double.isFinite(suf[0]) && smartInput();
        if (mixedNine) {
            curAbbrevPenalty=1.5-.5*ninePreference;
            bridgeNine(in,edges,suf,now);
        }
        String prev0 = prevWord();
        double blend = (n>=12 || mixedNine) && !curPure && preferChat && !privacy && sentence!=null
                && (t9 || parsable || !shortAlignment(lat)) ? (mixedNine ? .67 : SENTENCE) : 0;
        double lengthBonus=mixedNine ? .90 : !parsable && !t9 ? MIXED_CHAR : FULL_CHAR;
        if (phrase && blend==0) {
            blend=curPure ? .73 : .69;
            lengthBonus=curPure ? 1.80 : 2.50;
        }
        @SuppressWarnings("unchecked") ArrayList<St>[] dp = new ArrayList[n + 1];
        for (int i = 0; i <= n; i++) dp[i] = new ArrayList<>();
        dp[0].add(new St(0, 0, -1, -1, null));
        String[] previous = new String[width];
        int[] same = new int[width];
        double[][] step = new double[width][2];
        Left[] states=new Left[width];
        for (int j=0;j<width;j++) states[j]=new Left();
        ensureCaches();
        for (int i = 0; i < n; i++) {
            if (dp[i].isEmpty()) continue;
            if (blend>0) for (St st : dp[i]) {
                if (st.bi<0) st.history=sentence.advance(0,fullContext());
                else {
                    int prev=dp[st.bi].get(st.bk).history;
                    st.history=st.via==null ? prev : sentence.advance(prev,word(st.via));
                }
            }
            if (in.charAt(i) == '\'') {
                for (int k = 0; k < dp[i].size(); k++) {
                    St st = dp[i].get(k);
                    push(width,dp[i+1],i+1==n,st.score,st.lm,i,k,null);
                }
                continue;
            }
            // Many paths differ earlier in the sentence but share both the preceding
            // word and the last two characters. Score each distinct context just once.
            for (int k=0; k<dp[i].size(); k++) {
                St st=dp[i].get(k), at=st;
                while (at.via==null && at.bi>=0) at=dp[at.bi].get(at.bk);
                previous[k]=at.via==null ? prev0 : word(at.via);
                same[k]=k;
                for (int j=0; j<k; j++) if (previous[k]==previous[j] && st.history==dp[i].get(j).history) {
                    same[k]=j;
                    break;
                }
                if (same[k]==k) states[k].reset(previous[k]);
            }
            for (Edge e : edges[i]) {
                if (Double.isInfinite(suf[e.end])) continue;
                // Every incoming path uses the same reading and unigram.
                double base=e.overlay==null ? spellingPrior(e,singleCode && (i>0 || e.end<n)) : 0;
                for (int k=0; k<dp[i].size(); k++) {
                    St st=dp[i].get(k);
                    if (same[k]==k) {
                        double[] ws=step[k];
                        wordScore(previous[k],e,now,states[k],ws,base);
                        // A lone initial has no preceding syllable. Use the
                        // ordinary character calibration also for this case.
                        // Strong negative adjustments already enter spellingPrior.
                        if (openingInitial && e.tail && e.entry>=0) {
                            double gain=defaultGain(e.entry);
                            if (gain>-1 && e.entry<baseEntries && words.get(e.entry).length()==1) {
                                ws[0]+=gain;
                                if (sentence!=null) ws[0]+=initialContextBonus(0,e.entry);
                            }
                        }
                        if (blend>0 && e.overlay==null) {
                            String term=words.get(e.entry);
                            // Compare an aligned whole word with a competing
                            // full syllable. Charging every omitted ending
                            // separately systematically favors the shorter cut.
                            if (mixedNine && i==0 && queryPrevious==null && offerStarters && e.nAbbrev>=2) {
                                ws[0]+=Math.min(2.0,.85*e.nAbbrev)
                                        +.50*chat.bonus(term,uniCache[e.entry],true);
                            }
                            double change=blend*(sentence.score(st.history,term)-ws[1]);
                            ws[0]+=change+lengthBonus*term.length();
                            ws[1]+=change;
                            if (phrase) {
                                // The daily model describes only the first
                                // word. Use the evolving history thereafter.
                                if (i==0 && scores!=null) {
                                    double p=scores.weight(term);
                                    if (p>0) ws[0]+=(joint ? .85 : .35)*Math.min(6,Math.log1p(p/Math.max(.00001,Math.exp(ws[1]))));
                                }
                                ws[0]+=.5*e.nAbbrev;
                            }
                        }
                    }
                    double[] ws=step[same[k]];
                    push(width,dp[e.end], e.end==n, st.score+ws[0], st.lm+ws[1], i,k,e);
                }
            }
        }
        if (last != null) {
            anchor(last, dp);
            if (last.retro != null) anchor(last.retro, dp);
        }
        Collections.sort(dp[n], BY_ST);
        if (prefixes != null) collectPrefixes(dp, prefixes);

        ArrayList<Candidate> cands = new ArrayList<>();
        // 相同词可能由不同长度的按键匹配（例如 shenm 的末尾简拼和 shenmo 的完整口语拼写）。
        // 只复用从同一条词边出发的整句分数，否则选中“什么”后可能多留下一个 o。
        HashMap<Edge, Object[]> bestByFirst = new HashMap<>();
        HashSet<String> seenSent = new HashSet<>();
        ArrayList<Edge> ent = new ArrayList<>();
        int limit=t9 && preferChat && last!=null ? Math.max(nbest+5,sentenceLimit) : sentenceLimit;
        for (St st : dp[n]) {
            ent.clear();
            St cur = st;
            while (true) {
                if (cur.via != null) ent.add(cur.via);
                if (cur.bi < 0) break;
                cur = dp[cur.bi].get(cur.bk);
            }
            if (ent.isEmpty()) continue;
            // dp[n] is already sorted. After the last sentence slot, only
            // the best path for a not-yet-seen first edge can still be used.
            Edge first=ent.get(ent.size()-1);
            if (seenSent.size()>=limit && (first.entry<0 || bestByFirst.containsKey(first))) continue;
            Collections.reverse(ent);
            StringBuilder t = new StringBuilder();
            boolean extension = false, corrected = false, alternate = false;
            for (Edge edge : ent) {
                t.append(word(edge));
                extension |= edge.overlay != null;
                alternate |= edge.alternate != null;
                corrected |= edge.alternate != null || edge.cost>0;
            }
            String text = t.toString();
            if (first.entry >= 0 && !bestByFirst.containsKey(first))
                bestByFirst.put(first, new Object[]{st.score, text, st.lm});
            if ((ent.size() > 1 || extension) && (seenSent.size()<sentenceLimit || t9 && preferChat && last!=null
                    && seenSent.size()<nbest+5 && linkedEnding(last,st,text)) && seenSent.add(text)) {
                int[] arr = new int[extension ? 0 : ent.size()];
                Candidate c = new Candidate(text, text, n, st.score, arr, st.lm, false);
                c.corrected = corrected;
                if (alternate) {
                    StringBuilder display = new StringBuilder();
                    for (Edge part : ent) {
                        if (display.length() > 0) display.append(' ');
                        if (part.alternate != null) display.append(part.alternate.form.reading);
                        else if (part.overlay != null) display.append(part.overlay.reading);
                        else appendReading(display, part.entry);
                    }
                    c.entered = display.toString().replace(' ', '\'');
                }
                if (extension) {
                    StringBuilder reading = new StringBuilder();
                    for (Edge part : ent) {
                        if (reading.length() > 0) reading.append('/');
                        if (part.overlay != null) reading.append(part.overlay.reading);
                        else appendReading(reading, part.entry);
                    }
                    c.extra = reading.toString();
                } else for (int q = 0; q < arr.length; q++) arr[q] = ent.get(q).entry;
                cands.add(c);
            }
        }

        double gap = 0;
        if (!dp[n].isEmpty() && !Double.isInfinite(suf[0])) gap = Math.max(0, suf[0] - dp[n].get(0).score);
        int first = 0;
        while (first < n && in.charAt(first) == '\'') first++;
        HashSet<Integer> spelled = null;
        for (Edge e : edges[first]) {
            if (e.overlay != null) continue; // only consume complete overlay paths
            if (Double.isInfinite(suf[e.end])) continue;
            // A cheaper suffix must not let a typo path swallow the start of
            // the next syllable (hua + fen vs. huaf -> hua + en). Keep typo
            // paths for sentences and for words with no viable literal cut.
            if (!t9 && e.cost > 0 && e.end < n) {
                if (spelled == null) spelled = literalPrefixes(edges[first], suf);
                if (spelled.contains(e.entry)) continue;
            }
            double[] ws = wordScore(prev0, e, now, singleCode && e.end < n);
            double partial = e.end < n ? partialPenalty : 0;
            String w = words.get(e.entry);
            Object[] p = bestByFirst.get(e);
            double est; String evalText; double lmPart;
            if (p != null) { est = (Double) p[0]; evalText = (String) p[1]; lmPart = (Double) p[2]; }
            else { est = ws[0] + suf[e.end] - gap; evalText = w; lmPart = ws[1]; }
            Candidate item = new Candidate(w, evalText, e.end, est - partial, new int[]{e.entry}, lmPart, false);
            item.corrected = e.alternate != null || e.cost>0;
            if (e.alternate!=null) item.entered = e.alternate.form.reading.replace(' ', '\'');
            cands.add(item);
        }

        HashMap<String, Candidate> best = new HashMap<>();
        for (Candidate c : cands) {
            Candidate o = best.get(c.text);
            // For a polyphonic character prefer the actual full syllable to
            // a higher-frequency partial reading (24 = ci, not just ch...).
            if (o != null && shortNine && c.text.length() == 1) {
                boolean exact = exactNineCharacter(c, in);
                if (exact != exactNineCharacter(o, in)) {
                    if (exact) best.put(c.text, c);
                    continue;
                }
            }
            if (o == null || o.score < c.score) best.put(c.text, c);
        }
        // 只覆盖开头一段的候选：没覆盖的输入越多罚得越重，长输入时短词不再挤到前面
        // （同一个词先按原分数选出最好的切法，再按长度罚分，避免为了少罚分换成更差的切法）
        for (Candidate c : best.values()) if (c.consumed < n) c.score -= uncoveredPenalty * (n - c.consumed);
        result.addAll(best.values());
        Collections.sort(result, BY_CAND);
        return result;
    }

    // ================= 纠错 =================

    public boolean correction = true;
    double editPenalty = 3.5;
    private static final String[] KB_ROWS = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
    private static final float[] KB_OFFSET = {0f, 0.5f, 1.5f};

    /** 两个字母在 QWERTY 键盘上的距离（以键宽为单位） */
    public static double keyDistance(char a, char b) {
        float[] pa = keyPos(a), pb = keyPos(b);
        if (pa == null || pb == null) return 9;
        double dx = pa[0] - pb[0], dy = pa[1] - pb[1];
        return Math.sqrt(dx * dx + dy * dy);
    }

    public static float[] keyPos(char c) {
        for (int r = 0; r < 3; r++) {
            int i = KB_ROWS[r].indexOf(c);
            if (i >= 0) return new float[]{i + KB_OFFSET[r], r};
        }
        return null;
    }

    /** true：在音节格里容错（可多处）；false：旧的整串单次编辑变体 */
    public boolean fuzzyLattice = true;
    /** 简拼：整串都是声母时的每音节罚分；只有辅音的叹词音节（n 嗯、m 呣、hm 噷）整音节匹配时的罚分 */
    /** 联想候选池大小（送去重排的个数） */
    public int predictPool = 16;
    /** 含用户自造词的候选使用的神经分比例 */
    public double userWordNeuralFactor = 0.3;
    public double multiWordBonus = 1.0;   // 完整拼出的多字词加分：EvalJvm 整句 70.5→71.0%，HabEval 全拼词 88.3→89.0%、缺省 39.8→41.5%，纯声母不变
    private boolean curFullSpelled;
    public double abbrevPenaltyPure = 1.5, interjPenalty = 4.0, pureWordPenalty = .75;
    private double curAbbrevPenalty = 2;
    private boolean curPure = false;

    static boolean isVowelless(String syl) {
        for (int i = 0; i < syl.length(); i++) if ("aeiouv".indexOf(syl.charAt(i)) >= 0) return false;
        return true;
    }

    /** 全是字母且没有元音（可含分隔符） */
    static boolean isPureInitials(String in) {
        boolean any = false;
        for (int i = 0; i < in.length(); i++) {
            char c = in.charAt(i);
            if (c == '\'') continue;
            if (c < 'a' || c > 'z' || "aeiouv".indexOf(c) >= 0) return false;
            any = true;
        }
        return any;
    }
    /** 容错罚分：输入本身能切成合法拼音时用高罚分（多半没打错），切不通时用低罚分 */
    public double fuzzyPenaltyParsable = 8.0, fuzzyPenaltyBroken = 5.0;
    private double curFuzzyPenalty = 3.5;
    private final HashMap<String, List<Object[]>> fuzzyCache = new HashMap<>();

    /** 与 piece 相差一次编辑的音节及代价：相邻键替换、漏打、多打（连按更便宜）、相邻颠倒 */
    private List<Object[]> fuzzy(String piece) {
        List<Object[]> hit = fuzzyCache.get(piece);
        if (hit != null) return hit;
        HashMap<String, Double> best = new HashMap<>();
        fzPiece = piece;
        int L = piece.length();
        for (int k = 0; k < L; k++) {
            char c = piece.charAt(k);
            for (char d = 'a'; d <= 'z'; d++) {
                if (d == c) continue;
                double dist = keyDistance(c, d);
                if (dist > 1.2) continue;
                fz(best, piece.substring(0, k) + d + piece.substring(k + 1), 0.6 + 0.4 * dist);
            }
            String del = piece.substring(0, k) + piece.substring(k + 1);
            if (del.length() >= 2) fz(best, del, (k > 0 && piece.charAt(k - 1) == c) ? 0.6 : 1.0);
            if (k + 1 < L) fz(best, piece.substring(0, k) + piece.charAt(k + 1) + c + piece.substring(k + 2), 0.9);
        }
        for (int k = 0; k <= L; k++) {
            // 漏打；句中漏掉声母只在韵母开头时考虑（zhonguo → zhong guo），避免切分爆炸
            if (k == 0 && "aeiouv".indexOf(piece.charAt(0)) < 0) continue;
            for (char d = 'a'; d <= 'z'; d++) fz(best, piece.substring(0, k) + d + piece.substring(k), k == 0 ? 1.2 : 1.0);
        }
        hit = new ArrayList<>();
        for (java.util.Map.Entry<String, Double> e : best.entrySet()) hit.add(new Object[]{e.getKey(), e.getValue()});
        if (fuzzyCache.size() > 20000) fuzzyCache.clear();
        fuzzyCache.put(piece, hit);
        return hit;
    }

    /** 纠错代价按声母/韵母区分：声母是推断的主要依据，改动声母代价高，改动韵母代价低 */
    public double initialEditFactor = 1.0, finalEditFactor = 1.0;

    static String initialOf(String syl) {
        if (syl.length() >= 2 && (syl.startsWith("zh") || syl.startsWith("ch") || syl.startsWith("sh"))) return syl.substring(0, 2);
        return syl.isEmpty() || "aeiouv".indexOf(syl.charAt(0)) >= 0 ? "" : syl.substring(0, 1);
    }

    private String fzPiece;   // 当前正在生成变体的原片段

    private void fz(HashMap<String, Double> best, String v, double cost) {
        if (v.length() < 2 || !sylId.containsKey(v)) return;
        if (fzPiece != null) cost *= initialOf(v).equals(initialOf(fzPiece)) ? finalEditFactor : initialEditFactor;
        Double o = best.get(v);
        if (o == null || cost < o) best.put(v, cost);
    }

    /** 能否只用完整音节切完（allowTail：末尾允许未打完的音节） */
    boolean fullParse(String in, boolean allowTail) {
        return fullParse(in, allowTail, true);
    }

    private boolean fullParse(String in, boolean allowTail, boolean allowInterjection) {
        int n = in.length();
        boolean[] reach = new boolean[n + 1];
        reach[0] = true;
        for (int i = 0; i < n; i++) {
            if (!reach[i]) continue;
            if (in.charAt(i) == '\'') { reach[i + 1] = true; continue; }
            for (int j = i + 1; j <= Math.min(n, i + maxSylLen); j++) {
                String piece = in.substring(i, j);
                if (sylId.containsKey(piece) && (allowInterjection || !isVowelless(piece))) reach[j] = true;
                else if (allowTail && j == n && prefixes.contains(piece)) reach[j] = true;
            }
        }
        return reach[n];
    }

    /** 单步编辑的纠错变体：相邻键替换、多按一个键、相邻颠倒。返回 [变体, 代价]，最多 3 个 */
    List<String[]> correctionVariants(String in) {
        ArrayList<Object[]> vs = new ArrayList<>();
        int n = in.length();
        boolean ok = fullParse(in, true);
        // 输入本身能切分时只检查最后一个键（最常见的误触），否则检查所有位置
        int from = ok ? n - 1 : 0;
        HashSet<String> seen = new HashSet<>();
        for (int i = from; i < n; i++) {
            char c = in.charAt(i);
            if (c == '\'') continue;
            for (char d = 'a'; d <= 'z'; d++) {
                if (d == c) continue;
                double dist = keyDistance(c, d);
                if (dist > 1.2) continue;
                String v = in.substring(0, i) + d + in.substring(i + 1);
                double cost = 0.6 + 0.4 * dist + 0.1 * (n - 1 - i) / Math.max(1, n);
                if (seen.add(v) && fullParse(v, false)) vs.add(new Object[]{v, cost});
            }
            if (!ok) {
                String del = in.substring(0, i) + in.substring(i + 1);
                // 连按同一个键（jj）最常见，代价更低
                double dc = (i > 0 && in.charAt(i - 1) == c) ? 0.7 : 1.2;
                if (!del.isEmpty() && seen.add(del) && fullParse(del, false)) vs.add(new Object[]{del, dc});
                if (i + 1 < n) {
                    String tr = in.substring(0, i) + in.charAt(i + 1) + c + in.substring(i + 2);
                    if (seen.add(tr) && fullParse(tr, false)) vs.add(new Object[]{tr, 1.0});
                }
            }
        }
        Collections.sort(vs, new Comparator<Object[]>() {
            public int compare(Object[] a, Object[] b) { return Double.compare((Double) a[1], (Double) b[1]); }
        });
        ArrayList<String[]> out = new ArrayList<>();
        for (int i = 0; i < Math.min(4, vs.size()); i++) out.add(new String[]{(String) vs.get(i)[0], String.valueOf(vs.get(i)[1])});
        return out;
    }

    // ================= 下一个键的概率（供键盘做触摸纠错） =================

    private final HashMap<String, Double> sylPrefixFreq = new HashMap<>();
    private double[] sylFreq = new double[0];

    // 音节转移（词内相邻音节，按词频加权）与词首音节频率：让"下一个键"的概率看上一个音节
    private float[][] sylNext = new float[0][];
    private double[] sylStart = new double[0];
    private final HashMap<String, int[]> sylByPrefix = new HashMap<>();
    static boolean keyPriorContext = true;

    private static void addSyllablePrefix(HashMap<String, ArrayList<Integer>> index, String prefix, int id) {
        ArrayList<Integer> list = index.get(prefix);
        if (list == null) index.put(prefix, list = new ArrayList<>());
        list.add(id);
    }

    private void buildSylPrefixFreq() {
        double[] sf = new double[sylNames.size()];
        sylFreq = sf;
        int ns = sylNames.size();
        double[] start = new double[ns];
        float[][] next = new float[ns][];
        for (int id = 0; id < words.size(); id++) {
            short[] sy = syls.get(id);
            if (sy.length == 1) sf[sy[0]] += freq[id];
            if (sy.length == 0) continue;
            start[sy[0]] += freq[id];
            for (int k = 0; k + 1 < sy.length; k++) {
                if (next[sy[k]] == null) next[sy[k]] = new float[ns];
                next[sy[k]][sy[k + 1]] += freq[id];
            }
        }
        for (float[] row : next) if (row != null) {
            double t = 0;
            for (float v : row) t += v;
            if (t > 0) for (int i = 0; i < row.length; i++) row[i] /= t;
        }
        sylNext = next;
        double st = 0;
        for (double v : start) st += v;
        for (int i = 0; i < ns; i++) start[i] = st > 0 ? start[i] / st : 0;
        sylStart = start;
        HashMap<String, ArrayList<Integer>> byPre = new HashMap<>();
        for (int i = 0; i < ns; i++) {
            String n = sylNames.get(i);
            for (int k = 0; k < n.length(); k++) addSyllablePrefix(byPre, n.substring(0,k), i);
            // nu、lu 后的 e 与 nv、lv 后的 e 共用读音统计，不重复累加开头的 n、l。
            String alias = ueSpelling(n);
            if (!alias.equals(n) && sylId.get(alias)==i) {
                addSyllablePrefix(byPre, alias.substring(0,2), i);
                sylPrefixFreq.put(alias, sf[i]+1);
            }
        }
        sylByPrefix.clear();
        for (java.util.Map.Entry<String, ArrayList<Integer>> en : byPre.entrySet()) {
            int[] a = new int[en.getValue().size()];
            for (int i = 0; i < a.length; i++) a[i] = en.getValue().get(i);
            sylByPrefix.put(en.getKey(), a);
        }
        for (int i = 0; i < sf.length; i++) {
            String s = sylNames.get(i);
            for (int k = 1; k <= s.length(); k++) {
                String p = s.substring(0, k);
                Double o = sylPrefixFreq.get(p);
                sylPrefixFreq.put(p, (o == null ? 0 : o) + sf[i] + 1);
            }
        }
    }

    /** P(下一个字母 | 当前拼音串)，26 维，已与均匀分布平滑 */
    public float[] nextLetterPrior(String raw) {
        String in = normalize(raw).replace("'", "");
        int n = in.length();
        boolean[] reach = new boolean[n + 1];
        reach[0] = true;
        for (int i = 0; i < n; i++) {
            if (!reach[i]) continue;
            for (int j = i + 1; j <= Math.min(n, i + maxSylLen); j++) if (sylId.containsKey(in.substring(i, j))) reach[j] = true;
        }
        double[] w = new double[26];
        HashSet<String> tails = new HashSet<>();
        for (int p = 0; p <= n; p++) if (reach[p]) tails.add(in.substring(p));
        for (String t : tails) {
            for (int c = 0; c < 26; c++) {
                Double f = sylPrefixFreq.get(t + (char) ('a' + c));
                if (f != null) w[c] += f;
            }
        }
        double tot = 0;
        for (double x : w) tot += x;
        if (keyPriorContext && sylNext.length > 0) {
            // 上一个音节 → 下一个音节的转移：在每个可达切分点，按"上一个音节"给以 tail 开头的音节加权
            double[] v = new double[26];
            for (int p = 0; p <= n; p++) {
                if (!reach[p]) continue;
                String tail = in.substring(p);
                int[] cand = sylByPrefix.get(tail);
                if (cand == null) continue;
                ArrayList<Integer> prevs = new ArrayList<>();
                for (int j = Math.max(0, p - maxSylLen); j < p; j++) {
                    if (!reach[j]) continue;
                    Short id = sylId.get(in.substring(j, p));
                    if (id != null) prevs.add((int) id);
                }
                for (int t : cand) {
                    double pr = 0;
                    int used = 0;
                    for (int pv : prevs) if (sylNext[pv] != null) { pr += sylNext[pv][t]; used++; }
                    pr = used > 0 ? pr / used : sylStart[t];
                    v[sylNames.get(t).charAt(tail.length()) - 'a'] += pr;
                }
            }
            double vt = 0;
            for (double x : v) vt += x;
            if (vt > 0 && tot > 0) {
                for (int c = 0; c < 26; c++) w[c] = 0.5 * w[c] / tot + 0.5 * v[c] / vt;
                tot = 1;
            }
        }
        float[] out = new float[26];
        for (int c = 0; c < 26; c++) out[c] = (float) (tot > 0 ? 0.85 * w[c] / tot + 0.15 / 26 : 1.0 / 26);
        return out;
    }

    // ================= 九键 =================

    private static final String T9_KEYS = "22233344455566677778889999"; // a..z
    private static final HashSet<String> T9_INIT = new HashSet<>();
    static { for (String s : "2 3 4 5 6 7 8 9 94 24 74".split(" ")) T9_INIT.add(s); }
    private final ArrayList<String> sylDigits = new ArrayList<>();
    private final HashSet<String> t9Codes = new HashSet<>();
    private final HashSet<String> t9Prefixes = new HashSet<>();
    private final HashMap<String, int[]> byInitT9 = new HashMap<>();
    private final HashMap<String, ArrayList<String>> t9SylByCode = new HashMap<>();
    private final HashMap<String, int[]> byCodeT9 = new HashMap<>();

    private String codeKey(short[] sy) {
        StringBuilder b = new StringBuilder();
        for (short x : sy) { if (b.length() > 0) b.append('\''); b.append(sylDigits.get(x)); }
        return b.toString();
    }

    static boolean isDigit(char c) { return c >= '0' && c <= '9'; }
    static char t9Digit(char c) { return c >= 'a' && c <= 'z' ? T9_KEYS.charAt(c - 'a') : c; }
    public static String toT9(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) b.append(t9Digit(s.charAt(i)));
        return b.toString();
    }

    // The same digits can be a sequence of initials AND a full spelling.
    // Give every complete syllabification priority, even when its candidate
    // has already been pruned by the first-pass word beam.
    private boolean fullNineSpelling(String code) {
        int n=code.length();
        boolean[] reachable=new boolean[n+1];
        reachable[0]=true;
        for (int i=0;i<n;i++) if (reachable[i]) {
            for (int j=i+1;j<=Math.min(n,i+maxSylLen);j++) {
                if (!reachable[j] && t9Codes.contains(code.substring(i,j))) reachable[j]=true;
            }
            if (reachable[n]) return true;
        }
        return false;
    }

    private void buildT9() {
        sylDigits.clear();
        for (String sy : sylNames) {
            String d = toT9(sy);
            sylDigits.add(d);
            t9Codes.add(d);
            for (int k = 1; k < d.length(); k++) t9Prefixes.add(d.substring(0, k));
            ArrayList<String> l = t9SylByCode.get(d);
            if (l == null) { l = new ArrayList<>(); t9SylByCode.put(d, l); }
            l.add(ueSpelling(sy));
        }
        // 同码音节按单字频率排序
        for (ArrayList<String> l : t9SylByCode.values()) {
            Collections.sort(l, new Comparator<String>() {
                public int compare(String a, String b) {
                    return Double.compare(sylFreq[sylId.get(b)], sylFreq[sylId.get(a)]);
                }
            });
        }
        HashMap<String, ArrayList<Integer>> ctmp = new HashMap<>();
        for (int id = 0; id < words.size(); id++) {
            String k = codeKey(syls.get(id));
            ArrayList<Integer> l = ctmp.get(k);
            if (l == null) { l = new ArrayList<>(); ctmp.put(k, l); }
            l.add(id);
        }
        for (java.util.Map.Entry<String, ArrayList<Integer>> e : ctmp.entrySet()) {
            int[] a = new int[e.getValue().size()];
            for (int i = 0; i < a.length; i++) a[i] = e.getValue().get(i);
            byCodeT9.put(e.getKey(), a);
        }
        HashMap<String, ArrayList<Integer>> tmp = new HashMap<>();
        for (java.util.Map.Entry<String, int[]> e : byInit.entrySet()) {
            String k = toT9(e.getKey());
            ArrayList<Integer> l = tmp.get(k);
            if (l == null) { l = new ArrayList<>(); tmp.put(k, l); }
            for (int id : e.getValue()) l.add(id);
        }
        for (java.util.Map.Entry<String, ArrayList<Integer>> e : tmp.entrySet()) {
            int[] a = new int[e.getValue().size()];
            for (int i = 0; i < a.length; i++) a[i] = e.getValue().get(i);
            byInitT9.put(e.getKey(), a);
        }
    }

    private String norm(String raw) {
        if (!t9) return normalize(raw);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '2' && c <= '9')) b.append(c);
            else if (c == '1' || c == '\'') b.append('\'');
            else if (c >= 'A' && c <= 'Z') b.append(Character.toLowerCase(c));
            else if (c == 'ü' || c == 'Ü') b.append('v');
        }
        return b.toString();
    }

    private void appendReading(StringBuilder reading, int id) {
        boolean first = true;
        for (short sy : syls.get(id)) {
            if (!first) reading.append(' ');
            reading.append(sylNames.get(sy));
            first = false;
        }
    }

    /** 候选由哪些词组成（评测用） */
    public List<String> wordsOf(Candidate c) {
        ArrayList<String> out = new ArrayList<>();
        if (c.extra != null) {
            int start = 0;
            for (String chunk : c.extra.split("/")) {
                int end = start + chunk.split(" ").length;
                if (end > c.text.length()) return Collections.singletonList(c.text);
                out.add(c.text.substring(start, end));
                start = end;
            }
            if (start != c.text.length()) return Collections.singletonList(c.text);
        }
        for (int id : c.entries) out.add(words.get(id));
        return out;
    }

    public String pinyinOf(Candidate c) {
        if (c.extra != null) return c.extra.replace('/', '\'').replace(' ', '\'');
        StringBuilder b = new StringBuilder();
        for (int id : c.entries) for (short sy : syls.get(id)) { if (b.length() > 0) b.append('\''); b.append(sylNames.get(sy)); }
        return b.toString();
    }

    /**
     * 九键左侧拼音栏：对输入中第一段未选定的数字串，列出可能的首音节（长的在前），
     * 返回 [起始位置, 数字长度, 音节...] 由调用方替换。没有数字段时返回空。
     */
    public List<String> t9Syllables(String raw, int[] spanOut) {
        String in = norm(raw);
        ArrayList<String> out = new ArrayList<>();
        int st = 0;
        while (st < in.length() && !isDigit(in.charAt(st))) st++;
        if (st >= in.length()) return out;
        int en = st;
        while (en < in.length() && isDigit(in.charAt(en))) en++;
        String d = in.substring(st, en);
        spanOut[0] = st;
        HashSet<String> seen = new HashSet<>();
        for (int len = Math.min(d.length(), 6); len >= 1; len--) {
            ArrayList<String> l = t9SylByCode.get(d.substring(0, len));
            if (l == null) continue;
            for (String sy : l) if (seen.add(sy)) out.add(sy);
        }
        // 首字母
        String letters = "abcdefghijklmnopqrstuvwxyz";
        for (int i = 0; i < 26; i++) {
            char c = letters.charAt(i);
            if (c == 'i' || c == 'u' || c == 'v') continue; // 不能作声母
            if (T9_KEYS.charAt(i) == d.charAt(0) && seen.add(String.valueOf(c))) out.add(String.valueOf(c));
        }
        return out;
    }

    boolean mayBeIncomplete(String in) {
        return !t9 && in.length() >= 2 && !fullParse(in, false, false);
    }

    /** 只处理无法按普通全拼切分的输入。仅扫描通用模型本来要打分的候选。 */
    IncompleteRanker.Input incompleteInput(String in, List<Candidate> cands) {
        if (privacy || t9 || cands.isEmpty() || in.length() < 2 || in.length() > 42
                || in.equals("zh") || in.equals("ch") || in.equals("sh")) return null;
        Candidate first = cands.get(0);
        // A fuzzy match can lead the preliminary beam, especially for mixed
        // input (e.g. c + shou). It must not disable reranking of the other
        // aligned words. Never award an initials bonus to the correction itself.
        if ((first.corrected && first.entered != null) || first.extra != null
                || (hasLiveCounts && user.knows(first.text))) return null;
        int count = 0;
        Candidate best = null;
        for (int i = 0; i < Math.min(rerankTop, cands.size()); i++) {
            Candidate c = cands.get(i);
            if (c.consumed != in.length() || c.text.length() < 2 || c.corrected || c.completion
                    || c.extra != null || c.entries.length == 0 || !c.evalText.equals(c.text)) {
                c.omitted = 0;
                continue;
            }
            if (c.omitted == 0 && WordPack.initialCount(in, pinyinOf(c).split("'"), true) > 0)
                c.omitted = -1;
            if (c.omitted == 0) continue;
            if (best == null) best = c;
            count++;
        }
        if (best == null) return null;
        return new IncompleteRanker.Input(in, fullParse(in, true, false), PredictionModel.atStart(fullContext()),
                count, first.omitted, first.score - best.score, best.omitted < 0, initialPreference);
    }

    // A single keystroke per character. Do not consume an apostrophe, a
    // locked T9 syllable, or a fully spelled syllable as several initials.
    private boolean initialSequence(String input) {
        int n=input.length();
        if (n<AlignedInitials.MIN || n>AlignedInitials.MAX) return false;
        // A short stem ending in a doubled key also matches a repeated tap.
        // Keep the existing repeat-aware decoder and exact phrase matches.
        if (n<7 && input.charAt(n-1)==input.charAt(n-2)) return false;
        int vowels=0;
        for (int i=0;i<n;i++) {
            char key=input.charAt(i);
            if (key<'a' || key>'z' || "iuv".indexOf(key)>=0) return false;
            if ("aeo".indexOf(key)>=0) vowels++;
        }
        return vowels*5<=n && (vowels==0 || !fullParse(input,true,false));
    }

    // Restore dictionary IDs, including the correct readings of polyphones.
    // Prefer a whole term to a row of single characters when learning from
    // a subsequent confirmed selection. This lookup never creates entries.
    private int[] alignedEntries(String text,String code,String[] expected,boolean tail) {
        return alignedEntries(text,code,expected,tail,null);
    }

    private int[] alignedEntries(String text,String code,String[] expected,boolean tail,KeySegments.Split split) {
        int n=text.length(), count=0, mask=wordSlots.length-1;
        int[] path=new int[n];
        for (int pos=0;pos<n;) {
            int pick=-1;
            for (int end=Math.min(n,pos+maxWordSyl);end>pos && pick<0;end--) {
                String term=text.substring(pos,end);
                slots: for (int slot=firstSlot(term,mask);wordSlots[slot]!=0;slot=(slot+1)&mask) {
                    int id=wordSlots[slot]-1;
                    if (id>=baseEntries || !term.equals(words.get(id)) || hidden(id) || rareHidden(id)) continue;
                    short[] py=syls.get(id);
                    if (py.length!=term.length()) continue;
                    for (int j=0;j<py.length;j++) {
                        int k=pos+j;
                        String sound=sylNames.get(py[j]);
                        if (split!=null) {
                            String actual=t9 ? sylDigits.get(py[j]) : sound;
                            if ((split.abbreviated&(1<<k))!=0 ? !actual.startsWith(split.parts[k])
                                    : !actual.equals(split.parts[k])) continue slots;
                        } else if (expected==null || tail && k==n-1) {
                            char typed=expected==null ? code.charAt(k) : code.charAt(code.length()-1);
                            if ((t9 ? t9Digit(sound.charAt(0)) : sound.charAt(0))!=typed) continue slots;
                        } else if (t9 ? !sylDigits.get(py[j]).equals(toT9(expected[k]))
                                : !sound.equals(expected[k])) continue slots;
                    }
                    if (pick<0 || freq[id]>freq[pick]) pick=id;
                }
            }
            if (pick<0) return null;
            path[count++]=pick;
            pos+=syls.get(pick).length;
        }
        return java.util.Arrays.copyOf(path,count);
    }

    // A vowel in an otherwise consonant-heavy code is ambiguous. "ng" can
    // be two initials, but is also the end of many long syllables. Preserve
    // a compact mixed reading or one edit of a complete pinyin spelling.
    // Merely having a correction in the beam is not evidence against a
    // sentence: a true initial sequence often has such paths too.
    private boolean compactReading(String code,Candidate head) {
        if (head.consumed!=code.length() || head.text.length()>=code.length()
                || isPureInitials(code)) return false;
        String reading=pinyinOf(head);
        if (head.text.length()*2>code.length()) {
            // A few initials followed by a long final syllable or its
            // unfinished prefix. Require every preceding onset to agree.
            int offset=0, pos=0;
            for (;;) {
                int end=reading.indexOf('\'',offset);
                if (end<0) break;
                if (end==offset || pos>=code.length() || code.charAt(pos++)!=reading.charAt(offset))
                    return false;
                offset=end+1;
            }
            int remaining=code.length()-pos;
            return pos>0 && remaining>=4 && reading.regionMatches(offset,code,pos,remaining);
        }
        if (!head.corrected && head.omitted>0) return true;
        String full=reading.replace("'","");
        String shorter=code.length()<=full.length()?code:full;
        String longer=code.length()<=full.length()?full:code;
        int n=shorter.length();
        if (n==0 || longer.length()-n>1) return false;
        int i=0;
        while (i<n && shorter.charAt(i)==longer.charAt(i)) i++;
        if (i==n) return true;
        if (longer.length()!=n) return shorter.regionMatches(i,longer,i+1,n-i);
        if (shorter.regionMatches(i+1,longer,i+1,n-i-1)) return true;
        return i+1<n && shorter.charAt(i)==longer.charAt(i+1)
                && shorter.charAt(i+1)==longer.charAt(i)
                && shorter.regionMatches(i+2,longer,i+2,n-i-2);
    }

    // A confident three-initial reading may displace another path with
    // exactly the same omissions. Without context, protect frequent words
    // and competing replies that already have direct phrase evidence.
    private boolean preferShortInitials(String code,String left,Candidate head,List<Candidate> pool) {
        if (code.length()!=3 || head.omitted!=3 || head.text.length()!=3 || head.consumed!=3
                || head.corrected || head.finalInitial || head.completion || head.isSymbol()
                || protectChoice(head) || repetition(head.text) || pool.size()<2
                || pool.get(0).score-pool.get(1).score<1.5) return false;
        if (followsHan(left)) return true;
        if (!left.isEmpty() || head.chatRank || frequency(head.text)>=512) return false;
        for (DialogueModel.Match m:phrases.lookup(code,false,true,""))
            if (head.text.equals(m.text)) return false;
        return true;
    }

    private boolean rankAligned(String code,List<Candidate> list,boolean backup) {
        if (aligned==null || list.isEmpty() || !assistTyping() || !preferChat || !offerNext) return false;
        if (backup) {
            // Three-key abbreviations and dictionary entries usually keep
            // the ordinary lead. The context check below is more selective.
            int n=code.length();
            if (phrases==null || n<3 || n>6 || !pending.isEmpty() || code.indexOf('\'')>=0
                    || !isPureInitials(code) || repetition(code)
                    || n>=4 && (!initialSequence(code) || !hasWholeReading(code))) return false;
        } else if (!initialSequence(code) || hasWholeReading(code)) return false;
        String left=fullContext();
        if (left.isEmpty() && !offerStarters || backup && ReviewHistory.sensitive(left)) return false;
        Candidate head=list.get(0);
        if (compactReading(code,head)) return false;
        ArrayList<String> seeds=new ArrayList<>();
        for (int i=0;i<Math.min(8,list.size());i++) {
            Candidate c=list.get(i);
            if (c.classic || c.extra!=null || c.entered!=null || hasLiveCounts && user.knows(c.text)) return false;
            for (int id:c.entries) if (userOnly.get(id)) return false;
            if (seeds.size()<4 && !c.corrected && c.text.length()==code.length()
                    && c.consumed==code.length()) seeds.add(c.text);
        }
        AlignedInitials.Result r=aligned.predict(left,code,seeds);
        if (r==null || r.text.length==0) return false;
        int history=sentence==null ? 0 : sentence.advance(0,left);
        ArrayList<Candidate> pool=new ArrayList<>();
        HashSet<String> seen=new HashSet<>();
        for (int i=0;i<r.text.length;i++) {
            String text=r.text[i];
            if (!seen.add(text) || WordPack.suppressedWords.contains(text)) continue;
            int[] path=alignedEntries(text,code,null,false);
            if (path==null) continue;
            double lm=sentence==null ? 0 : sentence.score(history,text);
            Candidate c=new Candidate(text,text,code.length(),r.score[i]+(left.isEmpty() ? .32 : .18)*lm,path,lm,false);
            c.omitted=code.length();
            c.chatRank=true;
            if (backup) c.phraseInput=code;
            c.origin=head.origin;
            pool.add(c);
        }
        if (pool.isEmpty()) return false;
        Collections.sort(pool,BY_CAND);
        // At a cold start, short abbreviations have many possible readings.
        // Replace the character backoff with one batched word-path score.
        // Keep the long-phrase path and its latency unchanged.
        if (daily!=null && left.isEmpty() && code.length()<7 && pool.size()>=2
                && pool.get(0).score-pool.get(1).score<2.5) {
            int k=Math.min(8,pool.size());
            double[] weights=scorePaths(pool,k,"",32);
            if (weights!=null) {
                for (int j=0;j<k;j++) {
                    Candidate c=pool.get(j);
                    c.score+=1.1*weights[j]-.32*c.lmPart;
                }
                Collections.sort(pool.subList(0,k),BY_CAND);
                pool.subList(k,pool.size()).clear();
            }
        } else if (daily!=null && !left.isEmpty() && code.length()<=DailyPaths.MAX_LENGTH && pool.size()>=2
                && (pool.get(0).score-pool.get(1).score<4 || !pool.get(0).text.equals(head.text))) {
            int k=Math.min(pool.size(),Math.min(6,(DailyPaths.MAX_STATES-1)/(code.length()-1)));
            double[] weights=scorePaths(pool,k,left.substring(Math.max(0,left.length()-wordContextChars)),16);
            if (weights!=null) {
                for (int i=0;i<k;i++) pool.get(i).score+=.75*weights[i];
                Collections.sort(pool.subList(0,k),BY_CAND);
                pool.subList(k,pool.size()).clear();
            }
        }
        if (backup) {
            // Compare scores before mapping them onto the dictionary list.
            boolean decisive=preferShortInitials(code,left,head,pool);
            int at=1;
            for (Candidate c:pool) {
                if (at>=Math.min(maxCandidates,5)) break;
                if (!ReviewHistory.eligible(c.text) || head.text.equals(c.text)) continue;
                for (int i=list.size()-1;i>=at;i--) if (list.get(i).text.equals(c.text)) list.remove(i);
                c.score=list.get(at-1).score-.01;
                list.add(at++,c);
            }
            if (decisive && at>1 && list.get(1)==pool.get(0)) {
                Candidate best=list.remove(1);
                best.score=head.score+.01;
                list.add(0,best);
            }
            if (list.size()>maxCandidates) list.subList(maxCandidates,list.size()).clear();
            return at>1;
        }
        int count=phrases!=null && code.length()<=6 ? 5 : 3;
        int n=Math.min(count,Math.min(maxCandidates,pool.size()));
        if (n==0) return false;
        // Both scores are log probabilities, but over different spaces.
        // Keep the old tail in order below the promoted shortlist.
        double floor=pool.get(n-1).score, lead=head.score;
        for (int j=0;j<n;j++) {
            Candidate c=pool.get(j);
            for (int i=list.size()-1;i>=0;i--) if (list.get(i).text.equals(c.text)) list.remove(i);
            c.score=lead+(c.score-floor);
            list.add(j,c);
        }
        if (list.size()>maxCandidates) list.subList(maxCandidates,list.size()).clear();
        return true;
    }

    private void rerank(List<Candidate> cands, IncompleteRanker.Input profile, LastInitial last, boolean paths) {
        if (neural == null || alpha <= 0 || cands.isEmpty()) return;
        String full = fullContext();
        String ctx = full.length() > nnContextChars ? full.substring(full.length() - nnContextChars) : full;
        extendLastInitial(last, cands, ctx);
        int k = Math.min(rerankTop, cands.size());
        String[] texts = new String[k];
        for (int i = 0; i < k; i++) texts[i] = cands.get(i).evalText;
        IncompleteRanker model = incompleteRanker;
        double mix = profile == null || model == null || !enhanceIncomplete || privacy || t9
                ? 0 : model.weight(profile);
        Neural.BoundaryScores ends = mix > 0 || last != null && smartInput() ? new Neural.BoundaryScores(k, ctx.length()) : null;
        float[] s = neural.scoreBatch(ctx, texts, ends);
        if (s == null) return;
        // For a complete sentence, use the lead path's normalized neural score as
        // a confidence signal. Apply one common mixture to all ordinary paths.
        double scale = typedScale(texts[0].length(), s[0]);
        if (!preferChat && profile != null && profile.blank && profile.pure) {
            // In formal writing the general lexicon has priority over colloquial starters.
            scale *= .16;
            mix *= .20;
        }
        // 句首只有两个声母时，同码歧义大。保留通用排序（含个人习惯）的首选，其余照常融合。
        boolean keepFirst = mix > 0 && profile.keepFirst();
        Candidate habitual = mix > 0 && profile.habit > .5 && profile.blank && !profile.pure
                && profile.leading > 0 && !hasLiveCounts ? cands.get(0) : null;
        Candidate leader = null;
        double high = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < k; i++) {
            Candidate c = cands.get(i);
            double adjusted = c.score + typedAdjustment(c, s[i], scale);
            if (keepFirst && (leader == null || adjusted > high
                    || (adjusted == high && c.text.compareTo(leader.text) < 0))) {
                leader = c;
                high = adjusted;
            }
            if (mix > 0 && c.omitted != 0 && c.extra == null) {
                double[] features = IncompleteRanker.features(this, profile, c, s[i], ends, i);
                double delta = model.adjustment(profile, c, features);
                if (hasLiveCounts && delta < 0 && user.knows(c.text)) delta = 0;
                adjusted += mix * delta;
            }
            if (ends != null && c.finalInitial && c.extra == null && c.text.length() > 1) {
                // Conditional evidence matters more for the one unresolved character.
                // Keep a strong word or deliberate recent choice ahead of a weak guess.
                double delta = Math.min(1.6, Math.max(-1.2, .34 * (ends.last[i] + 5.2)));
                if (!t9 && c.entries.length > 1 && c.text.length() == 2) delta -= .70;
                if (preferChat && c.entries.length > 1) {
                    String ch = c.text.substring(c.text.length()-1);
                    delta += .42 * dialogue.transition(words.get(c.entries[c.entries.length-2]), ch, unigram(ch));
                }
                if (c.entries.length == 1) delta *= .55;
                if (hasLiveCounts && user.knows(c.text)) delta = Math.max(0, delta);
                adjusted += delta;
            }
            c.score = adjusted;
        }
        Collections.sort(cands.subList(0, k), BY_CAND);
        if (paths && daily!=null && offerNext && preferChat && !privacy && leader==null && habitual==null)
            rerankPaths(cands,k,full,profile!=null && (!profile.blank || full.isEmpty() && profile.pure)
                    && assistTyping());
        // When scores are almost tied and the user habitually abbreviates, keep the
        // first on-screen whole-word match stable across the asynchronous rerank.
        if (habitual != null && habitual.score + .42*profile.habit >= cands.get(0).score)
            leader = habitual;
        if (leader != null && leader != cands.get(0)) {
            leader.score = Math.nextUp(cands.get(0).score);
            cands.remove(leader);
            cands.add(0, leader);
        }
    }

    // Keep spelling, correction and learning evidence. The path model
    // compares existing choices only. Completions are inserted separately.
    private void rerankPaths(List<Candidate> cands,int k,String full,boolean initials) {
        // At the start of a sentence the model has no evidence to overturn
        // an explicit spelling repair. Leave that decision to the decoder.
        if (full.isEmpty() && (!offerStarters || !t9 && cands.get(0).corrected)) return;
        int n=Math.min(k,initials ? DailyPaths.MAX_PATHS : 8);
        if (n<2 || cands.get(0).evalText.length()<(!full.isEmpty() && (initials || t9) ? 2 : 3)) return;
        boolean longInput=false;
        for (int i=0;i<n;i++) if (cands.get(i).evalText.length()>10) { longInput=true; break; }
        // Long abbreviations are especially ambiguous. Compare all paths
        // sharing enough prefix states to fit the existing 72-node budget.
        // With unrelated paths the tree builder declines before inference.
        if (longInput && full.isEmpty()) n=Math.min(n,8);
        String context=full.substring(Math.max(0,full.length()-wordContextChars));
        double[] scores=scorePaths(cands,n,context,initials && !longInput ? 32 : 16);
        if (scores==null && longInput && n>8) {
            n=8;
            scores=scorePaths(cands,n,context,16);
        }
        if (scores==null) return;
        double head=cands.get(0).score;
        // Offset the model's per-character length penalty. Preserve the
        // absolute scale of the best path for emoji and completion placement.
        double weight=full.isEmpty() ? (initials ? 1.1 : .65) : (initials ? 1.3 : .85);
        if (longInput && !initials && !full.isEmpty()) weight=1.7;
        double mix=weight*Math.min(1,alpha/.3);
        for (int i=0;i<n;i++)
            cands.get(i).score+=mix*(scores[i]+(initials ? 4.5 : 4)*cands.get(i).evalText.length());
        Collections.sort(cands.subList(0,n), BY_CAND);
        double change=head-cands.get(0).score;
        for (int i=0;i<n;i++) cands.get(i).score+=change;
    }

    private double[] scorePaths(List<Candidate> cands,int n,String context,int span) {
        String[] texts=new String[n];
        for (int i=0;i<n;i++) {
            Candidate c=cands.get(i);
            if (c.classic || c.extra!=null || hasLiveCounts && user.knows(c.text)) return null;
            for (int entry:c.entries) if (userOnly.get(entry)) return null;
            texts[i]=c.evalText;
        }
        return daily.paths(context,texts,span);
    }

    static double typedScale(int length, double neuralScore) {
        if (length < 4) return TYPED_NEURAL_SCALE;
        double confidence = Math.max(0, Math.min(1, (neuralScore / length + 6.5) / 2.0));
        return .30 + .70 * confidence;
    }

    double typedAdjustment(Candidate c, double neuralScore, double scale) {
        // 小模型没见过的自造词只使用一部分神经分。
        double a = alpha * (c.extra != null ? .09 : scale);
        for (int id : c.entries) if (userOnly.get(id) && !dead.get(id)) { a = alpha * userWordNeuralFactor; break; }
        double change = a * (neuralScore - c.lmPart);
        return c.extra == null ? change : Math.max(-.55, Math.min(.45, change));
    }

    // ================= 上屏 =================

    public SelectResult select(String raw, Candidate c) { return select(raw, c, true); }

    /** Selection advances the decoder immediately. Only a successful editor commit may train it. */
    private static final class Receipt {
        final String left; // transient suffix, released as soon as the editor acknowledges
        final String previous, scene, text, reading;
        final List<String> selected;
        final boolean makePhrase, opening;
        int choiceKind;
        final int window;
        Receipt(int window, String context, String previous, String scene, String text, String reading, List<String> selected, boolean makePhrase) {
            this.window=window;
            left = context.substring(Math.max(0, context.length()-16));
            opening = PredictionModel.atStart(context);
            this.previous = previous; this.scene = scene; this.text = text; this.reading = reading;
            this.selected = selected; this.makePhrase = makePhrase;
        }
    }

    public SelectResult select(String raw, Candidate c, boolean learn) {
        return select(raw, c, learn, c.alternative);
    }

    SelectResult select(String raw, Candidate c, boolean learn, boolean alternative) {
        boolean adjust = learn && alternative && !privacy && !reviewFirst && !c.isSymbol() && !c.completion;
        SelectResult result = selectDeferred(raw, c, learn);
        if (adjust && result.receipt != null) {
            String code = norm(raw);
            result.receipt.choiceKind = choiceKind(code, mayBeIncomplete(code));
        }
        acknowledge(result);
        return result;
    }

    SelectResult selectDeferred(String raw, Candidate c, boolean learn) {
        drainOps();
        String in = norm(raw);
        if (c.isSymbol()) {
            if (!current(c) || !in.equals(c.symbolInput) || in.length() != raw.length())
                return new SelectResult(null, in);
            // 保留此前分段点选的汉字，但不把“字词 + 符号”造词或写进训练历史。
            String value = pendingText() + c.text;
            cancelPending();
            pushContext(value, null);
            return new SelectResult(value, "");
        }
        if (c.prediction) {
            if (!raw.isEmpty() || !current(c) || !pending.isEmpty()
                    || !predictionAllowed(context))
                return new SelectResult(null, in);
            SelectResult result = new SelectResult(c.text, "");
            if (learn && !privacy)
                result.receipt = new Receipt(conversation.generation(),context, learnPrev(), scene, c.text, inferReading(c.text),
                        Collections.singletonList(c.text), false);
            sessionWord = c.text;
            setContext(context + c.text);
            return result;
        }
        if (in.isEmpty() || (c.completion || c.chatRank || c.partialPick || c.continued) && !current(c)
                || c.partialPick && c.consumed >= in.length()
                || c.nineInput!=null && !raw.equals(c.nineInput)
                || c.phraseInput!=null && (!in.equals(c.phraseInput) || raw.length()!=in.length()))
            return new SelectResult(null, in);
        int start=pending.size();
        if (c.rare) {
            if (!current(c) || new WordPack.Term(c.text,c.extra,1).matchFull(in,0,t9)<0)
                return new SelectResult(null, in);
            pending.add(selectedRare(c));
        } else {
            if ((c.extra != null || c.completion) && c.consumed != in.length()) return new SelectResult(null, in);
            for (int id : c.entries) pending.add(id);
        }
        String remaining = in.substring(Math.min(c.consumed, in.length()));
        while (remaining.startsWith("'")) remaining = remaining.substring(1);
        if (!remaining.isEmpty()) {
            pendingPick = new PendingPick(this, start, c, remaining);
            return new SelectResult(null, remaining);
        }
        StringBuilder text = new StringBuilder(), reading = new StringBuilder();
        List<String> selected = new ArrayList<>();
        for (int id : pending) {
            selected.add(words.get(id));
            text.append(words.get(id));
            if (reading.length() > 0) reading.append('/');
            appendReading(reading, id);
        }
        if (c.extra != null && !c.rare) {
            text.append(c.text);
            selected.addAll(wordsOf(c));
            if (reading.length() > 0) reading.append('/');
            reading.append(c.extra);
        }
        boolean phrase = pendingPick != null && selected.size() > 1 && text.length() <= 8;
        cancelPending();
        SelectResult result = new SelectResult(text.toString(), "");
        if (learn && !privacy && !selected.isEmpty())
            result.receipt = new Receipt(conversation.generation(),context, learnPrev(), scene, result.commit, reading.toString(), selected, phrase);
        pushContext(result.commit, selected.isEmpty() ? null : selected.get(selected.size()-1));
        return result;
    }

    void acknowledge(SelectResult result) { acknowledge(result,true); }

    void acknowledge(SelectResult result,boolean sameLanguageSession) {
        Receipt r = result.receipt;
        result.receipt = null;
        if (r == null || privacy) return;
        Learned rec = new Learned();
        result.learned=rec;
        rec.epoch=user.editEpoch();
        rec.text = r.text; rec.scene = r.scene; rec.previous=r.previous; rec.opening=r.opening;
        if (!reviewFirst) {
            long now = System.currentTimeMillis() / 1000;
            // A reserved, non-text marker lets undo/forget/decay share the
            // existing pair counts without storing editor context.
            String before = r.opening ? PredictionModel.START : learnable(r.previous) ? r.previous : null;
            String prev = before;
            for (String w : r.selected) {
                if (!learnable(w)) { prev = null; continue; }
                user.learnWord(prev, w, r.scene, now);
                rec.pairs.add(new String[]{prev, w});
                prev = w;
            }
            String spelling = r.reading.replace('/', ' ');
            if (r.makePhrase && learnable(r.text) && WordPack.validReading(r.text, spelling)) {
                String p0 = before;
                boolean isNew = user.putPhrase(r.text, spelling);
                addUserEntry(r.text, spelling.split(" "));
                user.learnWord(p0, r.text, r.scene, now);
                // 撤回时只减去这次的计数；新造的词条只删词条本身，不动旧词频和授权
                rec.pairs.add(new String[]{p0, r.text});
                rec.phrasePair=true;
                if (isNew) rec.phrase = r.text;
            }
            if (r.choiceKind > 0 && learnable(r.text) && (r.makePhrase || r.selected.size() == 1))
                rec.choice = user.chose(r.text, r.choiceKind, now);
        }
        if (sameLanguageSession && !reviewFirst && recordHistory && !privacy && r.scene.equals(scene)) {
            rec.conversation=conversation.record(r.window,r.text,r.selected,r.previous,r.opening,System.nanoTime());
            if (rec.conversation!=null) {
                rec.window=r.window; rec.selected=r.selected;
            }
        }
        rec.choiceKind=r.choiceKind;
        rec.spelling=r.reading.replace('/', ' ');
        rec.sentence = recordHistory && r.text.length() >= 2 && learnable(r.text);
        if (rec.sentence) {
            rec.at = System.nanoTime();
            boolean contiguous = sameLanguageSession && lastLearn != null && lastLearn.row != null
                    && rec.at - lastLearn.at < 30000000000L && r.left.endsWith(lastLearn.text);
            rec.row = user.learnSentence(r.text, r.reading, contiguous ? lastLearn.row : null);
            if (rec.row!=null) rec.edit=new UserModel.RowEdit(rec.row);
        }
        if (sameLanguageSession) lastLearn = rec;
        gainMemo.clear();
    }

    /** A field or privacy boundary invalidates all pending choices and undo context. */
    public void resetSession(String packageName) {
        conversation.clear();
        recent=ConversationWindow.Evidence.EMPTY;
        sessionWord = null;
        setContext("");
        setScene(packageName);
        lastLearn = null;
        gainMemo.clear();
        hints.clear();
    }

    // One receipt per accepted commit. The service keeps a bounded index of
    // these on the engine queue. No editor context is copied into a receipt.
    static final class Learned {
        String text, scene, phrase; final ArrayList<String[]> pairs = new ArrayList<>(); boolean sentence;
        ReviewHistory.Row row; long at;
        UserModel.Choice choice;
        Object conversation;
        UserModel.RowEdit edit;
        int epoch,choiceKind,window;
        String spelling,previous;
        List<String> selected;
        boolean withdrawn,opening,phrasePair,detached;
        // Only the first selected word and a newly formed phrase can
        // depend on the preceding commit. Internal pairs stay intact.
        boolean fromPrevious(String[] pair) {
            return !opening && previous!=null && previous.equals(pair[0])
                    && (pair==pairs.get(0) || phrasePair && pair==pairs.get(pairs.size()-1));
        }
        String left(String[] pair) { return detached && fromPrevious(pair) ? null : pair[0]; }
    }
    private Learned lastLearn;

    void link(Learned next,String before,boolean present) {
        if (next==null || next.detached!=present || next.opening || next.previous==null
                || !before.endsWith(next.previous)) return;
        synchronized (user) {
            if (next.epoch!=user.editEpoch()) return;
            next.detached=!present;
            if (next.withdrawn) return;
            long now=System.currentTimeMillis()/1000;
            for (String[] pair:next.pairs) if (next.fromPrevious(pair))
                user.link(pair[0],pair[1],now,present);
            conversation.link(next.conversation,present);
            gainMemo.clear();
        }
    }

    /** 撤回最近一次学习：text 必须与那次上屏的文本一致。返回是否撤回了 */
    public boolean unlearnLast(String text) {
        drainOps();
        Learned l = lastLearn;
        if (l == null || text == null || !text.equals(l.text)) return false;
        revise(l,"");
        return true;
    }

    void revise(Learned l,String retained) {
        if (l==null) return;
        drainOps();
        synchronized (user) {
            if (l.epoch!=user.editEpoch()) return; // explicit review, clear, import or forget wins
            user.revise(l.edit,retained);
            boolean remove=!l.text.equals(retained);
            if (l.withdrawn==remove) return;
            l.withdrawn=remove;
            long now=System.currentTimeMillis()/1000;
            if (remove) {
                if (lastLearn==l) lastLearn=null;
                conversation.undo(l.conversation);
                if (!user.undoChoice(l.choice)) l.choice=null;
                for (String[] pw:l.pairs) user.unlearnWord(l.left(pw),pw[1],l.scene,now);
                if (l.phrase!=null && !user.knows(l.phrase)) user.removePhrase(l.phrase);
            } else {
                for (String[] pw:l.pairs) user.learnWord(l.left(pw),pw[1],l.scene,now);
                if (l.phrase!=null && !user.isPhrase(l.phrase)) {
                    user.putPhrase(l.phrase,l.spelling);
                    addUserEntry(l.phrase,l.spelling.split(" "));
                }
                if (l.choice!=null) l.choice=user.chose(l.text,l.choiceKind,now);
                if (l.selected!=null)
                    l.conversation=conversation.record(l.window,l.text,l.selected,l.detached ? null : l.previous,l.opening,System.nanoTime());
            }
            gainMemo.clear();
        }
    }

    /** Snapshot only the local decoder's pending choices, never editor text. */
    static final class Pending {
        private final ArrayList<Integer> entries=new ArrayList<>();
        private PendingPick picked;
        private long revision;
    }
    void savePending(Pending saved) {
        saved.entries.addAll(pending);
        saved.picked = pendingPick;
        saved.revision=installRevision;
    }
    void restorePending(Pending saved) {
        cancelPending();
        if (installRevision!=saved.revision) return;
        pending.addAll(saved.entries);
        pendingPick = saved.picked;
    }

    void undoPendingPick() {
        PendingPick pick = pendingPick;
        if (pick == null) return;
        pending.subList(pick.start, pending.size()).clear();
        pendingPick = pick.previous;
    }

    public void cancelPending() { pending.clear(); pendingPick = null; }

    public void commitText(String text) {
        commitText(text, !privacy);
    }

    /** learn 由调用方在入队时决定（切换输入框后，旧任务不会按新权限学习） */
    public void commitText(String text, boolean learn) {
        commitTracked(text,learn);
    }

    Learned commitTracked(String text,boolean learn) {
        drainOps();
        Learned rec=null;
        if (learn && !privacy && !reviewFirst && known(text) && learnable(text)) {
            String p0 = learnable(learnPrev()) ? learnPrev() : null;
            user.learnWord(p0, text, scene, System.currentTimeMillis() / 1000);
            rec=new Learned();
            rec.epoch=user.editEpoch();
            rec.text = text; rec.scene = scene; rec.previous=p0; rec.pairs.add(new String[]{p0, text});
            lastLearn = rec;
        }
        sessionWord = known(text) ? text : null;
        setContext(context + text);
        return rec;
    }

    private void pushContext(String text, String last) {
        contextRevision++;
        String c = context + text;
        context = c.length() > CONTEXT_CHARS ? c.substring(c.length() - CONTEXT_CHARS) : c;
        lastWord = last;
        sessionWord = last;
        prevLearnable = last != null;
    }

    public void setScene(String s) {
        String value=s==null ? "" : s;
        if (!value.equals(scene)) conversation.clear();
        scene=value;
    }

    /** 光标前文本（前缀文本），最长词典词匹配末尾作为 bigram 前词 */
    public void setContext(String text) {
        contextRevision++;
        if (text == null) text = "";
        if (text.isEmpty() && daily != null) daily.clear();
        context = text.length() > CONTEXT_CHARS ? text.substring(text.length() - CONTEXT_CHARS) : text;
        lastWord = null;
        for (int k = Math.min(4, context.length()); k >= 1; k--) {
            String w = context.substring(context.length() - k);
            if (known(w)) { lastWord = w; break; }
        }
        // 编辑框里的旧文字不作为学习前词，除非末尾正是本输入框刚上屏的那个词
        prevLearnable = lastWord != null && lastWord.equals(sessionWord);
        cancelPending();
    }

    // Combine word counts and neural scores first. Add independent suffix evidence last,
    // so out-of-vocabulary continuations survive the neural unknown-token penalty.
    private double nextScore(String prev, String w, double neuralLP, double a, long now) {
        double lm = logp(prev, w);
        double score = Math.exp((1-a)*lm + a*neuralLP) + .24 * Math.exp(defaultPrior(w));
        Double h = hints.get(w);
        return Math.log(score + (h == null ? 0 : h)) + userGain(prev, w, lm, now);
    }

    private boolean predictionAllowed(String before) {
        for (int i = before.length() - 1; i >= 0; i--) {
            char c = before.charAt(i);
            if (!Character.isWhitespace(c) && !Character.isSpaceChar(c))
                return PredictionModel.atStart(before) ? offerStarters : offerNext;
        }
        return offerEmpty;
    }

    /** 空输入也要区分句首与已有上文。密码框和隐私输入不显示联想。 */
    public List<Candidate> predictNext(int k) {
        drainOps();
        ArrayList<Candidate> out = new ArrayList<>();
        if (privacy || k <= 0 || !pending.isEmpty()) return out;
        String text = fullContext();
        boolean start = PredictionModel.atStart(text);
        if (!predictionAllowed(text)) return out;
        gainMemo.clear();
        DailyWords.Scores scores = prepareHints(null);
        long now = System.currentTimeMillis() / 1000;
        if (start) {
            if (hints.isEmpty()) {
                String[] first = {"我", "你", "好的", "你好", "今天", "我们", "请问", "谢谢"};
                for (int i = 0; i < first.length; ++i) hints.put(first[i], 1.0 / (i+1));
            }
            float[] head = neural == null || alpha <= 0 ? null : neural.nextLogProbs("");
            if (head != null) for (String w : neural.topNext(head, 8))
                if (known(w)) PredictionModel.boost(hints, w, .28 * Math.exp(neural.charLogProb(head, w)));
            for (Map.Entry<String, Double> h : hints.entrySet()) {
                String word = h.getKey();
                double scale = head == null ? 0 : Math.min(.22, alpha*.54);
                double adjust = scale == 0 ? 0 : scale * Math.max(-2, Math.min(2,
                        neural.charLogProb(head, word.substring(0,1)) + 4.5));
                if (hasLiveCounts) adjust += user.openingPreference(word,now);
                out.add(new Candidate(word, word, 0, Math.log(h.getValue())+adjust, new int[0], 0, true));
            }
            Collections.sort(out, BY_CAND);
            preferChoices(5, 0, out, false);
            demoteSuppressed(out);
            return stamp(out.subList(0, Math.min(k, out.size())));
        }
        String prev = prevWord();
        HashSet<String> ws = new HashSet<>();
        if (prev != null) {
            ArrayList<String> f = followers.get(prev);
            if (f != null) ws.addAll(f);
            if (hasLiveCounts) ws.addAll(user.followers(prev, now));
        }
        if (scores != null) {
            String visible=text.substring(Math.max(0,text.length()-wordContextChars));
            return predictWords(scores,ws,prev,now,k,daily.earlier(visible,scores));
        }
        String ctx = text.length() > nnContextChars ? text.substring(text.length() - nnContextChars) : text;
        float[] probs = neural == null || alpha <= 0 ? null : neural.nextLogProbs(ctx);
        if (probs != null) {
            List<String> heads = neural.topNext(probs, 14);
            ws.addAll(heads);
            if (preferChat && smartInput()) chat.expand(ws, heads);
        }
        ws.addAll(hints.keySet());
        Collections.addAll(ws, "的", "是", "了", "在", "有", "和", "我", "也");
        double a = probs == null ? 0 : Math.min(.93, alpha * 3.1);
        for (String w : ws) {
            if (w.isEmpty()) continue;
            // Reuse the first pass for all single characters. A prefix score is an
            // upper bound for multi-character words until the second pass.
            double first = probs == null ? 0 : neural.charLogProb(probs, w.substring(0, 1));
            double score = nextScore(prev, w, first, a, now);
            if (w.length() > 1 && probs != null) score += .65;
            out.add(new Candidate(w, w, 0, score, new int[0], score, true));
        }
        Collections.sort(out, BY_CAND);
        if (probs != null) {
            ArrayList<Candidate> multi = new ArrayList<>();
            int pool = Math.min(Math.max(k, Math.max(predictPool, 26)), out.size());
            for (int i = 0; i < pool; i++) if (out.get(i).text.length() > 1) multi.add(out.get(i));
            if (!multi.isEmpty()) {
                String[] texts = new String[multi.size()];
                for (int i = 0; i < texts.length; i++) texts[i] = multi.get(i).text;
                float[] sequence = neural.scoreBatch(ctx, texts);
                if (sequence != null) {
                    for (int i=0; i<texts.length; i++) {
                        String word = texts[i];
                        double first = neural.charLogProb(probs, word.substring(0,1));
                        double continuation = (sequence[i]-first)/(word.length()-1);
                        // Character probabilities predict the prefix and then the rest of a word.
                        // Compare continuations on a per-character scale, without favouring long guesses.
                        double lp = first + .92*Math.min(1.50, continuation+1.60);
                        multi.get(i).score = nextScore(prev, word, lp, a, now);
                    }
                    // Refill from single characters if a multi-character candidate drops.
                    for (int i = out.size()-1; i >= pool; --i)
                        if (out.get(i).text.length() > 1) out.remove(i);
                    Collections.sort(out, BY_CAND);
                }
            }
        }
        return finishPredictions(out, k, null);
    }

    private List<Candidate> finishPredictions(ArrayList<Candidate> out, int k, DailyWords.Scores scores) {
        if (privacy) return new ArrayList<>();
        preferChoices(5, 0, out, scores!=null && scores.length>4);
        spokenNext(out);
        dialogueNext(out);
        fieldNext(out);
        demoteSuppressed(out);
        return stamp(out.subList(0, Math.min(out.size(), k)),null,null,null,false,
                scores==null ? null : scores.keyMass(this,"",t9),null);
    }

    // All model probabilities refer to whole tokens here. A second pass over
    // each continuation with the character network would penalize longer words
    // and duplicate work. Keep the original decoder for typed pinyin and fallback.
    private List<Candidate> predictWords(DailyWords.Scores scores, HashSet<String> pool,
                                          String prev, long now, int k, Map<String,Double> earlier) {
        // The supplementary distribution is independent of DailyWords' cache.
        String left=fullContext();
        ContinuationModel.Result follow=continuations!=null && !privacy && preferChat && offerNext && alpha>0
                ? continuations.next(left) : null;
        HashMap<String,Double> spokenMass=null;
        if (follow!=null) {
            spokenMass=new HashMap<>();
            double scale=Math.min(1,alpha/.3)*(left.length()<=4 ? .22 : .30);
            for (int i=0;i<follow.text.length;i++) {
                String word=follow.text[i];
                if (word==null || follow.mass[i]<.002 || WordPack.suppressedWords.contains(word)) continue;
                double bias=word.length()>1 && left.length()<=4 ? 2.20 : 1;
                spokenMass.put(word,scale*bias*follow.mass[i]);
            }
        }
        for (String w : scores.top) if (known(w)) pool.add(w);
        pool.addAll(scores.near.keySet());
        pool.addAll(scores.far.keySet());
        pool.addAll(scores.endings.keySet());
        if (scores.tail!=null) pool.addAll(scores.tail.keySet());
        pool.addAll(hints.keySet());
        ArrayList<Candidate> out = new ArrayList<>();
        for (String word : pool) {
            if (word.isEmpty()) continue;
            double lm = logp(prev,word);
            Double hint = hints.get(word);
            double prior = hint == null ? 0 : hint;
            double mass = .04 * Math.exp(lm) + prior + scores.nextWeight(word) * Math.min(1,alpha/.3);
            double score = Math.log(mass) + userGain(prev,word,lm,now,false,scores.length>4 ? mass : 0);
            out.add(new Candidate(word,word,0,score,new int[0],score,true));
        }
        Collections.sort(out, BY_CAND);
        if (spokenMass!=null && !spokenMass.isEmpty()) {
            // A few characters can begin many different utterances. Until
            // more context arrives, add alternatives below the original lead.
            boolean keep=left.length()<=4 && !out.isEmpty();
            double ceiling=keep ? out.get(0).score-1.e-7 : Double.POSITIVE_INFINITY;
            for (int i=0;i<out.size();i++) {
                Candidate c=out.get(i);
                Double more=spokenMass.remove(c.text);
                if (more==null || i==0 && keep) continue;
                c.score=Math.min(ceiling, Math.log(Math.exp(c.score)+more));
                c.chatRank=true;
            }
            for (Map.Entry<String,Double> item:spokenMass.entrySet()) {
                String word=item.getKey();
                double score=Math.min(ceiling,Math.log(item.getValue()));
                Candidate c=new Candidate(word,word,0,score,new int[0],score,true);
                c.chatRank=true;
                out.add(c);
                pool.add(word);
            }
            Collections.sort(out,BY_CAND);
        }
        if (earlier!=null && !earlier.isEmpty() && !out.isEmpty()) {
            // Only suggest earlier terms as alternatives. A change of subject
            // must not replace the first local answer. Personal choices still
            // apply below, as for all other next-word predictions.
            Candidate first=out.get(0);
            double ceiling=first.score-1.e-7;
            for (int i=1;i<out.size();i++) {
                Candidate c=out.get(i);
                Double extra=earlier.get(c.text);
                if (extra!=null) c.score=Math.min(ceiling, Math.log(Math.exp(c.score)
                        +extra*Math.min(1,alpha/.3)));
            }
            for (Map.Entry<String,Double> entry:earlier.entrySet()) {
                String word=entry.getKey();
                if (pool.contains(word) || !known(word)) continue;
                double lm=logp(prev,word);
                double mass=.04*Math.exp(lm)+(scores.nextWeight(word)+entry.getValue())*Math.min(1,alpha/.3);
                double score=Math.min(ceiling,Math.log(mass)+userGain(prev,word,lm,now,false,
                        scores.length>4 ? mass : 0));
                out.add(new Candidate(word,word,0,score,new int[0],score,true));
            }
            Collections.sort(out,BY_CAND);
        }
        List<Candidate> ranked=finishPredictions(out,k,scores);
        if (scores.length>=12 && ranked.size()>=3) ranked.get(2).reserveThird=true;
        return ranked;
    }

    /** 恢复用户造词 */
    public void restorePhrases() {
        for (java.util.Map.Entry<String, String> e : user.phraseSnapshot().entrySet()) {
            addUserEntry(e.getKey(), e.getValue().split(" "));
        }
    }
}
