package com.shurufa.ime;

import static com.shurufa.ime.ExactWords.colloquial;
import com.shurufa.ime.SemanticOffers.Pick;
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
import java.util.TreeMap;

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
        PredictionModel.Endings endings;
        SemanticOffers semantic;
        Candidate syllable;
        // Each pass may reorder its list. Publish just the leading choices,
        // never a live view of the list being changed by the deferred pass.
        volatile Candidate[] offered;
        volatile AlignedInitials.Frame digitFrame;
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

    private boolean sameOfferOptions(Origin o) {
        return o.enhanced == enhanceIncomplete && o.chatEnabled == preferChat
                && o.next == offerNext && o.corrections == correction;
    }

    private boolean sameSource(Origin o) {
        return o!=null && o.privacy==privacy && o.revision==installRevision
                && (privacy || o.pack==installed && o.rows==user.reviewed());
    }

    boolean current(Candidate c) {
        Origin o = c.origin;
        // Ordinary dictionary pieces can also be promoted during a
        // continuation. Undo must retire every candidate from that cut.
        return sameSource(o) && o.picked == pendingPick
                && (o.picked == null || o.picked.alternatives == null || sameOfferOptions(o))
                && (!(c.partialPick || c.continued || o.picked != null)
                || o.context == contextRevision && o.nine == t9)
                && (!c.chatRank || o.context==contextRevision && o.nine==t9
                && o.chatEnabled==preferChat && o.enhanced==enhanceIncomplete
                && o.next==offerNext && o.starters==offerStarters) && (!c.classic || offerClassics) && (!c.prediction || o.classics == offerClassics)
                && (!c.completion || offerCompletions && o.context==contextRevision && o.nine==t9
                    && o.next==offerNext && o.chatEnabled==preferChat && o.enhanced==enhanceIncomplete)
                && (c.nineInput==null || nineInitials!=null && smartInput())
                && (c.exactTail != ExactTail.INITIALS || o.nine == t9 && o.context == contextRevision
                    && o.chatEnabled == preferChat && o.enhanced == enhanceIncomplete)
                && (!c.semantic || semantics!=null && alpha>0 && !WordPack.suppressedWords.contains(c.text))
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
    private NineOrder.Clauses clauses;
    private KeySegments segments;
    private ContinuationModel continuations;
    private SemanticModel semantics;
    private TopicIndex topics;
    private TopicIndex.Selection topicSelection;
    private TopicIndex.Focus semanticFocus;

    void loadTopics(InputStream data) throws IOException {
        // Even a failed reload must invalidate prior tap actions.
        topics=null;
        if (semantics!=null) semantics.clearTopics();
        topicSelection=null;
        semanticFocus=null;
        semanticQuery=null;
        semanticLead=null;
        installRevision++;
        if (data!=null) topics=new TopicIndex(data);
    }

    // Only the current cursor's query, never a history of prefixes. Discard
    // it at the same two context boundaries as pending partial selections.
    private SemanticModel.Query semanticQuery;
    private int semanticWindow;
    // Remember only the first prediction at the current cursor. Never
    // add it as a candidate when the new keys do not independently match.
    private String semanticLead;

    void loadSemantics(InputStream data) throws IOException {
        semantics=data==null ? null : new SemanticModel(data);
        if (data==null) topics=null;
        topicSelection=null;
        semanticFocus=null;
        semanticQuery=null;
        semanticLead=null;
        installRevision++;
    }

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
    private DailyBin[] dailyReadings;
    private final HashMap<String,DailyBin> syllableExtensions=new HashMap<>();

    void loadDaily(InputStream data) throws IOException {
        DailyWords old=daily;
        daily = data == null ? null : new DailyWords(data, true);
        if (semantics!=null) semantics.clearDaily();
        syllableExtensions.clear();
        dailyReadings=daily==null ? null : completionReadings(daily);
        if (daily!=null) daily.readings(this);
        if (old!=null) old.close();
        if (data==null) {
            loadAligned(null);
            loadSegments(null);
            loadContinuations(null);
            loadSemantics(null);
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
        clauses=null;
        if (old!=null) { old.close(); installRevision++; }
    }

    void loadNineOrder(InputStream data) throws IOException {
        nineOrder=nineInitials==null || data==null ? null : new NineOrder(data);
        clauses=null;
    }

    void loadNineShort(InputStream data) throws IOException {
        if (nineInitials!=null) nineInitials.loadShort(data);
    }

    void loadNinePhrases(InputStream data) throws IOException {
        clauses=nineOrder==null || data==null ? null : new NineOrder.Clauses(data);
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
    private ExactWords exactWords;
    void loadExact(InputStream in) throws IOException {
        setExact(in == null ? null : DecoderBackend.open(in));
    }

    void setExact(ExactWords table) {
        exactWords = table;
        installRevision++;
    }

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
        installSentencePrior(new SentencePrior(in));
    }
    void installSentencePrior(SentencePrior prior) {
        sentence = prior;
        installRevision++;
        bridgeCache.clear();
        initialCharacters.clear();
    }
    private static final double SENTENCE = .63;
    // A mixed spelling can be much shorter than its reading. Avoid biasing
    // towards deleting a syllable just because every log probability is negative.
    private static final double MIXED_CHAR = 1.65, FULL_CHAR = .18;

    void loadChat(InputStream in) throws IOException {
        bridgeCache.clear();
        staticOpenings.clear();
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
    // Log counts in eighths. The calibrated version has an offset of six
    // for the most negative frequency delta in PFQ1.
    private final byte[] componentFrequency = new byte['鿿' - '一' + 1];
    private final byte[] calibratedComponent = new byte[componentFrequency.length];
    private final HashMap<String, Integer> exceptionalReading = new HashMap<>();
    private String queryPrevious;
    private boolean hasLiveCounts;

    public void loadPrediction(InputStream links, InputStream words) throws IOException {
        general = PredictionModel.read(links, words);
        if (daily!=null) daily.readings(this);
        starters.clear();
        general.hints("", starters, false, false);
    }

    void install(WordPack pack) {
        if (semantics!=null) semantics.clearTopics();
        topicSelection=null;
        semanticFocus=null;
        semanticLead=null;
        installed = pack;
        installRevision++;
    }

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
    private enum ExactTail { HOMOPHONE, UNIQUE_TERM, INITIALS }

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
        boolean finalInitial, classic, keyOnlyClassic, reserveThird;
        int versePriority; // Nonzero only for a line matched by four initials alone.
        // Only generated replies are removed and regenerated during the second
        // pass. Existing words promoted by the chat model remain ordinary paths.
        private boolean generatedReply, chatRank, semantic;
        private boolean partialPick, continued;
        private Sentence sentence;
        private List<String> digitTails;
        private AlignedInitials.Frame digitFrame;
        private String nineInput, phraseInput;
        int omitted; // 正数为省略的韵母数，-1 仅表示未输完的尾音，0 不参与专用排序。
        public boolean completion = false;
        boolean alternateCut; // Same text as another pick, with a different key boundary.
        private boolean piece; // 逐段选词用的开头字词，接在排好的候选之后，不参与重排。
        private boolean rare; // 展开分组中的补充词，选中时才为它分配词条。
        private ExactTail exactTail;
        String symbolInput; // 精确匹配的原输入，仅点选生效，不进入字词学习或神经重排。
        public boolean isSymbol() { return symbolInput != null; }
        boolean requiresSameInput() {
            return completion || extra != null || isSymbol() || phraseInput != null || nineInput != null;
        }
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
    private int rareStart, rareEnd;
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
    // Different readings can share a numeric prefix. Keep a smaller
    // filter for the digit alphabet and still validate every word.
    private final java.util.BitSet longerDigits = new java.util.BitSet(1 << 18);
    private static int digitBit(int h) { return (h * 0x9e3779b9) >>> 14; }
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
    // Context is immutable until replaceContext(). Cache only its verdict,
    // never pending text, a previous editor buffer, or a proposed candidate.
    private Boolean contextSensitive;
    private boolean sensitiveContext(String text) {
        if (text != context) return ReviewHistory.sensitive(text);
        if (contextSensitive == null) contextSensitive = ReviewHistory.sensitive(text);
        return contextSensitive;
    }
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
        final boolean repaired;
        Sentence(String text, String[] syllables, String[] entered) {
            this(text, syllables, entered, false);
        }
        Sentence(String text, String[] syllables, String[] entered, boolean repaired) {
            this.repaired = repaired;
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
        final List<Sentence> alternatives;
        final boolean nine, privacy, digitInitials;
        final boolean corrections, enhanced, chat, next;
        final List<String> digitTails;
        final AlignedInitials.Frame digitFrame;
        final long revision;
        PendingPick(Engine e, int start, Candidate c, String remaining, String code) {
            previous = e.pendingPick;
            this.start = start;
            this.remaining = remaining;
            size = c.text.length();
            // This is evidence about the uncommitted composition only.
            // A literal one-key vowel does not imply abbreviated input.
            digitInitials = e.t9 && c.consumed == size && !c.corrected
                    && e.digitInitials(code, c);
            sentence = c.sentence;
            alternatives = e.offeredReadings(c, code, remaining);
            corrections = e.correction;
            enhanced = e.enhanceIncomplete;
            chat = e.preferChat;
            next = e.offerNext;
            digitTails = digitInitials ? c.digitTails : null;
            digitFrame = digitInitials && c.origin != null && !e.privacy ? c.origin.digitFrame : null;
            nine = e.t9;
            privacy = e.privacy;
            revision = e.installRevision;
        }

        boolean matches(Engine e, String code) {
            return this == e.pendingPick && privacy == e.privacy && revision == e.installRevision
                    && nine == e.t9 && remaining.equals(code);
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
        bundledEntries = words.size();
        if (daily!=null) dailyReadings=completionReadings(daily);
        // 较旧的主表混用了 nu/nv、lu/lv。即便试打小词表没有独立的 v 音节也能正常分词。
        if (sylId.containsKey("nu")) syl("nv");
        if (sylId.containsKey("lu")) syl("lv");
        // 一个读音只有一个编号。保留 nu + er、lu + e 等原有路径，不改写原始按键。
        alias("nue","nve");
        alias("lue","lve");
        // The optional character table also has readings absent from
        // the main lexicon. Reserve their IDs after all bundled readings,
        // before publishing the immutable nine-key index to the UI.
        rareStart = sylNames.size();
        for (String name : new String[]{"den", "eng", "fiao", "hng", "len", "nun"}) syl(name);
        rareEnd = sylNames.size();
        finishIndex();
        for (String s : sylId.keySet()) {
            for (int k = 1; k < s.length(); k++) prefixes.add(s.substring(0, k));
            maxSylLen = Math.max(maxSylLen, s.length());
        }
        buildSylPrefixFreq(rareStart);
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
            if (sy.length != 1) continue;
            if (!singleReading.containsKey(word)) singleReading.put(word, sylNames.get(sy[0]));
            if (word.length() == 1) {
                int i = word.charAt(0) - '一';
                if (i >= 0 && i < componentFrequency.length) {
                    double count = Math.log(Math.max(1, freq[id]));
                    double adjusted = count + (id < usage.length ? usage[id] / 16. : 0.);
                    componentFrequency[i] = (byte)Math.max(componentFrequency[i] & 255,
                            Math.min(255, Math.round(8 * count)));
                    calibratedComponent[i] = (byte)Math.max(calibratedComponent[i] & 255,
                            Math.min(255, Math.round(8 * (6 + adjusted))));
                }
            }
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
    private boolean hidden(int id) {
        // User and expansion rows are appended after the immutable base.
        return id >= baseEntries && (dead.get(id) || (privacy || reviewFirst) && userOnly.get(id));
    }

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
                    String ck = indexDigitCode(s);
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

    private final LearningPolicy.Scoring gainMemo = DecoderBackend.LEARNING.new Scoring();

    private double userGain(String prev, String w, double lm, long now) {
        return userGain(prev, w, lm, now, null, 0);
    }

    private double userGain(String prev, String w, double lm, long now, Edge edge, double wordMass) {
        if (!hasLiveCounts || privacy) return 0;
        LearningPolicy.Evidence p = user.evidence(prev, w, scene, now, gainMemo);
        // A selection in a different sentence is weak evidence here. Compare
        // it to the current prediction, not a tiny unrelated bigram score.
        // Half the contextual mass allows for the two-character bonus in
        // DailyWords. Keep the existing gain for a learned exact transition.
        if (wordMass > 0 && p.pair == 0) lm = Math.log(.5 * wordMass);
        boolean internal = edge != null && w.length() == 1 && prev != null && !prev.equals(queryPrevious);
        boolean unresolvedTail = internal && edge.tail;
        double gain = gainMemo.score(p, lm, evidenceHalf, wUserUni, wUserBi, wScene, learnCap,
                t9 && internal, unresolvedTail);
        return gain + recent.gain(w,unresolvedTail);
    }

    // ================= 切分与词边 =================

    private static final class Seg {
        final int end; final String text; final boolean full;
        final boolean digits;
        final double cost;          // 容错代价（0 表示原样匹配）
        Seg(int e, String t, boolean f) { this(e, t, f, false, 0); }
        Seg(int e, String t, boolean f, boolean d) { this(e, t, f, d, 0); }
        boolean repairWord;
        short sid = -1;             // 完整音节的 id（字母段）
        short legacyU = -1;         // 仅 nv/lv 接受指定汉字的旧读音
        ReadingMask match;          // 音节集合，由字典共享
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

    private boolean allowMedialRepair(String in) {
        return correction && fuzzyLattice && curFullSpelled && !t9 && !curPure && in.length() >= 8
                && in.indexOf('\'') < 0;
    }

    // One synchronous query can need the same spelling graph for
    // sentence search, homophones and partial choices. Keep it on the
    // call stack only. No candidate, cache or deferred job owns it.
    private static final class Lattice {
        final String input;
        ArrayList<Seg>[] rows;
        List<Edge> opening;
        boolean repairOpening;
        Lattice(String input) { this.input = input; }
    }

    private Lattice lattice(String in) {
        Lattice result = new Lattice(in);
        buildLattice(result);
        return result;
    }

    private void buildLattice(Lattice graph) {
        String in = graph.input;
        int n = in.length();
        boolean medial = allowMedialRepair(in);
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
                    if (t9Codes.contains(piece)) lat[i].add(prep(new Seg(j, piece, true, true)));
                    // 九键只在末尾允许未打完的音节（中间的简拼会让切分组合爆炸）
                    // 6 同时对应 o、m、n。已经匹配完整音节也必须保留更长的读音。
                    if (j == n && t9Prefixes.contains(piece))
                        lat[i].add(prep(new Seg(j, piece, false, true)));
                    continue;
                }
                Short literal = sylId.get(piece);
                if (literal != null) {
                    Seg exact = prep(new Seg(j, piece, true));
                    exact.repairWord = medial;
                    lat[i].add(exact);
                    // A dropped h can produce a *valid* syllable. Keep the
                    // original and let an attested word or its neighbours
                    // supply evidence for the retroflex alternative.
                    if (medial && piece.length() > 1 && "zcs".indexOf(piece.charAt(0)) >= 0
                            && piece.charAt(1) != 'h') {
                        String retroflex = piece.charAt(0) + "h" + piece.substring(1);
                        if (sylId.containsKey(retroflex))
                            lat[i].add(prep(new Seg(j, retroflex, true, false, 1.05 * initialEditFactor)));
                    }
                    // n、m 这类既是声母又是叹词音节：也按声母简拼解读（nh → 你好，而不只是 嗯…）
                    if (isVowelless(piece) && INITIALS.contains(piece)) lat[i].add(prep(new Seg(j, piece, false)));
                } else {
                    if (INITIALS.contains(piece) || (atEnd && prefixes.contains(piece))) lat[i].add(prep(new Seg(j, piece, false)));
                }
                // A reading reserved for the optional character panel may
                // have no word edges at all. Keep its literal reading but
                // also allow ordinary one-edit repairs (den → deng).
                if (correction && fuzzyLattice && !curPure && piece.length() >= 2) {
                    if (literal != null) {
                        if (i != 0 || atEnd || literal < rareStart || literal >= rareEnd
                                || !fullParse(in.substring(j), false, false)) continue;
                        graph.repairOpening = true;
                    }
                    for (Object[] fz : fuzzy(piece))
                        lat[i].add(prep(new Seg(j, (String) fz[0], true, false, (Double) fz[1])));
                }
            }
        }
        graph.rows = lat;
    }

    private static final class ReadingMask {
        final int id;
        final boolean[] allowed;
        ReadingMask(int id, List<String> readings, Seg part) {
            this.id = id;
            allowed = new boolean[readings.size()];
            for (int i = 0; i < allowed.length; i++) {
                String name = readings.get(i);
                allowed[i] = part.full ? name.equals(part.text)
                        : (!part.digits || name.length() > part.text.length()) && name.startsWith(part.text);
            }
        }
    }
    private final HashMap<String, ReadingMask> prefixMatch = new HashMap<>();

    // Full numeric syllables and their unfinished tails may share a
    // spelling, but they never share a set of permissible readings.
    private Seg prep(Seg g) {
        if (g.text.isEmpty()) return g;
        if (g.full && !g.digits) {
            Short id = sylId.get(g.text);
            g.sid = id == null ? -1 : id;
            if (g.text.equals("nv") || g.text.equals("lv")) {
                Short old = sylId.get(g.text.equals("nv") ? "nu" : "lu");
                if (old != null) g.legacyU = old;
            }
        } else {
            String key = g.full ? "=" + g.text : g.text;
            ReadingMask m = prefixMatch.get(key);
            if (m == null) {
                m = new ReadingMask(prefixMatch.size(), g.digits ? sylDigits : sylNames, g);
                prefixMatch.put(key, m);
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
        return s.match == null ? s.sid == sid : sid < s.match.allowed.length && s.match.allowed[sid];
    }

    private boolean matchesPart(Seg part, short syllable, int id, int at) {
        return segMatches(part, syllable) || part.legacyU == syllable && id < baseEntries
                && words.get(id).length() == syls.get(id).length
                && usesUmlaut(words.get(id).charAt(at), part.text.charAt(0));
    }

    private String initialKey(ArrayList<Seg> segs) {
        char[] key = new char[segs.size()];
        for (int i=0; i<key.length; i++) {
            char c = segs.get(i).text.charAt(0);
            key[i] = t9 ? t9Digit(c) : c;
        }
        return new String(key);
    }

    // Appending a key invalidates the unfinished lattice window, but not
    // a complete segment inside it. Large initials buckets are expensive
    // to rescan. Reuse the same dictionary matches at any absolute offset.
    private static final class Matches {
        final int[] source, ids;
        final int limit;
        final double penalty;

        Matches(int[] source, List<Edge> edges, int limit, double penalty) {
            this.source = source;
            this.limit = limit;
            this.penalty = penalty;
            ids = new int[edges.size()];
            for (int i = 0; i < ids.length; i++) ids[i] = edges.get(i).entry;
        }
    }
    private final HashMap<String, Matches> matches = new HashMap<>();

    // A fuzzy or partial spelling visits the same large initials buckets
    // many times, with different costs and different absolute offsets. Keep
    // just their syllable columns together. The IDs are immutable: appending
    // a reading replaces the bucket. Visibility and scores stay live.
    private static final int PACKED_READINGS = 256 * 1024; // at most 512 KiB of short values
    private final java.util.IdentityHashMap<int[], short[]> packedReadings = new java.util.IdentityHashMap<>();
    private int packedCount;

    private boolean matchColumns(int[] ids, ArrayList<Seg> segs, int end, int abbrev,
                                 boolean tail, double cost, ArrayList<Edge> out) {
        int n = segs.size(), size = ids.length;
        if (n < 2 || n > 3 || size > PACKED_READINGS / n) return false;
        Seg a = segs.get(0), b = segs.get(1), c = n == 3 ? segs.get(2) : null;
        // Old nu/lu readings require a character-level check for ü.
        if (a.legacyU >= 0 || b.legacyU >= 0 || c != null && c.legacyU >= 0) return false;
        short[] columns = packedReadings.get(ids);
        if (columns == null) {
            columns = new short[n * size];
            for (int i = 0; i < size; i++) {
                short[] reading = syls.get(ids[i]);
                if (reading.length != n) return false;
                for (int k = 0; k < n; k++) columns[k * size + i] = reading[k];
            }
            if (packedCount + columns.length > PACKED_READINGS) {
                packedReadings.clear();
                packedCount = 0;
            }
            packedReadings.put(ids, columns);
            packedCount += columns.length;
        }
        if (columns.length != n * size) return false;
        // Check a complete syllable before an ambiguous initial. Keep the
        // dictionary's original iteration order, including all score ties.
        int first = b.full && !a.full ? size : 0, second = size - first;
        Seg left = first == 0 ? a : b, right = first == 0 ? b : a;
        for (int i = 0; i < size; i++) {
            if (!segMatches(left, columns[first + i]) || !segMatches(right, columns[second + i])
                    || c != null && !segMatches(c, columns[2 * size + i])) continue;
            int id = ids[i];
            if (!hidden(id)) out.add(new Edge(end, id, abbrev, tail, cost));
        }
        return true;
    }

    private void matchBucket(int[] ids, ArrayList<Seg> segs, int end, int count, boolean tail,
                             int limit, ArrayList<Edge> out) {
        StringBuilder key = new StringBuilder(t9 ? "9" : "a");
        if (preferChat) key.append('+');
        if (tail) key.append('$');
        for (Seg part : segs) {
            int id = part.match != null ? part.match.id : -2 - part.sid;
            key.append((char) (id >>> 16)).append((char) id);
        }
        String code = key.toString();
        Matches old = matches.get(code);
        if (old == null || old.source != ids || old.penalty != curAbbrevPenalty || old.limit != limit) {
            ArrayList<Edge> group = new ArrayList<>();
            boolean fixed = true;
            candidate: for (int id : ids) {
                if (id >= bundledEntries) fixed = false;
                short[] sy = syls.get(id);
                if (sy.length != segs.size()) continue;
                for (int k = 0; k < sy.length; ++k)
                    if (!matchesPart(segs.get(k), sy[k], id, k)) continue candidate;
                if (!hidden(id)) group.add(new Edge(end, id, count, tail, 0));
            }
            // The entire group competes for a single end in pruneEdges.
            // Its stable top K contains every member that can survive the
            // final merge with competing segmentations for that same end.
            if (group.size() > limit) group = pruneEdges(group, limit);
            out.addAll(group);
            if (fixed) {
                if (matches.size() >= 1024) matches.clear();
                matches.put(code, new Matches(ids, group, limit, curAbbrevPenalty));
            }
        } else {
            for (int id : old.ids) out.add(new Edge(end, id, count, tail, 0));
        }
    }

    // Accumulate costs and both prefix keys once per edge, including
    // the initial of a full syllable before any later abbreviation.
    // Separators advance the input without changing this state.
    private void dfs(ArrayList<Seg>[] lat, int pos, int n, ArrayList<Seg> segs, ArrayList<Edge> out, int limit,
                     int abbreviations, int fullKey, int initials, double penalty, boolean spelled) {
        if (segs.size() >= maxWordSyl) return;
        for (Seg seg : lat[pos]) {
            if (seg.text.isEmpty()) {
                if (seg.end < n && !segs.isEmpty())
                    dfs(lat, seg.end, n, segs, out, limit, abbreviations, fullKey, initials, penalty, spelled);
                continue;
            }
            double cost = penalty + seg.cost;
            if (cost > 2.5) continue;
            int nAbbrev = abbreviations + (!seg.full && seg.end != n ? 1 : 0);
            boolean full = spelled && seg.full && (t9 || seg.sid >= 0 && seg.legacyU < 0);
            int syllable = t9 && full ? digitCode(seg).hashCode() : seg.sid;
            int hash = fullKey * 521 + syllable;
            char initial = seg.text.charAt(0);
            int brief = initials * 31 + (t9 ? t9Digit(initial) : initial);
            segs.add(seg);
            boolean tail = seg.end == n && !seg.full;
            boolean repair = !t9 && full && seg.repairWord && cost == 0 && segs.size() >= 2;
            int[] ids;
            if (!full) {
                ids = (t9 ? byInitT9 : byInit).get(initialKey(segs));
            } else if (t9) {
                StringBuilder code = new StringBuilder();
                for (int i = 0; i < segs.size(); i++) {
                    Seg part = segs.get(i);
                    if (i > 0) code.append('\'');
                    code.append(digitCode(part));
                }
                ids = byCodeT9.get(code.toString());
            } else {
                // A full path needs no initials string unless the exact
                // dictionary bucket fails and we actually try a correction.
                ids = byFull()[fullSlot(hash)];
            }
            if (ids != null && !full && !privacy && cost == 0 && ids.length >= 64
                    && (nAbbrev != 0 || tail)) {
                matchBucket(ids, segs, seg.end, nAbbrev, tail, limit, out);
            } else if (ids != null && (full || ids.length < 16 || !matchColumns(ids, segs, seg.end, nAbbrev, tail, cost, out))) {
                for (int id : ids) {
                    short[] sy = syls.get(id);
                    if (sy.length != segs.size()) continue;
                    boolean ok = true;
                    for (int k = 0; k < sy.length && ok; k++) ok = matchesPart(segs.get(k), sy[k], id, k);
                    if (ok && !hidden(id)) {
                        out.add(new Edge(seg.end, id, nAbbrev, tail, cost));
                        if (repair && (freq[id] >= 16 || userOnly.get(id))) repair = false;
                    }
                }
            }
            if (repair) repairSpelledWord(byInit.get(initialKey(segs)), segs, seg.end, out);
            if (seg.end < n && segs.size() < maxWordSyl) {
                int prefix = full ? hash : brief;
                if (t9 ? longerDigits.get(digitBit(prefix)) : longerPrefix.get(prefixBit(prefix)))
                    dfs(lat, seg.end, n, segs, out, limit, nAbbrev, hash, brief, cost, full);
            }
            segs.remove(segs.size() - 1);
        }
    }

    // A slip can also produce a valid syllable. Search the existing
    // same-initial word bucket instead of branching over the Cartesian
    // product of letter corrections in every syllable.
    private void repairSpelledWord(int[] bucket, ArrayList<Seg> segs, int end, ArrayList<Edge> out) {
        if (bucket == null) return;
        words: for (int id : bucket) {
            if (id >= baseEntries || freq[id] < 16) continue;
            short[] py = syls.get(id);
            if (py.length != segs.size()) continue;
            int changed = -1;
            for (int k = 0; k < py.length; k++) {
                if (segs.get(k).sid == py[k]) continue;
                if (changed != -1) continue words;
                changed = k;
            }
            if (changed < 0 || hidden(id) || rareHidden(id) || WordPack.suppressedWords.contains(words.get(id))) continue;
            String got = segs.get(changed).text, want = sylNames.get(py[changed]);
            if (got.length() < 2 || want.length() < got.length() || want.length() > got.length() + 1) continue;
            if (want.length() > got.length() && want.charAt(1) == 'h' && want.substring(2).equals(got.substring(1))) continue;
            for (Object[] edit : fuzzy(got)) {
                if (!want.equals(edit[0])) continue;
                out.add(new Edge(end, id, 0, false, .94 * (Double) edit[1]));
                break;
            }
        }
    }

    // —— 词边缓存：从位置 s 出发的词只取决于 in[s, s+窗口)，以及窗口是否到达串尾。
    // 长串每多打一个字母，前面绝大部分起点都能直接复用，解码近似增量。
    // A suffix can be reached from either a complete or a broken input.
    // Approximate edges are already pruned using both penalties. The same
    // spelling may therefore need a different shortlist after a new prefix
    // or a change to the user's typing preferences.
    private static final class CachedEdges {
        final double abbreviation, correction;
        final Edge[] relative;

        CachedEdges(List<Edge> edges, int start, double abbreviation, double correction) {
            this.abbreviation = abbreviation;
            this.correction = correction;
            relative = new Edge[edges.size()];
            for (int i = 0; i < relative.length; i++) {
                Edge x = edges.get(i);
                relative[i] = new Edge(x.end - start, x.entry, x.nAbbrev, x.tail, x.cost);
            }
        }
    }
    private final HashMap<String, CachedEdges> edgeCache = new HashMap<>();
    private static final int EDGE_WINDOW = 40;

    private List<Edge> openingEdges(Lattice graph) {
        if (graph.opening == null)
            graph.opening = edgesFrom(graph, 0, new ArrayList<Seg>(), false);
        return graph.opening;
    }

    private ArrayList<Edge> edgesFrom(Lattice graph, int s, ArrayList<Seg> segs, boolean widened) {
        String in = graph.input;
        ArrayList<Seg>[] lat = graph.rows;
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
        // Keep both parse modes warm as each keystroke changes the tail.
        char edit = !correction || !fuzzyLattice ? '-' : curFullSpelled ? 'F' : 'f';
        String key = (t9 ? "9" : "a") + (preferChat ? "" : "l") + (privacy || reviewFirst ? "p" : "")
                + (curPure ? "j" : "") + edit + (e == n ? "$" : "") + in.substring(s, e);
        if (allowMedialRepair(in)) key = "~" + key;
        // A reserved reading at the start can now be corrected, even
        // if it was already decoded in the middle of a longer sentence.
        if (s == 0 && graph.repairOpening) key = "!" + key;
        if (widened) key="+"+key; // Store only spelling alternatives, never the editor prefix.
        CachedEdges cached = edgeCache.get(key);
        if (cached == null || cached.abbreviation != curAbbrevPenalty || cached.correction != curFuzzyPenalty) {
            int limit = t9 ? 96 : widened ? 64 : keepApprox;
            ArrayList<Edge> raw = new ArrayList<>();
            dfs(lat, s, n, segs, raw, limit, 0, 1, 7, 0, true);
            ArrayList<Edge> abs = pruneEdges(raw, limit);
            cached = new CachedEdges(abs, s, curAbbrevPenalty, curFuzzyPenalty);
            if (edgeCache.size() > (widened ? 1200 : 4000)) edgeCache.clear();
            edgeCache.put(key, cached);
        }
        ArrayList<Edge> out = new ArrayList<>(cached.relative.length);
        for (Edge x : cached.relative) {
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
    // Also include bundled everyday words when using static dictionary IDs.
    // Neural tables are still indexed by the original baseEntries.
    private int bundledEntries;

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

    /** 每个终点上，简拼/容错得到的词只保留先验最高的若干个（长串里它们占词边的九成，几乎从不胜出） */
    static int keepApprox = 20;
    private ArrayList<Edge> pruneEdges(ArrayList<Edge> all,int limit) {
        ensureCaches();
        // A cached suffix may start at a different offset after a prefix pick.
        // Beam ties depend on traversal order. Visit ends in increasing order
        // so a change of absolute index cannot reorder the same relative edges.
        TreeMap<Integer, ArrayList<Edge>> approx = new TreeMap<>();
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
        staticOpenings.clear();
        bridgeCache.clear();
        matches.clear();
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
        PredictionModel.Bucket links;

        void reset(String prev) {
            links = general.transitions(prev);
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
        s += userGain(prev, w, lm, now, e, 0);
        if (prev != null && prev.equals(queryPrevious)) s += contextBonus(w, lm);
        else if (prev != null) s += 1.6 * (left == null ? general.transition(prev, w, lm)
                : PredictionModel.transitionScore(left.links, w, lm));
        ws[0]=s;
        ws[1]=lm;
    }

    double contextBonus(String w, double lm) {
        if (hints.isEmpty()) return 0;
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
        String keys = s.replace('ü','v').replace('Ü','v');
        // In ju/qu/xu/yu the dots of ü are omitted. Fold only the
        // reading, preserving the number of keys and every separator.
        return keys.indexOf('v') < 0 ? keys : keys.replace("jv","ju").replace("qv","qu")
                .replace("xv","xu").replace("yv","yu");
    }

    // 只转换分好音节的读音，不在连续输入中替换（例如 nu + er）。
    static String ueSpelling(String reading) {
        return SpellingMatcher.ueSpelling(reading);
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
        if (pending.isEmpty()) return context;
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

    // Inspected by viableRepair even if we already have enough sentences.
    private static final int REPAIR_WINDOW = 24;

    // Different last characters guarantee distinct complete strings, even
    // when the paths into a word have different segmentations. Collisions
    // or skipped samples can only lower the bound. Keep all ties.
    static final class EndScores {
        static final int BUCKETS = 128;
        private final double[] best = new double[BUCKETS], sorted = new double[BUCKETS];
        private final double[] leaders;
        private final int quota;
        private int seen;
        private double floor = Double.NEGATIVE_INFINITY;

        EndScores(int sentenceLimit, int width) {
            leaders = new double[width];
            quota = Math.max(REPAIR_WINDOW, sentenceLimit);
            java.util.Arrays.fill(best, Double.NEGATIVE_INFINITY);
        }

        void startCut() {
            java.util.Arrays.fill(leaders, Double.NEGATIVE_INFINITY);
        }

        void sample(String word, double score) {
            if (word.isEmpty()) return;
            int key = word.charAt(word.length() - 1) & (BUCKETS - 1);
            if (score > best[key]) best[key] = score;
            // Reuse the previous bound between powers of two.
            seen++;
            if (seen >= 32 && (seen & (seen - 1)) == 0) {
                System.arraycopy(best, 0, sorted, 0, BUCKETS);
                java.util.Arrays.sort(sorted);
                floor = sorted[BUCKETS - quota];
            }
        }

        boolean retain(int k, double score, boolean linked) {
            // All endings from this state have the same first edge. Its
            // best path is needed to rank that opening independently.
            if (score < floor && score < leaders[k] && !linked) return false;
            if (score > leaders[k]) leaders[k] = score;
            return true;
        }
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

        Openings() { ends = new int[0]; }

        Openings(int[] cuts) {
            ends=java.util.Arrays.copyOf(cuts,Math.min(3,cuts.length-1));
        }

        boolean matches(int[] cuts) {
            if (ends.length!=Math.min(3,cuts.length-1)) return false;
            for (int i=0;i<ends.length;i++) if (ends[i]!=cuts[i]) return false;
            return true;
        }

        void offer(String text,int end,int id,double score,double lm) {
            offer(text, end, id, null, score, lm);
        }

        void offer(String text, int end, int id, int[] path, double score, double lm) {
            ArrayList<Candidate> bucket=text.length()==1 ? singles : words;
            int at=0;
            while (at<bucket.size() && bucket.get(at).score>=score) at++;
            if (at>=KEEP) return;
            for (int j=0;j<bucket.size();j++) if (text.equals(bucket.get(j).text)) {
                if (j<at) return;
                bucket.remove(j);
                break;
            }
            bucket.add(at, new Candidate(text, text, end, score, path == null ? new int[]{id} : path, lm, false));
            if (bucket.size()>KEEP) bucket.remove(KEEP);
        }
    }

    // An initials bucket depends only on the first one to three digits
    // (or letters), so the same bucket recurs as a sentence grows. Cache
    // only built-in entry IDs. Never store a prefix, context, or user row.
    private final java.util.IdentityHashMap<int[],int[]> staticOpenings=new java.util.IdentityHashMap<>();
    private java.util.Set<String> staticSuppressed;
    private int staticPolicy=-1;

    private int[] isolatedOpenings(int[] ids,int syllables,boolean opening) {
        java.util.Set<String> suppressed=WordPack.suppressedWords;
        int policy=(opening ? 2 : 0) | (preferChat ? 1 : 0);
        if (staticSuppressed!=suppressed || staticPolicy!=policy) {
            staticOpenings.clear();
            staticSuppressed=suppressed;
            staticPolicy=policy;
        }
        int[] found=staticOpenings.get(ids);
        if (found!=null) return found;
        Openings row=new Openings();
        List<Candidate> bucket=syllables==1 ? row.singles : row.words;
        double bonus=preferChat ? Openings.CHAT_WEIGHT*ChatPrior.CAP : 0;
        for (int id:ids) {
            if (id>=baseEntries) return ids;
            double base=uniCache[id]+defaultGain(id);
            double score=base+readCache[id]+.6*(syllables-1);
            double floor=bucket.size()<Openings.KEEP ? Openings.MIN_SCORE : bucket.get(Openings.KEEP-1).score;
            if (score+bonus<floor) continue;
            String word=words.get(id);
            if (syls.get(id).length!=syllables || word.length()!=syllables) continue;
            if (preferChat) score+=Openings.CHAT_WEIGHT*chat.bonus(word,base,opening);
            if (score>=floor && !suppressed.contains(word)) row.offer(word,syllables,id,score,base);
        }
        int[] result=new int[bucket.size()];
        for (int i=0;i<result.length;i++) result[i]=bucket.get(i).entries[0];
        staticOpenings.put(ids,result);
        return result;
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
        boolean independent = queryPrevious == null && hints.isEmpty() && !hasLiveCounts;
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
            if (independent && initials && !privacy && ids.length>=192)
                ids=isolatedOpenings(ids,k+1,opening);
            List<Candidate> bucket=k==0 ? hits.singles : hits.words;
            HashSet<String> known=hasLiveCounts && !privacy ? user.knownAmong(ids,words) : null;
            next: for (int id:ids) {
                // For an isolated opening the LM adjustment is zero. Apply
                // the exact same upper bound before touching syllable rows.
                double floor=bucket.size()<Openings.KEEP ? Openings.MIN_SCORE : bucket.get(Openings.KEEP-1).score;
                double base=uniCache[id]+defaultGain(id);
                if (independent && base+readCache[id]+.6*k+maxBonus<floor) continue;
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
                double lm=independent ? base : left.score(word,base);
                double score=base+readCache[id];
                if (!independent) score=score+.35*(lm-base)+.5*contextBonus(word,lm);
                if (known!=null && known.contains(word)) score+=userGain(queryPrevious,word,lm,now);
                score+=.6*k;
                // T9 initials may match thousands of entries. Skip the
                // logarithmic chat score only when it cannot change the top.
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

    // The best T9 sentence can change after learning. A different sentence
    // may still have the exact split the user chose. Recover at most one
    // such opening, without inserting a new whole sentence into the beam.
    private void keepLearnedOpening(PrefixOrder picks, List<Candidate> row, String code) {
        if (!t9 || !hasLiveCounts || privacy || reviewFirst || pendingPick != null
                || code.length() < 4 || !keypadDigits(code)) return;
        for (int i = 0; i < Math.min(5, row.size()); i++) {
            Candidate source = row.get(i);
            int n = source.text.length();
            // A learned compound has at most eight characters. Require a
            // word on both sides, rather than matching a common last letter.
            if (n < 4 || n > 8 || source.consumed != code.length() || source.corrected
                    || source.completion || source.prediction || source.isSymbol() || source.continued) continue;
            for (int size = Math.min(5, n - 2); size >= 2; size--) {
                String tail = source.text.substring(size);
                if (!user.knows(tail) || WordPack.suppressedWords.contains(tail)) continue;
                Candidate part = learnedOpening(source, code, size, tail);
                if (part == null) continue;
                // Use a spare slot, then promote only among partial choices.
                picks.paths.add(part);
                picks.priority.add(0, part);
                return;
            }
        }
    }

    private Candidate learnedOpening(Candidate source, String code, int size, String tail) {
        String[] sounds = pinyinOf(source).split("'");
        if (sounds.length != source.text.length()) return null;
        int[] ends = WordPack.syllableEnds(code, sounds, true);
        if (ends == null) return null;
        int cut = ends[size - 1];
        if (cut <= 0 || cut >= code.length()) return null;
        boolean known = user.knows(source.text);
        String word = known ? source.text.substring(0, size) : null;
        if (!known && exactWords != null && cut > size) {
            // The learned expression itself may have left the beam. Accept
            // an alternate opening only with the same digits, a verified
            // reading and a count for the entire expression, including tail.
            for (ExactWords.Hit hit : exactWords.lookup(code.substring(0, cut), true)) {
                if (hit.text.length() != size || !user.knows(hit.text + tail)) continue;
                String[] prefix = hit.reading.split(" ");
                if (prefix.length != size) continue;
                System.arraycopy(prefix, 0, sounds, 0, size);
                word = hit.text;
                break;
            }
        }
        if (word == null || WordPack.suppressedWords.contains(word)
                || WordPack.suppressedWords.contains(word + tail)) return null;
        int[] ids = alignedEntries(word, "", sounds, false);
        if (ids == null) return null;
        Candidate part = new Candidate(word, word, cut, source.score, ids, source.lmPart, false);
        // A single tap can be recorded as several dictionary entries.
        // In that case require an independent reading for the whole term.
        if (known && !user.knows(word) && (exactWords == null
                || !listedTerm(exactWords.lookup(pinyinOf(part), false), word))) return null;
        part.sentence = new Sentence(word + tail, sounds, sounds);
        return part;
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
            PrefixOrder order = new PrefixOrder(row,picks,alternatives,commonOpenings(decoded,ends),head,fragment);
            keepLearnedOpening(order, row, in);
            return order;
        }
        return null;
    }

    private List<Candidate> mixPrefixes(List<Candidate> row, PrefixOrder picks, Origin origin, String code) {
        if (picks==null || picks.paths.isEmpty() || row.isEmpty()) return row;
        int length = code.length();
        // Keep all five leading choices, including tap-only continuations.
        // Interleave distinct cuts instead of grouping every short homophone.
        // Two-syllable spellings often have many genuine homophones.
        // Start their extra single characters after the first nine.
        int slot = picks.pair ? 20 : 5;
        int limit = maxCandidates;
        ArrayList<Candidate> out = new ArrayList<>(row);
        for (int rank=0;rank<picks.paths.size();rank++) {
            Candidate c=picks.paths.get(rank);
            // New homophones compete for existing partial positions. Avoid
            // pushing whole phrases down just to expand the shortlist.
            if (rank==picks.cuts) slot=Math.max(slot,20);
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
        if (picks.longInitials && out.size()>9) {
            Candidate mixed=out.get(8), next=out.get(9);
            if (mixed.consumed==length && mixed.text.length()<length && mixed.entries.length>1
                    && !mixed.completion && !mixed.corrected && !mixed.classic && !mixed.prediction
                    && mixed.extra==null && !protectChoice(mixed)
                    && next.consumed<length && !next.completion && !next.prediction)
                Collections.swap(out,8,9);
        }
        picks.rank(out,picks.pair ? 9 : 5,length);
        return out;
    }

    // Ordinary paths can be rescored or promoted independently of the first frame.
    private static Candidate copyPath(Candidate c) {
        Candidate d = new Candidate(c.text, c.evalText, c.consumed, c.score, c.entries, c.lmPart, c.prediction);
        d.corrected = c.corrected; d.extra = c.extra; d.entered = c.entered; d.origin = c.origin;
        d.omitted = c.omitted; d.finalInitial = c.finalInitial; d.classic = c.classic; d.keyOnlyClassic = c.keyOnlyClassic; d.rare = c.rare;
        d.versePriority = c.versePriority;
        d.exactTail = c.exactTail;
        d.reserveThird = c.reserveThird; d.generatedReply=c.generatedReply; d.chatRank=c.chatRank;
        d.nineInput=c.nineInput; d.phraseInput=c.phraseInput; d.digitFrame=c.digitFrame;
        d.piece=c.piece; d.partialPick=c.partialPick; d.continued=c.continued; d.sentence=c.sentence;
        return d;
    }

    /** 主查询：原输入 + 纠错变体，合并后神经重排 */
    public List<Candidate> query(String raw) { return query(raw, true); }

    private static boolean completeFirstFrame(Candidate first, boolean refresh) {
        return first.continued || first.piece || refresh && first.nineInput != null;
    }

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
        if (origin!=null && (origin.endings!=null || origin.semantic!=null || origin.syllable!=null) && !refresh) return null;
        if (completeFirstFrame(src.get(0), refresh)) return null;
        Prefixes prefixes = origin == null ? null : origin.prefixes;
        List<Candidate> original = prefixes != null && prefixes.original != null ? prefixes.original : src;
        List<Candidate> beam=refresh && origin.direct!=null ? origin.direct : original;
        ArrayList<Candidate> exact = null;
        int symbolIndex = 0, opened = 0;
        for (Candidate c : beam) {
            // This display-only single character must not enter the beam.
            if (origin!=null && c==origin.syllable) continue;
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
                && current(src.get(0)) && rankAligned(norm(origin.pending), out, false, null);
        if (!alignedResult)
            rerank(out, currentContext ? origin.incomplete : null, currentContext ? origin.last : null,
                    currentContext && origin.paths && origin.nine==t9);
        // Keep a whole aligned path in preference to its tap-only completion.
        List<Candidate> extraReadings = null;
        if (refresh && !alignedResult) {
            String code = norm(origin.pending);
            extraReadings = secondaryReadings(code);
            if (rankAligned(code, out, true, extraReadings)) alignedResult = true;
        }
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
        String ambiguousDigits=null;
        if (refresh) {
            String code=norm(origin.pending);
            if (!code.equals(origin.pending) || !mixedAlternatives(code,out,origin))
                phoneticAlternative(code,out,origin);
            spokenReplies(out,code,origin);
            boolean openings=t9 && code.equals(origin.pending) && nineSentences(out,code,origin);
            if (code.equals(origin.pending)) dialogueChoices(out,code,origin,true);
            if (openings && code.length()<=8) nineOpenings(out,code,origin);
            if (openings) coldNineReplies(out,code,origin,true);
            else if (t9 && code.equals(origin.pending)) ambiguousDigits=code;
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
        boolean livePrefixes = prefixes != null && currentContext && origin.nine == t9 && current(src.get(0));
        List<ExactWords.Hit> hits = Collections.emptyList();
        if (livePrefixes) {
            if (refresh) exactTerm = preferWholeTerm(out, prefixes.code, exactTerm);
            // Private queries deliberately leave origin.pending empty. Reapply
            // only the typed dictionary matches after the model has sorted
            // its own paths. Do not retain the raw input or refresh context.
            if (exactWords != null && (refresh || privacy)) {
                hits = privacy ? exactWords.lookup(prefixes.code, t9)
                        : exactMatches(out, prefixes.code);
                exactTerm = rankExact(out, prefixes.code, hits, exactTerm, origin);
            }
        }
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
        }
        for (Candidate c : out) if (!c.isSymbol() && !c.completion) c.alternative = c != out.get(0);
        if (livePrefixes) {
            PrefixOrder picks = refresh ? prefixPicks(out, prefixes, exactTerm) : prefixes.first;
            out = new ArrayList<>(mixPrefixes(out, picks, origin, prefixes.code));
        }
        if (currentContext && origin.pieces != null && origin.nine == t9 && current(src.get(0)))
            spellOut(out, origin.pieces.code, origin, null);
        if (livePrefixes) shareWrittenForms(out, hits, prefixes.code);
        if (extraReadings != null) shareLetters(out, extraReadings, origin);
        if (ambiguousDigits!=null) coldNineReplies(out,ambiguousDigits,origin,false);
        if (refresh && t9) {
            finishNineReplies(out, origin.pending, origin, ambiguousDigits != null, hits);
        }
        if (refresh) offerFieldInitials(out, origin.pending, origin);
        if (symbol != null && offerSymbols) out.add(Math.min(symbolIndex, out.size()), symbol);
        if (refresh && origin.endings!=null) showEndings(out,origin,origin.endings,src);
        if (refresh && daily!=null && (origin.semantic!=null || origin.syllable!=null)) {
            DailyWords.Scores cached=daily.cached(context.substring(Math.max(0,context.length()-wordContextChars)));
            if (cached!=null && origin.semantic!=null) showSemantic(out,origin,origin.semantic,src,cached,origin.endings);
            // A suppression update can arrive before the new pack is installed.
            if (origin.syllable!=null && src.contains(origin.syllable) && current(origin.syllable))
                showSyllable(out,origin,origin.syllable,cached,origin.semantic);
        }
        return out;
    }

    // The cold-start sentence encoder is intentionally disabled with pending
    // text. On T9 the remaining digits can then have no lexical path at all.
    // Carry only a still-aligned suffix, resolving its real dictionary IDs
    // again so a hidden word or a changed reading cannot be committed.
    private Candidate pendingSuffix(String code) {
        PendingPick pick = pendingPick;
        if (pick == null || pick.sentence == null || !pick.matches(this, code)) return null;
        return alignedSuffix(pick, pick.sentence, code);
    }

    private Candidate alignedSuffix(PendingPick pick, Sentence s, String code) {
        String text = s.text.substring(pick.size);
        if (text.isEmpty() || WordPack.suppressedWords.contains(text)) return null;
        String[] reading = java.util.Arrays.copyOfRange(s.syllables, pick.size, s.syllables.length);
        int[] ids = alignedEntries(text, "", reading, false);
        if (ids == null) return null;
        Candidate c = new Candidate(text, text, code.length(), 0, ids, 0, false);
        if (s.entered != s.syllables)
            c.entered = String.join("'", java.util.Arrays.copyOfRange(s.entered, pick.size, s.entered.length));
        c.continued = true;
        c.corrected = s.repaired;
        c.phraseInput = code;
        return c;
    }

    private static boolean keypadDigits(String code) {
        for (int i = 0; i < code.length(); i++)
            if (code.charAt(i) < '2' || code.charAt(i) > '9') return false;
        return !code.isEmpty();
    }

    // Private fields, context gates and an edited remainder can all leave
    // a digit sequence without a full path. The empty row hides the expand
    // button. Offer selectable cuts without enabling any gated predictors.
    private void emptyNinePrefixes(String code, List<Candidate> row) {
        if (!keypadDigits(code)) return;
        // A query for two digits can return a *single* syllable. Taking
        // that first and deduplicating by text eats the next initial
        // (我 is both 9 and 96). In a failed lattice, reserve genuine
        // one-digit-per-character cuts before showing full readings.
        ensureCaches();
        Openings hits = new Openings();
        for (int size = 1; size <= 3 && size < code.length(); size++) {
            int[] ids = byInitT9.get(code.substring(0, size));
            if (ids == null) continue;
            for (int id : ids) {
                String word = words.get(id);
                if (word.length() != size || syls.get(id).length != size || hidden(id) || rareHidden(id)
                        || WordPack.suppressedWords.contains(word)) continue;
                double prior = charPrior(id);
                hits.offer(word, size, id, prior + .6 * (size - 1), prior);
            }
        }
        for (int i = 0; i < Openings.KEEP; i++) {
            if (i < hits.singles.size()) row.add(hits.singles.get(i));
            if (i < hits.words.size()) row.add(hits.words.get(i));
        }
        for (Candidate cut : row) {
            cut.phraseInput = code;
            cut.partialPick = true;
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
        Lattice graph = new Lattice(in);
        ArrayList<Candidate> result = queryCore(graph, last, scores, edits, abbreviatedOpening, prefixes);
        if (in.isEmpty()) return result;
        if (correction && !t9 && !fuzzyLattice) {
            HashMap<String, Candidate> best = new HashMap<>();
            for (Candidate c : result) best.put(c.text, c);
            for (String[] v : correctionVariants(spelling)) {
                String var = v[0];
                double cost = Double.parseDouble(v[1]);
                int taken = 0;
                for (Candidate c : queryCore(new Lattice(var), null, scores, null, false, null)) {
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
            extraCandidates(result, in, general.terms, false, initials, null);
            if (!privacy) {
                extraCandidates(result, in, queryPack, false, initials, scores);
                extraCandidates(result, in, personal.terms, true, initials, null);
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
        List<Candidate> extraReadings = null;
        if (doRerank && !rankAligned(in, result, false, null)) {
            rerank(result, profile, last, paths);
            extraReadings = secondaryReadings(in);
            rankAligned(in, result, true, extraReadings);
        }
        demoteSuppressed(result);
        // The incomplete-input switch does not govern ordinary full spellings
        // or the complete onsets zh/ch/sh. Use the same boundary as prepareHints.
        boolean ordinary=!t9 && in.length()>1 && (INITIALS.contains(in) || !initials);
        boolean contextual=offerCompletions && offerNext && preferChat && !privacy && (ordinary || enhanceIncomplete)
                && pending.isEmpty() && in.length()==raw.length() && in.indexOf('\'')<0
                && (!t9 || keypadDigits(in)) && !result.isEmpty();
        PredictionModel.Endings endings=contextual ? PredictionModel.continuations(
                general.terms,queryPack,context,in,t9) : null;
        // Even one or two context characters can support a whole word.
        // With little context, prefer a matched term to a generic expansion.
        boolean firstKey=in.length()==1 && contextual && smartInput() && scores!=null
                && (scores.length>=5 || endings==null) && completionBin(in.charAt(0))>=0;
        // Reuse the reading scan for semantic candidates. With a short
        // literal ending firstKey can be false, so keep a direct fallback.
        ArrayList<Integer> shortlist=firstKey && semantics!=null ? new ArrayList<>() : null;
        if ((mayComplete || firstKey) && !result.isEmpty()) {
            List<Candidate> more = completions(in, result, scores, shortlist);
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
        if (openings && in.length()<=8) nineOpenings(result,in,null);
        if (openings) coldNineReplies(result,in,null,true);
        if (suffix != null) {
            for (int i = result.size() - 1; i >= 0; i--)
                if (result.get(i).text.equals(suffix.text)) result.remove(i);
            result.add(0, suffix);
        } else if (t9 && result.isEmpty() && in.equals(raw) && (enhanceIncomplete || !pending.isEmpty()))
            emptyNinePrefixes(in, result);
        trimCandidates(result, in);
        Candidate exactTerm = t9 ? null : appendExact(result, graph);
        List<ExactWords.Hit> hits = Collections.emptyList();
        if (in.length() == raw.length()) {
            exactTerm = preferWholeTerm(result, in, exactTerm);
            if (exactWords != null && prefixes != null) {
                hits = exactMatches(result, in);
                // The neural pass must see its original shortlist and scores.
                if (!hits.isEmpty() && !doRerank && direct == null && neural != null && alpha > 0 && !privacy) {
                    direct = new ArrayList<>(result);
                    if (offerSymbols) SymbolCandidates.insert(direct, in, t9);
                }
                exactTerm = rankExact(result, in, hits, exactTerm, null);
            }
        }
        demoteSuppressed(result);
        if (offerSymbols && in.length() == raw.length()) SymbolCandidates.insert(result, in, t9);
        if (result.isEmpty() && in.length() == raw.length() && in.length() > 1 && !keypadDigits(in))
            emptyOpening(in, result);
        if (contextual && endings==null && scores!=null && (ordinary || smartInput())
                && (firstKey && t9 || mayComplete && scores.length<3))
            endings=modelContinuation(in,scores);
        // Keep the original beam for the neural pass. A tap-only extension
        // must not displace an exact path in the automatic shortlist.
        // Exact suffix continuations take precedence over whole-word guesses.
        boolean spaceForWord=endings==null || endings.best[2]==null && endings.best[0].prefixChars!=context.length();
        SemanticOffers semantic=contextual && spaceForWord && (ordinary || smartInput())
                ? semantic(in,scores,result,shortlist) : null;
        if ((endings!=null || semantic!=null) && !doRerank && neural!=null && alpha>0 && direct==null && prefixes==null)
            direct=new ArrayList<>(result);
        stamp(result, profile, doRerank || privacy ? null : raw, last, paths,
                scores==null ? null : scores.keyMass(this,in,t9),direct);
        if (result.isEmpty()) return result;
        Origin origin = result.get(0).origin;
        // The symbol is an extra tap target. Keep it in the rerank
        // snapshot, but never count it against a text or prefix budget.
        List<Candidate> shown = result;
        int symbolIndex = -1;
        for (int i = 1; i < Math.min(3, result.size()); i++) {
            if (result.get(i).isSymbol()) {
                symbolIndex = i;
                shown = new ArrayList<>(result);
                shown.remove(i);
                break;
            }
        }
        if (prefixes != null) {
            prefixes.first = prefixPicks(shown, prefixes, exactTerm);
            shown = mixPrefixes(shown, prefixes.first, origin, in);
            if (!doRerank && neural != null && alpha > 0) {
                // Only the original paths compete for neural scores.
                prefixes.original = result;
                if (shown == result) shown = new ArrayList<>(result);
                origin.prefixes = prefixes;
            }
        }
        if (prefixes != null || in.length() == raw.length()) spellOut(shown, in, origin, graph);
        if (prefixes != null) shareWrittenForms(shown, hits, in);
        if (extraReadings != null && in.equals(raw)) shareLetters(shown, extraReadings, origin);
        if (in.equals(raw)) {
            if (t9 && doRerank) {
                if (!openings) coldNineReplies(shown, in, origin, false);
                finishNineReplies(shown, in, origin, !openings, hits);
            } else if (t9 && !shown.isEmpty() && (neural == null || alpha <= 0
                    || completeFirstFrame(shown.get(0), true))) {
                // There will be no second pass to supply the shorter cut.
                offerLeadingDigit(shown, in, origin);
            }
            offerFieldInitials(shown, in, origin);
        }
        if (symbolIndex >= 0) shown.add(Math.min(symbolIndex, shown.size()), result.get(symbolIndex));
        if (endings!=null) {
            if (!doRerank) origin.endings=endings;
            showEndings(shown,origin,endings,null);
        }
        if (semantic!=null) {
            if (!doRerank) origin.semantic=semantic;
            showSemantic(shown,origin,semantic,null,scores,endings);
        }
        if (contextual && !t9 && in.equals(raw) && (endings==null || endings.best[0].prefixChars==0)) {
            Candidate syllable=longerSyllable(in,scores);
            if (syllable!=null && showSyllable(shown,origin,syllable,scores,semantic) && !doRerank)
                origin.syllable=syllable;
        }
        return shown;
    }

    // ================= 逐段选词 =================
    // 任何一句话都可能含有词典和模型都猜不到的人名或生僻词。在排好的候选之后，列出能作为开头的词和
    // 第一个音节的全部常用字，保证整串总能一段一段选完。完整字表（含生僻字）在展开后的读音分组里。
    private static final int PIECE_WORDS = 9, PIECE_CHARS = 45, PIECE_LIMIT = 240;
    private static final int DIGIT_WORDS = 12, DIGIT_COMPOUNDS = 6, OFFERED_DEPTH = 36;

    private static final class Pieces {
        final String code;
        final int first;
        final boolean spelled;
        final List<Integer> cuts;
        final boolean[] spelledSuffix;
        int split = -1;
        final ArrayList<Candidate> words = new ArrayList<>();
        final ArrayList<Candidate> mixed = new ArrayList<>();
        final ArrayList<List<Candidate>> characters = new ArrayList<>();
        Pieces(String code, int first, boolean spelled, List<Integer> cuts, boolean[] spelledSuffix) {
            this.code = code; this.first = first; this.spelled = spelled; this.cuts = cuts;
            this.spelledSuffix = spelledSuffix;
        }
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

    /** Positions from which the rest can be spelled without abbreviations. */
    private boolean[] readable(String in) {
        int n = in.length();
        boolean[] ok = new boolean[n + 1];
        ok[n] = true;
        for (int i = n - 1; i >= 0; i--) {
            char key = in.charAt(i);
            if (key == '\'') { ok[i] = ok[i + 1]; continue; }
            boolean digit = isDigit(key);
            for (int j = i + 1; j <= Math.min(n, i + maxSylLen) && !ok[i]; j++) {
                if (in.charAt(j - 1) == '\'' || isDigit(in.charAt(j - 1)) != digit) break;
                if (!ok[j]) continue;
                String part = in.substring(i, j);
                ok[i] = digit ? j > i + 1 && t9Codes.contains(part) : sylId.containsKey(part) && !isVowelless(part);
            }
        }
        return ok;
    }

    // An i/u/v cannot begin an ordinary pinyin syllable. Keep a
    // user separator and any one-key reading defined by an installed pack.
    private boolean strandedFinal(String code, int end) {
        if (t9 || end <= 0 || end >= code.length() || code.charAt(end-1) == '\''
                || "iuv".indexOf(code.charAt(end)) < 0) return false;
        String tail = code.substring(end,end+1);
        return !sylId.containsKey(tail) && !prefixes.contains(tail);
    }

    // A transposed initial and vowel need not make an exact opening
    // unusable. Leave the raw suffix for the normal correction pass. A
    // trailing vowel alone, or a locked syllable, is never repairable here.
    private boolean swappedTail(String in, int end, boolean[] ok) {
        if (!correction || !fuzzyLattice || in.length() - end < 4 || in.indexOf('\'') >= 0) return false;
        for (int j = end + 2; j <= Math.min(in.length(), end + maxSylLen); j++) {
            if (!ok[j]) continue;
            String swapped = in.substring(end + 1, end + 2) + in.charAt(end) + in.substring(end + 2, j);
            if (sylId.containsKey(swapped)) return true;
        }
        return false;
    }

    private boolean completeSyllable(String part) {
        return part.length() > 1 && (isDigit(part.charAt(0)) ? t9Codes.contains(part) : sylId.containsKey(part));
    }

    /** 第一个音节的各种切法，首选候选的切法在前。完整音节以外，声母也可以独立成段。 */
    private List<Integer> openingCuts(String in, int first, boolean[] ok) {
        int n = in.length(), limit = in.indexOf('\'');
        if (limit < 0) limit = n;
        // A reading locked in the nine-key sidebar already has a fixed
        // length, including the closing separator after the last digit.
        if (t9 && limit < n && sylId.containsKey(in.substring(0, limit)))
            return Collections.singletonList(limit + 1);
        final ArrayList<Integer> cuts = new ArrayList<>(), mixed = new ArrayList<>(), initials = new ArrayList<>();
        // One complete syllable (lv) is not an initial and a stray letter.
        boolean digit = isDigit(in.charAt(0)), whole = !digit && completeSyllable(in);
        for (int i = Math.min(limit, maxSylLen); i > 0; i--) {
            if (isDigit(in.charAt(i - 1)) != digit) continue;
            int end = i < n && in.charAt(i) == '\'' ? i + 1 : i;
            String part = in.substring(0, i);
            if (strandedFinal(in, end) && !(completeSyllable(part) && swappedTail(in, end, ok))) continue;
            // A lone initial, e.g. the last key of a sentence, is a cut by itself.
            if (end >= n && (i > 1 && (digit || !INITIALS.contains(part)))) continue;
            // Prefer xi+an to xia+n. A mixed suffix is still selectable,
            // including T9 initials the ordinary lattice cannot decode.
            if (completeSyllable(part)) (ok[end] ? cuts : mixed).add(end);
            else if ((i == 1 || !digit && INITIALS.contains(part))
                    && (!whole || end == first || end < n && "aeo".indexOf(in.charAt(end)) >= 0))
                initials.add(end);
        }
        cuts.addAll(mixed);
        Integer wanted = first;
        if (cuts.remove(wanted) || initials.remove(wanted)) cuts.add(0, wanted);
        cuts.addAll(initials);
        return cuts;
    }

    private static String cutPart(String in, int end) {
        return in.substring(0, in.charAt(end - 1) == '\'' ? end - 1 : end);
    }

    private boolean fullOpening(String part, int end) {
        return completeSyllable(part) || t9 && part.length() < end && sylId.containsKey(part);
    }

    // A locked T9 spelling or a broken suffix can leave the lattice
    // empty. Without at least one real pick the keyboard cannot open
    // the reading groups. Do not synthesize a reading for that suffix.
    private void emptyOpening(String in, List<Candidate> row) {
        List<Integer> cuts = openingCuts(in, 0, readable(in));
        if (cuts.isEmpty()) return;
        int end = cuts.get(0);
        String part = cutPart(in, end);
        if (!fullOpening(part, end) && in.charAt(end - 1) != '\'') return;
        ensureCaches();
        List<Edge> edges = openingEdges(lattice(in));
        for (Candidate c : openingCharacters(in, end, edges)) {
            if (WordPack.suppressedWords.contains(c.text)) continue;
            c.phraseInput = in;
            c.partialPick = end < in.length();
            c.continued = !c.partialPick;
            row.add(c);
            return;
        }
    }

    private Pieces pieces(String in, int first, Lattice graph) {
        boolean[] spelledSuffix = readable(in);
        List<Integer> cuts = openingCuts(in, first, spelledSuffix);
        if (cuts.isEmpty()) return null;
        ensureCaches();
        final int main = cuts.get(0), n = in.length();
        boolean spelled = fullOpening(cutPart(in, main), main);
        boolean clean = spelled && (t9 || fullParse(in, true, false));
        Pieces out = new Pieces(in, first, spelled, cuts, spelledSuffix);
        if (graph == null) graph = lattice(in);
        List<Edge> edges = openingEdges(graph);
        if (!t9 && !clean && enhanceIncomplete && in.length() >= 3 && !isPureInitials(in))
            mixedOpenings(out, graph.rows);
        ArrayList<Edge> multi = new ArrayList<>();
        for (Edge e : edges) {
            if (e.end >= n || e.entry < 0 || e.alternate != null || e.tail || e.cost > 0 || clean && e.nAbbrev > 0
                    || syls.get(e.entry).length < 2 || hidden(e.entry) || rareHidden(e.entry)) continue;
            if (!strandedFinal(in, e.end)) multi.add(e);
        }
        Collections.sort(multi, new Comparator<Edge>() {
            double score(Edge e) { return prior(e) + .8 * syls.get(e.entry).length; }
            public int compare(Edge a, Edge b) { return Double.compare(score(b), score(a)); }
        });
        for (Edge e : multi) out.words.add(piece(e.entry, e.end));
        if (spelled && !t9) spelledRare(in, main, dictionaryReading(cutPart(in, main)), 1, out.words);
        for (int end : cuts) out.characters.add(openingCharacters(in, end, edges));
        return out;
    }

    // A complete syllable can be a strongly attested pair too.
    // For example, xi + an competes with xian even on the keypad.
    // Require the word to reach the saturation point of the word prior,
    // and its letter spelling to be a syllable too. A numeric collision
    // alone does not identify an alternative reading.
    private void supportSplitOpening(Pieces p) {
        for (ExactWords.Hit h : exactWords.lookup(p.code.substring(0, p.first), t9)) {
            if (h.weight < 80) break;
            if (h.text.length() != 2 || !h.supported || WordPack.suppressedWords.contains(h.text)) continue;
            if (t9 && !sylId.containsKey(h.reading.replace(" ", ""))) continue;
            int cut = h.reading.indexOf(' ');
            if (cut < 2 || !p.spelledSuffix[cut]) continue;
            int i = p.cuts.indexOf(cut);
            if (i < 0) continue;
            p.split = i;
            if (t9) {
                Short reading = sylId.get(h.reading.substring(0, cut));
                if (reading == null) return;
                List<Candidate> items = p.characters.get(i);
                // Only compare the most likely characters. Do not change
                // the scores shared with the literal decoder.
                Collections.sort(items.subList(0, Math.min(3 * PIECE_CHARS, items.size())), new Comparator<Candidate>() {
                    double score(Candidate c) {
                        // Unranked entries from the supplemental dictionary
                        // have a zero placeholder score, not a high prior.
                        if (c.entries.length != 1) return Double.NEGATIVE_INFINITY;
                        return c.score + (syls.get(c.entries[0])[0] == reading ? 4. : 0.);
                    }
                    public int compare(Candidate a, Candidate b) { return Double.compare(score(b), score(a)); }
                });
            }
            return;
        }
    }

    // The sentence beam limits all approximate edges sharing an endpoint.
    // A two-character word typed as one full syllable and one initial can
    // be lost to fuzzy single characters before either half is selectable.
    // Check the corresponding initials bucket without widening that beam.
    private void mixedOpenings(Pieces out, ArrayList<Seg>[] lat) {
        String in = out.code;
        int n = in.length();
        for (Seg left : lat[0]) {
            if (left.text.isEmpty() || left.cost != 0 || left.end >= n || strandedFinal(in, left.end)) continue;
            int at = in.charAt(left.end) == '\'' ? left.end + 1 : left.end;
            if (at >= n) continue;
            int[] bucket = byInit.get(in.substring(0, 1) + in.charAt(at));
            if (bucket == null) continue;
            for (Seg right : lat[at]) {
                if (right.text.isEmpty() || right.cost != 0 || left.full == right.full
                        || isVowelless((left.full ? left : right).text)
                        || !INITIALS.contains((left.full ? right : left).text) || strandedFinal(in, right.end)) continue;
                int end = right.end;
                if (end < n && in.charAt(end) == '\'') end++;
                for (int id : bucket) {
                    short[] pair = syls.get(id);
                    if (pair.length != 2 || id >= bundledEntries || !matchesPart(left, pair[0], id, 0)
                            || !matchesPart(right, pair[1], id, 1)) continue;
                    String word = words.get(id);
                    if (word.length() != 2 || WordPack.suppressedWords.contains(word)) continue;
                    Candidate c = piece(id, end);
                    c.score = uniCache[id] + readCache[id] + .3 * defaultGain(id) + association(id)
                            + .8 * end + (at == out.cuts.get(0) ? 2. : 0.);
                    c.omitted = 1;
                    c.phraseInput = in;
                    c.partialPick = end < n;
                    c.continued = end == n;
                    out.mixed.add(c);
                }
            }
        }
        Collections.sort(out.mixed, BY_CAND);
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
        boolean digit = isDigit(part.charAt(0)), full = fullOpening(part,end);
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
        int history = sentence == null || privacy || full ? -1 : sentence.advance(0, fullContext());
        if (full && !digit) {
            // Edges end at the last letter. The pick also eats the next
            // explicit separator, never the first key of the next syllable.
            for (Edge e : edges) if (e.end == part.length() && e.entry >= 0 && e.alternate == null && e.nAbbrev == 0
                    && e.cost == 0 && !e.tail) character(e.entry, end, 0, history, out);
        } else {
            String key = part.substring(0, 1);
            int[] ids = (full ? byCodeT9 : digit ? byInitT9 : byInit).get(full ? part : key);
            // An initial stands for hundreds of characters. The text before
            // it is the only clue to the intended one.
            if (ids != null) for (int id : ids) {
                short[] sy = syls.get(id);
                if (sy.length != 1) continue;
                // Supplemental and user entries may be hidden or reactivated.
                if (id >= baseEntries) cache = false;
                if (full) { character(id, end, 0, history, out); continue; }
                String name = (digit ? sylDigits : sylNames).get(sy[0]);
                if (!name.startsWith(part)) continue;
                character(id, end, name.equals(part) ? 0 : -1, history, out);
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

    private void character(int id, int end, double extra, int history, List<Candidate> out) {
        if (words.get(id).length() != 1 || syls.get(id).length != 1 || hidden(id) || rareHidden(id)) return;
        Candidate c = piece(id, end);
        if (history >= 0 && t9 && preferChat && pendingPick != null
                && pendingPick.digitInitials && pendingPick.remaining.length() > 2) {
            // After an initial pick, compare all letters on the same key.
            // Keep the character prior unless the preceding text adds evidence.
            double base = sentence.score(0, c.text);
            double gain = history == 0 ? 0 : sentence.score(history, c.text) - base;
            c.score = .8 * charPrior(id) + .2 * base + .65 * Math.min(6., Math.max(-1., gain)) + extra;
        } else {
            c.score = charPrior(id) + extra;
            if (history >= 0) c.score += initialContextBonus(history, id);
        }
        out.add(c);
    }

    private boolean digitInitials(String code, Candidate pick) {
        if (pick.consumed > code.length()) return false;
        if (pick.rare) return rareInitial(pick, code);
        int pos = 0;
        boolean abbreviated = false;
        for (int id : pick.entries) for (short sy : syls.get(id)) {
            String digits = sylDigits.get(sy);
            if (pos >= pick.consumed || digits.charAt(0) != code.charAt(pos++)) return false;
            if (digits.length() > 1) abbreviated = true;
        }
        return abbreviated && pos == pick.consumed;
    }

    private PendingPick continuingDigits(String code, Origin origin) {
        PendingPick p = origin.picked;
        if (!t9 || !enhanceIncomplete || p == null || !p.digitInitials || !p.matches(this, code)) return null;
        for (int i = 0; i < code.length(); i++)
            if (code.charAt(i) < '2' || code.charAt(i) > '9') return null;
        return p;
    }

    // Ambiguous shortcuts have too little evidence for the main
    // dialogue pass. Offer them only in place of unsupported guesses.
    // Never shift a single character or a cut off the accessible pages.
    private void offerFieldInitials(List<Candidate> row, String code, Origin origin) {
        int n = code.length();
        if (fields == null || n < 3 || n > 12 || row.isEmpty() || !pending.isEmpty()
                || !preferChat || !offerNext || !offerStarters || !smartInput() || repetition(code)
                || !(t9 ? keypadDigits(code) : code.indexOf('\'') < 0 && isPureInitials(code))
                || sensitiveContext(context)) return;
        int slot = 9, cap = maxCandidates + (t9 ? MAX_NINE_TAIL : MAX_EXACT_TAIL);
        for (DialogueModel.Match m : fields.fieldInitials(code, t9)) {
            if (blockedPhrase(m) || !ReviewHistory.eligible(m.text)) continue;
            int old = movableDigitTerm(row, m.text, n);
            if (old < Math.min(row.size(), 4 * PIECE_CHARS)) continue;
            if (old == row.size() && old >= cap) break;
            while (slot < Math.min(row.size(), 4 * PIECE_CHARS)
                    && !spareFieldGuess(row.get(slot), slot, n)) slot++;
            if (slot >= 4 * PIECE_CHARS) break;
            if (old < row.size()) {
                Collections.swap(row, slot, old);
            } else {
                int[] path = alignedEntries(m.text, code, m.reading(), false);
                if (path == null) continue;
                double score = row.get(Math.min(slot, row.size() - 1)).score;
                Candidate c = new Candidate(m.text, m.text, n, score, path, score, false);
                c.omitted = m.omitted;
                c.origin = origin;
                c.phraseInput = code;
                c.generatedReply = c.chatRank = c.alternative = c.piece = true;
                if (slot < row.size()) {
                    Candidate former = row.set(slot, c);
                    row.add(former);
                } else row.add(c);
            }
            slot = Math.max(18, slot + 1);
        }
    }

    private boolean spareFieldGuess(Candidate c, int slot, int n) {
        int size = c.text.length();
        if (c.consumed != n || size < 2 || size > n || size == n && slot < 27
                || c.extra != null || c.exactTail != null || c.completion || c.isSymbol()
                || c.corrected || c.continued || c.classic || c.omitted == 0 || protectChoice(c)
                || endsWithParticle(c.text) || c.text.endsWith("了")) return false;
        return frequency(c.text) == 0 && !compound(c.text) && !fields.contains(c.text)
                && (phrases == null || !phrases.contains(c.text))
                && (nineOrder == null || nineOrder.support(c.text) == 0);
    }

    // After a pick an isolated initial can be hard to resolve. Look for
    // dictionary words spanning the cut, using only the uncommitted text.
    private void initialEndings(List<Candidate> row, String code, Origin origin, Openings picked) {
        if (pending.isEmpty()) return;
        boolean terms = (exactWords != null || fields != null) && !privacy && preferChat
                && (t9 || code.length() <= 3 && isPureInitials(code));
        if (row.get(0).continued && !terms) return;
        StringBuilder left = new StringBuilder(), initials = new StringBuilder();
        short[] sounds = new short[3];
        for (int i = pending.size()-1; i >= 0 && left.length() < 3; i--) {
            int id = pending.get(i);
            String word = words.get(id);
            short[] names = syls.get(id);
            if (names.length != word.length()) return;
            for (int k = names.length-1; k >= 0 && left.length() < 3; k--) {
                sounds[2 - left.length()] = names[k];
                left.insert(0, word.charAt(k));
                initials.insert(0, (t9 ? sylDigits : sylNames).get(names[k]).charAt(0));
            }
        }
        if (terms) collectPickedTerms(picked, code, left, initials, sounds);
        if (row.get(0).continued) return;
        Openings hits = new Openings();
        for (int i = 0; i < left.length(); i++) {
            String prefix = left.substring(i), key = initials.substring(i);
            for (int size = 1; size <= Math.min(3, code.length()); size++) {
                if (!t9 && !INITIALS.contains(code.substring(size - 1,size))) break;
                if (strandedFinal(code, size)) continue;
                int[] ids = (t9 ? byInitT9 : byInit).get(key + code.substring(0, size));
                if (ids == null) continue;
                match: for (int id : ids) {
                    String word = words.get(id);
                    if (id >= bundledEntries || word.length() != key.length() + size || !word.startsWith(prefix)
                            || hidden(id) || rareHidden(id) || WordPack.suppressedWords.contains(word)) continue;
                    short[] reading = syls.get(id);
                    if (reading.length != word.length()) continue;
                    for (int j = 0; j < key.length(); j++)
                        if (reading[j] != sounds[3 - key.length() + j]) continue match;
                    String tail = word.substring(key.length());
                    // Prefer a boundary that is also a word in its own
                    // right, not the middle of a common stock phrase.
                    int[] rest = alignedEntries(tail, code, null, false);
                    if (rest == null || WordPack.suppressedWords.contains(tail)) continue;
                    int at = key.length();
                    for (int entry : rest) for (short sy : syls.get(entry))
                        if (sy != reading[at++]) continue match;
                    double score = charPrior(id) + 1.5 * key.length() + .65 * size;
                    if (rest.length == 1 && size > 1) score += 2 + Math.max(0., charPrior(rest[0])+14) * .5;
                    hits.offer(tail, size, id, rest, score, 0);
                }
            }
        }
        hits.words.addAll(hits.singles);
        Collections.sort(hits.words, BY_CAND);
        if (t9) offerEndings(row, code, origin, hits.words, 2, 6);
        else {
            offerEndings(row, code, origin, hits.words, 5, 8);
            offerEndings(row, code, origin, hits.words, 12, 16);
        }
    }

    // Only complete a word across this uncommitted cut. Never use a
    // character from an earlier message, and require its chosen reading.
    private void collectPickedTerms(Openings endings, String code,
                                    StringBuilder left, StringBuilder initials, short[] sounds) {
        boolean domain = fields != null && offerNext && smartInput() && code.length() <= 8
                && !sensitiveContext(fullContext());
        for (int i = 0; i < left.length(); i++) {
            String prefix = left.substring(i);
            int cut = prefix.length(), limit = Math.min(code.length(), 4 - cut);
            if (domain) {
                String[] selected = new String[cut];
                for (int j = 0; j < cut; j++) selected[j] = sylNames.get(sounds[3 - cut + j]);
                for (DialogueModel.Match m : fields.pickedTerms(prefix, selected, code, t9)) {
                    if (blockedPhrase(m) || !ReviewHistory.eligible(m.phrase)) continue;
                    int[] ids = alignedEntries(m.text, code, m.reading(), false);
                    // A complete verified suffix outranks shorter dictionary cuts.
                    if (ids != null) endings.offer(m.text, code.length(), -1, ids,
                            192 + 32 * cut + m.frequency, 0);
                }
            }
            if (exactWords == null) continue;
            for (int n = limit; n >= (t9 ? 1 : code.length()); n--) {
                String key = initials.substring(i) + code.substring(0, n);
                match: for (ExactWords.Hit hit : exactWords.pickedTerms(prefix, key, t9)) {
                    String tail = hit.text.substring(cut);
                    if (WordPack.suppressedWords.contains(hit.text) || WordPack.suppressedWords.contains(tail)
                            || !ReviewHistory.eligible(hit.text)) continue;
                    String[] sy = hit.reading.split(" ");
                    for (int k = 0; k < cut; k++)
                        if (!sylNames.get(sounds[3 - cut + k]).equals(sy[k])) continue match;
                    String[] reading = java.util.Arrays.copyOfRange(sy, cut, sy.length);
                    int[] ids = alignedEntries(tail, code, reading, false);
                    if (ids == null && legacyUmlauts(tail, reading)) ids = alignedEntries(tail, code, reading, false);
                    if (ids != null) endings.offer(tail, n, -1, ids, hit.termScore() + 32 * cut, 0);
                }
            }
        }
    }

    // Some older single-character entries encode ü as u. Only try
    // this spelling for characters allowed by the same umlaut table.
    private static boolean legacyUmlauts(String tail, String[] reading) {
        boolean changed = false;
        for (int i = 0; i < reading.length; i++) {
            if (reading[i].length() == 2 && reading[i].charAt(1) == 'v'
                    && usesUmlaut(tail.charAt(i), reading[i].charAt(0))) {
                reading[i] = reading[i].charAt(0) == 'l' ? "lu" : "nu";
                changed = true;
            }
        }
        return changed;
    }

    private void offerPickedTerms(List<Candidate> row, String code, Origin origin, Openings endings) {
        endings.words.addAll(endings.singles);
        Collections.sort(endings.words, BY_CAND);
        // Preserve page one and individual character cuts. Move a weaker
        // multi-key reading down only if another cut remains for its head.
        int slot = 9;
        for (Candidate c : endings.words) {
            int old = 0;
            while (old < row.size() && !row.get(old).text.equals(c.text)) old++;
            if (old < row.size()) {
                Candidate before = row.get(old);
                if (old <= slot || before.consumed != c.consumed || before.completion || before.isSymbol()
                        || before.corrected || before.classic || protectChoice(before)) continue;
                if (old < 4 * PIECE_CHARS) {
                    row.add(slot++, row.remove(old));
                    continue;
                }
            } else if (row.size() >= maxCandidates + (t9 ? MAX_NINE_TAIL : MAX_EXACT_TAIL)) continue;
            if (row.size() >= 4 * PIECE_CHARS) {
                int spare = spareReading(row, slot);
                if (spare < 0) continue;
                if (old < row.size()) {
                    Collections.swap(row, old, spare);
                    row.add(slot++, row.remove(spare));
                    continue;
                }
                row.add(row.remove(spare));
            }
            c.partialPick = c.consumed < code.length();
            c.continued = !c.partialPick;
            c.origin = origin;
            c.phraseInput = code;
            c.alternative = c.piece = true;
            row.add(Math.min(slot++, row.size()), c);
        }
    }

    private int spareReading(List<Candidate> row, int slot) {
        for (int j = slot; j < 4 * PIECE_CHARS; j++) {
            Candidate c = row.get(j);
            if (c.isSymbol() || c.exactTail != null || c.classic || c.completion || protectChoice(c)) continue;
            if (c.consumed > c.text.length()) return j;
            if (j >= 3 * PIECE_WORDS && c.text.length() > 1 && hasSingleCut(row, c, 2 * PIECE_CHARS))
                return j;
        }
        return -1;
    }

    private static boolean hasSingleCut(List<Candidate> row, Candidate term, int limit) {
        for (int i = 0; i < Math.min(row.size(), limit); i++) {
            Candidate single = row.get(i);
            if (single.consumed == 1 && single.text.length() == 1 && !single.completion
                    && !single.corrected && !single.isSymbol()
                    && term.text.charAt(0) == single.text.charAt(0)) return true;
        }
        return false;
    }

    private static void offerEndings(List<Candidate> row, String code, Origin origin,
                                     List<Candidate> endings, int slot, int limit) {
        for (Candidate match : endings) {
            if (slot >= limit) break;
            String text = match.text;
            int old = 0;
            while (old < row.size() && !text.equals(row.get(old).text)) old++;
            if (old < row.size()) {
                if (old < slot || row.get(old).consumed != match.consumed || row.get(old).completion) continue;
                row.add(slot++, row.remove(old));
                continue;
            }
            Candidate c = match;
            c.partialPick = match.consumed < code.length();
            c.continued = !c.partialPick;
            c.origin = origin;
            c.phraseInput = code;
            c.alternative = c.piece = true;
            row.add(Math.min(slot++, row.size()), c);
        }
    }

    // An aligned word can disappear entirely once chat predictions and
    // prefix cuts fill the first page. Reuse the static initials index.
    // Do not treat a complete spelling as a sentence of initials.
    private void initialTerms(List<Candidate> row, String code, Origin origin, boolean continuing,
                              boolean fullDigits) {
        int n = code.length();
        if (n > maxWordSyl || !enhanceIncomplete) return;
        if (!t9) {
            if (n < 4 || !isPureInitials(code) || code.indexOf('\'') >= 0) return;
        } else if (n < (continuing ? 2 : 3)) return;
        boolean complete = !continuing && fullDigits;
        // A verified supplemental term can be pushed off the first page
        // by generated replies. Recover at most one, never as the default.
        boolean placed = false;
        if (t9 && !complete && !continuing && !privacy && context.isEmpty() && pending.isEmpty()) {
            for (WordPack.Term term : general.terms.matches(code)) {
                if (term.word.length() != n || !toT9(term.initials).equals(code)
                        || WordPack.suppressedWords.contains(term.word)) continue;
                int old = 0;
                while (old < row.size() && !term.word.equals(row.get(old).text)) old++;
                if (old < row.size() && (row.get(old).consumed != n || row.get(old).completion)) continue;
                if (old == row.size()) {
                    Candidate c = new Candidate(term.word, term.word, n, 0, new int[0], overlayPrior(term), false);
                    c.extra = term.reading;
                    c.piece = c.alternative = c.continued = true;
                    c.origin = origin;
                    c.phraseInput = code;
                    row.add(Math.min(8, row.size()), c);
                } else if (old > 8) row.add(8, row.remove(old));
                placed = true;
                break;
            }
        }
        boolean compounds = t9 && !complete && !continuing && preferChat && sentence != null && smartInput();
        int[] best = initialWords(code, compounds ? InitialOrder.COMPOUND : InitialOrder.TERM);
        if (best == null) return;
        int slot = !t9 ? 3 : complete ? 18 : continuing ? 7 : placed ? 11 : 8;
        int budget = !t9 ? 2 : complete || n == 2 ? 4 : compounds ? best.length : 10;
        for (int i = 0; i < best.length; i++) {
            // Extra terms must not displace a phrase whose ending can
            // still be offered after a partial selection.
            if (compounds && i == DIGIT_WORDS + DIGIT_COMPOUNDS) slot = Math.max(OFFERED_DEPTH, slot);
            int id = best[i];
            String text = words.get(id);
            if (hidden(id) || rareHidden(id) || WordPack.suppressedWords.contains(text)) continue;
            if (!t9 && freq[id] < 4) continue;
            if (budget-- == 0) break;
            int old = 0;
            while (old < row.size() && !text.equals(row.get(old).text)) old++;
            if (old < row.size()) {
                Candidate c = row.get(old);
                if (old <= slot || c.completion || c.consumed != n) continue;
                row.add(slot, row.remove(old));
            } else {
                Candidate c = piece(id, n);
                c.omitted = n;
                c.origin = origin;
                c.phraseInput = code;
                c.alternative = c.continued = true;
                row.add(Math.min(slot, row.size()), c);
            }
            slot += slot < 18 ? 3 : 2;
        }
    }

    // A two-key opening can be one syllable or two initials (sh and s+h,
    // for example). Preserve the actual word in the second interpretation
    // even if the full-sentence beam did not take that path.
    private List<Candidate> openingTerms(String in, boolean spelled, boolean fullDigits) {
        int n = in.length();
        // These are literal dictionary choices even without a specialist
        // model (including the two meanings of zh, ch and sh). The T9
        // branch uses the optional digit-initial interpretation.
        if (t9 && !enhanceIncomplete || n < 2 || in.indexOf('\'') >= 0
                || (t9 ? !keypadDigits(in) || fullDigits && n > maxWordSyl : spelled && n > 2))
            return Collections.emptyList();
        ArrayList<Candidate> out = new ArrayList<>();
        for (int end = Math.min(maxWordSyl, n); end >= 2; end--) {
            if (end < n && (end > 4 || strandedFinal(in, end))) continue;
            String key = in.substring(0, end);
            if (!t9 && !isPureInitials(key) && !(end == 2 && "aeo".indexOf(in.charAt(1)) >= 0)) continue;
            int[] ids = initialWords(key, InitialOrder.PREFIX);
            if (ids == null) continue;
            int keep = end == n ? (n == 2 ? 36 : 24) : 6;
            if (!t9 && end == 2 && end < n && isPureInitials(in)) keep = 18;
            for (int id : ids) {
                if (hidden(id) || rareHidden(id) || WordPack.suppressedWords.contains(words.get(id))) continue;
                Candidate c = piece(id, end);
                c.omitted = end;
                c.phraseInput = in;
                c.partialPick = end < n;
                c.continued = end == n;
                out.add(c);
                if (--keep == 0) break;
            }
        }
        return out;
    }

    // Keep distinctive compounds within reach without making the user
    // scroll past all of them to pick a more common single character.
    private void associatedPairs(List<Candidate> row, String code, Origin origin) {
        int budget = Math.min(15, maxCandidates + MAX_NINE_TAIL - row.size());
        if (budget <= 0) return;
        int[] ids = initialWords(code.substring(0, 2), InitialOrder.PAIR);
        if (ids == null || ids.length == 0) return;
        ArrayList<Candidate> pairs = new ArrayList<>();
        for (int id : ids) {
            if (hidden(id) || rareHidden(id) || WordPack.suppressedWords.contains(words.get(id))) continue;
            Candidate c = piece(id, 2);
            c.omitted = 2;
            pairs.add(c);
            if (pairs.size() == budget) break;
        }
        for (int page = 0; page < 3; page++) {
            int slot = maxCandidates + page * PIECE_CHARS;
            offerEndings(row, code, origin, pairs, slot, slot + 5);
        }
    }

    // Give competing first syllables a share of the strip. An exact
    // spelling can contain hundreds of homophones, especially on T9.
    // Keep the first page and the internal order of each list intact.
    private void interleavePieces(List<Candidate> row, int start, boolean ambiguous, boolean shortCode,
                                  boolean preferFull, boolean single, boolean split) {
        if (start <= 9 || start == row.size()) return;
        int count = row.size() - start;
        if (start <= maxCandidates + 9) {
            if (!ambiguous) return;
            for (int i = 0; i < 4 && i < count; i++) {
                int slot = 9 + i * 4;
                if (slot < start + i) row.add(slot, row.remove(start + i));
            }
            return;
        }
        // A longer complete keypad syllable or one following a pick
        // usually means full spelling. Keep common homophones together.
        int keep = split ? 63 : preferFull ? 81 : 27;
        if (start <= keep) return;
        int stride = split ? 2 : preferFull ? 3 : shortCode ? 2 : 1;
        ArrayList<Candidate> original = new ArrayList<>(row.subList(keep, row.size()));
        int a = 0, b = start - keep;
        for (int i = keep; i < row.size();) {
            if (b < original.size()) row.set(i++, original.get(b++));
            // Keep shorter interpretations accessible early. After twelve
            // pages give more space to the full syllable's rarer characters.
            int batch = !split && single && i > 12 * 9 ? 6 : stride;
            for (int k = 0; k < batch && a < start - keep; k++) row.set(i++, original.get(a++));
        }
    }

    // Check the leading path's first two to four syllables. A new partial
    // pick has a literal reading, so it can use the same commit/undo path as
    // an exact long-tail dictionary word.
    private void offerSpelledPrefix(List<Candidate> row, String in, Origin origin) {
        if (exactWords == null || in.length() < 7 || row.isEmpty()) return;
        Candidate head = row.get(0);
        if (head.consumed != in.length() || head.completion || head.corrected || head.continued
                || head.isSymbol() || head.classic || head.generatedReply || head.extra != null
                || head.text.length() < 3 || head.entries.length < 2 || head.omitted != 0) return;
        String[] parts = pinyinOf(head).split("'");
        int[] cuts = WordPack.syllableEnds(in, parts, t9);
        if (cuts == null || parts.length != head.text.length()) return;
        int top = 0, end = 0;
        boolean strong = false;
        ExactWords.Hit best = null;
        for (int size = 2; size <= 4 && size < parts.length; size++) {
            int cut = cuts[size - 1];
            if (cut < 4 || cut + 2 > in.length()) continue;
            ExactWords.Hit first = null;
            int rival = 0;
            List<ExactWords.Hit> hits = exactWords.lookup(in.substring(0, cut), t9);
            // A rare noun may survive only in the full dictionary. Let
            // the user choose the word, with its exact two-syllable span,
            // before searching the long list of unrelated homophones.
            if (t9 && size == 2 && cut >= 5 && row.size() >= 18) {
                int alternate = 18, offered = 0;
                for (ExactWords.Hit h : hits) {
                    if (h.weight < 16) break;
                    if (h.known || !(h.nominal || h.topic) || !h.aligned(parts, 0, size)
                            || WordPack.suppressedWords.contains(h.text)) continue;
                    if (literalPrefix(row, in, origin, h, cut, alternate)) alternate++;
                    if (++offered == 3) break;
                }
            }
            for (ExactWords.Hit hit : hits) {
                if (!hit.aligned(parts, 0, size)) continue;
                if (first == null) first = hit;
                else { rival = hit.weight; break; }
            }
            if (first == null || first.weight < 24 || !(first.known || first.supported)
                    || WordPack.suppressedWords.contains(first.text)) continue;
            // The head may start with this word but have a wrong tail. Check
            // that the word itself can already be selected before skipping it.
            boolean offered = false;
            for (int j = 0; j < Math.min(11, row.size()); j++)
                if (row.get(j).text.equals(first.text)) { offered = true; break; }
            if (offered) continue;
            int margin = first.weight - rival;
            int score = first.prefixScore(margin, head.text);
            if (score > top) {
                top = score;
                best = first;
                end = cut;
                strong = first.supported && margin >= (t9 ? 8 : 4);
            }
        }
        if (best == null) return;
        int slot = 10;
        if (strong && row.size() >= 9) {
            Candidate ninth = row.get(8);
            if (ninth.consumed == in.length() && !ninth.completion && !ninth.corrected
                    && !ninth.isSymbol() && !ninth.classic && !protectChoice(ninth)) slot = 8;
        }
        literalPrefix(row, in, origin, best, end, slot);
    }

    private boolean literalPrefix(List<Candidate> row, String in, Origin origin, ExactWords.Hit hit,
                                  int end, int slot) {
        for (int i = 0; i < row.size(); i++) {
            Candidate item = row.get(i);
            if (!item.text.equals(hit.text)) continue;
            if (i <= slot || item.consumed != end || item.completion || item.corrected
                    || slot >= 18 && (item.isSymbol() || item.classic || item.continued || protectChoice(item))) return false;
            row.add(slot, row.remove(i));
            return true;
        }
        // Leave room for the main prefix if it still has to be inserted.
        if (slot >= 18 && row.size() + 1 >= maxCandidates + MAX_NINE_TAIL) return false;
        int id = exactEntry(hit);
        if (id >= 0 && hidden(id)) return false;
        Candidate c = id >= 0 ? piece(id, end) : new Candidate(hit.text, hit.text, end, 0, new int[0], 0, false);
        if (id < 0) { c.extra = hit.reading; c.rare = true; }
        c.origin = origin;
        c.piece = c.partialPick = c.alternative = true;
        c.phraseInput = in;
        row.add(Math.min(slot, row.size()), c);
        return true;
    }

    private void spellOut(List<Candidate> row, String in, Origin origin, Lattice graph) {
        if (origin == null || row.isEmpty() || row.get(0).prediction) return;
        PendingPick pick = continuingDigits(in, origin);
        boolean abbreviated = pick != null;
        int first = abbreviated && in.length() > 1 ? 1 : firstEnd(row, in);
        boolean afterPick = origin.picked != null && origin.picked.matches(this, in);
        int syllables = syllableCount(in);
        Pieces p = origin.pieces;
        if (p == null || p.first != first || !p.code.equals(in)) {
            p = origin.pieces = pieces(in, first, graph);
            // Both passes use this order. An isolated syllable keeps
            // its own homophones ahead of competing prefix readings.
            if (p != null && !abbreviated && (afterPick || syllables >= 4)
                    && first >= 4 && first <= maxSylLen && in.indexOf('\'') < 0
                    && p.cuts.size() > 1 && p.spelledSuffix[first] && p.spelledSuffix[0]
                    && exactWords != null && completeSyllable(in.substring(0, first)))
                supportSplitOpening(p);
        }
        if (p == null) return;
        boolean spelled = p.spelled && (t9 || fullParse(in, true, false));
        if (spelled && !t9) alignOpeningCharacters(row, p, origin);
        liftPieces(row, in, origin, spelled);
        if (!p.mixed.isEmpty() && row.size() >= 9) {
            // Protect the first seven results and any usable character cut.
            // When the strongest mixed word is already easy to reach, use
            // the second page for competing readings.
            Candidate best = p.mixed.get(0);
            // Do not trade an existing correction or a complete opening
            // syllable for an additional abbreviated reading.
            int slot = !t9 && p.spelled && best.consumed <= first ? 9 : 7;
            for (int i = 0; i < 9; i++) {
                Candidate c = row.get(i);
                if (!t9 && c.consumed == in.length() && (c.corrected
                        || i >= 7 && (c.omitted != 0 || c.finalInitial))) slot = 9;
                if (c.text.equals(best.text) && c.consumed == best.consumed
                        || c.consumed < in.length() && c.text.length() > 2 && row.get(0).text.startsWith(c.text))
                    slot = 9;
                if (c.consumed < in.length() || c.completion || c.isSymbol()) slot = Math.max(slot, i + 1);
            }
            offerEndings(row, in, origin, p.mixed, slot, 9);
            offerEndings(row, in, origin, p.mixed, 10, 14);
        }
        // A long input leaves many readings which differ by one homophone.
        // Keep them reachable, but below the pieces which can replace it.
        ArrayList<Candidate> later = new ArrayList<>();
        int openings = 0;
        boolean nineAligned = false;
        boolean numeric = t9 && enhanceIncomplete && keypadDigits(in);
        boolean fullDigits = numeric && in.length() >= 3 && fullNineSpelling(in);
        boolean letterSuffix = afterPick && !t9 && enhanceIncomplete && !p.spelled
                && p.cuts.get(0) == 1 && in.indexOf('\'') < 0;
        boolean probableInitials = numeric && preferChat && in.length() >= 2
                && (abbreviated || !afterPick && !fullDigits && !hasExactNineReading(in));
        boolean completeDigits = fullDigits && !abbreviated && in.length() >= 5 && syllables >= 2;
        boolean longInput = syllables >= 4 || completeDigits;
        if (longInput || probableInitials || letterSuffix && in.length() >= 3 && isPureInitials(in)) {
            // Preserve page one for long inputs. For shorter full keypad
            // spellings also keep direct word matches and the first three
            // slots of page two. Ambiguous initials get two full pages.
            int guard = syllables >= 4 ? 9 : completeDigits ? 12 : 18;
            int whole = 0, kept = 0;
            for (int i = 0; i < row.size(); i++) {
                Candidate c = row.get(i);
                boolean fixed = c.completion || c.isSymbol() || c.exactTail != null
                        || completeDigits && syllables < 4 && c.entries.length == 1 && !c.corrected && c.omitted == 0;
                boolean full = !fixed && c.consumed == in.length();
                if (full) whole++;
                // Only the aligned digit model sets nineInput. Some long
                // initial sequences also parse as a full spelling.
                if (c.nineInput != null) nineAligned = true;
                // Preserve the decoder's partial readings, including repairs. An
                // initial with the same glyph can consume fewer keys and leave
                // the next syllable unusable. Only defer whole-sentence variants.
                if (kept < guard || fixed || !full || whole <= 6
                        || !t9 && c.corrected && whole <= 9) {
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
        int start = row.size(), cap = maxCandidates + (t9 ? MAX_NINE_TAIL : MAX_EXACT_TAIL);
        int limit = Math.min(start + PIECE_LIMIT, cap - later.size());
        List<Candidate> terms = openingTerms(in, spelled, fullDigits && !abbreviated);
        int[] at = new int[p.characters.size()];
        boolean ambiguous = numeric && !fullDigits && in.length() >= 3 && p.spelled;
        if (ambiguous) {
            int one = p.cuts.indexOf(1);
            if (one >= 0) at[one] = take(row, p.characters.get(one), 0, 4, limit, seen, origin);
        }
        int slots = probableInitials ? 3 : completeDigits ? 6 : PIECE_WORDS;
        int words = take(row, p.words, 0, Math.max(0, slots - openings), limit, seen, origin);
        // After a manual cut on a mixed spelling, many near-identical
        // two-syllable alternatives can crowd out the initial's character
        // list. Keep the common starts and defer the last few homophones.
        // After three pages of alternatives, show four additional
        // mixed words now and defer the rest. Keep all existing partial
        // repairs in place, as they may be the only way past a typo.
        boolean letterCut = letterSuffix && start >= 3 * PIECE_WORDS && in.length() > 4 && !isPureInitials(in);
        int mixed = take(row, p.mixed, 0, completeDigits ? 3 : letterCut ? 4 : 7, limit, seen, origin);
        int term = !t9 && in.length() == 2 ? take(row, terms, 0, 6, limit, seen, origin) : 0;
        // A digit beam can start with a bare initial even when the whole
        // code has a full spelling. Favour cuts leaving a readable suffix.
        boolean missedFull = fullDigits && p.spelledSuffix[0] && !abbreviated
                && (!p.spelled || !p.spelledSuffix[p.cuts.get(0)]);
        int[] share = new int[at.length];
        for (int k = 0; k < at.length; k++) {
            String part = cutPart(in, p.cuts.get(k));
            boolean preferInitial = part.length() == 1 && (numeric ? abbreviated || !fullDigits : !p.spelled);
            if (probableInitials && abbreviated)
                share[k] = part.length() == 1 ? PIECE_CHARS : 3;
            else if (missedFull)
                share[k] = completeSyllable(part) && p.spelledSuffix[p.cuts.get(k)] ? 36 : (k == 0 ? 9 : 3);
            else if (preferInitial) share[k] = 36;
            else if (k == p.split) share[k] = PIECE_CHARS;
            else if (k == 0 && completeDigits && !afterPick && p.spelledSuffix[p.cuts.get(k)])
                share[k] = PIECE_CHARS + 18;
            else if (k == 0 && !ambiguous) share[k] = PIECE_CHARS;
            else if (fullDigits && completeSyllable(part)) share[k] = p.spelledSuffix[p.cuts.get(k)] ? 24 : 3;
            else if (k == 0 || completeSyllable(part) || numeric && in.length() <= maxWordSyl) share[k] = 9;
            else share[k] = 1;
        }
        for (int round = 0; row.size() < limit; round++) {
            int size = row.size();
            for (int k = 0; k < at.length; k++)
                at[k] = take(row, p.characters.get(k), at[k], share[k], limit, seen, origin);
            if (round == 0) {
                if (p.cuts.size() > 1 && (abbreviated || !t9 && !spelled && enhanceIncomplete
                        && in.length() > 2 && in.indexOf('\'') < 0))
                    alternateOpenings(row, p, origin, limit);
                if (!probableInitials && (t9 || spelled)) take(row, p.words, words, PIECE_WORDS, limit, seen, origin);
            }
            int batch = round > 0 && probableInitials && in.length() > 4 ? 3 : 9;
            term = take(row, terms, term, batch, limit, seen, origin);
            if (size == row.size()) break;
        }
        if (letterCut) take(row, p.mixed, mixed, 3, cap - later.size(), seen, origin);
        boolean single = numeric && !abbreviated && hasExactNineReading(in);
        interleavePieces(row, start, ambiguous, numeric && in.length() == 2,
                single && (afterPick || in.length() >= 4), single, single && p.split >= 0);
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
        Openings picked = null;
        if (abbreviated || letterSuffix) {
            picked = new Openings();
            initialEndings(row, in, origin, picked);
        }
        if (!t9 || numeric) initialTerms(row, in, origin, abbreviated, fullDigits);
        // With no previous pick, reserve the ambiguous short sentence
        // pages for ordinary terms. A two-key pair is itself a whole term.
        if (numeric && preferChat && in.length() >= 2 && (abbreviated || !afterPick
                && (in.length() == 2 || in.length() >= maxWordSyl
                && (!fullDigits || first == 1 || !p.spelledSuffix[0]))))
            associatedPairs(row, in, origin);
        if (pick != null && pick.digitTails != null) restoreDigitTails(row, in, origin, pick.digitTails);
        if (spelled && !abbreviated && !probableInitials) offerSpelledPrefix(row, in, origin);
        preferEverydayReading(row, in);
        if (!afterPick && (!t9 || probableInitials && !abbreviated))
            offerInitialTerms(row, in, origin, spelled);
        if (!t9 && !afterPick) offerMixedPairs(row, in, origin);
        if (numeric && (abbreviated || !afterPick && !fullDigits))
            offerDigitTerms(row, in, origin, abbreviated);
        if (numeric && pick != null) continueDigits(row, in, origin, pick);
        if (numeric && in.length() >= 3) {
            if (!afterPick && !fullDigits && !privacy && context.isEmpty()) {
                for (int i = 0; i < Math.min(9, row.size()); i++) {
                    Candidate c = row.get(i);
                    if (c.digitFrame != null && c.digitFrame.accepts(in, 0)) {
                        origin.digitFrame = c.digitFrame;
                        break;
                    }
                }
            }
            if (nineAligned && !afterPick && in.length() >= 7 && context.isEmpty())
                refineInitialPage(row, in);
            if (!afterPick && in.length() >= 6 && origin.digitFrame != null && !fullDigits
                    && context.isEmpty() && smartInput() && preferChat && offerNext && offerStarters) {
                sentenceOpenings(row, in, origin);
                sortDigitCharacters(row, in, origin, "");
            }
            // A single digit can be a whole syllable (a, e, n, o).
            // Do not hide its exact cut behind an initial or another
            // reading of the same character when the suffix is complete.
            if (completeDigits && first == 1 && p.spelledSuffix[1]) {
                int[] ids = byCodeT9.get(in.substring(0, 1));
                if (ids != null) for (int id : ids) {
                    if (freq[id] < 1024 || this.words.get(id).length() != 1 || hidden(id) || rareHidden(id)) continue;
                    offerDigitCut(row, in, origin, this.words.get(id), PIECE_CHARS);
                }
            }
            rememberDigitTails(row, in);
        }
        if (!t9) {
            PendingPick selected = origin.picked;
            if (selected != null && selected.alternatives != null && selected.matches(this, in)
                    && selected.corrections == correction && selected.enhanced == enhanceIncomplete
                    && selected.chat == preferChat && selected.next == offerNext) {
                ArrayList<Candidate> matches = new ArrayList<>(selected.alternatives.size());
                for (Sentence s : selected.alternatives) {
                    if (WordPack.suppressedWords.contains(s.text)) continue;
                    Candidate c = alignedSuffix(selected, s, in);
                    if (c != null) matches.add(c);
                }
                if (!matches.isEmpty()) restoreAlternatives(row, in, origin, matches);
            }
            if (correction && !spelled && !privacy) retainOpeningWord(row, in, afterPick);
            if (in.length() >= 3) {
                Candidate[] offered = new Candidate[Math.min(OFFERED_DEPTH, row.size())];
                for (int i = 0; i < offered.length; i++) offered[i] = row.get(i);
                origin.offered = offered;
            }
        }
        if (picked != null && (!picked.words.isEmpty() || !picked.singles.isEmpty()))
            offerPickedTerms(row, in, origin, picked);
    }

    // A matching complete alternative can be lost when decoding a short
    // suffix on its own. Resolve the exact syllable cut only after a tap.
    private List<Sentence> offeredReadings(Candidate partial, String code, String remaining) {
        Origin origin = partial.origin;
        if (t9 || remaining.length() < 2 || partial.corrected || partial.text.isEmpty() || !current(partial)
                || origin.context != contextRevision || origin.nine || origin.pieces == null
                || !sameOfferOptions(origin)
                || !origin.pieces.code.equals(code) || partial.consumed + remaining.length() != code.length())
            return null;
        Candidate[] offered = origin.offered;
        if (offered == null) return null;
        ArrayList<Sentence> alternatives = null;
        for (Candidate whole : offered) {
            if (partial.sentence != null && partial.sentence.text.equals(whole.text)) continue;
            if (whole.consumed != code.length() || (whole.corrected && !correction) || whole.completion
                    || whole.isSymbol() || whole.prediction || whole.extra != null || whole.classic
                    || whole.text.length() < partial.text.length() + 2 || !whole.text.startsWith(partial.text)
                    || WordPack.suppressedWords.contains(whole.text)) continue;
            String[] sounds = pinyinOf(whole).split("'");
            if (sounds.length != whole.text.length()) continue;
            int[] ends = WordPack.syllableEnds(code, sounds, false);
            Sentence hit = null;
            if (ends != null && ends[partial.text.length() - 1] == partial.consumed) {
                hit = new Sentence(whole.text, sounds, sounds, whole.corrected);
            } else if (whole.corrected) {
                String full = String.join("", sounds);
                int cut = 0;
                for (int i = 0; i < partial.text.length(); i++) cut += sounds[i].length();
                if (cut == partial.consumed && full.regionMatches(0, code, 0, cut)
                        && oneEdit(remaining, full.substring(cut))) {
                    hit = new Sentence(whole.text, sounds, sounds, true);
                }
            }
            if (hit != null) {
                if (alternatives == null) alternatives = new ArrayList<>(4);
                alternatives.add(hit);
                if (alternatives.size() == 8) break;
            }
        }
        return alternatives;
    }

    // A missing internal letter, repeat, swap or nearby key. An unrelated
    // final consonant belongs to the next syllable and must survive the cut.
    private static boolean oneEdit(String typed, String full) {
        int n = typed.length(), m = full.length();
        if (n < 4 || Math.abs(n-m) > 1) return false;
        int i = 0;
        while (i < Math.min(n,m) && typed.charAt(i) == full.charAt(i)) i++;
        if (n == m)
            return i+1 < n && typed.charAt(i) == full.charAt(i+1)
                    && typed.charAt(i+1) == full.charAt(i) && typed.regionMatches(i+2, full, i+2, n-i-2)
                    || i > 0 && i < n && keyDistance(typed.charAt(i), full.charAt(i)) <= TypingRules.SLIP_RADIUS
                    && typed.regionMatches(i+1, full, i+1, n-i-1);
        if (n < m) return i > 0 && i < n && typed.regionMatches(i, full, i+1, n-i);
        return i > 0 && typed.charAt(i) == typed.charAt(i-1) && typed.regionMatches(i+1, full, i, m-i);
    }

    // Four initials can denote both a word and a line of verse. Leave
    // the quote in second place when the next item has direct evidence.
    // Change the displayed order only, not the beam for deferred reranking.
    private void preferEverydayReading(List<Candidate> row, String in) {
        if (row.size() < 2 || row.get(0).versePriority == 0 || privacy || !preferChat
                || !enhanceIncomplete || !pending.isEmpty()) return;
        Candidate verse = row.get(0), next = row.get(1);
        if (protectChoice(verse) || frequency(verse.text) >= 32 || next.consumed != in.length()
                || next.omitted != in.length() || next.text.length() != in.length()
                || next.extra != null || next.corrected || next.completion || next.continued
                || next.isSymbol() || next.classic || next.piece || WordPack.suppressedWords.contains(next.text)) return;
        // Keep highly ranked lines ahead of the dictionary. A model
        // reply can win only within a clause, away from quote boundaries.
        boolean reply = t9 && next.chatRank && offerNext && followsHan(context)
                && !sensitiveContext(context);
        if (!reply) {
            if (verse.versePriority >= Classics.FAMILIAR || next.entries.length != 1) return;
            int id = next.entries[0];
            if (id < 0 || id >= baseEntries || freq[id] < 32 || hidden(id) || rareHidden(id)
                    || !matchesInitials(id, in)) return;
        }
        verse.alternative = true;
        next.alternative = false;
        Collections.swap(row, 0, 1);
    }

    private void continueDigits(List<Candidate> row, String in, Origin origin, PendingPick pick) {
        AlignedInitials.Frame frame = pick.digitFrame;
        AlignedInitials model = nineInitials;
        if (frame == null || model == null || sentence == null || !context.isEmpty()
                || !smartInput() || !preferChat || !offerNext || !offerStarters
                || !pick.chat || !pick.next || !pick.enhanced) return;
        String selected = pendingText();
        AlignedInitials.Result r = model.resume(frame, selected, in);
        if (r == null || r.text.length == 0) return;
        origin.digitFrame = frame;
        int n = in.length(), first = 0;
        for (int i = 0; i < Math.min(9, row.size()); i++) {
            Candidate item = row.get(i);
            if (item.consumed == n && item.text.length() == n
                    && (item.exactTail != null || item.continued || attested(item, in))) first = 9;
        }
        if (n >= 2) {
            int history = sentence.advance(0, selected);
            // Only four alternatives can be shown. Defer allocating a
            // Candidate and its syllable records until an offer survives.
            String[] best = new String[4];
            double[] scores = new double[4];
            int count = 0;
            for (int i = 0; i < r.text.length; i++) {
                String text = r.text[i];
                if (!displayableReply(text, true) || WordPack.suppressedWords.contains(text)) continue;
                double score = r.score[i] + .25 * sentence.score(history, text);
                int j = count;
                while (j > 0 && (scores[j-1] < score
                        || scores[j-1] == score && best[j-1].compareTo(text) > 0)) {
                    if (j < best.length) {
                        scores[j] = scores[j-1];
                        best[j] = best[j-1];
                    }
                    j--;
                }
                if (j == best.length) continue;
                best[j] = text;
                scores[j] = score;
                if (count < best.length) count++;
            }
            if (count > 0) {
                String word = best[0];
                offerDigitCut(row, in, origin, word, first + (n > 4 ? 1 : 2));
                if (n >= 4) offerDigitCut(row, in, origin, word.substring(0, 2), first + 4);
                if (n >= 7) offerDigitCut(row, in, origin, word.substring(0, 4), first + 6);
                for (int i = 1; i < count; i++)
                    offerDigitCut(row, in, origin, best[i], first + 9 + (i-1) * 4);
            }
        }
        for (int i = 0; i < Math.min(3, r.openings.length); i++)
            offerDigitCut(row, in, origin, String.valueOf(r.openings[i]), first + 3 + 4 * i);
        sortDigitCharacters(row, in, origin, selected);
    }

    // Keep the leading word, a character and a longer boundary available
    // when a long sentence is only partly right. The normal reading stays
    // on page two unless it has lexical or explicit spelling evidence.
    private void sentenceOpenings(List<Candidate> row, String code, Origin origin) {
        int n = code.length();
        if (n < 7 || row.size() < 10 || nineOrder == null || nineOrder.initialsOdds(code) < 1.5
                || !code.equals(row.get(0).nineInput) || row.get(0).text.length() != n) return;
        String head = row.get(0).text;
        String shortWord = head.substring(0, 2), second = null, further = null;
        boolean firstThree = frequency(head.substring(0, 3)) > 0 || frequency(head.substring(2, 4)) == 0
                && frequency(head.substring(1, 3)) > 0;
        String word = head.substring(0, firstThree ? 3 : 4);
        boolean hasWord = false, hasShort = false;
        int donor = -1, aligned = 0;
        for (int i = 0; i < Math.min(36, row.size()); i++) {
            Candidate c = row.get(i);
            if (code.equals(c.nineInput) && c.text.length() == n) {
                if (i < 9) aligned++;
                else if (further == null) further = c.text;
                if (i < 18 && second == null && !c.text.startsWith(shortWord)) second = c.text.substring(0, 2);
            }
            if (i == 0 || i >= 9) continue;
            if (c.consumed == c.text.length()) {
                hasWord |= c.text.equals(word);
                hasShort |= c.text.equals(shortWord);
            } else if (c.consumed == n && c.text.length() > 1 && n > c.text.length()
                    && !c.corrected && !c.completion && !c.isSymbol()
                    && c.extra == null && c.exactTail == null && !attested(c, code) && !explicitNineMix(c, code))
                donor = i;
        }
        if (donor >= 0) {
            String next = !hasShort ? shortWord : n <= 10 && further != null && aligned <= 5 ? further
                    : !hasWord ? word : second != null ? second : further;
            if (next != null) {
                row.add(8, row.remove(donor));
                offerDigitCut(row, code, origin, next, 8);
            }
        }
        // Spend only duplicate sentence openings. Keep five full
        // interpretations, or four for messages longer than sixteen keys.
        if (n > 10) {
            int limit = n > 16 ? 4 : 5;
            for (String cut : new String[]{shortWord, second, head.substring(0, 3), head.substring(0, 4)}) {
                if (cut == null) continue;
                int duplicates = -1, count = 0;
                boolean shown = false;
                // Earlier iterations can already have filled both cuts.
                boolean shortShown = false, wordShown = false;
                for (int i = 0; i < 9; i++) {
                    Candidate c = row.get(i);
                    if (c.consumed == c.text.length()) {
                        shown |= c.text.equals(cut);
                        shortShown |= c.text.equals(shortWord);
                        wordShown |= c.text.equals(word);
                    }
                    if (!code.equals(c.nineInput) || c.text.length() != n) continue;
                    count++;
                    if (i < limit || !c.generatedReply || protectChoice(c)) continue;
                    for (int j = 0; j < i; j++) {
                        Candidate prev = row.get(j);
                        if (code.equals(prev.nineInput) && prev.text.length() == n
                                && prev.text.regionMatches(0, c.text, 0, 2)) {
                            duplicates = i;
                            break;
                        }
                    }
                }
                if (count <= limit || duplicates < 0) break;
                if (shown || WordPack.suppressedWords.contains(cut)) continue;
                if (cut.length() == 3 && frequency(cut) == 0 && shortShown && wordShown && word.length() == 4)
                    continue;
                row.add(8, row.remove(duplicates));
                offerDigitCut(row, code, origin, cut, 8);
            }
        }
        offerDigitCut(row, code, origin, shortWord, 9);
        offerDigitCut(row, code, origin, word, 11);
        if (second != null) offerDigitCut(row, code, origin, second, 13);
    }

    private void sortDigitCharacters(List<Candidate> row, String code, Origin origin, String selected) {
        AlignedInitials model = nineInitials;
        if (model == null || origin.digitFrame == null || row.isEmpty()) return;
        int[] ranks = AlignedInitials.characterRanks();
        int[] slots = new int[row.size() + 180];
        int count = 0;
        for (int i = 0; i < row.size(); i++) {
            Candidate c = row.get(i);
            if (c.text.length() != 1) continue;
            int label = model.id(c.text.charAt(0));
            if (label == 0 || ranks[label] > 0 || ranks[label] == -2) continue;
            if (c.consumed != 1) {
                ranks[label] = -1;
            } else if (i == 0 || c.corrected || c.completion || c.classic || c.isSymbol()
                    || protectChoice(c)) {
                ranks[label] = -2;
            } else {
                slots[count++] = i;
                ranks[label] = count;
            }
        }
        if (count == 0) return;
        char[] ranked = model.characters(origin.digitFrame, selected, code, ranks, Math.min(count, 180));
        if (ranked == null) return;
        int at = 0;
        for (char ch : ranked) {
            int label = model.id(ch), from = ranks[label] - 1;
            int slot = slots[at];
            Candidate old = row.get(slot);
            if (from >= 0) {
                if (from != at) {
                    Collections.swap(row, slot, slots[from]);
                    ranks[model.id(old.text.charAt(0))] = from + 1;
                }
            } else {
                if (row.size() >= maxCandidates + MAX_NINE_TAIL) continue;
                String text = String.valueOf(ch);
                if (WordPack.suppressedWords.contains(text)) continue;
                int[] ids = alignedEntries(text, code, null, false);
                if (ids == null) continue;
                Candidate c = new Candidate(text, text, 1, 0, ids, 0, false);
                c.origin = origin;
                c.omitted = 1;
                c.chatRank = c.alternative = c.piece = true;
                c.partialPick = code.length() > 1;
                c.alternateCut = ranks[label] == -1;
                c.phraseInput = code;
                slots[count++] = row.size();
                ranks[model.id(old.text.charAt(0))] = count;
                row.add(row.set(slot, c));
            }
            at++;
        }
    }

    // Never replace a longer reading of the same text. Selecting a short
    // cut has its own syllable IDs and leaves exactly the unused digits.
    // A full reading can hide the one-key cut of the same character,
    // e.g. 我 on 96 while composing 叫我吗. After an explicit initial
    // pick, even the last two digits can be separate initials.
    private void offerLeadingDigit(List<Candidate> row, String code, Origin origin) {
        int n = code.length();
        if (n < 2 || row.size() < 9 || !enhanceIncomplete || !preferChat
                || privacy || !keypadDigits(code)) return;
        if (continuingDigits(code, origin) == null) {
            if (origin.picked != null || !pending.isEmpty() || !context.isEmpty() || n < 4
                    || repetition(code)) return;
            boolean mixed = false;
            for (int i = 0; i < Math.min(row.size(), 18); i++) {
                Candidate c = row.get(i);
                if (c.consumed == n && c.text.length() * 2 > n && !c.completion && !c.corrected) {
                    mixed = true;
                    break;
                }
            }
            if (!mixed) return;
        }
        int slot = OFFERED_DEPTH;
        for (int i = 0; i < 9; i++) {
            Candidate c = row.get(i);
            if (c.consumed < 2 || c.text.isEmpty() || c.completion || c.isSymbol()
                    || c.classic || c.corrected || protectChoice(c)) continue;
            if (c.text.length() > 1 && (i > 2 || c.text.length() != c.consumed)) continue;
            if (hasSingleCut(row, c, OFFERED_DEPTH)) continue;
            int count = row.size();
            offerDigitCut(row, code, origin, c.text.substring(0, 1), slot);
            // With only two keys left even the first two replies can
            // each consume both keys. Keep both one-key cuts available.
            if (n == 2 && slot == OFFERED_DEPTH) {
                slot++;
                continue;
            }
            // Offset an insertion by deferring one partial spelling.
            // Preserve full readings and every one-key opening.
            if (row.size() > count && count > 4 * PIECE_CHARS) {
                for (int j = slot + 1; j < 4 * PIECE_CHARS; j++) {
                    Candidate p = row.get(j);
                    if (p.consumed <= p.text.length() || p.consumed >= n || p.corrected || p.completion
                            || p.isSymbol() || p.extra != null || p.classic || p.exactTail != null
                            || protectChoice(p)) continue;
                    row.add(Math.min(count, 5 * PIECE_CHARS), row.remove(j));
                    break;
                }
            }
            return;
        }
    }

    private void offerDigitCut(List<Candidate> row, String code, Origin origin, String text, int slot) {
        int cut = text.length();
        if (WordPack.suppressedWords.contains(text)) return;
        boolean other = false;
        for (int i = 0; i < row.size(); i++) {
            Candidate old = row.get(i);
            if (!old.text.equals(text)) continue;
            if (old.consumed == cut) {
                if (i > slot && !old.isSymbol() && !old.completion && !old.corrected
                        && !old.classic && !protectChoice(old))
                    row.add(slot, row.remove(i));
                return;
            }
            other = true;
        }
        if (other && cut == code.length() || row.size() >= maxCandidates + MAX_NINE_TAIL) return;
        int[] ids = alignedEntries(text, code, null, false);
        if (ids == null) return;
        Candidate c = new Candidate(text, text, cut, 0, ids, 0, false);
        c.origin = origin;
        c.piece = c.alternative = c.chatRank = true;
        c.partialPick = cut < code.length();
        c.continued = !c.partialPick;
        c.alternateCut = other;
        c.phraseInput = code;
        c.omitted = cut;
        row.add(Math.min(row.size(), slot), c);
    }

    // Keep a word and a single-character cut on page one. Move only
    // redundant cuts when another whole aligned interpretation is available.
    private void refineInitialPage(List<Candidate> row, String code) {
        if (row.size() <= 9 || !code.equals(row.get(0).nineInput)) return;
        boolean single = false, word = false;
        for (int i = 0; i < 9; i++) {
            Candidate c = row.get(i);
            if (c.consumed >= code.length() || c.completion || c.corrected || c.isSymbol()
                    || c.classic || protectChoice(c)) continue;
            boolean first = c.consumed == 1;
            boolean duplicate = first ? single : word;
            if (first) single = true;
            else word = true;
            if (i < 6 || !duplicate) continue;
            for (int j = 9; j < Math.min(18, row.size()); j++) {
                if (!code.equals(row.get(j).nineInput)) continue;
                Collections.swap(row, i, j);
                break;
            }
        }
    }

    // The selected prefix can begin several replies. Keep the alternatives
    // from this frame, including a whole phrase just beyond the first page.
    // Store only the text after a one-digit-per-character cut.
    private static void rememberDigitTails(List<Candidate> row, String code) {
        int n = code.length();
        for (int i = 0; i < Math.min(18, row.size()); i++) {
            Candidate c = row.get(i);
            int cut = c.consumed;
            if (!c.partialPick || c.corrected || cut <= 0 || cut >= n || cut != c.text.length()) continue;
            List<String> tails = null;
            for (int j = 0; j < Math.min(OFFERED_DEPTH, row.size()); j++) {
                Candidate other = row.get(j);
                if (other.consumed != n || other.text.length() != n || other.corrected
                        || other.completion || other.isSymbol() || !other.text.startsWith(c.text)
                        || WordPack.suppressedWords.contains(other.text)) continue;
                if (tails == null) tails = new ArrayList<>(4);
                tails.add(other.text.substring(cut));
                if (tails.size() == 4) break;
            }
            c.digitTails = tails;
        }
    }

    private void restoreDigitTails(List<Candidate> row, String code, Origin origin, List<String> tails) {
        ArrayList<Candidate> matches = new ArrayList<>(tails.size());
        for (String text : tails) {
            if (text.length() != code.length() || WordPack.suppressedWords.contains(text)) continue;
            int[] ids = alignedEntries(text, code, null, false);
            if (ids == null) continue;
            Candidate c = new Candidate(text, text, code.length(), 0, ids, 0, false);
            c.omitted = code.length();
            matches.add(c);
        }
        if (!matches.isEmpty()) restoreAlternatives(row, code, origin, matches);
    }

    private static void restoreAlternatives(List<Candidate> row, String code, Origin origin, List<Candidate> matches) {
        // Pinyin offers extra endings after the first two pages. Keep
        // the following block of short choices on its original pages,
        // too. Reserving every cut can bury an ending under hundreds
        // of prefixes, so protect one full budget of single characters.
        int guard = Math.min(row.size(), origin.nine ? 18 : Math.min(Long.SIZE, 18 + PIECE_CHARS));
        long cuts = 0;
        for (int i = 5; i < guard; i++)
            if (row.get(i).consumed < code.length()) cuts |= 1L << i;
        if (origin.nine) {
            offerEndings(row, code, origin, matches, 5, 9);
        } else {
            // Leave all already visible matching endings in place. Add
            // at most two more on page one and keep page two for cuts.
            int slot = 5;
            for (int i = 5; i < Math.min(9, row.size()); i++) {
                Candidate c = row.get(i);
                // A whole correction can be the only path that fixes
                // an edit hidden by a literal reading of the same keys.
                if (c.corrected && c.consumed == code.length()) slot = i + 1;
                for (Candidate m : matches) if (m.text.equals(c.text)) slot = i + 1;
            }
            offerEndings(row, code, origin, matches, slot, Math.min(9, slot + 2));
            offerEndings(row, code, origin, matches, 18, 18 + matches.size());
        }
        while (cuts != 0) {
            int at = Long.numberOfTrailingZeros(cuts);
            cuts &= cuts - 1;
            int next = at;
            while (next < row.size() && row.get(next).consumed >= code.length()) next++;
            if (next >= row.size()) break;
            if (next == at) continue;
            // Shift only the few alternatives this piece moved across.
            Candidate piece = row.get(next);
            for (int j = next; j > at; j--) row.set(j, row.get(j - 1));
            row.set(at, piece);
        }
    }

    // A user who accepts a single character may leave a typo the remaining
    // input cannot repair on its own. Prefer a repair for a visible opening
    // over a competing correction whose first character is itself buried.
    private static void groupOpeningRepair(List<Candidate> row, int length) {
        for (int j = 0; j < Math.min(18, row.size()); j++) {
            Candidate head = row.get(j);
            if (head.text.length() != 1 || head.corrected || head.isSymbol() || head.completion) continue;
            for (int i = Math.max(j + 1, 9); i < row.size(); i++) {
                Candidate phrase = row.get(i);
                if (!phrase.corrected || phrase.text.length() < 2 || phrase.consumed >= length
                        || phrase.completion || phrase.isSymbol() || phrase.exactTail != null
                        || head.consumed >= phrase.consumed || !phrase.text.startsWith(head.text)) continue;
                int slot = Math.max(j + 1, 9);
                if (i > slot) row.add(slot, row.remove(i));
                return;
            }
        }
    }

    // Selecting one character can leave an isolated typo which
    // cannot be decoded in isolation. Keep a nearby matching word on
    // the same page as its opening character. Only trade a redundant
    // assembled sentence or an incomplete alternative near a page end.
    private void retainOpeningWord(List<Candidate> row, String in, boolean afterPick) {
        int n = in.length();
        for (int end = afterPick ? 9 : 18; end <= 18 && end < row.size(); end += 9) {
            for (int i = end; i < Math.min(end + 9, row.size()); i++) {
                Candidate word = row.get(i);
                if (word.consumed >= n || word.text.length() < 2 || word.completion
                        || word.isSymbol() || word.exactTail != null || word.entries.length != 1
                        || !word.corrected && (end == 9 || !afterPick || word.omitted != 0
                        || !in.substring(0, word.consumed).equals(pinyinOf(word).replace("'", "")))) continue;
                boolean matching = false;
                for (int j = end - 9; j < end; j++) {
                    Candidate head = row.get(j);
                    // Prefer a longer opening that is already available,
                    // e.g. 进一步 over a competing repair for 进.
                    if (head.consumed < n && (head.consumed >= word.consumed
                            && head.text.startsWith(word.text) || end == 9 && head.text.length() >= 3
                            && head.text.charAt(0) == word.text.charAt(0))) {
                        matching = false;
                        break;
                    }
                    if (head.text.length() == 1 && word.text.startsWith(head.text)
                            && head.consumed < word.consumed && !head.corrected) matching = true;
                }
                if (!matching) continue;
                for (int j = end - 1; j >= end - 4; j--) {
                    Candidate c = row.get(j);
                    if (c.isSymbol() || c.classic || c.completion || c.extra != null || c.exactTail != null
                            || c.continued || c.chatRank || protectChoice(c)) continue;
                    if (c.consumed == n && c.entries.length > 1 && c.corrected
                            || end == 18 && c.consumed < n && !c.corrected
                            && c.text.length() > 1 && !c.text.startsWith(word.text)) {
                        Collections.swap(row, i, j);
                        return;
                    }
                }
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

    // In mixed pinyin, sh can be one initial or two. On T9 a previous
    // pick can point to single-key initials. Keep a few frequent glyphs
    // under both interpretations, with a visible key-boundary hint.
    private void alternateOpenings(List<Candidate> row, Pieces p, Origin origin, int limit) {
        if (!p.cuts.contains(1) || !t9 && !INITIALS.contains(p.code.substring(0, 1))) return;
        HashMap<String,Integer> present = new HashMap<>();
        for (Candidate c : row)
            if (c.text.length() == 1 && !c.isSymbol() && !c.corrected && !c.completion)
                present.put(c.text, c.consumed);
        int added = 0;
        for (int k = 0; k < p.cuts.size(); k++) {
            int end = p.cuts.get(k);
            if (t9 ? end != 1 : end <= 1 || end >= p.code.length()) continue;
            List<Candidate> items = p.characters.get(k);
            for (int i = 0; i < Math.min(t9 ? 72 : 5, items.size()); i++) {
                Candidate c = items.get(i);
                Integer old = present.get(c.text);
                if (c.entries.length != 1 || old == null || (t9 ? old <= 1 : old != 1 && old != end)) continue;
                if (row.size() >= limit) return;
                Candidate alt = piece(c.entries[0], old == 1 ? end : 1);
                alt.alternative = alt.partialPick = alt.alternateCut = true;
                alt.phraseInput = p.code;
                alt.origin = origin;
                present.remove(c.text);
                row.add(Math.min(27 + (t9 ? i : added), row.size()), alt);
                if (++added == (t9 ? 16 : 5)) return;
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
            // Keep the first word and character cuts. Further guesses can
            // use page two if they would displace a whole corrected reading.
            int last = 8 - fixed.size();
            if (!t9 && at >= first + 2 && (old < 0 || old > last) && last >= at && last < row.size()
                    && row.get(last).corrected && row.get(last).consumed == n) {
                if (old < 0) {
                    c.origin = origin;
                    c.alternative = true;
                    row.add(last + 1, c);
                }
                continue;
            }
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
        if (left.isEmpty() && !offerStarters || sensitiveContext(left)) return false;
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
        // A legal full spelling can still be a string of weak fragments.
        // Require agreement between segmentation and word scoring before
        // widening the mixed shortlist or changing the automatic choice.
        boolean fragmented = t9 && interior && complete && head != null && Boolean.TRUE.equals(better)
                && head.entries.length >= 3 && !head.corrected && !head.completion && !head.isSymbol()
                && left.isEmpty() && split.probability >= .82 && split.confidence >= -.25
                && score >= -5 && head.score < -5.25 * head.text.length() && !compound(head.text);
        if (fragmented) {
            boolean weak = head.omitted > 0 && head.finalInitial && head.entries.length >= 4
                    || head.score < -6.25 * head.text.length() && score >= -4.75;
            pos = weak ? 0 : 1;
        }
        int limit = interior ? 5 : split.kind == 2 ? 3 : 2;
        // After a final initial only a single dictionary entry may take
        // the fourth slot. Another assembly would crowd out literal inputs.
        if (t9 && strong && split.kind == 2 && pool.size() > 3 && pool.get(3).entries.length == 1)
            limit = 4;
        for (Candidate c:pool) {
            if (pos >= (fragmented ? 6 : 5) || limit-- == 0) break;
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
        return protectChoice(c, false);
    }

    private boolean personalChoice(Candidate c) {
        return c.entered != null || c.rare || hasLiveCounts && user.knows(c.text)
                || personal.terms.byWord(c.text) != null;
    }

    private boolean protectChoice(Candidate c, boolean allowOfficial) {
        if (personalChoice(c)) return true;
        WordPack.Term term = queryPack.byWord(c.text);
        if (term != null && (!allowOfficial || !term.official)) return true;
        for (int id : c.entries) if (userOnly.get(id)) return true;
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
        if (t9 && opening && pure && nineOrder != null && code.length() >= 3
                && head.consumed == code.length() && head.omitted > 0 && head.text.length() < code.length()
                && head.extra == null && !head.chatRank && !head.corrected && !head.completion
                && !fullNineSpelling(code)) {
            // A few digits can accidentally read as one syllable followed
            // by a final initial. Require independent usage and transition
            // evidence before displacing that mixed reading.
            if (m.confidence >= 96 && nineOrder.initialsOdds(code) >= 4
                    && nineOrder.support(m.text) >= 5 && m.strength >= 16) return true;
            // A curated complete reply is stronger than a weak fragment
            // when nearly every character of the latter is an initial too.
            if (m.authored && code.length() >= 5 && m.confidence >= 32 && head.score < -16
                    && !head.finalInitial && head.omitted >= code.length() - 1
                    && frequency(head.text) < 128 && nineOrder.support(head.text) == 0) return true;
        }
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

    // Collapse one short interjection only for screening a public, aligned
    // prediction. Learning and context always check the original text.
    static boolean displayableReply(String text,boolean interjections) {
        if (!ReviewHistory.sensitive(text)) return true;
        if (!interjections) return false;
        for (int i=2;i<text.length();i++) {
            char ch=text.charAt(i);
            if (ch!=text.charAt(i-1) || ch!=text.charAt(i-2)) continue;
            int end=i+1;
            while (end<text.length() && text.charAt(end)==ch) end++;
            boolean familiar = "哈嘻嘿呵呜啊哇嘤喵嗯".indexOf(ch) >= 0 && end - i <= 4
                    || end == i + 1 && text.length() >= 7 && "不来对好啦啧买吃哦是呀美约哟走别快行".indexOf(ch) >= 0;
            return familiar && !ReviewHistory.sensitive(text.substring(0,i)+text.substring(end));
        }
        return false;
    }

    // Aligned replies have one BMP character per digit. DailyPaths needs
    // one state for the root and each distinct nonterminal prefix. Find
    // how many paths fit before invoking the scorer, without building a
    // second tree or retrying after an overflowing request.
    private static int sharedDigitPaths(List<Candidate> pool, int n, int primary) {
        int limit = Math.min(pool.size(), DailyPaths.MAX_PATHS);
        int budget = Math.min(64, DailyPaths.MAX_STATES) - 1;
        for (int i = 0; i < limit; i++) {
            String text = pool.get(i).evalText;
            if (text.length() != n) return primary;
            int shared = 0;
            for (int j = 0; j < i && shared < n - 1; j++) {
                String earlier = pool.get(j).evalText;
                int k = 0;
                while (k < n - 1 && text.charAt(k) == earlier.charAt(k)) k++;
                shared = Math.max(shared, k);
            }
            budget -= n - 1 - shared;
            if (budget < 0) return Math.max(primary, i);
        }
        return limit;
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
        if (contextual && (n<=(words ? 2 : 9) || nineOrder==null || sensitiveContext(context))) return false;
        for (int i=0;i<n;i++) if (code.charAt(i)<'2' || code.charAt(i)>'9') return false;
        boolean full=fullNineSpelling(code);
        if (full && (contextual || n<7 || nineOrder==null || !nineOrder.hasUsage())) return false;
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
        boolean plausible=false;
        if (full) {
            // Some initial sequences split into legal syllables by chance.
            // Only consider them against assembled dictionary fragments.
            if (odds<1.5 || head==null || head.chatRank || head.classic || head.entries.length<=1
                    || head.consumed!=n || head.text.length()<2 || head.finalInitial) return false;
            plausible=sentence.score(0,head.text)>=-5.*head.text.length();
            if (plausible && odds<2.5
                    || literalNineWord(code,0,"",new int[]{64})
                    || exactWords!=null && !exactWords.lookup(code,true).isEmpty()) return false;
        }
        boolean fluent=mixed && explicitNineMix(head,code);
        boolean cold=!contextual && nineOrder!=null && nineOrder.hasUsage() && (!fluent || odds>=.5);
        if (dense && odds<1.25 && (!cold || n<4 || odds<.5 || fluent)) return false;
        if (head==null && n>6 && nineOrder!=null && odds<0) return false;
        AlignedInitials.Result r=cold ? nineInitials.coldDigits(code) : null;
        if (r==null) r=nineInitials.predict("",code,Collections.<String>emptyList(), cold && !full && odds>=.5);
        if (r==null) return false;
        int history=sentence.advance(0,context);
        ArrayList<Candidate> pool=new ArrayList<>();
        for (int i=0;i<r.text.length;i++) {
            String text=r.text[i];
            if (!displayableReply(text,cold && !full && odds>=.75) || WordPack.suppressedWords.contains(text)) continue;
            int[] path=alignedEntries(text,code,null,false);
            if (path==null) continue;
            double lm=sentence.score(history,text);
            Candidate c=new Candidate(text,text,n,r.score[i]+(n<=6 ? .15 : .35)*lm,path,lm,false);
            c.digitFrame=r.frame;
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
                nineOrder.apply(code,r.text,pool,r.shortOrder);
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
            // A confident sequence of initials can have many equally
            // plausible endings. Preserve the usual allowance for mixed
            // input, full spellings and ambiguous key sequences.
            int primary = Math.min(pool.size(), Math.min(8, (DailyPaths.MAX_STATES - 1) / (n - 1)));
            int k = cold && !full && odds >= 1.25 && (!fluent || odds >= 2.25)
                    ? sharedDigitPaths(pool, n, primary) : primary;
            double[] weights=scorePaths(pool,k,"",32);
            if (weights!=null) {
                for (int j=0;j<k;j++) {
                    Candidate c=pool.get(j);
                    c.score+=.8*weights[j]-.35*c.lmPart;
                    // A word-only model may repeatedly favor the same
                    // opening. Ask for a larger gain if most primary
                    // readings already start with this half-sentence.
                    if (j >= primary) {
                        int common = 0;
                        for (int v = 0; v < primary; v++)
                            if (c.text.regionMatches(0, pool.get(v).text, 0, n / 2)) common++;
                        c.score -= common * 2 >= primary ? 1. : .25;
                    }
                }
                Collections.sort(pool.subList(0,k),BY_CAND);
            }
        }
        // The word model ignores the digits. Keep a clear winner from the
        // aligned model if it passed the filters and reads fluently. Use
        // the word model for the remaining alternatives in all cases.
        if (cold && !full && n>=7 && odds>=.75 && r.score.length>=2 && r.score[0]>=r.score[1]+1.5) {
            for (int i=0;i<pool.size();i++) {
                Candidate c=pool.get(i);
                if (c.text.equals(r.text[0]) && c.lmPart>=-4.*n) {
                    Collections.rotate(pool.subList(0,i+1),1);
                    break;
                }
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
        if (full && (evidence < -1.75*n || odds < 2. || plausible && odds<4.
                || pool.get(0).lmPart < -5.*n)) lead=false;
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
        return cold && !fluent && odds>=.5 && daily!=null;
    }

    // A valid segmentation can win the main pass even when it is a
    // sequence of unrelated words. Offer a few aligned alternatives only
    // when the main pass skipped the digit model. Do not run the word
    // network a second time for these low-priority alternatives.
    private String[] fallbackNine(String code) {
        AlignedInitials.Result result = nineInitials.predict("", code, Collections.<String>emptyList());
        if (result == null) return null;
        String[] best = new String[3];
        double[] scores = new double[best.length];
        int count = 0;
        for (int i = 0; i < result.text.length; i++) {
            String text = result.text[i];
            if (ReviewHistory.sensitive(text) || WordPack.suppressedWords.contains(text)) continue;
            double score = result.score[i] + .35 * sentence.score(0, text);
            int pos = count;
            while (pos > 0 && score > scores[pos - 1]) pos--;
            if (pos >= best.length) continue;
            count = Math.min(count + 1, best.length);
            System.arraycopy(best, pos, best, pos + 1, count - pos - 1);
            System.arraycopy(scores, pos, scores, pos + 1, count - pos - 1);
            best[pos] = text;
            scores[pos] = score;
        }
        return count == 0 || scores[0] < -4.5 * code.length()
                ? null : java.util.Arrays.copyOf(best, count);
    }

    // Preserve fully spelled readings, personal choices and the only
    // word/character prefix. Two independent clauses may replace weak
    // initials on page one, with the displaced alternatives still available.
    private String[] alternateNineReplies(List<Candidate> out, String code, Origin origin, boolean undecoded) {
        if (code == null || code.length() < 3 || code.length() > (undecoded ? 16 : 6) || nineInitials == null
                || sentence == null || nineOrder == null || !smartInput() || !preferChat
                || !offerNext || !offerStarters || !context.isEmpty() || !pending.isEmpty()
                || out.size() < 9 || !keypadDigits(code) || repetition(code)) return null;
        int n = code.length();
        if (n >= 5 && out.get(0).consumed == n
                && (attested(out.get(0), code) || out.get(0).corrected || out.get(0).extra != null)) return null;
        int aligned = 0;
        if (n >= 5) for (int i = 0; i < 9; i++) {
            Candidate c = out.get(i);
            if (c.consumed == n && c.text.length() == n) aligned++;
        }
        if (aligned >= 6) return null;
        String[] replies;
        int protectedMix = 0;
        if (n <= 6) {
            replies = nineInitials.shortReplies(code);
        } else {
            if (aligned > 0 || !nineOrder.hasUsage()) return null;
            double odds = nineOrder.initialsOdds(code);
            if (odds < -1.75 || odds < -.75 && fullNineSpelling(code)) return null;
            // Avoid a second decoder on an unfinished mixed spelling.
            // When the evidence is ambiguous we can still offer initials
            // in place of a weak assembly without losing a fluent reading.
            boolean room = false;
            for (int i = 0; i < 9; i++) {
                Candidate c = out.get(i);
                if ((c.finalInitial || i >= 4) && explicitNineMix(c, code)) {
                    if (c.finalInitial) return null;
                    protectedMix |= 1 << i;
                } else if (i >= 4 && !attested(c, code)) room = true;
            }
            if (!room) return null;
            replies = fallbackNine(code);
        }
        if (replies == null || replies.length == 0) return null;
        // Prefer a well-supported, already visible reply to a weak
        // combination of unrelated characters consuming the same keys.
        Candidate first = out.get(0);
        boolean mixed = first.text.length() > 1 && first.text.length() < n
                && !attested(first, code) && first.exactTail == null;
        if (first.consumed == n && (mixed || n <= 4 && first.text.length() == n)
                && !first.classic && !first.corrected && !first.completion && first.extra == null
                && !protectChoice(first) && !replies[0].equals(first.text)) {
            double current = nineOrder.support(first.text);
            double alternative = nineOrder.support(replies[0]);
            // Two established replies may share a short code. Keep the
            // lexical winner when the digits themselves are ambiguous.
            if (alternative >= (mixed ? 1.5 : 3) && alternative >= current + 1.5
                    && frequency(first.text) < 4096
                    && (!compound(first.text) || current > 0 && (mixed || nineOrder.initialsOdds(code) >= 1.25))) {
                for (int i = 1; i < 9; i++) {
                    Candidate c = out.get(i);
                    if (c.consumed == n && replies[0].equals(c.text) && !c.classic && !c.corrected
                            && !c.completion && c.extra == null && !c.isSymbol() && !protectChoice(c)) {
                        if (mixed) Collections.swap(out, 0, i);
                        else out.add(0, out.remove(i));
                        break;
                    }
                }
            }
        }
        List<String> proposed = java.util.Arrays.asList(replies);
        boolean abbreviated = !fullNineSpelling(code);
        boolean single = n <= maxSylLen && t9Codes.contains(code);
        int used = 0;
        for (String text : replies) {
            if (ReviewHistory.sensitive(text) || WordPack.suppressedWords.contains(text)) continue;
            int old = 0;
            while (old < out.size() && !text.equals(out.get(old).text)) old++;
            if (old < 9) continue;
            if (old < out.size()) {
                Candidate c = out.get(old);
                if (c.consumed != n || c.corrected || c.extra != null || c.classic
                        || c.isSymbol() || c.completion || protectChoice(c)) continue;
            }
            boolean strong = n <= 4 && !abbreviated && replies[0].equals(text)
                    && nineOrder.support(text) >= 3;
            int slot = -1, weight = 4;
            double evidence = text.equals(replies[0]) ? nineOrder.support(text) : 0;
            for (int i = 8; i >= 3; i--) {
                Candidate c = out.get(i);
                if (i == 3 && (evidence < 3 || c.text.length() != n || c.consumed != n)) {
                    // A fluent mixed reading already occupies a late slot.
                    // Trade only a weak, repetitive assembly, never a word.
                    if (slot >= 0 || protectedMix == 0 || c.consumed != n || c.text.length() < 3
                            || attested(c, code) || explicitNineMix(c, code)
                            || sentence.score(0, c.text) >= -5.75 * c.text.length()
                            || !repeatedEdge(out, i, n, 2)) break;
                }
                if ((protectedMix & 1 << i) != 0) continue;
                if (c.completion || c.extra != null || c.exactTail != null || c.classic
                        || c.isSymbol() || c.corrected || protectChoice(c) || proposed.contains(c.text)) continue;
                if (c.consumed < n) {
                    boolean duplicate = false;
                    for (int j = 0; j < i; j++) {
                        Candidate prev = out.get(j);
                        if (prev.consumed < n && !prev.completion
                                && (prev.text.length() == 1) == (c.text.length() == 1)) {
                            duplicate = true;
                            break;
                        }
                    }
                    if (duplicate) { slot = i; break; }
                } else if (c.consumed == n && i >= 3 && evidence >= 3
                        && (c.text.length() == n || !single && i >= 5 && c.omitted > 0 && frequency(c.text) < 1024)
                        && c.text.length() > 1 && evidence >= nineOrder.support(c.text) + 1.) {
                    if (weight == 4) { slot = i; weight = 3; }
                } else if (c.consumed == n && c.text.length() > 1
                        && (n >= 5 ? !attested(c, code) : c.text.length() == n
                                || abbreviated && c.text.length() < n && c.omitted != 0
                                || strong && i >= 6 && c.text.length() < n && !attested(c, code))
                        && !compound(c.text)) {
                    int risk = c.text.length() == n ? 2 : 1;
                    if (risk < weight) { slot = i; weight = risk; }
                }
            }
            if (slot < 0) break;
            // Keep one reliable daily expression. If a second one conflicts
            // with a reply, first look for redundant endings on this page.
            Candidate visible = out.get(slot);
            if (abbreviated && n >= 4 && n <= 6 && visible.consumed == n && visible.text.length() == n
                    && phrases != null && phrases.dailyReply(visible.text) && nineOrder.support(text) < 3.75) {
                if (used > 0) break;
                boolean another = false;
                for (int i = 0; i < slot; i++) {
                    Candidate c = out.get(i);
                    if (c.consumed == n && c.text.length() == n && phrases.dailyReply(c.text)) another = true;
                }
                if (!another) break;
                for (int i = 8; i > slot; i--) {
                    Candidate c = out.get(i);
                    if (c.consumed != n || c.text.length() != n || c.omitted != n || c.completion
                            || c.corrected || c.extra != null || c.exactTail != null || c.classic
                            || c.isSymbol() || protectChoice(c) || proposed.contains(c.text)
                            || phrases.dailyReply(c.text) || nineOrder.support(c.text) >= 3.75) continue;
                    for (int j = 0; j < i; j++) {
                        Candidate prev = out.get(j);
                        if (prev.consumed == n && prev.text.length() == n
                                && prev.text.regionMatches(n - 2, c.text, n - 2, 2)) {
                            slot = i;
                            break;
                        }
                    }
                }
            }
            if (slot >= maxCandidates || reservePersonal(out, slot, text) != slot) continue;
            int[] path = alignedEntries(text, code, null, false);
            if (path == null) continue;
            if (old >= out.size()) {
                // On a long code leave the second page of full-spelling
                // alternatives intact. Short codes already have a large tail.
                old = n > 6 ? -1 : Math.min(out.size(), OFFERED_DEPTH) - 1;
                while (old >= 9) {
                    Candidate v = out.get(old);
                    if (v.consumed == n && !v.completion && v.extra == null && v.exactTail == null
                            && !v.classic && !v.corrected && !v.isSymbol() && v.text.length() > 1
                            && !protectChoice(v) && !proposed.contains(v.text) && !compound(v.text)
                            && (n < 5 || !attested(v, code))) break;
                    old--;
                }
                if (old < 9 && n <= 6 || out.size() >= maxCandidates + MAX_NINE_TAIL) continue;
                Candidate c = new Candidate(text, text, n, out.get(slot).score, path, sentence.score(0, text), false);
                c.nineInput = code;
                c.omitted = n;
                c.chatRank = c.generatedReply = c.alternative = true;
                c.origin = origin;
                if (old < 9) {
                    old = Math.min(out.size(), OFFERED_DEPTH);
                    out.add(old, c);
                } else {
                    Candidate displaced = out.set(old, c);
                    out.add(Math.min(225, out.size()), displaced);
                }
            }
            Collections.swap(out, old, slot);
            // Promote the displaced multi-character choice on page two
            // without moving any single-character reading to another page.
            for (int i = old - 1; n <= 6 && i >= 9; i--) {
                Candidate v = out.get(i);
                if (v.text.length() == 1 || v.isSymbol() || v.classic || protectChoice(v)
                        || v.consumed == n && v.omitted == 0 && !v.corrected && !v.completion) continue;
                Collections.swap(out, old, i);
                old = i;
            }
            if (++used >= (aligned > 0 ? 1 : 2)) break;
        }
        return replies;
    }

    private static boolean literalDigit(Candidate c, int n) {
        return c.text.length() == 1 && c.consumed == n && c.omitted == 0
                && !c.corrected && !c.completion && !c.isSymbol();
    }

    private void coldNineReplies(List<Candidate> out,String code,Origin origin,boolean decoded) {
        int n=code.length();
        if (clauses==null || daily==null || nineInitials==null || nineOrder==null || sentence==null
                || !t9 || !smartInput() || !preferChat || !offerNext || !offerStarters
                || n<3 || n>16 || !context.isEmpty() || !pending.isEmpty() || repetition(code)) return;
        for (int i=0;i<n;i++) if (code.charAt(i)<'2' || code.charAt(i)>'9') return;
        double likelihood=nineOrder.initialsOdds(code);
        double odds=decoded ? likelihood : -1;
        boolean cautious=odds<.5;
        if (cautious && (n>10 || out.isEmpty() || likelihood<-.75)) return;
        Candidate head=out.isEmpty() ? null : out.get(0);
        if (head!=null && (head.classic || head.corrected || head.extra!=null || head.isSymbol()
                || protectChoice(head))) return;
        for (int i=0;i<Math.min(out.size(),5);i++) {
            Candidate c=out.get(i);
            if (c.corrected || protectChoice(c)
                    || cautious && (!decoded || i<3) && c.consumed==n && c.text.length()==n) return;
        }
        List<NineOrder.Reply> replies=clauses.replies(code,daily,!cautious);
        if (replies.isEmpty()) return;
        NineOrder.Reply first=replies.get(0);
        int runner=replies.size()>1 && !replies.get(1).joined ? replies.get(1).weight : 0;
        boolean lead=!first.joined && n>=4 && odds>=.75 && first.weight>=32
                && first.weight>=runner+5 && head!=null && !head.text.equals(first.text)
                && !attested(head,code) && (head.text.length()==n || head.consumed<n)
                && nineOrder.support(head.text)*16+10<=first.weight;
        if (lead) for (NineOrder.Reply r:replies)
            if (!r.joined && r.text.equals(head.text) && r.weight+24>first.weight) { lead=false; break; }
        // Three digits often encode a whole common word. Preserve the first five.
        int slot=cautious ? 6 : n==3 ? 5 : n>=7 ? 2 : 3;
        int budget=n<=6 && first.weight<48 ? 2 : 5;
        for (int i=0;i<replies.size() && i<budget;i++) {
            NineOrder.Reply reply=replies.get(i);
            if (cautious && (i>=2 || reply.weight<(n<4 ? 72 : 34))) break;
            String text=reply.text;
            if (ReviewHistory.sensitive(text) || WordPack.suppressedWords.contains(text)) continue;
            int at=reservePersonal(out,i==0 && lead ? 0 : slot,text);
            if (at>=maxCandidates) break;
            int old=-1;
            for (int j=0;j<out.size();j++) if (out.get(j).text.equals(text)) { old=j; break; }
            int exchange=-1;
            if (cautious && !decoded && at<9 && out.size()>=9) {
                // Protect every complete multi-character reading, as well as
                // the only cut of a given length, on the first page.
                reserve:for (int j=8;j>=at;j--) {
                    Candidate c=out.get(j);
                    if (c.consumed>=n || c.isSymbol() || c.completion || c.classic || c.corrected
                            || c.extra!=null || protectChoice(c)) continue;
                    for (int k=0;k<j;k++) if (out.get(k).consumed==c.consumed
                            && !out.get(k).isSymbol() && !out.get(k).completion) {
                        exchange=j; break reserve;
                    }
                }
                // A complete parse can also be a sequence of weak,
                // unrelated syllables. Reclaim only a late guess, never
                // a whole dictionary entry, a personal choice or a cut.
                if (exchange<0 && i==0 && n>=4 && likelihood>=.5) {
                    for (int j=8;j>=at;j--) {
                        Candidate c=out.get(j);
                        if (c.consumed==n && c.text.length()>1 && c.text.length()<n && !attested(c,code)
                                && c.extra==null && !c.corrected && !c.completion && !c.chatRank
                                && c.exactTail==null && !c.isSymbol()) {
                            exchange=j;
                            break;
                        }
                    }
                }
                // Keep a single-character reading or an attested word at
                // the boundary. A short code may spell either in full.
                Candidate boundary = out.get(8);
                if (exchange < 0 && (out.get(0).text.length() >= 2
                        || literalDigit(boundary, n) || boundary.text.length() > 1 && attested(boundary, code))) at = 9;
                if (at>=maxCandidates) break;
            }
            // Reserve room for both the last full reading and an optional
            // symbol that is inserted after the ranking pass.
            if (!decoded && n <= 6 && at >= 9 && at < 18 && out.size() >= 18
                    && (old < 0 || old >= 18) && t9Codes.contains(code)
                    && (literalDigit(out.get(17), n) || literalDigit(out.get(16), n))) at = 18;
            if (at >= maxCandidates) break;
            if (old>=0 && (old<=at || cautious && old<9 || out.get(old).consumed!=n
                    || out.get(old).extra!=null || protectChoice(out.get(old)) || out.get(old).classic)) continue;
            // Word IDs tie the model to a vocabulary, but each path still
            // needs to match the current nine-key readings character by character.
            int[] path=alignedEntries(text,code,null,false);
            if (path==null) continue;
            if (old>=0) out.remove(old);
            at=Math.min(out.size(),at);
            double score=at==0 ? out.isEmpty() ? 0 : out.get(0).score+.01 : out.get(at-1).score-.01;
            Candidate c=new Candidate(text,text,n,score,path,sentence.score(0,text),false);
            c.nineInput=code;
            c.omitted=n;
            c.chatRank=c.generatedReply=true;
            c.origin=origin;
            c.alternative=at!=0;
            out.add(at,c);
            if (exchange>=0) out.add(9,out.remove(exchange+1));
            if (at!=0) slot=at+2;
        }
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
                || sensitiveContext(left)) return;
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
                && (c.chatRank && c.omitted==0 || c.entries.length==1 || learnedShortReading(c, code)));
    }

    // Once the user has used this sequence at the start of a sentence,
    // the second pass must not treat it as a random string of characters.
    private boolean learnedShortReading(Candidate c, String code) {
        return hasLiveCounts && t9 && !reviewFirst && !privacy && context.isEmpty() && pending.isEmpty()
                && code.length() >= 3 && code.length() <= 6 && c.entries.length > 1
                && c.extra == null && !c.isSymbol() && keypadDigits(code)
                && user.learnedOpening(c.entries, words, System.currentTimeMillis() / 1000);
    }

    private static boolean blockedPhrase(DialogueModel.Match m) {
        return WordPack.suppressedWords.contains(m.phrase) || WordPack.suppressedWords.contains(m.text);
    }

    private int reservePersonal(List<Candidate> out, int slot, String text) {
        return reservePersonal(out, slot, text, false);
    }

    private int reservePersonal(List<Candidate> out, int slot, String text, boolean completeTerm) {
        for (int i=slot;i<Math.min(5,out.size());i++) {
            Candidate c=out.get(i);
            if (c.text.equals(text)) break;
            if (c.classic && (!completeTerm || i == 0) || protectChoice(c)) slot=i+1;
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
        if (sensitiveContext(left)) return;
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
        if (left.length()<2 || sensitiveContext(left)) return;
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
    private boolean rareHidden(int id) {
        return id >= baseEntries && rareIds.get(id) && (privacy || reviewFirst || !user.knows(words.get(id)));
    }
    static final int MAX_EXACT_TAIL = 300;
    // Different syllables can share a code. 94 alone has over 400 characters.
    static final int MAX_NINE_TAIL = 512;

    public void loadRare(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(Math.min(1 << 22, Math.max(8192, in.available())));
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
            if (e.end != end || e.nAbbrev != 0 || e.cost != 0 || e.tail || e.entry < 0
                    || hidden(e.entry) || rareHidden(e.entry)) continue;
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
        // A few extra one-edit sentences can displace the only usable
        // opening for a misspelling. Reserve up to two such cuts without
        // feeding new sentences back into the model.
        if (!t9 && correction && !privacy && in.length() >= 6 && pendingPick != null) {
            int end = Math.min(row.size(), keep + 8);
            for (int j = keep; j < end && keep < maxCandidates + 2; j++) {
                Candidate c = row.get(j);
                if (c.corrected && c.consumed < in.length() && c.entries.length == 1) row.set(keep++, c);
            }
        }
        if (keep < row.size()) row.subList(keep, row.size()).clear();
    }

    /** 补齐精确同音词。手动分隔只能出现在音节之间，不能跨过分隔符重新切分。 */
    // Only a complete, typed reading can use this vocabulary. It must not
    // displace a contextual reply, a manual split or a personal preference.
    private List<ExactWords.Hit> exactMatches(List<Candidate> row, String in) {
        List<ExactWords.Hit> hits = exactWords.lookup(in, t9);
        return hits.isEmpty() ? compoundMatches(row, in, true) : hits;
    }

    private List<ExactWords.Hit> compoundMatches(List<Candidate> row, String in, boolean allowSpan) {
        List<ExactWords.Hit> hits = Collections.emptyList();
        if (row.isEmpty() || in.length() < 8 || in.length() > 48 || in.indexOf('\'') >= 0
                || privacy || !preferChat || !context.isEmpty() && (!offerNext || sensitiveContext(context)) || !pending.isEmpty()) return hits;
        Candidate head = row.get(0);
        if (head.consumed != in.length() || head.completion || head.corrected || head.continued
                || head.classic || head.generatedReply || head.isSymbol() || head.extra != null
                || head.text.length() < 4 || head.text.length() > 14 || head.entries.length < 2
                || head.omitted != 0 || protectChoice(head)) return hits;
        String reading = pinyinOf(head);
        String code = reading.replace("'", "");
        if (!in.equals(t9 ? toT9(code) : code)) return hits;
        String[] parts = reading.split("'");
        if (parts.length != head.text.length()) return hits;
        hits = exactWords.compounds(in, t9, parts, head.text, WordPack.suppressedWords);
        if (!allowSpan || !hits.isEmpty() || !context.isEmpty() || sentence == null
                || head.exactTail != null || head.phraseInput != null) return hits;
        return embeddedTerm(head, parts, code);
    }

    // Try a single homophone inside a verified full spelling. The unchanged
    // sides keep their readings even on the keypad. Only visit boundaries
    // of the leading lexical path, never its alternative segmentations.
    private List<ExactWords.Hit> embeddedTerm(Candidate head, String[] parts, String code) {
        String word = head.text;
        int len = parts.length;
        double baseline = sentence.score(0, word);
        if (baseline >= -3.6 * len) return Collections.emptyList();
        byte[] edges = new byte[len + 1];
        int end = 0;
        for (int id : head.entries) {
            String part = words.get(id);
            if (part.isEmpty() || !word.startsWith(part, end)) return Collections.emptyList();
            edges[end] = (byte)part.length();
            end += part.length();
        }
        if (end != len) return Collections.emptyList();
        edges[len] = 1;
        return exactWords.embedded(word, code, parts, edges, new ExactWords.Scorer() {
            @Override public double delta(String joined, int start, int end) {
                if (compound(word.substring(start, end)) || WordPack.suppressedWords.contains(joined)
                        || WordPack.suppressedWords.contains(joined.substring(start, end)))
                    return Double.NEGATIVE_INFINITY;
                return sentence.score(0, joined) - baseline;
            }
        });
    }

    private static boolean multipleChanges(String a, String b) {
        if (a.length() != b.length()) return true;
        int edits = 0;
        for (int i = 0; i < a.length(); i++)
            if (a.charAt(i) != b.charAt(i) && ++edits == 2) return true;
        return false;
    }

    private boolean preferExact(List<Candidate> row, String in, List<ExactWords.Hit> hits) {
        if (privacy || !preferChat || sentence == null || !context.isEmpty() && (!offerNext || sensitiveContext(context)) || !pending.isEmpty()
                || in.length() < 4 || in.indexOf('\'') >= 0 || row.isEmpty()) return false;
        Candidate head = row.get(0);
        if (head.consumed != in.length() || head.completion || head.continued
                || head.classic || head.generatedReply || head.isSymbol() || head.extra != null
                || head.text.length() < 2 || head.text.length() >= in.length()
                || protectChoice(head) || repetition(head.text)) return false;
        ExactWords.Hit best = hits.get(0);
        if (head.omitted <= 0 && !context.isEmpty() && exactWords.contextualize(hits, context, false, false))
            return !hits.get(0).text.equals(head.text);
        if (in.length() < 5 || best.text.equals(head.text)) return false;
        int length = best.text.length();
        // A correction can drop a whole syllable. Let a directly attested
        // long spelling compete on the usual evidence below.
        if (head.corrected && (best.joined || length < 4 || !context.isEmpty())) return false;
        boolean aligned = best.reading.replace('/', ' ').equals(pinyinOf(head).replace('\'', ' '));
        double original = sentence.score(0, head.text);
        double perChar = original / head.text.length();
        if (best.joined) {
            // Weak associations should not turn ordinary chat into two
            // unrelated nouns with the same spelling.
            double cutoff = best.weight < 108 && aligned ? -6.25 : best.weight < 116 ? -5.25 : -4.9;
            // Four-character input has many plausible 2+2 splits. Require
            // evidence beyond the spelling to override a fluent fragment.
            if (length == 4 && head.text.length() == 4 && best.weight + 8 * best.references < 152)
                cutoff = Math.min(cutoff, -6.);
            // A rare technical modifier may fit the topic but make
            // the expression far less likely after a one-character edit.
            if (best.technical) return context.isEmpty() && perChar < -5.8
                    && !compound(head.text) && frequency(head.text) == 0
                    && (fields == null || !fields.contains(head.text))
                    && (phrases == null || !phrases.contains(head.text))
                    && (!aligned || sentence.score(0, best.text) >= original - 8
                        || multipleChanges(head.text, best.text));
            return best.supported && perChar < cutoff;
        }
        // The host owns the lattice and field packs. Only independent
        // dictionary evidence can protect an existing interpretation.
        boolean allowSpecialist = context.isEmpty()
                && (fields == null || !fields.contains(head.text))
                && (phrases == null || !phrases.contains(head.text));
        return exactWords.preferTerm(hits, head.text, in.length(), t9, aligned, perChar,
                head.entries.length != 1, compound(head.text), allowSpecialist && head.entries.length > 1);
    }

    private int exactEntry(ExactWords.Hit hit) {
        if (hit.joined) return -1;
        int id = findEntry(hit.text, hit.reading.split(" "));
        // Selecting a partial word allocates a temporary entry. Undo, or
        // selecting it without learning, must leave the public spelling
        // available without enabling the temporary entry in the beam.
        return rareHidden(id) ? -1 : id;
    }

    private Candidate digitTerm(ExactWords.Hit hit, int len, String in, Origin origin) {
        int id = exactEntry(hit);
        if (id >= 0 && (hidden(id) || rareHidden(id))) return null;
        Candidate term = new Candidate(hit.text, hit.text, len, 0,
                id >= 0 ? new int[]{id} : new int[0], 0, false);
        if (id < 0) term.extra = hit.reading;
        term.omitted = len;
        term.exactTail = ExactTail.INITIALS;
        term.piece = term.partialPick = len < in.length();
        // The overlay can carry an entire selection in extra, but a cut
        // must add a real pending word before the remaining digits decode.
        term.rare = term.partialPick && id < 0;
        term.alternative = true;
        term.origin = origin;
        term.phraseInput = in;
        return term;
    }

    // Direct queries and reranks both finish on the display copy so the
    // first frame never feeds its own alternatives back into the scorer.
    private void finishNineReplies(List<Candidate> row, String code, Origin origin, boolean undecoded,
                                   List<ExactWords.Hit> hits) {
        // Extra homophones can push a common single character just
        // beyond the second page. Exchange only unlearned extensions.
        int n = code == null ? 0 : code.length();
        if (n >= 3 && n <= 6 && row.size() > 18 && t9Codes.contains(code)) {
            for (int j = 18; j < Math.min(20, row.size()); j++) {
                Candidate c = row.get(j);
                if (!literalDigit(c, n) || frequency(c.text) < 64) continue;
                for (int i = 17; i >= 9; i--) {
                    Candidate before = row.get(i);
                    if (before.exactTail == ExactTail.HOMOPHONE && before.extra != null
                            && !protectChoice(before)) {
                        Collections.swap(row, i, j);
                        break;
                    }
                }
            }
        }
        String[] replies = alternateNineReplies(row, code, origin, undecoded);
        offerShortTerms(row, code, origin);
        reserveShortReply(row, code, origin, replies);
        if (n >= 5 && n <= 10) offerClauseFallback(row, code, origin);
        if (!hits.isEmpty() && n >= 5 && n <= 8 && row.size() > 9 && pending.isEmpty()
                && context.isEmpty() && !privacy && !repetition(code)) preferFieldAlternative(row, hits, code);
        if (n >= 8 && !hits.isEmpty() && row.size() >= 9 && !privacy && preferChat
                && context.isEmpty() && pending.isEmpty() && sentence != null)
            preferTypedReading(row, hits, n);
        if (n >= 2) offerLeadingDigit(row, code, origin);
        if (n >= 8 && n <= 24 && row.size() >= 2 && fields != null && sentence != null
                && nineOrder != null && preferChat && !privacy && smartInput()
                && pending.isEmpty() && context.isEmpty())
            preferSpelledTerm(row, code, hits);
        preferChosenDigits(row, code, origin);
    }

    // A fully spelled domain term can lose to a sequence of individually
    // common words. Compare only after cuts and user choices are settled.
    // A short word or two plausible readings sharing a stem need more evidence.
    private void preferSpelledTerm(List<Candidate> row, String code, List<ExactWords.Hit> hits) {
        Candidate head = row.get(0), next = row.get(1);
        int n = code.length(), size = next.text.length();
        if (next.consumed != n || next.omitted != 0 || next.classic || next.corrected
                || next.completion || next.continued || next.isSymbol() || next.extra != null
                || head.text.length() < size || !fields.spelledDigitTerm(next.text, code)
                || protectChoice(next) || colloquial(head.text)
                || !weakDigitAssembly(head, n, hits, true)) return;
        double cutoff = size == 3 ? -6.0 : head.text.regionMatches(0, next.text, 0, 2) ? -5.6 : -4.8;
        if (sentence.score(0, head.text) < cutoff * head.text.length()) Collections.swap(row, 0, 1);
    }

    // Share the last of the first five positions. A tap-only extension
    // must not bury a complete dictionary reading. Keep the extension
    // on the same page, and leave learned and partial choices untouched.
    private void preferTypedReading(List<Candidate> row, List<ExactWords.Hit> hits, int n) {
        Candidate join = row.get(4);
        if (join.consumed != n || protectChoice(join)) return;
        ExactWords.Hit first = hits.get(0);
        if (join.completion) {
            Candidate head = row.get(0);
            if (first.joined || first.text.length() < 3 || join.classic || join.continued
                    || join.corrected || join.isSymbol() || head.consumed != n || head.completion
                    || head.corrected || head.classic || protectChoice(head)) return;
            for (int i = 5; i < 9; i++) {
                Candidate path = row.get(i);
                if (path.consumed != n || path.omitted != 0 || path.corrected || path.completion
                        || path.continued || path.classic || path.isSymbol() || protectChoice(path)
                        || path.extra != null && path.exactTail != ExactTail.HOMOPHONE) continue;
                for (int j = 0; j < Math.min(3, hits.size()); j++) {
                    ExactWords.Hit hit = hits.get(j);
                    if (!hit.joined && hit.text.equals(path.text)) {
                        Collections.swap(row, 4, i);
                        return;
                    }
                }
            }
            return;
        }
        // A guessed compound and an ordinary four-syllable expression
        // can have the same keys. Preserve strong technical combinations.
        if (!first.joined || first.supported || first.technical || first.text.length() != 4
                || !first.text.equals(join.text) || join.exactTail != ExactTail.HOMOPHONE) return;
        for (int i = 5; i < 9; i++) {
            Candidate path = row.get(i);
            if (path.consumed != n || path.text.length() != 4 || path.omitted != 0 || path.corrected
                    || path.completion || path.continued || path.classic || path.isSymbol()
                    || path.extra != null || path.exactTail != null || protectChoice(path)) continue;
            double score = sentence.score(0, path.text);
            if (score < -24) return;
            double gain = score - sentence.score(0, first.text);
            boolean spoken = score >= -20 && gain >= 4;
            if (!spoken && first.weight < 128 && gain >= 2) {
                // Agreement between several full readings of the same
                // ending is stronger than a single guessed combination.
                int same = 0;
                for (int j = 0; j < 4; j++) {
                    Candidate c = row.get(j);
                    if (c.consumed == n && c.text.length() == 4 && c.omitted == 0 && !c.corrected
                            && !c.completion && c.text.regionMatches(2, path.text, 2, 2)) same++;
                }
                spoken = gain >= 8 && score >= -22 || gain >= 4 && path.text.endsWith("的")
                        || same >= 3 && !join.text.regionMatches(2, path.text, 2, 2);
            }
            if (spoken) Collections.swap(row, 4, i);
            return;
        }
    }

    // Five or six digits often have several variations of one sentence.
    // Only give a new reply their space if it adds a different reading.
    private static boolean repeatedSpan(List<Candidate> row, String text, int skip) {
        int n = text.length();
        for (int i = 0; i < 9; i++) {
            Candidate other = row.get(i);
            if (i == skip || other.consumed != n || other.text.length() != n
                    || other.completion || other.isSymbol()) continue;
            int run = 0;
            for (int j = 0; j < n; j++) {
                run = other.text.charAt(j) == text.charAt(j) ? run + 1 : 0;
                if (run == 3) return true;
            }
        }
        return false;
    }

    // A recurrent clause with little standalone evidence can replace
    // one speculative sentence near the bottom, never a word or a cut.
    private void offerClauseFallback(List<Candidate> row, String code, Origin origin) {
        if (row.size() < 9 || clauses == null || daily == null || nineInitials == null
                || nineOrder == null || sentence == null || privacy || !enhanceIncomplete
                || !smartInput() || !preferChat || !offerNext || !offerStarters
                || !pending.isEmpty() || !context.isEmpty() || !keypadDigits(code)
                || repetition(code) || nineOrder.initialsOdds(code) < .5) return;
        String text = clauses.fallback(code, daily);
        if (text == null || fullNineSpelling(code)) return;
        int n = code.length();
        for (int i = 8; i >= 5; i--) {
            Candidate c = row.get(i);
            if (c.consumed != n || c.text.length() != n || !c.generatedReply || !c.chatRank
                    || c.omitted != n || c.classic || c.extra != null || c.exactTail != null
                    || c.completion || c.corrected || attested(c, code) || nineOrder.support(c.text) > 0
                    || phrases != null && phrases.dailyReply(c.text)) continue;
            if (n <= 6 && (!repeatedSpan(row, c.text, i) || repeatedSpan(row, text, i))) continue;
            placeDigitReply(row, code, origin, text, i, true);
            break;
        }
    }

    private boolean alignedChoice(Candidate c, String code) {
        if (c.text.length() != code.length() || c.consumed != code.length() || c.completion
                || c.isSymbol() || c.corrected || c.partialPick) return false;
        if (c.extra == null) return digitInitials(code, c);
        int pos = 0;
        for (String sound : c.extra.split("[ /]")) {
            if (sound.isEmpty() || pos >= code.length() || t9Digit(sound.charAt(0)) != code.charAt(pos++))
                return false;
        }
        return pos == code.length();
    }

    // The final layout may contain valid readings that were absent from
    // the neural pass. Recheck them against the current digits.
    private void preferChosenDigits(List<Candidate> row, String code, Origin origin) {
        if (!hasLiveCounts || privacy || reviewFirst || !context.isEmpty() || !pending.isEmpty()
                || !preferChat || !smartInput() || !enhanceIncomplete || code == null || code.length() < 3 || code.length() > 8
                || !keypadDigits(code) || row.size() < 2 || hasExactNineReading(code)) return;
        Candidate head = row.get(0);
        if (head.isSymbol() || head.entered != null || head.consumed != code.length()
                || head.text.length() == 1 || head.completion) return;
        // The normal decay and undo policy still applies. One recent
        // correction counts, an old preference only breaks score ties.
        Map<String, Double> boosts = user.choiceBoost(4, System.currentTimeMillis() / 1000);
        if (boosts.isEmpty()) {
            keepLearnedReply(row, code, origin);
            return;
        }
        double best = Math.max(1., boosts.getOrDefault(head.text, 0.));
        int choice = -1;
        for (int j = 1; j < row.size(); j++) {
            Candidate c = row.get(j);
            if (c.consumed != code.length() || c.text.length() != code.length()) continue;
            Double amount = boosts.get(c.text);
            if (amount != null && amount > best && !WordPack.suppressedWords.contains(c.text)
                    && (!c.continued || c.piece && c.extra == null) && alignedChoice(c, code)) {
                choice = j;
                best = amount;
            }
        }
        if (choice >= 1) {
            // A fully aligned cut is safe to tap. Keep the ordinary
            // spelling as the default for Space and automatic commits.
            boolean manual = row.get(choice).continued || head.text.length() != code.length()
                    && literalNineWord(code, 0, "", new int[]{64});
            if (!manual) row.add(0, row.remove(choice));
            else if (choice > 1) placeLearnedAlternative(row, row.get(choice), choice);
        } else if (best <= 1.) {
            keepLearnedReply(row, code, origin);
        }
    }

    // A learned first word can suppress the short reply that originally
    // supplied it. Recheck just the cached model paths. Never synthesize a
    // new sentence from history or displace the user's leading spelling.
    private void keepLearnedReply(List<Candidate> row, String code, Origin origin) {
        int n = code.length();
        if (n > 6 || nineInitials == null || sentence == null || !offerNext || !offerStarters
                || repetition(code) || maxCandidates < 2 || row.size() >= maxCandidates + MAX_NINE_TAIL) return;
        AlignedInitials.Result beam = null;
        for (int i = 0; i < Math.min(5, row.size()); i++) {
            Candidate prefix = row.get(i);
            if (prefix.consumed != n || prefix.text.length() < 2 || prefix.text.length() >= n
                    || prefix.entries.length != 1 || prefix.entered != null || prefix.corrected
                    || prefix.completion || prefix.extra != null || prefix.isSymbol()
                    || !user.knows(prefix.text)) continue;
            if (beam == null) {
                beam = nineInitials.coldDigits(code);
                if (beam == null) return;
            }
            for (String text : beam.text) {
                if (!text.startsWith(prefix.text) || WordPack.suppressedWords.contains(text)
                        || ReviewHistory.sensitive(text)) continue;
                int[] path = alignedEntries(text, code, null, false);
                if (path == null || path.length < 2 || !words.get(path[0]).equals(prefix.text)
                        || !user.learnedOpening(path, words, System.currentTimeMillis() / 1000)) continue;
                Candidate second = row.get(1);
                if (second.classic || second != prefix && protectChoice(second)) return;
                for (int j = 0; j < row.size(); j++) {
                    Candidate c = row.get(j);
                    if (!c.text.equals(text)) continue;
                    if (j > 1 && !c.continued && alignedChoice(c, code))
                        placeLearnedAlternative(row, c, j);
                    return;
                }
                Candidate c = new Candidate(text, text, n, prefix.score, path, sentence.score(0, text), false);
                c.origin = origin;
                c.nineInput = code;
                c.omitted = n;
                c.chatRank = c.generatedReply = c.alternative = true;
                placeLearnedAlternative(row, c, -1);
                return;
            }
        }
    }

    private void placeLearnedAlternative(List<Candidate> row, Candidate choice, int old) {
        if (old >= 0) row.remove(old);
        row.add(1, choice);
        if (old >= 0 && old < 9 || row.size() <= 9) return;
        // When possible keep the last whole abbreviation or prefix cut
        // on page one. Defer a lower mixed reading or a repeated opening.
        int n = choice.consumed;
        Candidate last = row.get(9);
        if (last.consumed == n && last.text.length() != n) return;
        for (int i = 8; i >= 5; i--) {
            Candidate c = row.get(i);
            if (c.consumed != n || c.omitted <= 0 || c.text.length() <= 1 || c.extra != null
                    || c.classic || c.isSymbol() || c.completion || c.continued || c.corrected || protectChoice(c)) continue;
            if (c.text.length() < n || c.entries.length > 1 && repeatedEdge(row, i, n, 2)) {
                row.add(9, row.remove(i));
                break;
            }
        }
    }

    // Reuse a reply already on the next page when several generated
    // alternatives lack both dictionary and conversation evidence. Neither
    // a literal reading nor a prefix cut is eligible for this exchange.
    private void balanceShortReplies(List<Candidate> row, int n) {
        int guesses = 0, last = -1;
        for (int i = 0; i < Math.min(18, row.size()); i++) {
            if (i == 9 && (guesses < 3 || last < 3)) return;
            Candidate c = row.get(i);
            if (!c.generatedReply || !c.chatRank || c.consumed != n || c.omitted != n
                    || c.text.length() != n || c.extra != null || c.exactTail != null || c.continued
                    || c.completion || c.corrected || c.classic || c.isSymbol() || protectChoice(c)) continue;
            double support = nineOrder.support(c.text);
            if (i < 9) {
                if (support == 0 && frequency(c.text) == 0 && (phrases == null || !phrases.dailyReply(c.text))) {
                    guesses++;
                    last = i;
                }
            } else if (support > 0 && reservePersonal(row, last, c.text) == last) {
                Collections.swap(row, last, i);
                return;
            }
        }
    }

    // Reuse the same checked replies and exact-word results for both
    // decisions. Missing short codes are common for five or six digits.
    private void reserveShortReply(List<Candidate> row, String code, Origin origin, String[] replies) {
        if (code == null || code.length() < 3 || code.length() > 6 || row.size() < 9
                || nineInitials == null || sentence == null || nineOrder == null
                || privacy || !enhanceIncomplete || !smartInput() || !preferChat || !offerNext
                || !offerStarters || !pending.isEmpty() || !context.isEmpty() || !keypadDigits(code)
                || repetition(code)) return;
        if (replies == null) replies = nineInitials.shortReplies(code);
        if (replies == null) return;
        List<ExactWords.Hit> exact = exactWords == null ? Collections.emptyList() : exactWords.lookup(code, true);
        reserveSupportedReplies(row, code, origin, replies, exact);
        if (code.length() <= 4) shareShortCode(row, code, origin, replies, exact);
        if (!t9Codes.contains(code)) reserveMixedReply(row, code, origin, replies, exact);
        replaceDigitGuesses(row, code, origin, replies, exact);
    }

    // Compare unverified assemblies only. A literal word, a reply
    // with recorded support and every prefix cut keep their places.
    private boolean weakDigitAssembly(Candidate c, int n, List<ExactWords.Hit> exact) {
        return weakDigitAssembly(c, n, exact, false);
    }

    private boolean weakDigitAssembly(Candidate c, int n, List<ExactWords.Hit> exact, boolean allowJoin) {
        return c.consumed == n && c.text.length() >= 2 && c.text.length() < n
                && (c.extra == null || allowJoin && c.extra.contains("/"))
                && c.exactTail == null && !c.isSymbol() && !c.continued && !c.completion && !c.corrected
                && !c.classic && !protectChoice(c) && !endsWithParticle(c.text) && frequency(c.text) == 0
                && !compound(c.text) && !listedTerm(exact, c.text)
                && (fields == null || !fields.contains(c.text))
                && (phrases == null || !phrases.contains(c.text)) && nineOrder.support(c.text) == 0;
    }

    // Share a crowded numeric code between literal and abbreviated readings.
    private void replaceDigitGuesses(List<Candidate> row, String code, Origin origin, String[] replies,
                                     List<ExactWords.Hit> exact) {
        int n = code.length();
        if (n < 4) return;
        Candidate head = row.get(0);
        boolean literal = head.consumed == n && head.text.length() < n && head.omitted == 0
                && (head.extra != null || attested(head, code));
        if (literal && (n != 4 || head.extra != null || protectChoice(head) || head.classic)) return;
        // For four keys the fifth slot can still be an unattested
        // assembly. Only offer a frequent reply at that depth or beside
        // a complete spelling. Do not disturb the latter's second page.
        int first = n == 4 ? 4 : 5;
        for (int page = 0; page < (literal ? 1 : 2); page++) {
            int end = Math.min(row.size(), 9 + page * 9);
            for (int i = end - 1; i >= (page == 0 ? first : 9); i--) {
                Candidate c = row.get(i);
                if (!weakDigitAssembly(c, n, exact)
                        || c.omitted == 0 && (c.entries.length < 2 || sentence.score(0, c.text) >= -11.5)) continue;
                if (i == 4 || literal) {
                    if (explicitNineMix(c, code)) continue;
                    placeShortReply(row, code, origin, replies, i, 2.5);
                } else {
                    placeShortReply(row, code, origin, replies, i, 0);
                }
                break;
            }
        }

        // Even a full spelling may leave unrelated pairs on the first
        // page. After chat ranking, offer at most one supported reply and
        // one indexed term. Keep the first two choices and all prefixes.
        if (n != 4 || exactWords == null || t9Codes.contains(code)) return;
        boolean addedReply = false;
        for (int i = 8; i >= 2; i--) {
            Candidate c = row.get(i);
            if (c.text.length() != 2 || c.entries.length < 2 || !weakDigitAssembly(c, n, exact)
                    || sentence.score(0, c.text) >= -10.5) continue;
            if (!addedReply) {
                for (int k = 0; k < Math.min(3, replies.length); k++) {
                    String text = replies[k];
                    if (nineOrder.support(text) >= 2.25 && placeDigitReply(row, code, origin, text, i, false)) {
                        addedReply = true;
                        break;
                    }
                }
                if (addedReply) continue;
            }
            for (ExactWords.Hit hit : exactWords.shortTerms(code)) {
                int old = movableDigitTerm(row, hit.text, n);
                if (old >= 9 && placeDigitTerm(row, old, i, hit, code, origin)) break;
            }
            break;
        }
    }

    private void reserveMixedReply(List<Candidate> row, String code, Origin origin, String[] replies,
                                   List<ExactWords.Hit> exact) {
        if (code.length() >= 4 && row.size() > 9 && nineOrder.initialsOdds(code) >= 0)
            balanceShortReplies(row, code.length());
        Candidate head = row.get(0);
        if (head.corrected || head.classic || protectChoice(head)) return;
        // At most one further whole sentence in a weak slot. Recheck
        // the final four positions after any earlier exchanges.
        int n = code.length(), slot = -1, other = -1;
        for (int i = 8; i >= 5; i--) {
            Candidate c = row.get(i);
            if (c.consumed != n || c.text.length() < 2 || c.text.length() >= n
                    || c.isSymbol() || c.classic || c.corrected || c.continued
                    || c.extra != null || c.exactTail != null || protectChoice(c)
                    || c.generatedReply || c.phraseInput != null && c.chatRank) continue;
            if (c.completion) {
                if (other < 0) for (int j = 0; j < i; j++) {
                    if (row.get(j).completion) { other = i; break; }
                }
                continue;
            }
            if (nineOrder.support(c.text) > 0 || explicitNineMix(c, code)) continue;
            long count = frequency(c.text);
            if (c.omitted > 0 && count < 512) {
                slot = i;
                break;
            }
            if (slot < 0 && c.omitted == 0 && count == 0 && !compound(c.text) && !attested(c, code))
                slot = i;
        }
        if (slot < 0) slot = other;
        if (slot < 0 || listedTerm(exact, row.get(slot).text)) return;
        double odds = nineOrder.initialsOdds(code);
        double floor = odds < -.5 ? 3 : 0;
        placeShortReply(row, code, origin, replies, slot, floor);
    }

    // A frequent, independent reply can displace a weak mixture or a
    // less common reply. Never override a possible full spelling,
    // a selected prefix, a dictionary override or a user's own choice.
    private void preferShortReply(List<Candidate> row, String code, String text) {
        int n = code.length();
        Candidate head = row.get(0);
        if (head.consumed != n || head.omitted == 0 || head.text.equals(text) || head.extra != null
                || head.classic || head.completion || head.corrected || head.isSymbol() || protectChoice(head)
                || n == 4 && head.text.length() < n && (frequency(head.text) >= 8192 || nineOrder.support(head.text) > 0)
                || head.text.length() == n && compound(head.text) && nineOrder.support(head.text) == 0
                || nineOrder.initialsOdds(code) < 1 || fullNineSpelling(code)) return;
        double support = nineOrder.support(text);
        double floor = head.text.length() < n && frequency(head.text) >= 8192 ? 4.75 : 4;
        double prior = nineOrder.support(head.text);
        if (support < floor || support < prior + 1) return;
        // For two attested whole messages, a smaller gap is sufficient
        // only when both the aligned beam and the usage table agree.
        boolean close = support < prior + 2;
        if (close && (head.text.length() != n || prior < 1 || prior > 5 || frequency(head.text) >= 16384
                || !nineInitials.leadsShortBeam(code, text))) return;
        if (reservePersonal(row, 0, text) != 0) return;
        for (int i = 1; i < 9; i++) {
            Candidate c = row.get(i);
            if (!c.text.equals(text)) continue;
            if (c.consumed != n || c.classic || c.isSymbol() || c.completion || c.corrected || protectChoice(c)) return;
            if (close && i >= 4 && support < prior + 1.5) return;
            Candidate first = copyPath(c), previous = copyPath(head);
            previous.alternative = true;
            first.score = Math.nextUp(head.score);
            if (close) {
                // Keep the previous spelling one tap away.
                for (int j = i; j > 1; j--) row.set(j, row.get(j - 1));
                row.set(1, previous);
            } else {
                row.set(i, previous);
            }
            row.set(0, first);
            return;
        }
    }

    // With several literal readings on the same short code, let one
    // independently supported reply compete with a second completion
    // or a weak generated line. Keep the best completion and every cut.
    private void shareShortCode(List<Candidate> row, String code, Origin origin,
                                String[] replies, List<ExactWords.Hit> exact) {
        int n = code.length(), fallback = -1, extra = -1, singles = 0, completions = 0;
        Candidate head = row.get(0);
        for (int i = 0; i < 9; i++) {
            Candidate c = row.get(i);
            if (c.consumed != n) continue;
            if (literalDigit(c, n)) singles++;
            if (c.completion) completions++;
            if (i < 2 || c.extra != null || c.exactTail != null || c.corrected || c.continued
                    || c.classic || c.isSymbol() || protectChoice(c)) continue;
            if (c.completion) {
                if (completions > 1 && i >= 6 && nineOrder.support(c.text) == 0) extra = i;
            } else if (c.generatedReply && c.text.length() == n && nineOrder.support(c.text) <= 2
                    && (phrases == null || !phrases.dailyReply(c.text) || fullNineSpelling(code))
                    && frequency(c.text) < 128 && (i >= 3
                    || head.omitted == 0 && !attested(c, code) && !compound(c.text))) {
                boolean cached = false;
                for (String text : replies) if (c.text.equals(text)) cached = true;
                if (!cached) fallback = i;
            }
        }
        int slot = fallback >= 0 ? fallback : singles >= 2 ? extra : -1;
        if (slot < 0 || listedTerm(exact, row.get(slot).text)) return;
        double threshold = Math.max(slot == extra ? 3 : 2.5, nineOrder.support(row.get(slot).text) + 2);
        placeShortReply(row, code, origin, replies, slot, threshold);
    }

    // Keep literal readings and leading completions. Late slots occupied
    // by speculative mixtures or low-evidence completions can also
    // show a common reply. Reuse any replies unpacked before the term pass.
    private void reserveSupportedReplies(List<Candidate> row, String code, Origin origin, String[] replies,
                                         List<ExactWords.Hit> exact) {
        int n = code.length(), aligned = 0, slot = -1, spare = -1;
        Candidate head = row.get(0);
        if (n >= 5 && head.consumed == n && head.omitted == 0
                && (head.extra != null || frequency(head.text) >= 1024)) return;
        int overlap = -1, completions = 0;
        if (n <= 4) preferShortReply(row, code, replies[0]);
        for (int i = 0; i < 9; i++) {
            Candidate c = row.get(i);
            if (c.consumed != n) continue;
            if (c.text.length() == n) aligned++;
            if (c.completion) completions++;
            if (i < 4 || c.text.length() < 2 || c.extra != null || c.exactTail != null || c.corrected
                    || c.classic || c.isSymbol() || c.continued || protectChoice(c)) continue;
            double support = nineOrder.support(c.text);
            if (c.completion) {
                if (completions > 1 && support == 0 && head.omitted == 0 && !head.classic) overlap = i;
                continue;
            }
            if (c.omitted > 0 && support < 2.5 && !attested(c, code) && !compound(c.text)
                    && !explicitNineMix(c, code) && (phrases == null || !phrases.dailyReply(c.text))) overlap = i;
            if (i < 5 || c.phraseInput != null || c.generatedReply || c.text.length() >= n || support > 0)
                continue;
            if (n <= 4 && i >= 6 && c.omitted != 0 && !explicitNineMix(c, code)
                    && (frequency(c.text) < 4096 || i == 8 && !t9Codes.contains(code))) spare = i;
            if (attested(c, code) || compound(c.text) || phrases != null && phrases.spoken(c.text)) continue;
            slot = i;
        }
        if (aligned > 4) slot = -1;
        if (n > 4 && slot < 0 && spare < 0 && overlap < 0) return;
        for (ExactWords.Hit hit : exact) {
            if (slot >= 0 && hit.text.equals(row.get(slot).text)) slot = -1;
            if (spare >= 0 && hit.text.equals(row.get(spare).text)) spare = -1;
            if (overlap >= 0 && hit.text.equals(row.get(overlap).text)) overlap = -1;
        }
        if (slot >= 0) placeShortReply(row, code, origin, replies, slot, 0);
        if (spare >= 0 && spare != slot)
            placeShortReply(row, code, origin, replies, spare, 2);
        if (overlap >= 0 && overlap != slot && overlap != spare) {
            Candidate candidate = row.get(overlap);
            for (String text : replies) if (text.equals(candidate.text)) return;
            double threshold = candidate.completion ? 4.5 : n <= 4 ? 3 : 2;
            placeShortReply(row, code, origin, replies, overlap, threshold);
        }
        // On a short code, a late mixture or an extra completion can
        // share the page with an independently attested whole reply. Check
        // the final row so the same slot is never promoted a second time.
        if (n > 4) return;
        // Three digits can also spell a single syllable. Two whole
        // replies are enough there. Keep common words and the first six
        // positions, including any literal reading of that syllable.
        boolean syllable = n == 3 && t9Codes.contains(code);
        if (syllable && aligned >= 2) return;
        int last = -1;
        for (int i = 8; i >= (syllable ? 6 : 4); i--) {
            Candidate c = row.get(i);
            if (c.consumed != n || c.text.length() < 2 || c.corrected || c.isSymbol()
                    || c.classic || c.continued || c.extra != null || c.exactTail != null
                    || c.generatedReply || protectChoice(c)) continue;
            if (c.completion) {
                if (syllable && frequency(c.text) >= 4096) continue;
                if (i >= 5 && last < 0) last = i;
            } else if (c.omitted > 0 && c.text.length() == 2 && c.phraseInput == null
                    && nineOrder.support(c.text) == 0 && frequency(c.text) < (syllable ? 4096 : 16384)) {
                last = i;
                break;
            }
        }
        if (last < 0) return;
        if (listedTerm(exact, row.get(last).text)) return;
        placeShortReply(row, code, origin, replies, last, 3);
    }

    private void placeShortReply(List<Candidate> row, String code, Origin origin, String[] replies, int slot,
                                 double threshold) {
        for (String text : replies) {
            if (threshold > 0 && nineOrder.support(text) < threshold) continue;
            if (placeDigitReply(row, code, origin, text, slot, false)) break;
        }
    }

    private boolean placeDigitReply(List<Candidate> row, String code, Origin origin, String text,
                                    int slot, boolean fallback) {
        if (slot >= maxCandidates) return false;
        int n = code.length(), old = movableDigitTerm(row, text, n);
        if (old < 0 || reservePersonal(row, slot, text) != slot) return false;
        if (slot >= 9 && old < Math.min(18, row.size())) return false;
        if (old == row.size()) {
            if (old >= maxCandidates + MAX_NINE_TAIL) return false;
            int[] path = alignedEntries(text, code, null, false);
            if (path == null) return false;
            Candidate c = new Candidate(text, text, n, row.get(slot).score, path, sentence.score(0, text), false);
            c.nineInput = code;
            c.omitted = n;
            c.chatRank = c.generatedReply = c.alternative = true;
            c.origin = origin;
            if (fallback) old = 9;
            row.add(old, c);
        }
        Collections.swap(row, old, slot);
        // Leave page two for literal readings. Keep displaced short
        // readings and completions nearby, above the long tail.
        if (old > 18 && (slot >= 9 || row.get(old).completion || n <= 4)) row.add(18, row.remove(old));
        return true;
    }

    private int movableDigitTerm(List<Candidate> row, String text, int n) {
        if (WordPack.suppressedWords.contains(text) || ReviewHistory.sensitive(text)) return -1;
        for (int i = 0; i < row.size(); i++) {
            Candidate c = row.get(i);
            if (text.equals(c.text)) {
                return i < 9 || c.consumed != n || c.corrected || c.completion || c.isSymbol()
                        || c.classic || protectChoice(c) ? -1 : i;
            }
        }
        return row.size();
    }

    private boolean placeDigitTerm(List<Candidate> row, int old, int slot, ExactWords.Hit hit,
                                   String code, Origin origin) {
        if (old <= slot || slot >= maxCandidates || reservePersonal(row, slot, hit.text) != slot) return false;
        if (old == row.size()) {
            if (old >= maxCandidates + MAX_NINE_TAIL) return false;
            Candidate term = digitTerm(hit, code.length(), code, origin);
            if (term == null) return false;
            old = Math.min(old, OFFERED_DEPTH);
            row.add(old, term);
        }
        Collections.swap(row, old, slot);
        return true;
    }

    // Page one is reserved for the strongest readings. On each page
    // prefer a duplicate cut, then a weak assembly, then an unlikely
    // whole reply. Keep literal matches, learned words and existing terms.
    private int digitTermCost(List<Candidate> row, int i, int n, List<ExactWords.Hit> terms) {
        Candidate c = row.get(i);
        if (c.corrected || c.completion || c.isSymbol() || c.classic || protectChoice(c)) return -1;
        boolean later = i >= 18;
        boolean single = c.text.length() == 1;
        if (!later && (c.extra != null || c.exactTail != null) || later && single) return -1;
        int page = i < 9 ? 0 : 3;
        if (c.consumed < n) {
            if (i < 9 && single) return -1;
            int needed = later ? 2 : i < 9 ? 1 : 3;
            for (int j = 0; j < i; j++) {
                Candidate p = row.get(j);
                if (p.consumed < n && !p.completion && !p.isSymbol()
                        && (p.text.length() == 1) == single && --needed == 0) return page;
            }
            return -1;
        }
        if (c.consumed != n || single || nineOrder.support(c.text) > 0 || c.exactTail != null
                || c.extra != null || compound(c.text) || frequency(c.text) > 0) return -1;
        for (ExactWords.Hit hit : terms) if (hit.text.equals(c.text)) return -1;
        if (later) return c.omitted != 0 ? page : -1;
        if (c.text.length() > n || phrases != null && phrases.dailyReply(c.text)) return -1;
        if (c.text.length() < n) {
            // A full spelling can still be an unsupported concatenation
            // of unrelated characters. Never demote a dictionary reading.
            if (c.omitted == 0) {
                if (c.entries.length < 2 || sentence == null) return -1;
                if (n < 5 || i < 9 && c.text.length() < 3) {
                    if (n != 4 || c.text.length() != 2 || sentence.score(0, c.text) >= -11.5
                            || !repeatedEdge(row, i, n, 1)) return -1;
                    // Keep the final weak slot for the spoken fallback.
                    if (i < 9) {
                        boolean spare = false;
                        for (int j = 5; j < i; j++) {
                            Candidate p = row.get(j);
                            if (p.consumed == n && p.text.length() == 2 && p.entries.length > 1 && frequency(p.text) == 0
                                    && p.extra == null && p.exactTail == null && !p.completion) spare = true;
                        }
                        if (!spare) return -1;
                    }
                } else if (sentence.score(0, c.text) >= -5.4 * c.text.length()) return -1;
            }
            return page + 1;
        }
        // A run of unsupported variations on one opening or ending
        // gives little extra coverage. Keep the first and all known replies.
        if (i < 9 && n >= 4 && c.omitted > 0 && c.phraseInput == null && repeatedEdge(row, i, n, 2)
                && sentence != null && sentence.score(0, c.text) < -3.65 * n) return page + 2;
        double limit = i < 9 ? 5 : n == 3 ? 4.5 : 4.1;
        if (c.phraseInput != null || "我你他她咱您谁".indexOf(c.text.charAt(0)) >= 0
                || "吧吗呢呀啊哦了啦么嘛".indexOf(c.text.charAt(n - 1)) >= 0
                || sentence == null || sentence.score(0, c.text) >= -limit * n) return -1;
        return page + 2;
    }

    private static boolean repeatedEdge(List<Candidate> row, int i, int n, int width) {
        String word = row.get(i).text;
        int at = word.length() - width;
        for (int j = 0; j < i; j++) {
            Candidate other = row.get(j);
            if (other.consumed == n && other.text.length() == word.length()
                    && (word.regionMatches(0, other.text, 0, width)
                        || word.regionMatches(at, other.text, at, width))) return true;
        }
        return false;
    }

    private static final Comparator<ExactWords.Hit> BY_TERM = new Comparator<ExactWords.Hit>() {
        @Override public int compare(ExactWords.Hit a, ExactWords.Hit b) {
            return Integer.compare(b.termScore(), a.termScore());
        }
    };

    private void offerFieldReadings(List<Candidate> row, String code, Origin origin, boolean literal) {
        if (literal && code.length() > 4) return;
        List<ExactWords.Hit> terms = exactWords.initials(code, true, 1);
        if (terms.isEmpty()) return;
        Collections.sort(terms, BY_TERM);
        // A complete syllable or word still permits a specialist
        // abbreviation. Keep its first page intact.
        if (literal) {
            offerLaterTerms(row, code, terms, origin, true);
            return;
        }
        // Shorter codes have far more competing readings. Require stronger
        // corpus evidence before offering one without any context.
        int n = code.length(), floor = n == 3 ? 80 : n == 4 ? 54 : n == 5 ? 32 : 26;
        int first = 9, second = Math.min(18, row.size()), next = 18;
        boolean secondReady = false;
        int[] costs = null;
        for (int k = 0; k < Math.min(4, terms.size()); k++) {
            ExactWords.Hit hit = terms.get(k);
            if (hit.termScore() < floor) break;
            if (hit.references == 0 && hit.familiar < 2 && !(hit.supported && hit.topic)) continue;
            int old = movableDigitTerm(row, hit.text, n);
            if (old < 0) continue;
            // Keep the bounds independent. A swap on page one must
            // not make the whole second page unreachable. Score its
            // duplicate cuts only after the first page has settled.
            if (costs == null) {
                costs = new int[second];
                for (int i = 5; i < first; i++) costs[i] = digitTermCost(row, i, n, terms);
            }
            int slot = -1;
            for (int i = first - 1; i >= 5; i--) {
                if (costs[i] >= 0 && (slot < 0 || costs[i] < costs[slot])) slot = i;
            }
            if (slot < 0) {
                if (old < 18) continue;
                if (!secondReady) {
                    secondReady = true;
                    for (int i = 9; i < second; i++) costs[i] = digitTermCost(row, i, n, terms);
                }
                for (int i = second - 1; i >= 9; i--) {
                    if (costs[i] >= 0 && (slot < 0 || costs[i] < costs[slot])) slot = i;
                }
            }
            if (slot < 0) {
                while (next < Math.min(OFFERED_DEPTH, row.size()) && digitTermCost(row, next, n, terms) < 0)
                    next++;
                if (next >= Math.min(OFFERED_DEPTH, row.size())) break;
                slot = next;
            }
            if (!placeDigitTerm(row, old, slot, hit, code, origin)) continue;
            if (slot < 9) first = slot;
            else if (slot < 18) second = slot;
            else next = slot + 3;
        }
        if (n >= 4 && sentence != null) preferDigitTerm(row, code, terms, origin);
        if (n <= 4) offerLaterTerms(row, code, terms, origin, false);
    }

    // Even a literal code can have dozens of two-character combinations.
    // On page two, only trade an unsupported pair for a well-attested
    // abbreviation. Deeper in the list we can also defer redundant cuts.
    private void offerLaterTerms(List<Candidate> row, String code, List<ExactWords.Hit> terms,
                                 Origin origin, boolean spelled) {
        int n = code.length(), early = 9, slot = 18, left = DIGIT_COMPOUNDS;
        List<ExactWords.Hit> full = spelled ? exactWords.lookup(code, true) : Collections.emptyList();
        int limit = Math.min(row.size(), 4 * PIECE_CHARS);
        hits:
        for (ExactWords.Hit hit : terms) {
            if (slot >= limit) break;
            int old = movableDigitTerm(row, hit.text, n);
            if (old < 18) continue;
            if (early < 18 && hit.initialScore() >= 72 && (hit.references > 0 || hit.familiar >= 2)) {
                while (early < 18) {
                    Candidate c = row.get(early++);
                    if (c.consumed != n || c.text.length() != 2 || c.corrected || c.completion
                            || c.isSymbol() || c.classic || c.extra != null || c.exactTail != null
                            || protectChoice(c) || nineOrder.support(c.text) > 0 || frequency(c.text) > 0
                            || compound(c.text) || listedTerm(full, c.text)) continue;
                    if (placeDigitTerm(row, old, early - 1, hit, code, origin)) continue hits;
                }
            }
            if (old < 4 * PIECE_CHARS) continue;
            for (; slot < limit; slot++) {
                Candidate c = row.get(slot);
                if (c.text.length() <= 1 || c.isSymbol() || c.completion || c.corrected || c.classic
                        || c.exactTail != null || c.extra != null || protectChoice(c)) continue;
                // Some full pairs also have a multi-entry path. Protect
                // the word even if the beam kept only that path.
                if (spelled && c.consumed == n && (compound(c.text) || frequency(c.text) != 0
                        || listedTerm(full, c.text)
                        || c.omitted == 0 && (sentence == null || sentence.score(0, c.text) >= -5. * c.text.length()))) continue;
                if (c.consumed > c.text.length() && (c.omitted > 0 || c.entries.length > 1)
                        || slot >= 30 && c.text.length() == 2 && c.consumed < n
                        && hasSingleCut(row, c, 4 * OFFERED_DEPTH)) break;
            }
            if (slot == limit) break;
            if (old == row.size()) {
                if (old >= maxCandidates + MAX_NINE_TAIL) break;
                Candidate term = digitTerm(hit, n, code, origin);
                if (term == null) continue;
                row.add(term);
            }
            Collections.swap(row, old, slot++);
            if (--left == 0) break;
        }
    }

    // Full syllables do not necessarily form a real word. A verified
    // initialism may outrank a weak juxtaposition of unrelated characters.
    // Never use this to compare two words or two conversational replies.
    private void preferDigitTerm(List<Candidate> row, String code, List<ExactWords.Hit> terms, Origin origin) {
        int n = code.length(), slot = -1;
        for (int i : new int[]{0, 4, 3}) {
            Candidate c = row.get(i);
            int size = c.text.length();
            if (c.consumed != n || size < 2 || size >= n || c.entries.length < 2
                    || c.extra != null || c.exactTail != null || c.chatRank || c.phraseInput != null
                    || c.isSymbol() || c.completion || c.corrected || c.continued || c.classic
                    || c.generatedReply || attested(c, code) || nineOrder.support(c.text) > 0
                    || phrases != null && phrases.dailyReply(c.text)
                    || sentence.score(0, c.text) >= (i == 0 ? -4.5 : -5.75) * size) continue;
            slot = i;
            break;
        }
        if (slot < 0) return;
        ExactWords.Hit best = null;
        int high = n == 4 ? 63 : 33;
        for (ExactWords.Hit h : terms) {
            if (h.references == 0 && !(h.supported && h.nominal)) continue;
            int value = h.baseScore() + (h.supported ? 6 : 0) + (h.topic ? 16 : 0)
                    + 11 * h.references + (h.familiar >= 2 ? 7 : 0);
            if (value > high) {
                high = value;
                best = h;
            }
        }
        if (best == null || WordPack.suppressedWords.contains(best.text) || ReviewHistory.sensitive(best.text)) return;
        int old = 0;
        while (old < row.size() && !best.text.equals(row.get(old).text)) old++;
        if (old < row.size()) {
            Candidate c = row.get(old);
            if (slot > 0 && old < 9 || c.consumed != n || c.corrected || c.completion || c.isSymbol()
                    || c.classic || protectChoice(c)) return;
        }
        int displaced = old == row.size() ? Math.min(old, OFFERED_DEPTH) : old;
        if (placeDigitTerm(row, old, slot, best, code, origin) && slot == 0) {
            Candidate lead = copyPath(row.get(0));
            Candidate previous = copyPath(row.get(displaced));
            previous.alternative = true;
            row.set(0, lead);
            row.set(displaced, previous);
        }
    }

    // Offer the two high-frequency interpretations before looking for
    // competing subject terms. Leave recognized full syllables intact.
    private void offerShortTerms(List<Candidate> row, String code, Origin origin) {
        if (code == null || code.length() < 3 || code.length() > 6 || row.size() < 9
                || exactWords == null || nineOrder == null || !nineOrder.hasUsage() || nineInitials == null
                || privacy || !enhanceIncomplete || !smartInput() || !preferChat || !offerNext || !offerStarters
                || !pending.isEmpty() || !context.isEmpty() || !keypadDigits(code) || repetition(code)
                || t9Codes.contains(code)) return;
        int n = code.length(), end = 9;
        for (ExactWords.Hit hit : exactWords.shortTerms(code)) {
            int old = movableDigitTerm(row, hit.text, n);
            if (old < 0) continue;
            int slot = -1;
            for (int i = end - 1; i >= 5; i--) {
                Candidate c = row.get(i);
                if (c.consumed != n || c.text.length() < 2 || c.text.length() > n || c.omitted == 0
                        || c.corrected || c.completion || c.extra != null || c.exactTail != null
                        || c.isSymbol() || c.classic || protectChoice(c) || nineOrder.support(c.text) > 0) continue;
                if (c.text.length() < n) {
                    if (frequency(c.text) >= 4096) continue;
                    slot = i;
                    break;
                }
                if (slot < 0 && n == 4 && sentence != null && !compound(c.text)
                        && "我你他她咱您谁".indexOf(c.text.charAt(0)) < 0
                        && "吧吗呢呀啊哦了啦么嘛".indexOf(c.text.charAt(n - 1)) < 0
                        && sentence.score(0, c.text) < -4.2 * n) slot = i;
            }
            if (slot < 5) break;
            if (placeDigitTerm(row, old, slot, hit, code, origin)) end = slot;
        }
        offerFieldReadings(row, code, origin, literalNineWord(code, 0, "", new int[]{64}));
    }

    // Use only one initial per character. This runs on the display copy
    // after prefix mixing, leaving the neural shortlist and its scores intact.
    private void offerDigitTerms(List<Candidate> row, String in, Origin origin, boolean continuing) {
        int n = in.length();
        if (exactWords == null || n < 2 || privacy || !preferChat || row.size() < 18 || repetition(in)) return;
        int slot = n <= 4 && !continuing ? (n == 2 ? 54 : 18) : OFFERED_DEPTH;
        int end = Math.min(row.size(), 225);
        int budget = maxCandidates + MAX_NINE_TAIL - row.size();
        ArrayList<Candidate> deferred = new ArrayList<>();
        for (int len = Math.min(4, n); len >= 2 && slot < end; len--) {
            int limit = len == n ? (n == 4 ? 12 : 36) : len == 4 ? 5 : 10;
            for (ExactWords.Hit hit : exactWords.digitOpenings(in, len, limit)) {
                if (WordPack.suppressedWords.contains(hit.text)) continue;
                int old = 0;
                while (old < row.size() && !row.get(old).text.equals(hit.text)) old++;
                if (old < row.size() && (old <= slot || row.get(old).consumed != len)) continue;
                // On a one-initial-per-digit path, keep every single and
                // every already aligned word in place. Defer only guesses
                // that combine several digits into a syllable.
                while (slot < end) {
                    Candidate c = row.get(slot);
                    if (c.consumed > c.text.length() && c.consumed > 1 && !c.corrected
                            && !c.classic && !c.completion && !c.isSymbol() && c.extra == null
                            && c.exactTail == null && !protectChoice(c)) break;
                    slot++;
                }
                if (slot == end) break;
                if (old < row.size()) {
                    if (old > slot) Collections.swap(row, old, slot++);
                    continue;
                }
                if (deferred.size() >= budget) continue;
                Candidate term = digitTerm(hit, len, in, origin);
                if (term != null) deferred.add(row.set(slot++, term));
            }
        }
        row.addAll(end, deferred);
    }

    // The aligned sentence model can assemble a fluent phrase from a
    // frequent abbreviation. Promote a single reading only with independent
    // evidence. A shorter, more ambiguous code needs a wider margin.
    private boolean preferInitialTerm(Candidate head, List<ExactWords.Hit> hits, int n, boolean mixed,
                                      boolean onPage, boolean field, boolean vowelOnly,
                                      double headScore) {
        ExactWords.Hit first = hits.get(0);
        if (sentence == null || head.isSymbol() || head.classic || head.continued || head.completion
                || head.text.isEmpty() || head.text.equals(first.text) || protectChoice(head)) return false;
        double cost = head.consumed < n ? Double.POSITIVE_INFINITY : -headScore / head.text.length();
        // A complete reading from the reply model or an enabled dictionary
        // already matched every key. Low generative likelihood is normal
        // for specialist terms and should not count against such a reading.
        if (!t9 && anchoredInitial(head, n)) return false;
        // A vowel can start a syllable on its own. Recover an unambiguous
        // abbreviation when the ordinary parse stopped early or guessed.
        if (vowelOnly && n >= 4 && (head.corrected || head.consumed < n)
                && (first.known || first.topic || first.references != 0 || first.supported || first.weight >= 24)
                && (hits.size() == 1 || first.initialScore() - hits.get(1).initialScore() >= 6)) return true;
        // The reply model can promote an existing lexical path too.
        // Its agreement with the spelling alone is insufficient on a
        // short code. Check for independent evidence or an intact phrase.
        if (!t9 && !mixed && !field && head.consumed == n && head.omitted == n
                && head.text.length() == n && !head.corrected && head.entries.length >= 2) {
            int[] path = head.entries;
            int left = words.get(path[0]).length(), right = words.get(path[path.length - 1]).length();
            if (head.chatRank && path.length == 2 && left > 1 && right > 1) {
                for (ExactWords.Hit rival : hits)
                    if (rival.text.equals(head.text) && rival.familiar >= 2 && first.familiar == 0) return false;
                if (first.weight < 24 && first.references == 0 && first.familiar == 0
                        && !first.supported && !first.known
                        && headScore >= sentence.score(0, words.get(path[0]))
                        + sentence.score(0, words.get(path[1])) + 1) return false;
            }
            if (n >= 5 && path.length == 3 && left > 1 && right > 1
                    && words.get(path[1]).equals("的") && cost < 4
                    && general.transition(words.get(path[0]), words.get(path[2]), unigram(words.get(path[2]))) > 0
                    || n >= 5 && path.length == 2 && Math.max(left, right) >= 4 && Math.min(left, right) == 1
                    && cost < 4
                    && first.references == 0 && !first.supported && !first.known) return false;
        }
        if (t9 && field && head.consumed == n && head.text.length() == n) {
            // A technical passage is weak evidence for an everyday
            // homophone. Retain an already aligned phrase on a short code
            // unless the competing term has multiple specialist references.
            if (n <= 4 && ExactWords.sharesOpening(context, head.text)) return false;
            if (n <= 4 && !colloquial(head.text) && !(first.supported && first.references >= 2
                    && first.familiar < 2)) return false;
            for (ExactWords.Hit rival : hits) {
                if (rival.text.equals(head.text) && (rival.references >= 2
                        || rival.known && rival.supported && rival.topic)) return false;
            }
        }
        if (field && !head.corrected && cost > (n == 3 ? 4.4 : 3.8)) {
            for (ExactWords.Hit rival : hits)
                if (rival.text.equals(head.text) && rival.weight >= 48 && rival.familiar > 0) return false;
            return true;
        }
        if (compound(head.text)) return false;
        ExactWords.Mode mode;
        if (t9) mode = head.text.length() < n ? ExactWords.Mode.DIGITS_SHORT_HEAD : ExactWords.Mode.DIGITS;
        else if (mixed) mode = head.text.length() == n && head.omitted == n
                ? ExactWords.Mode.MIXED_INITIAL_HEAD : ExactWords.Mode.MIXED;
        else mode = head.chatRank ? ExactWords.Mode.RANKED_REPLY : ExactWords.Mode.LETTERS;
        switch (exactWords.initialOrder(hits, head.text, n, mode, cost, head.corrected, onPage)) {
            case LEAD:
                return true;
            case CHECK_DIGITS:
                return context.isEmpty() && head.consumed == n && head.extra == null && head.exactTail == null
                        && offerNext && offerStarters && nineOrder != null && nineOrder.hasUsage()
                        && nineOrder.support(head.text) <= 0 && (phrases == null || !phrases.spoken(head.text))
                        && !nineOrder.familiarSpan(head.text) && !listedTerm(hits, head.text);
            case CHECK_MIXED:
                // Preserve an attested expansion even if it missed this shortlist.
                if (first.text.length() < 4 || first.omitted < 2
                        || first.omitted == 2 && (first.references < 2 || first.initialScore() < 50
                                || head.text.regionMatches(0, first.text, 0, 2))
                        || listedTerm(hits, head.text) || confirmedExpansion(head)) return false;
                boolean reliable = first.topic || first.references > 0;
                return !(head.consumed == n && head.text.length() == first.text.length()
                        && (head.chatRank || head.generatedReply) && cost < (reliable ? 3.8 : 4.1));
            default:
                return false;
        }
    }

    // An existing reading may repeat the previous topic, or attach a
    // particle to an intact word. For short utterances, require the two
    // leading paths to agree on the subject or the measured quantity.
    private boolean shortUtterance(List<Candidate> row, String rival, double cost) {
        String text = row.get(0).text;
        int n = text.length();
        if (!context.isEmpty()) {
            if (text.regionMatches(n - 2, rival, rival.length() - 2, 2)) return false;
            for (int i = context.length() - 2, stop = Math.max(0, context.length() - 32); i >= stop; --i)
                if (context.regionMatches(i, text, n - 2, 2)) return true;
            return false;
        }
        Candidate other = row.size() < 2 ? null : row.get(1);
        String alternative = n == 4 && other != null && other.consumed == n && other.omitted == n
                && other.text.length() == n && !other.corrected && !other.completion ? other.text : null;
        switch (exactWords.shortReply(text, alternative)) {
            case QUANTITY:
                return true;
            case CHECK_STEM:
                return cost <= 4 && compound(text.substring(0, n - 1));
            case CHECK_MODIFIER:
                return compound(text.substring(0, 2)) && phrases != null && phrases.contains(text.substring(2));
            default:
                return false;
        }
    }

    // Lower scores are cheaper to move to page two. A synthetic path
    // through one infrequent entry can otherwise outrank an independently
    // attested reply solely because it has fewer word boundaries.
    private int initialPageCost(List<Candidate> row, int i, int n) {
        Candidate c = row.get(i);
        boolean aligned = c.text.length() == n && c.omitted == n;
        double usage = aligned && c.chatRank && nineOrder != null ? nineOrder.support(c.text) : 0;
        if (n == 3 && aligned && c.chatRank && c.entries.length == 1 && c.exactTail == null
                && context.isEmpty() && nineOrder != null && frequency(c.text) < 128
                && usage < 3 && (phrases == null || !phrases.spoken(c.text))) return 3;
        if (anchoredInitial(c, n) || compound(c.text) || c.exactTail == ExactTail.INITIALS) return 6;
        if (usage >= (n == 3 ? 3 : 2) || n == 3 && aligned && (!c.chatRank || !context.isEmpty())
                && phrases != null && phrases.spoken(c.text)) return 5;
        for (int j = 0; j < i && c.text.length() >= 3; j++) {
            Candidate prev = row.get(j);
            if (prev.consumed == n && prev.text.length() >= 3 && prev.text.regionMatches(0, c.text, 0, 2)) return 2;
        }
        return sentence != null && sentence.score(0, c.text) < -5.2 * c.text.length() ? 3 : 4;
    }

    private boolean favorSpokenInitial(Candidate reply, ExactWords.Hit term) {
        if (context.isEmpty() || sentence == null || !reply.chatRank
                || reply.omitted != 3 || reply.text.length() != 3
                || phrases == null || phrases.spoken(term.text)) return false;
        int history = sentence.advance(0, context);
        double gap = sentence.score(history, reply.text) - sentence.score(history, term.text);
        return gap >= 3 && gap >= sentence.score(0, reply.text) - sentence.score(0, term.text) + 1.5;
    }

    private static boolean anchoredInitial(Candidate c, int n) {
        return n >= 4 && c.consumed == n && c.omitted == n && c.text.length() == n && !c.corrected
                && !c.completion && (c.generatedReply || c.extra != null);
    }

    // Mixed lookup has a stricter shortlist than literal lookup. A
    // generated reading may still be a complete, independently attested
    // term even if it did not enter the mixed shortlist.
    private boolean confirmedExpansion(Candidate c) {
        if (c.extra != null) return true;
        if (!c.generatedReply || c.corrected || c.completion) return false;
        if (fields != null && fields.contains(c.text) || phrases != null && phrases.contains(c.text)) return true;
        String full = pinyinOf(c);
        return listedTerm(exactWords.lookup(full, false), c.text);
    }

    private static boolean listedTerm(List<ExactWords.Hit> hits, String text) {
        for (ExactWords.Hit h : hits) if (h.text.equals(text)) return true;
        return false;
    }

    // When every available slot is occupied, prefer an expansion
    // repeating an earlier opening or a weak multi-word assembly.
    private int redundantMixedReading(List<Candidate> row, List<ExactWords.Hit> hits, int n,
                                      int slot, boolean protectPair) {
        for (int i = 8; i >= Math.max(slot, 4); i--) {
            Candidate c = row.get(i);
            if (c.consumed != n || c.completion || c.isSymbol() || c.classic || c.exactTail != null
                    || c.extra != null && !c.generatedReply || protectChoice(c)
                    || protectPair && !c.chatRank && c.entries.length <= 2 && c.omitted > 0
                    || listedTerm(hits, c.text)) continue;
            for (int j = 0; j < i; j++) {
                Candidate p = row.get(j);
                if (p.consumed == n && p.text.regionMatches(0, c.text, 0, 2)) return i;
            }
            if (!c.corrected && (c.generatedReply && c.omitted == n && c.text.length() == n
                    || i >= 6 && c.entries.length > 1 && c.extra == null)) return i;
        }
        return -1;
    }

    // A final consonant can start a second syllable which the ordinary
    // beam missed. Keep real words, corrections, learned choices and
    // single-character cuts. Fill only positions held by weak assemblies.
    private void offerMixedPairs(List<Candidate> row, String in, Origin origin) {
        int n = in.length();
        if (n < 3 || n > 7 || row.size() <= 9 || exactWords == null || !smartInput() || !preferChat
                || !context.isEmpty() || !pending.isEmpty() || !completeSyllable(in.substring(0, n - 1))
                || fullParse(in, false, false)) return;
        List<ExactWords.Hit> hits = exactWords.initials(in, false, n - 1);
        int slot = 5, late = 18;
        int limit = Math.min(OFFERED_DEPTH, row.size());
        for (ExactWords.Hit hit : hits) {
            if (hit.initialScore() < 27) break;
            int old = movableDigitTerm(row, hit.text, n);
            if (old < slot) continue;
            if (hit.initialScore() < 44 || !hit.known && !hit.supported) slot = Math.max(9, slot);
            while (slot < limit) {
                Candidate c = row.get(slot);
                if (c.text.length() == 2 && c.consumed == n && c.entries.length > 1
                        && c.exactTail == null && c.extra == null && !c.chatRank && !c.isSymbol()
                        && !c.completion && !c.corrected && !attested(c, in) && !listedTerm(hits, c.text)) break;
                slot++;
            }
            // A dense page of genuine homophones has no weak candidates.
            // Add missing readings after page two instead of displacing one.
            boolean append = slot == limit;
            if (append && (old != row.size() || old < late || late >= 22 || hit.initialScore() < 45))
                continue;
            if (old == row.size()) {
                if (old >= maxCandidates + MAX_EXACT_TAIL) break;
                Candidate term = digitTerm(hit, n, in, origin);
                if (term == null) continue;
                term.omitted = 1;
                if (append) {
                    row.add(late++, term);
                    continue;
                }
                old = Math.min(old, OFFERED_DEPTH);
                row.add(old, term);
            }
            if (old > slot) Collections.swap(row, old, slot++);
        }
    }

    private void offerInitialTerms(List<Candidate> row, String in, Origin origin, boolean spelled) {
        int n = in.length();
        if (exactWords == null || n < 3 || n > (t9 ? 8 : 24) || !enhanceIncomplete || row.isEmpty()
                || t9 && n <= 4 && !exactWords.fieldContext(context)
                || !preferChat || privacy || !context.isEmpty() && (!offerNext || sensitiveContext(context)) || !pending.isEmpty() || repetition(in)) return;
        int cut = 1;
        boolean varied = false, correctedPair = false;
        if (!t9 && !isVowelless(in)) {
            if (spelled || in.indexOf('\'') >= 0 || fullParse(in, true, false)) return;
            for (cut = Math.min(6, n); cut > 1; cut--)
                if (completeSyllable(in.substring(0, cut))) break;
            varied = cut < 2 || n - cut < 2 || !isVowelless(in.substring(cut));
            if (!varied && n - cut == 2 && in.endsWith("h") && "zcs".indexOf(in.charAt(cut)) >= 0) return;
            for (int i = 0; i < Math.min(9, row.size()); i++) {
                Candidate c = row.get(i);
                // A correction near the bottom of the page is not proof
                // that these keys already spell a two-syllable word.
                if (c.consumed == n && c.text.length() == 2 && c.entries.length == 1) {
                    if (n == 3 || !c.corrected) return;
                    correctedPair = true;
                }
            }
        }
        boolean shortDigits = t9 && n <= 4;
        List<ExactWords.Hit> hits = shortDigits ? exactWords.fieldInitials(in)
                : varied ? exactWords.mixed(in, sylId) : exactWords.initials(in, t9, cut);
        boolean mixed = varied || cut > 1;
        // An n or g may start the next syllable. Try the shorter
        // spelling only after an empty lookup on the longest syllable.
        if (mixed && !varied && hits.isEmpty() && cut >= 3
                && (in.charAt(cut - 1) == 'n' || in.charAt(cut - 1) == 'g')
                && completeSyllable(in.substring(0, cut - 1))) {
            hits = exactWords.initials(in, false, cut - 1);
        }
        List<ExactWords.Hit> vowels = mixed ? exactWords.vowelInitials(in) : Collections.emptyList();
        boolean vowelOnly = hits.isEmpty() && !vowels.isEmpty();
        if (vowelOnly) {
            hits = vowels;
            varied = mixed = false;
        }
        if (hits.isEmpty()) return;
        boolean field = !mixed && exactWords.contextualize(hits, context, true, shortDigits);
        // A strong tie can supply alternatives, but never a new lead.
        if (shortDigits && !field && hits.get(0).contextFit < 84) return;
        ExactWords.Hit first = hits.get(0);
        Candidate head = row.get(0);
        boolean onPage = false;
        for (int i = 0; i < Math.min(9, row.size()); i++)
            if (row.get(i).consumed == n && row.get(i).text.equals(first.text)) onPage = true;
        boolean conversational = n == 4 && !t9 && !mixed && ExactWords.conversational(head.text);
        double headScore = sentence == null || head.text.isEmpty() || head.isSymbol()
                ? Double.NEGATIVE_INFINITY : sentence.score(0, head.text);
        boolean lead = preferInitialTerm(head, hits, n, mixed, onPage, field, vowelOnly, headScore);
        // In a close conflict keep both options together, ahead of less
        // well supported expansions. Don't promote the term again below.
        boolean keepReply = lead && !t9 && !field && n >= 4 && head.consumed == n && !head.corrected
                && head.omitted == n && head.text.length() == n && headScore >= -4.8 * n
                && shortUtterance(row, first.text, -headScore / n);
        if (keepReply) lead = false;
        if (lead && correctedPair) {
            // Keep a one-edit repair or an existing fluent expansion ahead
            // of a weak alternative, without suppressing other readings.
            if (head.corrected) {
                if (oneEdit(in, pinyinOf(head).replace("'", ""))) lead = false;
            } else if (mixed && head.consumed == n && head.text.length() == first.text.length()) {
                boolean sameOpening = head.text.charAt(0) == first.text.charAt(0);
                if (sameOpening && (first.references == 0 || !first.topic && !first.supported)
                        || first.weight < 24 && first.references < 2 && !first.topic && !first.known) lead = false;
            }
        }
        // A three-letter reading is still ambiguous. Preserve a fluent
        // short reply or a competing name with the same opening.
        if (vowelOnly && lead && (n == 3
                || head.text.regionMatches(0, first.text, 0, 2)
                || n == 4 && head.text.length() == n && (first.text.regionMatches(n - 1, head.text, n - 1, 1)
                        || headScore >= -3.4 * n))) lead = false;
        // A mixed spelling often admits several equally exact expansions.
        // Preserve an attested original word, or two independently frequent
        // words, unless the specialist reading has stronger support.
        if (lead && varied && head.consumed == n) {
            if (confirmedExpansion(head)) lead = false;
            if (first.references < 2 && first.familiar < 2) {
                boolean fluentPair = head.entries.length == 2
                        && head.entries[0] >= 0 && head.entries[0] < baseEntries
                        && head.entries[1] >= 0 && head.entries[1] < baseEntries
                        && words.get(head.entries[0]).length() > 1 && words.get(head.entries[1]).length() > 1
                        && freq[head.entries[0]] >= 1024 && freq[head.entries[1]] >= 1024;
                if (!first.known && (first.initialScore() < 30 || fluentPair)
                        || fluentPair && (head.generatedReply || head.chatRank && !first.supported
                        && first.familiar == 0 && first.references == 0
                        && headScore >= -4.25 * head.text.length()))
                    lead = false;
            }
            for (ExactWords.Hit rival : hits) {
                if (rival.text.equals(head.text) && rival.known && rival.familiar >= first.familiar
                        && rival.weight >= first.weight) lead = false;
            }
        }
        // Decide the mixed reading first. Its margin must not depend on
        // adding a second way to consume the same keystrokes.
        if (mixed && n >= 5 && !vowels.isEmpty()) {
            ExactWords.Hit alt = vowels.get(0);
            if (alt.topic || alt.supported || alt.references > 0) hits.add(1, alt);
        }
        boolean compact = !t9 && !mixed && n <= 4;
        boolean technical = compact && n == 4 && first.references > 0 && first.traffic < 2;
        // A common chat code can still stand for an attested term.
        // Reserve one competing interpretation, keeping the lead fixed.
        if (compact && hits.size() > 2) {
            int topical = 0;
            for (int i = 1; i < hits.size(); i++)
                if (hits.get(i).termScore() > hits.get(topical).termScore()) topical = i;
            if (topical > 1 && hits.get(topical).references > 0) hits.add(1, hits.remove(topical));
            int common = 0;
            for (int i = 1; i < hits.size(); i++)
                if (hits.get(i).baseScore() > hits.get(common).baseScore()) common = i;
            if (common > 1 && hits.get(common).supported) hits.add(1, hits.remove(common));
        }
        int added = 0;
        int place = t9 ? (field ? 3 : shortDigits ? 4 : n >= 6 && first.topic ? 5 : 7) : n == 3 ? 4 : 3;
        for (ExactWords.Hit hit : hits) {
            // Space out contextual readings on the first two pages.
            if (shortDigits && added >= 6) break;
            if (WordPack.suppressedWords.contains(hit.text)) continue;
            if (compact && place < 5 && row.size() >= 5) {
                Candidate fifth = row.get(4);
                if (anchoredInitial(fifth, n) || n == 3 && context.isEmpty() && fifth.chatRank
                        && fifth.consumed == n && frequency(fifth.text) >= 512
                        && phrases != null && phrases.spoken(fifth.text)) place = 5;
            }
            int target = place;
            if (hit == first && (lead || keepReply)) target = lead ? 0 : 1;
            int slot = reservePersonal(row, target, hit.text);
            if (mixed && hit.omitted == n && slot > 6) slot = reservePersonal(row, 6, hit.text);
            int old = 0;
            while (old < row.size() && !hit.text.equals(row.get(old).text)) old++;
            Candidate item;
            boolean fresh = old == row.size();
            if (!fresh) {
                item = row.get(old);
                if (old <= slot || item.consumed != n || item.completion || item.corrected || item.classic
                        || item.isSymbol() || protectChoice(item)) continue;
                row.remove(old);
            } else {
                int id = exactEntry(hit);
                if (id >= 0 && hidden(id)) continue;
                item = new Candidate(hit.text, hit.text, n, 0, id >= 0 ? new int[]{id} : new int[0], 0, false);
                if (id < 0) item.extra = hit.reading;
                item.omitted = hit.omitted;
                item.exactTail = ExactTail.INITIALS;
                item.origin = origin;
                item.phraseInput = in;
            }
            // Preserve the character and word cuts that were already
            // visible on page one, as well as symbols and personal entries.
            int move = -1;
            if (mixed && !correctedPair && slot >= 9 && hit.omitted < n && added < 2
                    && (first.text.length() >= 4 || !varied && hit.text.length() == 3)
                    && hits.size() > 1 && hit == hits.get(1)
                    && (hit.references > 0 || hit.supported || hit.topic || hit.known || hit.weight >= 22)
                    && hit.initialScore() >= first.initialScore() - 36)
                slot = reservePersonal(row, 6, hit.text);
            // Do not demote an existing exact alternative to make
            // space for a less well attested variant of the winner.
            if (mixed && lead && hit != first && first.text.length() >= 4 && hit.omitted < n && slot < 5
                    && old >= 9 && row.size() >= 9 && hit.references == 0 && !hit.known
                    && listedTerm(hits, row.get(4).text))
                slot = reservePersonal(row, 5, hit.text);
            if (slot < 9 && old >= 9 && row.size() >= 9) {
                int penalty = Integer.MAX_VALUE;
                for (int i = 8; i >= Math.max(compact || shortDigits || varied ? 4 : 5, slot); i--) {
                    Candidate alt = row.get(i);
                    // A confirmed technical reading can take the position
                    // of a second speculative verse. Keep the first poem
                    // and any continuation the user is entering in pieces.
                    if (shortDigits && added == 0 && penalty > 1 && alt.classic && alt.completion
                            && !alt.continued && !alt.isSymbol() && !protectChoice(alt)) {
                        for (int j = 0; j < i; j++) {
                            Candidate prior = row.get(j);
                            if (prior.classic && prior.completion) {
                                move = i;
                                penalty = 1;
                                break;
                            }
                        }
                    }
                    if (alt.isSymbol() || alt.classic || alt.completion || alt.extra != null
                            || alt.corrected || protectChoice(alt)) continue;
                    boolean eligible = alt.consumed == n;
                    // Preserve aligned mixed readings. A vowel used
                    // as an initial still gets its separate interpretation.
                    // Keep the field decoder's own reading when adding a
                    // less familiar expansion of the same initials.
                    if (eligible && !t9 && !mixed && hit.familiar < 2 && alt.text.length() == n
                            && fields != null && fields.domainTerm(alt.text)) continue;
                    if (eligible && mixed && added > 0 && first.text.length() >= 4 && hit.omitted < n
                            && (alt.entries.length == 1 || alt.exactTail != null
                            || alt.omitted > 0 && (alt.text.length() == hit.text.length()
                                    || lead && !alt.chatRank && alt.entries.length <= 2)
                            || listedTerm(hits, alt.text))) continue;
                    if (eligible && correctedPair && mixed && (alt.entries.length == 1 || alt.exactTail != null
                            || fields != null && fields.contains(alt.text)
                            || !alt.chatRank && alt.omitted > 0 && alt.text.length() == item.text.length())) continue;
                    if (shortDigits && eligible && (alt.exactTail != null || alt.text.length() != n && attested(alt, in))) continue;
                    for (int j = 0; !eligible && j < i; j++) {
                        Candidate prev = row.get(j);
                        if (prev.consumed < n && !prev.completion && !prev.isSymbol()
                                && (prev.text.length() == 1) == (alt.text.length() == 1)) {
                            eligible = true;
                        }
                    }
                    int cost = (alt.consumed == n ? 2 : 0) + (alt.text.length() == item.text.length() ? 1 : 0);
                    if (eligible && varied && alt.consumed == n) {
                        if (alt.entries.length == 1 || alt.exactTail != null) continue;
                        if (i == 4 && sentence != null && alt.entries.length >= 3
                                && sentence.score(0, alt.text) >= -4.5 * alt.text.length()) continue;
                        for (ExactWords.Hit match : hits) if (match.text.equals(alt.text)) cost = 7;
                        // Preserve the only reading of a different opening before
                        // keeping two sentences with the same first two characters.
                        if (cost < 7 && alt.entries.length <= 2) cost = 5;
                        if (cost < 7 && alt.chatRank && alt.text.length() >= 3 && alt.omitted > 0)
                            cost = 6;
                        for (int j = 0; cost < 7 && j < i; j++) {
                            Candidate earlier = row.get(j);
                            if (earlier.consumed == n && earlier.text.regionMatches(0, alt.text, 0, 2)) {
                                cost = 2;
                                break;
                            }
                        }
                    }
                    if (eligible && shortDigits && alt.consumed == n && alt.text.length() == n) {
                        if (ExactWords.sharesOpening(context, alt.text)) continue;
                        cost = colloquial(alt.text) ? 1 : compound(alt.text) || frequency(alt.text) > 0 ? 6 : 4;
                        if (added == 0 && (row.get(8).continued
                                || n == 3 && !row.get(8).chatRank && row.get(8).text.length() == n)) {
                            if (alt.continued) cost = 8;
                            else if (!alt.generatedReply && !alt.chatRank && cost == 6) cost = 7;
                        }
                    }
                    if (eligible && compact && alt.consumed == n) cost = initialPageCost(row, i, n);
                    if (eligible && cost < penalty) {
                        penalty = cost;
                        move = i;
                    }
                }
                boolean strong = hit.references != 0 || hit.supported && hit.familiar > 0
                        || n == 4 && !conversational && (hit.topic || hit.supported);
                if (compact && slot > 0 && (penalty >= 6 || penalty >= 4
                        && (added > 0 && !strong || n == 3 && !hit.topic && hit.familiar == 0 && !strong)))
                    move = -1;
                // A three-letter code has many expansions. Do not move a
                // well-supported reply off the page if the preceding text
                // strongly favors it over an unrelated specialist expansion.
                if (compact && n == 3 && !field && slot > 0 && move >= 0 && penalty == 5
                        && favorSpokenInitial(row.get(move), hit)) move = -1;
                if (shortDigits && penalty >= 6 && added > 0
                        && !(penalty == 6 && added == 1 && hit.contextFit >= 112 && hit.references > 0)) move = -1;
                if (varied && (penalty >= 7 || penalty >= 6 && !hit.supported && hit.references == 0
                        && (lead && hit != first || hit.initialScore() < 30))) move = -1;
                if (mixed && move < 0 && slot > 0 && !correctedPair && hit.omitted < n
                        && (first.text.length() >= 4 || !varied && first.references > 0)
                        && (hit == first || added < 2)
                        && (hit.topic || hit.supported || hit.references > 0 || hit.weight >= 22)) {
                    move = redundantMixedReading(row, hits, n, slot, lead && added > 0);
                }
                if (mixed && move < 0 && slot > 0 && hit == first && hit.omitted < n
                        && (hit.topic || hit.supported || hit.known || hit.references > 0 || hit.weight >= 20))
                    move = mixedFallback(row, hits, slot, n);
                if (move < 0 && (slot > 0 || shortDigits)) slot = 9;
            }
            if (shortDigits) {
                added++;
                // Preserve access to the one-key and word cuts on later
                // pages. Defer one weak assembly per new interpretation.
                if (fresh && row.size() >= OFFERED_DEPTH) {
                    for (int i = OFFERED_DEPTH - 1; i >= 18; i--) {
                        Candidate c = row.get(i);
                        if (c.consumed == n && c.text.length() > 1 && c.text.length() < n
                                && c.extra == null && c.exactTail == null && !c.corrected && !c.isSymbol()
                                && !c.completion && !attested(c, in)) {
                            row.add(row.remove(i));
                            break;
                        }
                    }
                }
            }
            row.add(Math.min(slot, row.size()), item);
            if (move >= 0 && move < 8) row.add(9, row.remove(move + 1));
            if (correctedPair && mixed && slot < 18 && old >= 18 && row.size() > 18)
                retainMixedWord(row, item, in);
            // An added whole term must not push the last one-key cut
            // off the first two pages. Move a weak assembly down instead.
            if (t9 && slot < 18 && old >= 18 && row.size() > 18 && row.get(18).consumed == 1) {
                for (int i = 17; i >= 9; i--) {
                    Candidate c = row.get(i);
                    if (c.consumed == n && c.text.length() > 1 && c.text.length() < n
                            && c.extra == null && c.exactTail == null && !c.corrected && !c.isSymbol()
                            && !c.completion && !attested(c, in)) {
                        row.add(18, row.remove(i));
                        break;
                    }
                }
            }
            if (slot != 0) place = slot + (compact && (slot == 4 || slot == 5 && anchoredInitial(row.get(4), n))
                    ? 1 : !shortDigits && (t9 || slot >= 7) ? 3 : 2);
            if (!t9 && move >= 0) {
                added++;
                // If an expansion won the first slot, the next attested
                // reading can still take a duplicate further down the page.
                if (compact && added >= (technical ? 3 : 2) || mixed && !(varied && slot == 0
                        && first.supported && first.references > 0)) place = Math.max(9, place);
            }
        }
        if (compact && row.size() > 9 && (!context.isEmpty() || n >= 3 && pending.isEmpty()))
            preferFieldAlternative(row, hits, in);
        if (mixed && !lead && !keepReply && context.isEmpty() && head == row.get(0))
            preferMixedReading(row, hits, head, in, varied);
    }

    // One verified mixed reading can take the place of a redundant repair
    // or a speculative assembly. Leave word cuts and field terms alone.
    private int mixedFallback(List<Candidate> row, List<ExactWords.Hit> hits, int slot, int n) {
        int repairs = 0;
        for (int i = 0; i < 9; i++)
            if (row.get(i).consumed == n && row.get(i).corrected) repairs++;
        for (int i = 8; i >= Math.max(4, slot); i--) {
            Candidate c = row.get(i);
            if (c.consumed != n || c.completion || c.classic || c.isSymbol() || c.continued
                    || c.exactTail != null || c.extra != null || protectChoice(c)
                    || listedTerm(hits, c.text) || fields != null && fields.contains(c.text)) continue;
            if (c.corrected) {
                if (repairs >= 3 && i >= 5) return i;
            } else if (c.omitted != 0 && c.entries.length >= 2 && !compound(c.text)
                    && (c.text.length() != hits.get(0).text.length() || !c.chatRank)) return i;
        }
        return -1;
    }

    // Finalize page membership before choosing between a typed expansion
    // and a speculative correction. A real one-key typo still takes priority.
    private void preferMixedReading(List<Candidate> row, List<ExactWords.Hit> hits, Candidate head,
                                    String in, boolean varied) {
        ExactWords.Hit best = hits.get(0);
        int n = in.length(), size = best.text.length(), score = best.initialScore();
        int margin = hits.size() < 2 ? 256 : score - hits.get(1).initialScore();
        if (size < 3 || best.omitted < 2 || best.omitted >= n || head.isSymbol() || head.classic
                || head.continued || head.completion || head.text.isEmpty() || head.text.equals(best.text)
                || protectChoice(head)) return;
        boolean established = score >= 24 && margin >= (size > 3 ? 4 : 8)
                && (best.topic || best.known || best.supported || best.references > 0 || best.weight >= 24);
        if (head.corrected) {
            if (!established) return;
            String full = pinyinOf(head).replace("'", "");
            // A correction at the first letter also counts here. Prefix
            // selection requires a literal opening and uses oneEdit alone.
            if (n == full.length() && in.regionMatches(1, full, 1, n - 1) || oneEdit(in, full)) return;
        } else {
            boolean split = size >= 4 && head.text.length() > size;
            boolean technical = best.traffic <= 1 && best.references > 0 && best.nominal && score >= 55
                    || best.topic && score >= 58;
            // A single interior vowel can be the initial of the next
            // character. Retain an already fluent full-length reading.
            boolean prefer = established && margin >= 10 && (split || technical)
                    && !head.text.regionMatches(0, best.text, 0, 2)
                    && !(varied && size + 1 == n && head.chatRank && head.omitted == n
                    && sentence != null && sentence.score(0, head.text) >= -3.5 * n);
            // A fully spelled first syllable is stronger evidence than an
            // unrelated sentence using each of its letters as an initial.
            // Compare only after the shortlist has kept the other readings.
            if (!prefer && !varied && best.omitted == size - 1 && head.consumed == n
                    && head.extra == null && head.exactTail == null && sentence != null) {
                boolean fragmented = head.text.length() == n && size >= 4 && best.weight >= 16;
                boolean backed = size >= 4 ? margin >= 4 && best.weight >= 16 && score >= 28
                        : n >= 5 && margin >= 6 && score >= 72;
                prefer = (fragmented || backed && !colloquial(head.text)) && frequency(head.text) == 0
                        && sentence.score(0, head.text) < -(fragmented ? 3.25 : 3.5) * head.text.length()
                        && (nineOrder == null || nineOrder.support(head.text) == 0)
                        && (phrases == null || !phrases.spoken(head.text));
            }
            if (!prefer || listedTerm(hits, head.text) || compound(head.text) || confirmedExpansion(head)) return;
        }
        for (int i = 1; i < Math.min(row.size(), 9); i++) {
            Candidate c = row.get(i);
            if (c.classic || protectChoice(c)) return;
            if (c.text.equals(best.text) && c.consumed == n && !c.corrected && !c.completion
                    && !c.isSymbol() && !c.continued) {
                row.add(0, row.remove(i));
                return;
            }
        }
    }

    // One more field reading can share the page with a short sentence.
    // Require independent evidence when there is no preceding text. On
    // the number pad use full spellings and keep the assembled replies.
    private void preferFieldAlternative(List<Candidate> row, List<ExactWords.Hit> hits, String code) {
        int best = 0, from = -1, n = code.length(), omitted = t9 ? 0 : n;
        boolean cold = context.isEmpty();
        if (cold && row.get(0).classic) return;
        for (ExactWords.Hit hit : hits) {
            if (hit.omitted != omitted) continue;
            int priority;
            if (t9) {
                if (hit.joined || hit.text.length() < 2 || hit.weight < 32 || hit.references == 0) continue;
                priority = hit.weight + 8 * hit.references + (hit.supported ? 6 : 0);
            } else if (cold) {
                priority = hit.termScore();
                if (priority < 40 || hit.references == 0 && !hit.topic) continue;
            } else {
                priority = hit.contextFit;
            }
            if (priority <= best) continue;
            for (int i = 9; i < Math.min(18, row.size()); i++) {
                Candidate c = row.get(i);
                if (hit.text.equals(c.text) && c.consumed == n && c.omitted == omitted
                        && !c.completion && !c.corrected && !c.classic && !c.isSymbol()
                        && !c.continued && !protectChoice(c)) {
                    best = priority;
                    from = i;
                    break;
                }
            }
        }
        if (from < 0) return;
        for (int i = 8; i >= (cold ? 5 : 4); i--) {
            Candidate c = row.get(i);
            if (c.consumed != n || c.generatedReply || c.completion || c.corrected || c.classic || c.isSymbol()
                    || c.extra != null || c.exactTail != null || c.continued) continue;
            if (t9) {
                if (c.text.length() != 2 || c.entries.length < 2 || c.omitted < 0) continue;
            } else {
                if (c.text.length() != n || c.omitted != n || c.entries.length == 1 || compound(c.text)) continue;
                if (cold && (colloquial(c.text) || phrases != null && phrases.contains(c.text)
                        || fields != null && fields.contains(c.text)
                        || sentence == null || sentence.score(0, c.text) >= -4.25 * n)) continue;
            }
            if (listedTerm(hits, c.text) || attested(c, code)
                    || nineOrder != null && nineOrder.support(c.text) > 0) continue;
            Collections.swap(row, i, from);
            return;
        }
    }

    // In a crowded mixed list keep an aligned dictionary word at the
    // second page boundary. Defer another correction, a duplicate cut or
    // a weak assembly. Never take away the only cut at a given position.
    private void retainMixedWord(List<Candidate> row, Candidate added, String input) {
        Candidate last = row.get(18);
        int n = input.length();
        if (last.consumed != n || last.entries.length != 1 || last.omitted <= 0
                || last.corrected || last.completion) return;
        for (int i = 17; i >= 9; i--) {
            Candidate c = row.get(i);
            if (c == added || c.consumed <= 1 || c.isSymbol() || c.completion || c.classic
                    || c.extra != null || protectChoice(c)) continue;
            if (c.consumed < n) {
                boolean duplicate = false;
                for (int j = 0; j < i; j++) {
                    Candidate prev = row.get(j);
                    if (prev.consumed == c.consumed && !prev.completion && !prev.isSymbol()) {
                        duplicate = true;
                        break;
                    }
                }
                if (!duplicate) continue;
            } else if (!c.corrected && (c.entries.length == 1 || attested(c, input))) continue;
            row.add(18, row.remove(i));
            return;
        }
    }

    // A short input can be a complete specialist term and a misspelling
    // of a much more frequent word. Add the new reading in place of a weak
    // homophonic assembly, keeping existing correction and completion slots.
    private int homophoneSlot(List<Candidate> row, int n, int target) {
        if (t9 || target >= 9 || row.size() < 9) return -1;
        Candidate last = row.get(8);
        if (!last.corrected && last.omitted != -1 && !last.finalInitial
                && !(last.completion && (!last.classic || frequency(last.text) >= 64))
                && !protectChoice(last)) return -1;
        if (last.entries.length == 1 && frequency(last.text) < 64 && !protectChoice(last)) return -1;
        for (int i = 7; i >= Math.max(target, 3); --i) {
            Candidate alt = row.get(i);
            if (alt.consumed == n && !alt.corrected && !alt.completion && alt.omitted == 0
                    && !alt.finalInitial && !alt.classic && !alt.isSymbol() && alt.extra == null
                    && alt.exactTail == null && !alt.chatRank && !protectChoice(alt)
                    && (alt.entries.length > 1 || frequency(alt.text) < 64)) return i;
        }
        // Do not exclude all direct readings from an ambiguous short code.
        // Preserve an established idiom when the page already includes
        // the higher-ranked exact match and no weak assembly can yield.
        if (last.completion && last.classic && target >= 5) return 9;
        return target < 5 || !last.corrected || last.text.length() < 3 ? -1 : 9;
    }

    // A syllable like jie is also ji'e. Keep its single characters
    // visible. A second tap-only completion can yield one place to a
    // well-supported whole word, but never trade a personal choice.
    private int spareCompletion(List<Candidate> row) {
        boolean seen = false;
        int last = -1;
        for (int i = 1; i < Math.min(8, row.size()); i++) {
            Candidate c = row.get(i);
            if (!c.completion || c.classic || protectChoice(c)) continue;
            if (seen && i >= 4) last = i;
            seen = true;
        }
        return last;
    }

    // Keep the first tap-only completion of a stem. An unlearned
    // extension of that same stem can yield to a complete reading.
    private boolean shareCompletion(List<Candidate> row, int old) {
        for (int i = 8; i < Math.min(18, old); i++) {
            Candidate c = row.get(i);
            if (!c.completion || c.classic || c.text.length() < 3 || protectChoice(c, true)) continue;
            for (int j = 1; j < i; j++) {
                Candidate before = row.get(j);
                if (before.completion && c.text.regionMatches(0, before.text, 0, 2)) {
                    Collections.swap(row, i, old);
                    return true;
                }
            }
        }
        return false;
    }

    // A likely chat phrase and a pair of loosely related nouns can
    // share exactly four syllables. Keep an unconfirmed join available
    // on the second page when it would interrupt a fluent reading.
    private boolean keepChatReading(List<Candidate> row, int n, ExactWords.Hit pair) {
        if (t9 || !context.isEmpty() || !pending.isEmpty() || sentence == null || pair.technical
                || pair.text.length() != 4 || row.size() < 9 || pair.supported && pair.weight >= 120)
            return false;
        String head = row.get(0).text;
        if (head.length() != 4 || row.get(0).consumed != n) return false;
        // Several independent readings can agree on the same
        // conversational opening even when the ending is uncertain.
        if (!pair.supported && "我你他她它咱您谁".indexOf(head.charAt(0)) >= 0
                && !head.regionMatches(0, pair.text, 0, 1)) {
            int agreed = 0;
            for (int i = 0; i < 5; i++) {
                Candidate c = row.get(i);
                if (c.consumed == n && c.text.length() == 4 && head.regionMatches(0, c.text, 0, 2)) agreed++;
            }
            if (agreed >= 3) return true;
        }
        boolean chat = colloquial(head) || "他她它".indexOf(head.charAt(0)) >= 0
                || head.indexOf('的') >= 0 || head.endsWith("也");
        if (!chat) {
            if (pair.supported || pair.weight >= 116) return false;
            // Repeated endings plus an existing reading of the first
            // word are stronger than a speculative change to the ending.
            boolean first = false, spoken = false;
            int same = 0;
            for (int i = 0; i < 9; i++) {
                Candidate c = row.get(i);
                if (c.consumed != n || c.text.length() != 4) continue;
                if (c.text.regionMatches(0, pair.text, 0, 2)) first = true;
                if (c.text.regionMatches(2, head, 2, 2)) same++;
                if (colloquial(c.text)) spoken = true;
            }
            if (!first || !spoken && (same < 3 || head.regionMatches(2, pair.text, 2, 2))) return false;
        }
        return sentence.score(0, head) >= (chat ? -23 : -26);
    }

    private Candidate rankExact(List<Candidate> row, String in, List<ExactWords.Hit> hits,
                                Candidate fallback, Origin origin) {
        if (hits.isEmpty()) return fallback;
        int n = in.length();
        boolean takeLead = preferExact(row, in, hits);
        ExactWords.Hit first = hits.get(0);
        // A low-frequency title match is not evidence against an
        // independently supported two-word reading with the same keys.
        if (hits.size() == 1 && !first.joined && first.topic && !first.known
                && first.weight <= 8 && first.text.length() >= 4) {
            for (ExactWords.Hit pair : compoundMatches(row, in, false)) {
                if (pair.topic && !pair.text.equals(first.text)) hits.add(pair);
            }
        }
        boolean single = n <= maxSylLen && context.isEmpty() && pending.isEmpty() && completeSyllable(in);
        int slot = n <= 4 || t9 && n < 7 ? 5 : 2;
        if (hits.get(0).joined) {
            // Two well-supported compounds can share the first page.
            // Chat completions and ambiguous everyday pairs keep priority.
            slot = 4;
            for (int i = 0; i < Math.min(6, row.size()); i++)
                if (row.get(i).completion) slot = 9;
        }
        int rank = 0;
        for (ExactWords.Hit hit : hits) {
            int target = rank == 0 && takeLead ? 0 : rank < 6 ? slot : Math.min(row.size(), 36 + 3 * (rank - 6));
            int spare = -1;
            if (single && target > 0) {
                // Exact weights use 8 * log2(1 + count). Reserve page
                // one for corroborated readings, page two for less
                // frequent splits if they leave common characters visible.
                if (target < 9 && hit.weight >= 48) spare = spareCompletion(row);
                // A rare alternate split (under 255 observations) must
                // not replace a common continuation of a typed syllable.
                // Keep the split on page two, e.g. 简单 and 吉安 for jian.
                if (!t9 && spare >= 0 && hit.weight < 64 && frequency(row.get(spare).text) >= 4096) {
                    spare = -1;
                    target = 9;
                } else if (spare < 0) {
                    target = Math.max(target, 9);
                    if (hit.weight < 40 || row.size() > 17 && row.get(17).text.length() == 1
                            && frequency(row.get(17).text) >= 64) target = Math.max(target, 18);
                }
            }
            if (target > 0 && target < 9 && hit.joined) {
                target = hit.topic && !keepChatReading(row, n, hit) ? Math.max(4, target) : 9;
            }
            rank++;
            if (WordPack.suppressedWords.contains(hit.text)) continue;
            int old = -1;
            for (int i = 0; i < row.size(); i++) {
                if (row.get(i).text.equals(hit.text)) { old = i; break; }
            }
            Candidate item = old == -1 ? null : row.get(old);
            if (item != null && (item.classic || item.isSymbol() || protectChoice(item)
                    || item.extra != null && item.exactTail == null)) continue;
            // A lower, unrelated quotation should not block a contextual
            // full reading. Keep existing personal picks and the leading verse.
            target = reservePersonal(row, target, hit.text, target == 0 && !context.isEmpty());
            // Keep an already visible unfinished final and its tap-only
            // completions ahead of extra homophones of the shorter spelling.
            if (target > 0) {
                for (int i = target; i < Math.min(5, row.size()); i++) {
                    Candidate early = row.get(i);
                    if (early.omitted == -1 || early.completion) target = i + 1;
                }
            }
            boolean present = item != null && item.consumed == n && !item.completion && !item.corrected
                    && item.omitted == 0;
            if (single && t9 && present && old >= 9 && target >= 9
                    && hit.weight >= 48 && hit.known && hit.supported && shareCompletion(row, old)) continue;
            if (present && old <= target) continue;
            // A weak two-word join already on screen does not need
            // a second boost over a natural 2+2 or 2+3 reading.
            if (present && old < 9 && target > 0 && !t9 && hit.joined && !hit.supported
                    && context.isEmpty() && pending.isEmpty() && hit.text.length() <= 5 && hit.weight < 100)
                continue;
            if (item != null && old == 0 && target != 0) continue;
            if (!present) {
                int id = exactEntry(hit);
                if (id >= 0 && hidden(id)) continue;
                double floor = row.isEmpty() ? 0 : row.get(row.size() - 1).score;
                item = new Candidate(hit.text, hit.text, n, floor - 1, id >= 0 ? new int[]{id} : new int[0], 0, false);
                if (id < 0) item.extra = hit.reading;
                item.exactTail = ExactTail.HOMOPHONE;
                item.phraseInput = in;
                item.origin = origin;
            }
            int drop = old < 0 || old >= 9 ? homophoneSlot(row, n, target) : -1;
            if (spare >= 0 && (old < 0 || old >= 9) && target < 9) {
                target = Math.min(spare, target);
                drop = spare;
            }
            if (drop == 9 && target != 0) target = 9;
            if (old >= 0) row.remove(old);
            int at = Math.min(row.size(), old < 0 ? target : Math.min(old, target));
            row.add(at, item);
            if (drop >= 0 && drop < 8) row.add(9, row.remove(drop + 1));
            if (at == 0) fallback = item;
            if (target > 0) {
                if (single) slot = Math.max(9, target + 3);
                else if (hit.joined) slot = target + 3;
                else slot += slot < 5 ? 2 : 3;
            }
        }
        if (!t9 && !single && hits.size() >= 2 && row.size() > 9 && n >= 4 && n <= 12
                && in.indexOf('\'') < 0
                && !privacy && preferChat && context.isEmpty() && pending.isEmpty()
                && !first.joined && first.text.equals(row.get(0).text))
            restoreSpelledReading(row, hits, n);
        return fallback;
    }

    // At the six-reading cutoff a single-source specialist term can push
    // another spelling back to page five. Within one frequency doubling,
    // trade only with a weak assembly, leaving cuts and the top five intact.
    private void shareHomophones(List<Candidate> row, List<ExactWords.Hit> hits, int n) {
        ExactWords.Hit a = hits.get(5), b = hits.get(6);
        if (a.text.length() != 2 || b.text.length() != 2 || a.joined || b.joined
                || !a.reading.equals(b.reading) || a.weight > b.weight + 8
                || !a.topic || a.known || a.supported || a.references != 0
                || b.topic && !b.known && !b.supported && b.references == 0) return;
        int old = 0;
        while (old < row.size() && !row.get(old).text.equals(b.text)) old++;
        if (old < 18 || old == row.size()) return;
        Candidate item = row.get(old);
        if (item.consumed != n || item.completion || item.omitted != 0 || item.corrected
                || item.isSymbol() || item.classic || item.continued || protectChoice(item)) return;
        // A new opening can use a repeated one. Keep every displaced
        // first-page choice on page two and leave each cut in its slot.
        int first = -1, spare = -1;
        boolean newStart = true, competing = false;
        for (int i = 0; i < 18; i++) {
            Candidate c = row.get(i);
            if (i < 9) {
                if (c.text.regionMatches(0, b.text, 0, 1)) newStart = false;
                if (c.text.equals(a.text)) competing = true;
            }
            if (i < 5 || c.text.length() != 2 || c.consumed != n || c.omitted != 0
                    || c.completion || c.corrected || c.classic || c.isSymbol() || c.continued
                    || c.prediction || protectChoice(c)) continue;
            boolean repeated = false;
            for (int k = 0; k < i; k++) {
                Candidate earlier = row.get(k);
                if (earlier.consumed == n && earlier.text.length() == 2
                        && earlier.text.charAt(0) == c.text.charAt(0)) {
                    repeated = true;
                    break;
                }
            }
            if (!repeated) continue;
            if (i < 9 && a.text.equals(c.text)) {
                if (first < 0) first = i;
                continue;
            }
            if (c.entries.length != 2 || c.extra != null || c.exactTail != null
                    || listedTerm(hits, c.text) || compound(c.text)
                    || phrases != null && phrases.contains(c.text)
                    || fields != null && fields.contains(c.text)) continue;
            if (i < 9) first = i;
            else spare = i;
        }
        if (spare < 0) return;
        Collections.swap(row, old, spare);
        if (competing && newStart && first >= 0) Collections.swap(row, first, spare);
    }

    // Keep a second written form on the first page if a tap-only completion
    // and four prefix cuts have pushed it out. Trade places with a weak
    // assembly, leaving all cuts, continuations and personal choices intact.
    private void shareWrittenForms(List<Candidate> row, List<ExactWords.Hit> hits, String in) {
        if (t9 || privacy || !preferChat || !context.isEmpty() || !pending.isEmpty()
                || row.size() <= 9 || hits.size() < 2) return;
        int n = in.length();
        if (hits.size() > 6 && n > 4 && in.indexOf('\'') < 0 && !completeSyllable(in))
            shareHomophones(row, hits, n);
        if (!row.get(4).completion) return;
        ExactWords.Hit first = hits.get(0), second = hits.get(1);
        Candidate alt = row.get(9), guess = row.get(3);
        if (first.joined || second.joined || first.text.length() < 4 || !first.text.equals(row.get(0).text)
                || !alt.text.equals(second.text) || !first.reading.equals(second.reading)
                || multipleChanges(first.text, second.text) || alt.consumed != n
                || alt.completion || alt.corrected || alt.omitted != 0 || alt.classic
                || alt.isSymbol() || alt.continued || alt.prediction || protectChoice(alt)
                || WordPack.suppressedWords.contains(alt.text)) return;
        if (guess.consumed == n && guess.entries.length > 1 && !guess.completion
                && !guess.corrected && !guess.continued && !guess.classic && !guess.isSymbol() && !guess.prediction
                && guess.extra == null && guess.exactTail == null && !protectChoice(guess)
                && guess.omitted == 0 && frequency(guess.text) == 0 && !compound(guess.text)
                && (phrases == null || !phrases.contains(guess.text)))
            Collections.swap(row, 3, 9);
    }

    // With unfinished finals ahead of them, several full readings may
    // have shared a target slot. Restore the better match if a weaker
    // one pushed it onto page two. Keep cuts and the first five intact.
    private void restoreSpelledReading(List<Candidate> row, List<ExactWords.Hit> hits, int n) {
        ExactWords.Hit second = hits.get(1);
        if (second.joined || second.text.length() != 2 || !second.supported || second.weight < 32
                || !second.reading.equals(hits.get(0).reading)
                || WordPack.suppressedWords.contains(second.text)) return;
        int end = Math.min(18, row.size()), old = 9;
        while (old < end && !row.get(old).text.equals(second.text)) old++;
        if (old == end) return;
        Candidate c = row.get(old);
        if (c.omitted != 0 || c.completion || c.corrected || c.isSymbol() || c.consumed != n
                || c.classic || c.continued || protectChoice(c)) return;
        int slot = -1, tails = 0, later = -1;
        for (int i = 1; i < 9; i++) {
            Candidate other = row.get(i);
            if (other.consumed != n || other.classic || other.completion || other.isSymbol()
                    || other.corrected || other.continued || protectChoice(other)) continue;
            if (other.omitted == -1 && other.extra == null && other.exactTail == null) {
                if (++tails >= 3 && i >= 5 && frequency(other.text) < 1024) later = i;
            }
            if (i < 5 || other.omitted != 0 || other.exactTail != ExactTail.HOMOPHONE) continue;
            for (int k = 2; k < Math.min(hits.size(), 6); k++) {
                ExactWords.Hit h = hits.get(k);
                if (h.text.equals(other.text) && h.weight + 6 <= second.weight) slot = i;
            }
        }
        // A frequent, independently supported word can also take
        // the place of a third or later unfinished final.
        if (slot < 0 && second.known && second.weight >= 56) slot = later;
        if (slot >= 0) Collections.swap(row, old, slot);
    }

    private Candidate appendExact(List<Candidate> result, Lattice graph) {
        String in = graph.input;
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
        int budget = MAX_EXACT_TAIL - Math.max(0, result.size() - maxCandidates);
        if (budget <= 0) return null;
        List<Edge> start = openingEdges(graph);
        for (Candidate c : exactCandidates(start, in.length())) {
            if (!seen.add(c.text)) continue;
            c.exactTail = ExactTail.HOMOPHONE;
            result.add(c);
            if (--budget == 0) return null;
        }
        appendRare(result, String.join(" ", syl), syl.size(), in.length(), seen, budget, false);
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

    // Only the public, enabled dictionary can vouch for a relationship.
    // Neither the editor text nor pairs derived from it enter a cache.
    private boolean compound(String word) {
        int id = mostFrequent(word);
        return id >= 0 && id < baseEntries && !hidden(id) && !rareHidden(id)
                && !WordPack.suppressedWords.contains(word);
    }

    private int related(String word, String left) {
        int best = 0, matches = 0;
        for (int end = left.length(); end >= 2; end--) {
            for (int len = 2; len <= 3 && len <= end && len + word.length() <= maxWordSyl; len++) {
                String part = left.substring(end - len, end);
                if (part.equals(word)) continue;
                boolean before = compound(part + word);
                if (!before && !compound(word + part)) continue;
                if (before && end == left.length()) return 6;
                best = Math.max(best, len + word.length() >= 5 ? 4 : 2);
                matches++;
            }
        }
        // A repeated noun (keyboard → keyboard layout) helps disambiguate
        // an abbreviation, but never beats an adjacent compound.
        if (word.length() >= 3 && left.contains(word.substring(0, 2))) best = Math.max(best, 3);
        return best + (matches > 1 ? 1 : 0);
    }

    private boolean matchesInitials(int id, String in) {
        short[] py = syls.get(id);
        if (py.length != in.length()) return false;
        for (int i = 0; i < py.length; i++)
            if ((t9 ? sylDigits : sylNames).get(py[i]).charAt(0) != in.charAt(i)) return false;
        return true;
    }

    private void preferCompound(List<Candidate> row, String in) {
        Candidate head = row.get(0);
        if (head.consumed != in.length() || head.classic || head.corrected || head.continued
                || head.completion || head.isSymbol() || protectChoice(head)) return;
        int start = context.length();
        while (start > 0 && start > context.length() - 12) {
            char c = context.charAt(start - 1);
            if (c < '一' || c > '\u9fff') break;
            start--;
        }
        if (context.length() - start < 2) return;
        String left = context.substring(start);
        boolean abbreviated = enhanceIncomplete && in.length() <= 4
                && (t9 ? !fullNineSpelling(in) : isPureInitials(in));
        int high = 2;
        Candidate best = null;
        for (int i = 0; i < Math.min(24, row.size()); i++) {
            Candidate c = row.get(i);
            if (c.entries.length != 1 || c.consumed != in.length() || c.completion || c.corrected
                    || c.extra != null || c.omitted < 0 || c.text.length() < 2 || c.text.length() > 4
                    || c.entries[0] >= baseEntries || c.isSymbol() || protectChoice(c)
                    || WordPack.suppressedWords.contains(c.text)) continue;
            String py = pinyinOf(c).replace("'", "");
            boolean spelled = in.equals(t9 ? toT9(py) : py);
            if (!spelled && (!abbreviated || c.text.length() != in.length()
                    || !matchesInitials(c.entries[0], in))) continue;
            int score = related(c.text, left);
            if (score > high) { high = score; best = c; }
        }
        if (best != null && best != head) {
            row.remove(best);
            row.add(0, best);
        }
    }

    // At a cold start an attested technical term can lose to an assembly
    // of conversational fragments. Compare only the very same syllables,
    // even on nine keys. A rival word, a manual split or a personal choice
    // is better evidence than the static dictionary.
    private Candidate preferWholeTerm(List<Candidate> row, String in, Candidate fallback) {
        if (privacy || !preferChat || sentence == null || !pending.isEmpty() || in.length() < 3
                || in.length() > maxWordSyl * maxSylLen || in.indexOf('\'') >= 0 || row.size() < 2)
            return fallback;
        if (!context.isEmpty()) {
            if (offerNext && !sensitiveContext(context)) preferCompound(row, in);
            return fallback;
        }
        if (in.length() < 6) return fallback;
        Candidate head = row.get(0);
        if (head.entries.length < 2 || head.text.length() < 3 || head.text.length() > maxWordSyl
                || head.consumed != in.length() || head.completion || head.corrected || head.continued
                || head.omitted != 0 || head.extra != null || head.classic || head.generatedReply
                || protectChoice(head) || frequency(head.text) != 0 || repetition(head.text)) return fallback;
        String syllables = pinyinOf(head);
        String code = syllables.replace("'", "");
        if (!in.equals(t9 ? toT9(code) : code)) return fallback;
        Candidate best = null;
        long high = 0, other = 0;
        for (Candidate c : row) {
            if (c.entries.length != 1 || c.consumed != in.length() || c.completion || c.corrected
                    || c.extra != null || c.omitted != 0 || c.isSymbol() || c.text.length() != head.text.length()
                    || !syllables.equals(pinyinOf(c))) continue;
            int id = c.entries[0];
            if (id >= baseEntries || hidden(id) || rareHidden(id) || protectChoice(c)
                    || WordPack.suppressedWords.contains(c.text)) return fallback;
            if (freq[id] > high) {
                other = high;
                high = freq[id];
                best = c;
            } else other = Math.max(other, freq[id]);
        }
        if (best == null) {
            if (!t9 || in.length() < 8 || head.text.length() != 4 || attested(head, in)) return fallback;
            best = spokenPair(row, in, head);
            if (best == null) return fallback;
        } else if (high < 32 || high / 20 < other) return fallback;
        row.remove(best);
        row.add(0, best);
        return best;
    }

    // Distinct initials can share a digit even on a fully typed keypad.
    // A familiar 2+2 expression can then lose to two independently common
    // words. Compare both the whole reading and the gain across the join.
    private Candidate spokenPair(List<Candidate> row, String in, Candidate head) {
        double top = sentence.score(0, head.text);
        for (int i = 1; i < Math.min(9, row.size()); i++) {
            Candidate c = row.get(i);
            if (c.consumed != in.length() || c.omitted != 0 || c.text.length() != 4
                    || c.entries.length != 2 || c.corrected || c.completion || c.extra != null
                    || c.classic || c.isSymbol() || c.generatedReply || c.continued || protectChoice(c)) continue;
            String first = words.get(c.entries[0]), last = words.get(c.entries[1]);
            if (first.length() != 2 || last.length() != 2) continue;
            double score = sentence.score(0, c.text);
            if (score < top + 4) continue;
            double gain = score - sentence.score(0, first) - sentence.score(0, last);
            if (gain >= 7 && gain >= top - sentence.score(0, head.text.substring(0, 2))
                    - sentence.score(0, head.text.substring(2)) + 7
                    && in.equals(toT9(pinyinOf(c).replace("'", "")))
                    && !WordPack.suppressedWords.contains(c.text)) return c;
        }
        return null;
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
        if (in.isEmpty()) return out;
        if (t9) {
            // A digit sequence can be a complete spelling of several
            // syllables. Read their exact entries only when the grid opens.
            if (!hasExactNineReading(in)) {
                addOpenings(out, in, ranked);
                return out;
            }
            boolean digits = isDigit(in.charAt(0));
            String code = digits ? in : toT9(in);
            int[] ids = byCodeT9.get(code);
            if (ids == null) ids = new int[0]; // a reading in the optional table only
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
                addGroup(out,matches,ranked,name,1,in.length());
            }
            addOpenings(out, in, ranked);
            return out;
        }
        List<String> syl = leadingSyllables(in,ranked);
        boolean complete = sylId.containsKey(in);
        if (syl.isEmpty()) {
            if (!complete) {
                addOpenings(out, in, ranked);
                return out;
            }
            syl = Collections.singletonList(in);
        }
        String display = raw.length()==in.length() && (raw.indexOf('ü')>=0 || raw.indexOf('Ü')>=0) ? raw : in;
        prepareHints(in);
        List<Edge> edges = openingEdges(lattice(in));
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
            if (!strandedFinal(in, end)) addGroup(out,edges,ranked,label.toString(),i+1,end);
        }
        // A split can win the main ranking (e.g. chu + a). Still offer the
        // exact character tab. A typed apostrophe never passes the check.
        if (complete && !in.equals(syl.get(0))) addGroup(out,edges,ranked,display,1,in.length());
        Collections.reverse(out);
        // A new term need not exist yet. Keep other *complete* first readings
        // reachable (shu + nen / shun + en), without crossing a manual break.
        int first=in.indexOf('\'');
        int limit=first<0 ? in.length() : first;
        for (int i=Math.min(first<0 ? limit-1 : limit,maxSylLen); i>=1; i--) {
            String other=in.substring(0,i);
            if (other.equals(syl.get(0)) || !sylId.containsKey(other) || isVowelless(other)
                    || i<limit && !fullParse(in.substring(i,limit),false,false)) continue;
            addGroup(out,edges,ranked,display.substring(0,i),1,i);
        }
        if (!fullParse(in, true, false) || complete) addOpenings(out, in, ranked);
        return out;
    }

    /** 整串不是单个音节时，按第一个音节的读音或声母分组，列全可以开头的字。 */
    private void addOpenings(List<Group> groups, String in, List<Candidate> ranked) {
        prepareHints(in);
        List<Integer> cuts = openingCuts(in, firstEnd(ranked, in), readable(in));
        if (cuts.isEmpty()) return;
        ensureCaches();
        List<Edge> edges = isDigit(in.charAt(0)) ? Collections.<Edge>emptyList()
                : openingEdges(lattice(in));
        Origin origin = new Origin(this,null,null,null,false,null,null);
        java.util.LinkedHashMap<String,List<Candidate>> found = new java.util.LinkedHashMap<>();
        java.util.LinkedHashMap<String,List<Candidate>> extra = new java.util.LinkedHashMap<>();
        HashMap<String,HashSet<String>> seen = new HashMap<>();
        for (int end : cuts) {
            String part = cutPart(in, end);
            boolean digit = isDigit(part.charAt(0)), full = fullOpening(part,end);
            List<Candidate> row = openingCharacters(in, end, edges);
            // A single initial has hundreds of readings. Only pay for the
            // optional character rows after the user opens the grid.
            if (!full && rare != null) {
                row = new ArrayList<>(row);
                for (int i = 0; i < sylNames.size(); i++) {
                    String name = (digit ? sylDigits : sylNames).get(i);
                    if (name.startsWith(part))
                        rarePieces(sylNames.get(i), 1, end, row);
                }
            }
            for (Candidate c : row) {
                String name = ueSpelling(pinyinOf(c));
                String label = !digit ? part : full ? name : initialOf(name);
                if (label.isEmpty()) label = name.substring(0, 1);
                // Keep n/n… and a/a… separate so a single-key exact tab
                // cannot hide every other syllable with the same initial.
                if (!full && name.length() > part.length() && sylId.containsKey(label)) label += "…";
                List<Candidate> items = found.get(label);
                if (items == null) {
                    found.put(label, items = new ArrayList<>());
                    seen.put(label, new HashSet<>());
                }
                if (!seen.get(label).add(c.text)) continue;
                // A single digit maps to several initials. Each can have
                // over a thousand characters before the supplemental list
                // begins. Give that list a direct tab after the initials.
                if (digit && !full && c.rare && name.length() > part.length()
                        && items.size() >= PIECE_CHARS && !items.get(0).rare) {
                    items = extra.get(label);
                    if (items == null) extra.put(label, items = new ArrayList<>());
                }
                c.origin = origin;
                c.alternative = true;
                c.phraseInput = in;
                c.partialPick = end < in.length();
                c.continued = !c.partialPick;
                if (!full && name.length() > part.length()) c.omitted = 1;
                items.add(c);
            }
        }
        for (Group g : groups) found.remove(g.label);
        for (java.util.Map.Entry<String,List<Candidate>> e : extra.entrySet())
            found.put(e.getKey() + " 生僻", e.getValue());
        for (java.util.Map.Entry<String,List<Candidate>> e : found.entrySet()) {
            demoteSuppressed(e.getValue());
            groups.add(new Group(e.getKey(), e.getValue()));
        }
    }

    private boolean rareInitial(Candidate c, String in) {
        if (c.exactTail == ExactTail.INITIALS && c.partialPick && t9 && c.rare
                && c.omitted == c.consumed && c.text.length() == c.consumed
                && c.extra != null && in.equals(c.phraseInput)) {
            WordPack.Term term = new WordPack.Term(c.text, c.extra, 1);
            return term.initials.length() == c.consumed && in.startsWith(toT9(term.initials));
        }
        if (!c.piece || c.omitted != 1 || c.text.length() != 1 || !in.equals(c.phraseInput)) return false;
        String part = cutPart(in, c.consumed);
        String reading = t9 && isDigit(part.charAt(0)) ? toT9(c.extra) : c.extra;
        return (part.length() == 1 || INITIALS.contains(part)) && reading.startsWith(part)
                && reading.length() > part.length();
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

    private static boolean endsWithParticle(String text) {
        return text.length() > 1 && "呢呀嘛么吗吧啦哇啊哦喔呐撒".indexOf(text.charAt(text.length()-1)) >= 0;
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
                if (!exact && endsWithParticle(first.text)) return;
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
        int direct = -1;
        if (assist && pure && start && preferChat && letters == 4 && !result.isEmpty()
                && !protectChoice(result.get(0)) && general.terms.matches(in).isEmpty()
                && queryPack.matches(in).isEmpty() && personal.terms.matches(in).isEmpty()) {
            int[] ids = byInit.get(in);
            long other = 0;
            if (ids != null) for (int id : ids) {
                if (hidden(id) || rareHidden(id) || WordPack.suppressedWords.contains(words.get(id))) continue;
                // A supplemental everyday word or an approved user term
                // has its own priority. It must not lose a shortlist slot.
                if (id >= baseEntries) { direct = -1; break; }
                if (direct < 0 || freq[id] > freq[direct]) {
                    if (direct >= 0) other = freq[direct];
                    direct = id;
                } else other = Math.max(other, freq[id]);
            }
            // A competing dictionary word or an existing lead needs no
            // further incentive to choose a specific split.
            if (direct >= 0 && (freq[direct] < 4 * Math.max(1, other)
                    || words.get(direct).equals(result.get(0).text))) direct = -1;
        }
        String[][] readings = new String[result.size()][];
        for (int i = 0; i < result.size(); i++) {
            Candidate c = result.get(i);
            if (c.consumed == in.length() && c.text.length() >= 2 && !c.corrected && !c.completion)
                readings[i] = pinyinOf(c).split("'");
        }
        char[] omissions = DecoderBackend.SPELLING.abbreviations(in, readings, readings.length);
        boolean changed = false;
        for (int i = 0; i < result.size(); i++) {
            int omitted = omissions[i];
            if (omitted == 0) continue;
            Candidate c = result.get(i);
            String[] syllables = readings[i];
            c.omitted = omitted;
            double reward = Math.min(3.4, (0.75 + 1.5 * habit) * omitted);
            if (pure) {
                // 纯简拼里保证多字整词参与竞争，zh/ch/sh 本身就是一个声母。
                reward = 0.4 + 0.8 * habit + Math.min(1.4, 0.7 * Math.max(0, letters - syllables.length));
            }
            if (assist && preferChat && c.entries.length == 1 && c.extra == null)
                reward += (pure ? 1 : .60) * chat.bonus(c.text, c.lmPart, start);
            // A long compound can have a low count despite both halves
            // being familiar words. Require a real dictionary entry as
            // well as evidence for both parts, never a generated splice.
            if (direct >= 0 && c.text.length() == 4 && c.entries.length == 1
                    && c.entries[0] == direct && c.extra == null && !protectChoice(c)) {
                long support = Math.min(frequency(c.text.substring(0, 2)), frequency(c.text.substring(2)));
                if (support >= 256) reward += Math.min(3., Math.log1p(support / 48.));
            }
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

    // Several unrelated catalog shortcuts can fill the beam before
    // semantic reranking gets to see it. On the third and fourth digit,
    // look for an actual ordinary alternative supported by the left text.
    // This must work even when the client skipped the preceding frame.
    private double ordinarySupport(List<Candidate> result,String code,DailyWords.Scores scores) {
        int n=code.length();
        if (scores==null || !t9 || n<3 || n>4 || !keypadDigits(code) || !smartInput()
                || !offerCompletions || !pending.isEmpty() || semantics==null || topics==null
                || topics.prefix==null || queryPack.selectedTopics.size()<=8) return 0;
        double best=0;
        for (Candidate c:result)
            if (c.consumed==n && !c.corrected && !c.isSymbol() && c.extra==null)
                best=Math.max(best,scores.weight(c.text));
        if (best<.00015) return 0;
        if (topicSelection==null) topicSelection=topics.bind(queryPack);
        return topicSelection==null ? 0 : best;
    }

    private void extraCandidates(List<Candidate> result,String in,WordPack pack,boolean approved,
                                 boolean initials,DailyWords.Scores scores) {
        List<WordPack.Term> matches = initials ? pack.mixedMatches(in) : pack.matches(in);
        if (matches.isEmpty()) return;
        double ordinary=matches.size()>8 && !approved && pack==queryPack ? ordinarySupport(result,in,scores) : 0;
        double pressure=ordinary>0 ? topicSelection.crowding(matches,in.length()) : 0;
        String left=pressure>0 ? context.substring(Math.max(0,context.length()-wordContextChars)) : null;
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
            if (pressure>0 && !exact && topicSelection.ambiguous(term,in.length(),left)
                    && !(hasLiveCounts && user.knows(term.word)) && personal.terms.byWord(term.word)==null
                    && scores.weight(term.word)<Math.min(.001,ordinary/2)) score-=pressure;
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
    private static final class DailyBin {
        int[] entry=new int[16], label=new int[16];
        int size;
        void add(int id,int token) {
            if (size==entry.length) {
                entry=java.util.Arrays.copyOf(entry,2*size);
                label=java.util.Arrays.copyOf(label,2*size);
            }
            entry[size]=id;
            label[size++]=token;
        }
    }

    private DailyBin[] completionReadings(DailyWords model) {
        DailyBin[] table=new DailyBin[34];
        for (int i=0;i<baseEntries;i++) {
            String term=words.get(i);
            int token=model.id(term);
            if (token<2) continue;
            short[] reading=syls.get(i);
            if (reading.length==0 || reading.length!=term.length()) continue;
            String syllable=sylNames.get(reading[0]);
            if (term.length()==1) {
                // Only proper prefixes which are themselves complete
                // syllables need an alternative to ordinary decoding.
                for (int n=2;n<syllable.length();n++) {
                    String prefix=syllable.substring(0,n);
                    if (!sylId.containsKey(prefix)) continue;
                    DailyBin bin=syllableExtensions.get(prefix);
                    if (bin==null) syllableExtensions.put(prefix,bin=new DailyBin());
                    bin.add(i,token);
                }
                continue;
            }
            if (syllable.isEmpty()) continue;
            char letter=syllable.charAt(0);
            if (letter<'a' || letter>'z') continue;
            for (int key=0;key<2;key++) {
                int bin=key==0 ? letter-'a' : 26+t9Digit(letter)-'2';
                if (table[bin]==null) table[bin]=new DailyBin();
                table[bin].add(i,token);
            }
        }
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

    // A digit covers several initials. A likely single character may
    // be absent from the direct beam. On short contexts also follow a
    // whole word past its first key, until the regular decoder takes over.
    private PredictionModel.Endings modelContinuation(String code, DailyWords.Scores scores) {
        boolean single=code.length()==1;
        String best=null;
        double weight=single ? .05 : .005;
        int reading=-1;
        for (String word:scores.top) {
            if ((word.length()==1)!=single || WordPack.suppressedWords.contains(word)) continue;
            double p=scores.weight(word);
            if (p<=weight) continue;
            int id=baseSpelling(word,code,t9,false);
            if (!single && id<0) id=baseSpelling(word,code,t9,true);
            if (id<0) continue;
            weight=p;
            best=word;
            reading=id;
        }
        if (best==null) return null;
        PredictionModel.Endings result=new PredictionModel.Endings(code,t9);
        result.best[0]=new PredictionModel.Ending(best,reading,weight);
        return result;
    }

    // These are display alternatives only. Retain both automatic choices,
    // including the order chosen by the background ranker.
    private void showEndings(List<Candidate> row, Origin origin, PredictionModel.Endings endings,
                             List<Candidate> before) {
        if (row.isEmpty()) return;
        PredictionModel.Ending first=endings.best[0];
        int slot=2;
        if (row.size()>2) {
            Candidate third=row.get(2);
            // Be conservative on an ambiguous first key. A second matching
            // key can distinguish a specific term from general completions.
            boolean term=first.entry<0;
            boolean firstKey=endings.code.length()==1;
            boolean weak=firstKey && term && first.weight<.01;
            boolean protect=third.reserveThird && (first.weight<.02
                    || third.completion && (firstKey || !term));
            if (third.classic || third.isSymbol() || weak || protect) slot=4;
        }
        showEnding(row,origin,first,endings.code,slot,before,false);
        if (endings.best[1]!=null)
            showEnding(row,origin,endings.best[1],endings.code,7,before,false);
        if (endings.best[2]!=null)
            showEnding(row,origin,endings.best[2],endings.code,11,before,false);
    }

    private void showEnding(List<Candidate> row, Origin origin, PredictionModel.Ending ending, String code,
                            int slot, List<Candidate> before, boolean semantic) {
        if (slot>=maxCandidates || WordPack.suppressedWords.contains(ending.word)) return;
        if (before!=null) {
            // The caller may have explicitly filtered out completions.
            boolean present=false;
            for (Candidate c:before) if (c.consumed==code.length() && c.text.equals(ending.word)) {
                present=true;
                break;
            }
            if (!present) return;
        }
        for (int i=0;i<row.size();i++) {
            Candidate c=row.get(i);
            if (!c.text.equals(ending.word)) continue;
            if (c.consumed<code.length()) {
                // A shorter cut leaves input behind. Keep its separate label.
                c.alternateCut=true;
                continue;
            }
            if (i<=slot || c.isSymbol() || c.rare) return;
            // A correction is not needed when the keys literally begin the expected word.
            row.remove(i);
            if (!c.corrected) {
                row.add(slot,c);
                return;
            }
            break;
        }
        int[] entries=ending.entry<0 ? new int[0] : new int[]{ending.entry};
        Candidate c=new Candidate(ending.word,ending.word,code.length(),Math.log(ending.weight),
                entries,0,false);
        c.semantic=semantic;
        c.extra=ending.reading;
        c.phraseInput=code;
        c.completion=true;
        c.reserveThird=slot==2;
        c.origin=origin;
        row.add(Math.min(row.size(),slot),c);
    }

    // A complete syllable can still be the start of a longer one, e.g.
    // "xi" in "xiang". The ordinary spelling paths and the multi-word
    // completion index both deliberately omit that single character.
    // Keep just one tap-only reading, independent of installed word packs.
    private Candidate longerSyllable(String code,DailyWords.Scores scores) {
        if (t9 || scores==null || topics==null || topics.prefix==null || semantics==null
                || code.length()<2 || maxCandidates<3
                || !offerCompletions || !offerNext || privacy || !preferChat || alpha<=0
                || !pending.isEmpty() || PredictionModel.atStart(context)) return null;
        DailyBin bin=syllableExtensions.get(code);
        if (bin==null || sensitiveContext(context)) return null;
        // Keep room for whole words in contexts prone to a less common
        // multi-character continuation. Use only committed left context.
        int start=Math.max(0,context.length()-wordContextChars);
        double prior=topics.prefix.continuation(context.substring(start));
        double best=SemanticOffers.syllableFloor(prior);
        ensureCaches();
        int at=-1;
        for (int i=0;i<bin.size;i++) {
            int id=bin.entry[i];
            // Spread a character probability over its actual readings.
            // In particular, discount 了 as "liao" relative to "le".
            double p=scores.indexedWeight(bin.label[i]);
            if (p<=best) continue;
            p*=Math.exp(readCache[id]);
            if (p<=best || hidden(id) || rareHidden(id) || WordPack.suppressedWords.contains(words.get(id))) continue;
            best=p;
            at=id;
        }
        if (at<0) return null;
        String w=words.get(at);
        Candidate c=new Candidate(w,w,code.length(),Math.log(best),new int[]{at},0,false);
        c.phraseInput=code;
        c.completion=c.semantic=c.reserveThird=true;
        return c;
    }

    // Only an extra shared offer created for this row may move to
    // fourth. An existing dictionary item moved up by showEnding,
    // a learned word and a preceding prediction all stay protected.
    private boolean movableShare(Candidate c,Origin origin,String code) {
        if (c.origin!=origin || !c.completion || !c.reserveThird || !code.equals(c.phraseInput)
                || c.entries.length!=0 || c.text.equals(semanticLead) || personalChoice(c)) return false;
        WordPack.Term term=queryPack.byWord(c.text);
        return term==null || !term.official && topicSelection!=null && topicSelection.verified(term);
    }

    // Apply after both ranking passes. Keep both leaders and never
    // displace the only exact reading, a protected choice or a promised
    // continuation. Check the regular choice even behind a shared offer.
    private boolean showSyllable(List<Candidate> row,Origin origin,Candidate choice,DailyWords.Scores scores,
                                 SemanticOffers offers) {
        if (row.size()<3 || scores==null || choice==null || !origin.next || !origin.completions) return false;
        String code=choice.phraseInput;
        double p=Math.exp(choice.score);
        Candidate third=row.get(2), regular=third;
        if (third.semantic) {
            if (offers==null || code.length()!=2 || row.size()<4 || maxCandidates<4
                    || !movableShare(third,origin,code)) return false;
            regular=row.get(3);
        }
        if (regular.semantic || regular.isSymbol() || regular.classic || regular.partialPick
                || regular.continued || regular.corrected || regular.consumed!=code.length()
                || protectChoice(regular) || regular.reserveThird && !regular.completion) return false;
        if (literalReading(regular,code) && (regular.text.length()>1 || !literalReading(row.get(0),code)
                && !literalReading(row.get(1),code))) return false;
        double direct=5*scores.weight(regular.text), front=.12*frontSupport(row,scores);
        if (p<=direct || p<front) return false;
        if (third.semantic && !offers.yieldsToSyllable(third.text,p,Math.max(direct,front),
                scores.weight(third.text))) return false;
        // An earlier cut (e.g. x | i) is a different action. Retain it
        // with the same remaining-key hint as other word completions.
        for (int i=0;i<row.size();i++) {
            Candidate c=row.get(i);
            if (choice.text.equals(c.text) && (i<2 || c.consumed>=code.length() || protectChoice(c))) return false;
        }
        for (Candidate c:row) if (choice.text.equals(c.text)) c.alternateCut=true;
        if (choice.origin==null) choice.origin=origin;
        row.add(2,choice);
        return true;
    }

    private static final double SEMANTIC_MIN=.0006;

    private SemanticOffers semantic(String code, DailyWords.Scores scores, List<Candidate> row,
                                    List<Integer> shortlist) {
        if (semantics==null || scores==null || !preferChat || privacy || !offerNext || alpha<=0
                || code.length()>WordPack.MAX_CODE || !pending.isEmpty() || PredictionModel.atStart(context)
                || !code.isEmpty() && !offerCompletions) return null;
        boolean zero=code.isEmpty();
        int bin=code.length()==1 ? completionBin(code.charAt(0)) : -1;
        DailyBin entries=bin>=0 && dailyReadings!=null ? dailyReadings[bin] : null;
        if (!zero && entries==null && !queryPack.hasTopics()) return null;
        String recentText=context.substring(Math.max(0,context.length()-wordContextChars));
        if (semanticQuery==null || semanticWindow!=wordContextChars) {
            semanticLead=null;
            semanticWindow=wordContextChars;
            semanticQuery=semantics.encode(recentText);
            semanticFocus=null;
        }
        SemanticModel.Query q=semanticQuery;
        if (q==null) return null;
        String left=recentText.substring(q.start);
        SemanticOffers offers=new SemanticOffers(code);
        if (topics!=null && !queryPack.selectedTopics.isEmpty()
                && (!zero || queryPack.selectedTopics.size()<=8) && (semanticFocus==null
                || topics.prefix!=null && semanticFocus.typed==zero)) {
            if (topicSelection==null) topicSelection=topics.bind(queryPack);
            if (topicSelection!=null) semanticFocus=topicSelection.focus(queryPack,left,!zero,q);
        }
        // On a very broad selection no keys means no reliable constraint.
        // Preserve the original exact-anchor path until the first keystroke.
        TopicIndex.Focus focus=zero && semanticFocus!=null && semanticFocus.active>8 ? null : semanticFocus;
        TopicIndex.Match[] subjects=focus==null ? null : focus.route(code,t9,q,left);
        int scanned=0;
        if (focus!=null) {
            offers.focus(focus);
            offers.routing=subjects!=focus.best;
            if (!zero && (code.length()<=2 || offers.sequence!=null)
                    && (subjects[0]!=null || focus.selection.hasShared())) {
                offers.focused=true;
                offers.start=context.length()-left.length();
                if (code.length()==1 || offers.sequence!=null && code.length()<=4) {
                    int last=code.length()-1;
                    float[] keys=scores.keyMass(this,code.substring(0,last),t9);
                    int at=code.charAt(last)-(t9 ? '2' : 'a');
                    if (last>0) {
                        float[] first=scores.keyMass(this,"",t9);
                        int key=code.charAt(0)-(t9 ? '2' : 'a');
                        if (first!=null && key>=0 && key<first.length) offers.onsetMass=first[key];
                    }
                    offers.keySupport=keys!=null && at>=0 && at<keys.length ? keys[at] : last==0 ? 1. : 0.;
                }
            }
            // Apply the actual reading first. Routing to the wrong native
            // topic must not make an active shared spelling unreachable.
            for (TopicIndex.Posting p:focus.selection.shared(code)) {
                WordPack.Term term=p.term;
                if (zero && p.match.mentioned) continue;
                boolean literal=code.length()>1 && term.matchFull(code,0,t9)==code.length();
                if (!zero && !literal && !term.starts(code,t9)) continue;
                if (WordPack.suppressedWords.contains(term.word) || left.contains(term.word)) continue;
                WordPack.Term present=queryPack.byWord(term.word);
                if (personal.terms.byWord(term.word)!=null || present!=null
                        && (present.topic==null && !present.official || !present.reading.equals(term.reading))) continue;
                if (++scanned>WordPack.TOPIC_LIMIT/2) break;
                boolean prefix=code.length()>1 && TopicIndex.starts(term.full,code,t9);
                offers.shared(q,scores,p,left,frequency(term.word),literal,prefix);
            }
        }
        // Preserve the most recent literal anchor for ordinary entries
        // in broad selections, independent of the cross-pack reranker.
        if (focus==null || subjects[0]==null || focus.active>32 && focus.anchored && !offers.routing) {
            for (WordPack.Term term:queryPack.related(left,!zero)) {
                if (!zero && !term.starts(code,t9)) continue;
                if (++scanned>WordPack.TOPIC_LIMIT) break;
                if (WordPack.suppressedWords.contains(term.word) || left.contains(term.word)) continue;
                offers.topic(q,scores,term,left,frequency(term.word),null,false);
            }
        } else {
            // With a large selection, score only the most strongly
            // indicated native subjects. The keyed postings above still
            // include every matching shared sense.
            int remaining=focus.active>32 ? offers.routing ? 5 : 2 : focus.best.length;
            if (offers.routing && code.length()==2) subjects=focus.nativeSubjects(subjects);
            search: for (TopicIndex.Match match:subjects) {
                if (match==null) break;
                if (offers.routing && match.compatible==0) continue;
                if (remaining--<=0) break;
                for (WordPack.Term term:match.topic.entries) {
                    if (!zero && !term.starts(code,t9)) continue;
                    if (WordPack.suppressedWords.contains(term.word) || left.contains(term.word)) continue;
                    WordPack.Term present=queryPack.byWord(term.word);
                    if (present==null || present.topic==null || !present.reading.equals(term.reading)) continue;
                    if (++scanned>WordPack.TOPIC_LIMIT) break search;
                    boolean prefix=offers.sequence!=null && code.length()>=2 && match.profile!=null
                            && TopicIndex.starts(term.full,code,t9);
                    offers.topic(q,scores,term,left,frequency(term.word),match,prefix);
                }
            }
        }
        if (entries!=null) {
            // DailyWords has a closed vocabulary. Use it as corroboration
            // for weaker common words that missed the first completion.
            int best=-1;
            double confidence=1.2;
            int count=shortlist==null ? entries.size : shortlist.size();
            for (int j=0;j<count;j++) {
                int index=shortlist==null ? j : shortlist.get(j);
                int id=entries.entry[index];
                String w=words.get(id);
                double prob=scores.indexedWeight(entries.label[index]);
                if (prob<SEMANTIC_MIN || hidden(id) || rareHidden(id) || WordPack.suppressedWords.contains(w)
                        || shortlist==null && !continues(id,code) || left.contains(w)) continue;
                boolean visible=false;
                for (int i=0;i<Math.min(12,row.size());i++) if (row.get(i).text.equals(w)) {
                    visible=true;
                    break;
                }
                if (visible) continue;
                double score=.52*q.common(daily,w)+Math.log(prob/.001);
                if (score>confidence) {
                    best=id;
                    confidence=score;
                }
            }
            if (best>=0) offers.offer(new PredictionModel.Ending(words.get(best),best,SemanticOffers.mass(confidence)));
        }
        return zero || offers.focused || offers.hits[0]!=null || offers.extra[0]!=null ? offers : null;
    }

    // Make at most one substitution on the 12-item prediction strip. Keep
    // the first five, personal and dictionary choices. Compare raw token
    // probabilities before the extra bonuses for multi-character phrases.
    private void balanceNext(List<Candidate> row, DailyWords.Scores scores, PredictionModel.Ending hit) {
        int at=-1;
        if (hit!=null) {
            for (int i=0;i<row.size();i++) if (row.get(i).text.equals(hit.word)) { at=i; break; }
            if (at>=0 && at<12) hit=null;
        }
        int limit=hit==null ? Math.min(24,row.size()) : 12;
        double low=Double.POSITIVE_INFINITY, high=Double.NEGATIVE_INFINITY;
        int from=-1,to=-1;
        for (int i=5;i<limit;i++) {
            Candidate c=row.get(i);
            if (c.classic || WordPack.suppressedWords.contains(c.text) || daily.id(c.text)<2
                    || i<12 && protectChoice(c)) continue;
            double score=Math.log(.00005+scores.probability(c.text))+.20*c.score;
            // The bounded semantic term cannot reverse a larger gap.
            if (i<12 ? score-.18>=low : score+.30<=high) continue;
            if (c.text.length()>=2) {
                double affinity=semanticQuery.common(daily,c.text);
                if (Double.isFinite(affinity)) score+=.06*Math.max(-3,Math.min(5,affinity));
            }
            if (i<12) {
                if (score<low) { low=score; to=i; }
            } else if (score>high) { high=score; from=i; }
        }
        if (to<0) return;
        if (hit!=null) {
            if (at>=12) Collections.swap(row,to,at);
            else {
                Candidate c=new Candidate(hit.word,hit.word,0,Math.log(hit.weight),new int[0],0,true);
                c.extra=hit.reading;
                c.semantic=c.chatRank=true;
                Candidate displaced=row.set(to,c);
                row.add(12,displaced);
            }
        } else if (from>=0 && high-low>.35) Collections.swap(row,to,from);
    }

    private boolean topicalSlot(Candidate c) {
        return c.consumed==1 && !c.classic && !c.rare && !c.isSymbol() && !c.partialPick && !c.continued
                && !c.corrected && !protectChoice(c) && !WordPack.suppressedWords.contains(c.text);
    }

    private static double frontSupport(List<Candidate> row,DailyWords.Scores scores) {
        return scores.weight(row.get(0).text)+scores.weight(row.get(1).text);
    }

    private static double headSupport(List<Candidate> row,DailyWords.Scores scores) {
        double total=0;
        for (int i=0;i<Math.min(6,row.size());i++) total+=scores.weight(row.get(i).text);
        return Math.log(.002+total);
    }

    private double choiceOdds(int index,Candidate c,DailyWords.Scores scores,double support,int start) {
        double affinity=c.text.length()>1 ? semanticQuery.common(daily,c.text) : 0;
        return topics.logOdds(index,t9,c,scores,support,frequency(c.text),context.indexOf(c.text,start)>=0,
                Double.isFinite(affinity) ? affinity : 0);
    }

    // Compare the topic leader with the strongest available regular choice,
    // never with a slot from the underlying automatic decoding beam.
    private boolean pickThird(List<Candidate> row,SemanticOffers offers,DailyWords.Scores scores,boolean hold) {
        if (row.size()<3 || !topicalSlot(row.get(2))) return false;
        double support=headSupport(row,scores);
        int best=2;
        double margin=t9 ? .25 : row.get(2).text.length()==1 ? .8 : .4;
        PrefixModel.Row r=offers.sequence==null ? null : new PrefixModel.Row(1,t9,offers.keySupport,offers.onsetMass,row,scores);
        double odds=choiceOdds(best,row.get(best),scores,support,offers.start);
        for (int j=3;j<Math.min(10,row.size());j++) {
            Candidate c=row.get(j);
            if (!topicalSlot(c)) continue;
            double v=choiceOdds(j,c,scores,support,offers.start);
            // Retain an existing third pick when the calibration is close.
            if (v>odds+(best==2 ? margin : 0)) {
                odds=v;
                best=j;
            }
        }
        Candidate direct=row.get(best);
        double guard=odds+2+.65*Math.log(.15+120*scores.weight(direct.text));
        // The reranker can switch the regular challenger from a phrase to
        // a character. Retain a previously visible suggestion for small
        // changes, while still allowing stronger evidence to displace it.
        double stability=hold ? 1.6 : 0;
        if (r!=null) {
            double likelihood=offers.sequence.domain(r);
            guard+=.55*Math.max(-1,Math.min(2,-likelihood))+.88*Math.max(-1,r.peak+1.85)
                    +.26*Math.max(-1,Math.min(2,r.support+3.5))+.78-.72*offers.continuation;
            if (offers.routingRisk()) guard+=.60;
            if (t9) guard-=.15;
        }
        if (offers.promote(guard-stability,t9,scores.length,
                frontSupport(row,scores),scores.weight(scores.top[0]),direct.text.length()>1)) return true;
        if (best>2) row.add(2,row.remove(best));
        return false;
    }

    private boolean literalReading(Candidate c,String code) {
        if (c.completion || c.corrected || c.entries.length!=1 || c.entries[0]<0 || c.entries[0]>=syls.size())
            return false;
        int j=0;
        for (int syl:syls.get(c.entries[0])) {
            String s=(t9 ? sylDigits : sylNames).get(syl);
            if (!code.startsWith(s,j)) return false;
            j+=s.length();
        }
        return j==code.length();
    }

    // Apply a single swap at each boundary after inserting the new words.
    // On the outer boundary compare only direct single-character paths.
    private void balanceChoices(List<Candidate> row,SemanticOffers offers,DailyWords.Scores scores,
                                int keep,int limit) {
        if (row.size()<=limit || keep>=limit) return;
        boolean tail=limit==12;
        double support=headSupport(row,scores);
        int from=-1, to=-1;
        double most=Double.NEGATIVE_INFINITY, least=Double.POSITIVE_INFINITY;
        for (int j=Math.max(keep,tail ? 6 : 3);j<Math.min(tail ? 26 : 11,row.size());j++) {
            Candidate c=row.get(j);
            if (c.semantic || !topicalSlot(c)) continue;
            if (tail && (c.completion || c.reserveThird || c.text.length()!=1)) continue;
            double v=choiceOdds(j,c,scores,support,offers.start);
            if (j<limit) {
                if (v<least) {least=v;to=j;}
            } else if (v>most) {most=v;from=j;}
        }
        if (from>=0 && to>=0 && most>least+(tail ? .65 : .45)) Collections.swap(row,from,to);
    }

    private int nativeSlot(List<Candidate> row,SemanticOffers offers,DailyWords.Scores scores) {
        PredictionModel.Ending first=offers.hits[0];
        if (first==null || row.size()<=4 || first.weight<SemanticOffers.mass(1.45)) return 6;
        Candidate fifth=row.get(4);
        if (fifth.completion || fifth.classic || fifth.isSymbol() || protectChoice(fifth)
                || scores.weight(fifth.text)>=.001) return 6;
        Candidate third=row.get(2);
        if (offers.code.length()==1 && first.weight>=SemanticOffers.mass(2.25) && !third.completion
                && !third.classic && !third.isSymbol() && !third.reserveThird && !protectChoice(third)
                && third.text.length()==1 && scores.weight(third.text)<.0002
                && (!offers.focused || topicalSlot(third))) return 2;
        return 4;
    }

    private boolean secondKeyChoice(Candidate c) {
        return c.consumed==2 && !c.classic && !c.isSymbol() && !c.partialPick && !c.continued
                && !c.corrected && !c.semantic && c.phraseInput==null && (c.completion || !c.reserveThird)
                && !protectChoice(c) && !WordPack.suppressedWords.contains(c.text);
    }

    // The second key can be an entire reading. Keep literal homophones and
    // promised suffixes. Otherwise compare the ordinary choices using their
    // own prefix calibration before letting a shared word into third place.
    private boolean keepSecondKey(List<Candidate> row,SemanticOffers offers,DailyWords.Scores scores) {
        if (row.size()<3) return false;
        Candidate third=row.get(2);
        if (!secondKeyChoice(third) || literalReading(third,offers.code)) return true;
        double support=headSupport(row,scores);
        int best=2;
        double odds=choiceOdds(2,third,scores,support,offers.start);
        for (int j=3;j<Math.min(row.size(),10);j++) {
            Candidate c=row.get(j);
            if (!secondKeyChoice(c)) continue;
            double v=choiceOdds(j,c,scores,support,offers.start);
            if (v>odds+(best==2 ? .4 : 0)) {
                best=j;
                odds=v;
            }
        }
        if (best>2) row.add(2,row.remove(best));
        // A positive log-odds estimate means this ordinary choice alone
        // is more likely than all alternatives combined.
        return odds>=0;
    }

    // Do not apply soft ranking to personal terms, promised continuations,
    // alternatives consuming only part of the input or complete phrases.
    private boolean movable(Candidate c,String code) {
        return movable(c,code,false);
    }

    private boolean movable(Candidate c,String code,boolean allowCorrection) {
        return c.consumed==code.length() && !c.classic && !c.isSymbol() && !c.partialPick && !c.continued
                && (!c.corrected || allowCorrection) && !c.semantic
                && (c.completion || !c.reserveThird) && !protectChoice(c)
                && !WordPack.suppressedWords.contains(c.text);
    }

    private double regularOdds(SemanticOffers offers,PrefixModel.Row r,int i,Candidate c,
                               DailyWords.Scores scores,boolean literal) {
        double sim=c.text.length()>1 ? semanticQuery.common(daily,c.text) : 0;
        if (!Double.isFinite(sim)) sim=0;
        boolean repeat=context.indexOf(c.text,offers.start)>=0;
        long freq=frequency(c.text);
        double prior=topics.logOdds(i,t9,c,scores,r.support,freq,repeat,sim);
        return offers.sequence.regular(r,i,c,scores,prior,freq,literal,repeat,sim);
    }

    // With several installed packs an initials-only match from an
    // unrelated catalog can be a weaker choice than an actual spelling.
    // Preserve personal, learned, imported, official and exact readings.
    private boolean catalogInitials(Candidate c,String code,DailyWords.Scores scores) {
        if (code.length()<2 || topicSelection==null || c.entered!=null || c.rare || c.reserveThird
                || c.isSymbol() || c.classic || c.corrected || c.partialPick || c.continued || c.semantic
                || c.consumed!=code.length() || c.phraseInput!=null || hasLiveCounts && user.knows(c.text)
                || scores.weight(c.text)>=.001 || personal.terms.byWord(c.text)!=null) return false;
        WordPack.Term term=queryPack.byWord(c.text);
        if (term==null || term.topic==null || term.official || !topicSelection.verified(term)
                || !term.starts(code,t9) || TopicIndex.starts(term.full,code,t9) || literalReading(c,code)) return false;
        for (int id:c.entries) if (userOnly.get(id)) return false;
        return true;
    }

    // A two-initial catalog hit can win a position in the direct beam,
    // even when no semantic completion has been promoted. Reconsider
    // just the third position. A complete syllable or zh/ch/sh is not
    // evidence of two separate initials.
    private void restoreInitials(List<Candidate> row,SemanticOffers offers,DailyWords.Scores scores) {
        String code=offers.code;
        if (t9 || code.length()!=2 || !isPureInitials(code) || INITIALS.contains(code)
                || sylId.containsKey(code) || row.size()<=3 || queryPack.selectedTopics.size()<=8
                || offers.start<0 || offers.start>context.length()) return;
        Candidate third=row.get(2);
        if (!catalogInitials(third,code,scores)) return;
        WordPack.Term term=queryPack.byWord(third.text);
        String left=context.substring(offers.start);
        if (!topicSelection.ambiguous(term,2,left)) return;
        // Insist on stronger daily evidence when the subject fits or the
        // text is too short to identify it reliably.
        double floor=left.length()<2 || topicSelection.topical(term) ? SEMANTIC_MIN : .25*SEMANTIC_MIN;
        double best=Math.max(floor,3*scores.weight(third.text));
        int at=-1;
        for (int i=3;i<Math.min(row.size(),24);i++) {
            Candidate other=row.get(i);
            if (other.extra!=null || other.completion || other.entries.length!=1
                    || other.text.length()!=2 || !movable(other,code)) continue;
            double value=scores.weight(other.text);
            if (value>best) {at=i;best=value;}
        }
        if (at>0) row.add(2,row.remove(at));
    }

    private Pick prefixThird(List<Candidate> row,SemanticOffers offers,DailyWords.Scores scores) {
        String code=offers.code;
        int n=code.length();
        if (row.size()<3) return Pick.ORDINARY;
        Candidate third=row.get(2);
        boolean spelling=offers.spelledShared() || offers.spelledNative() || n>=3 && offers.initials(t9);
        boolean cut=n>=3 && spelling && third.consumed<n && third.partialPick && !third.continued
                && !third.corrected && !third.classic && !third.isSymbol() && !third.reserveThird
                && !protectChoice(third) && row.get(0).consumed==n && row.get(1).consumed==n;
        boolean optional=n>=4 && spelling && third.keyOnlyClassic && third.completion
                && !protectChoice(third) && scores.weight(third.text)<.002;
        boolean initials=offers.canReplaceInitials(t9) && catalogInitials(third,code,scores);
        boolean weak=cut || optional || initials;
        // Past the short-prefix calibrator, a fully typed spelling should
        // not lose third place to a weak typo correction on the final key.
        // Ambiguous digits and reserved or learned choices stay protected.
        boolean literalOverTypo=n>4 && !t9 && offers.exact() && offers.spelledShared()
                && third.corrected && !third.completion && !third.reserveThird
                && scores.weight(third.text)<.25*SEMANTIC_MIN;
        if (!weak && !movable(third,code,literalOverTypo)) return Pick.ORDINARY;
        if (offers.exact()) return Pick.SHARED;
        boolean exact=literalReading(third,code);
        if (exact && third.text.length()>1 && (n<4 || !spelling || scores.weight(third.text)>.002)) return Pick.ORDINARY;
        boolean protect=exact && !literalReading(row.get(0),code) && !literalReading(row.get(1),code);
        // The neural calibration is trained only through the fourth key.
        if (n>4) {
            if (scores.weight(third.text)>=.003
                    || protect && (row.get(0).consumed!=n || row.get(1).consumed!=n)) return Pick.ORDINARY;
            if (offers.spelledShared() || offers.initials(t9) && !exact) return Pick.SHARED;
            return offers.convincingNative() ? Pick.NATIVE : Pick.ORDINARY;
        }
        PrefixModel.Row r=new PrefixModel.Row(n,t9,offers.keySupport,offers.onsetMass,row,scores);
        int best=2;
        double odds=weak && n>2 ? -4. : regularOdds(offers,r,2,third,scores,exact);
        if (!weak && (!exact || n==2) && (third.phraseInput==null || n==2)) {
            for (int i=3;i<Math.min(row.size(),10);i++) {
                Candidate other=row.get(i);
                if (!movable(other,code)) continue;
                boolean literal=literalReading(other,code);
                // Keep the last literal choice. When a full homophone
                // remains above it, admit a strong ordinary prediction
                // only if it also beats the incumbent by a wide margin.
                if (protect && !literal) continue;
                double value=regularOdds(offers,r,i,other,scores,literal);
                double margin=n==2 ? (exact || t9 ? .45 : third.completion ? .8 : .65) : 1.05;
                double floor=n==2 ? -3.45 : -3.8;
                if (n==2 && t9 && third.completion && !other.completion) {
                    // A digit can continue either a spelling or the initials
                    // of another word. Do not trade a strong completion for
                    // an ambiguous direct path on a small score difference.
                    margin=1.1;
                    floor=-2.7;
                }
                if (exact && !literal) {
                    margin=1.15;
                    floor=-1.65;
                }
                if (value>floor && value>odds+(best==2 ? margin : 0)) {
                    best=i;
                    odds=value;
                }
            }
        }
        Candidate direct=row.get(best);
        Pick chosen=offers.challenger(r,odds,scores.weight(direct.text),
                best==2 ? exact : literalReading(direct,code),protect);
        if (best>2 && chosen==Pick.ORDINARY) row.add(2,row.remove(best));
        return chosen;
    }

    private boolean specificThird(List<Candidate> row,SemanticOffers offers,DailyWords.Scores scores) {
        if (!offers.exact() && !offers.specific()) return false;
        if (row.size()<3) return true;
        Candidate c=row.get(2);
        if (protectChoice(c) || c.isSymbol() || c.classic) return false;
        // Use spelling evidence on the second key. A generic completion
        // can move down one place, but exact readings and promised suffixes
        // keep their slots. The one-key classifier is not used here.
        if (offers.code.length()==2) {
            if (c.partialPick || c.continued || c.consumed!=2) return false;
            if (c.completion && !c.semantic && c.phraseInput==null)
                return offers.beatsShortCompletion(scores.weight(c.text),
                        frontSupport(row,scores),scores.weight(scores.top[0]));
            if (scores.weight(c.text)>=.001) return false;
        }
        if (c.reserveThird) return false;
        return offers.exact() || !literalReading(c,offers.code)
                && (!c.completion || scores.weight(c.text)<.001 && !c.semantic);
    }

    // Leave room for literal paths. Shift the least-supported direct option
    // to position 13, retaining any stronger choices that were behind it.
    private int displacement(List<Candidate> row,DailyWords.Scores scores,int keep,double ceiling) {
        int at=-1;
        for (int j=11;j>=Math.max(keep,6);j--) {
            Candidate c=row.get(j);
            if (c.completion || c.rare || c.isSymbol() || c.classic || c.reserveThird
                    || c.partialPick || c.continued || protectChoice(c)) continue;
            double evidence=(scores.weight(c.text)+.00002)*Math.exp(.20*(11-j));
            if (evidence<ceiling) {ceiling=evidence;at=j;}
        }
        return at;
    }

    private static boolean wasVisible(List<Candidate> first,PredictionModel.Ending hit,int max) {
        if (first!=null && hit!=null) {
            for (int i=0;i<Math.min(max,first.size());i++) {
                Candidate c=first.get(i);
                if (c.semantic && c.completion && c.text.equals(hit.word)) return true;
            }
        }
        return false;
    }

    // A promoted term still requires an explicit tap. Keep direct choices first.
    private void showSemantic(List<Candidate> row, Origin origin, SemanticOffers offers,
                              List<Candidate> before, DailyWords.Scores scores, PredictionModel.Endings endings) {
        if (row.isEmpty()) return;
        boolean firstKey=offers.code.length()==1;
        // A literal suffix may be an ordinary character moved into position
        // by showEndings, so its completion flag alone is not sufficient.
        int keep=2;
        if (semanticLead!=null || endings!=null && endings.best[0].prefixChars>0) {
            for (int j=2;j<Math.min(12,row.size());j++) {
                Candidate c=row.get(j);
                if (c.consumed!=offers.code.length()) continue;
                if (c.text.equals(semanticLead)) keep=j+1;
                if (endings!=null) for (PredictionModel.Ending suffix:endings.best) {
                    if (suffix!=null && suffix.prefixChars>0 && c.text.equals(suffix.word)) keep=j+1;
                }
            }
        }
        if (keep>=12) return;
        boolean calibrate=firstKey && offers.focused && topics!=null && semanticQuery!=null;
        boolean spelled=keep==2 && !firstKey && offers.focused && offers.sequence!=null
                && (offers.code.length()<=4 || offers.spelledShared() || offers.spelledNative() || offers.initials(t9));
        Pick pick=spelled ? prefixThird(row,offers,scores) : Pick.ORDINARY;
        if (spelled && pick==Pick.ORDINARY) restoreInitials(row,offers,scores);
        boolean protectedPair=!spelled && keep==2 && offers.focused && offers.code.length()==2
                && keepSecondKey(row,offers,scores);
        int primary=pick==Pick.NATIVE ? 2 : Math.max(keep,nativeSlot(row,offers,scores));
        boolean sharedThird=spelled && (offers.spelledShared() || offers.code.length()==2 || pick!=Pick.ORDINARY)
                ? pick==Pick.SHARED : keep==2 && !firstKey && !protectedPair && specificThird(row,offers,scores);
        boolean hold=calibrate && offers.sharedFirst() && wasVisible(before,offers.extra[0],3);
        if (keep==2 && calibrate && (primary!=2 || hold || offers.strongerShared())
                && pickThird(row,offers,scores,hold)) {
            sharedThird=offers.sharedFirst();
            primary=sharedThird ? (primary==2 ? 4 : primary) : 2;
        }
        if (primary==4 && sharedThird && !protectChoice(row.get(3))) primary=3;
        int nativeCount=0;
        for (int i=0;i<offers.nativeLimit();i++) {
            PredictionModel.Ending hit=offers.hits[i];
            if (hit==null) break;
            if (SemanticOffers.repeats(context,hit.word,endings)) continue;
            if (offers.routing && i>0 && hit.word.startsWith(offers.hits[0].word)) continue;
            if (offers.sequence!=null && offers.code.length()>=2 && offers.extra[0]!=null
                    && hit.word.startsWith(offers.extra[0].word) && !hit.word.equals(offers.extra[0].word)) continue;
            if (i==2 && hit.weight<SemanticOffers.mass(firstKey ? .15 : -.6)) break;
            if (i==1 && hit.weight<SemanticOffers.mass(firstKey ? -.15 : -.75)) break;
            int slot=i==0 ? primary : Math.max(keep,i==1 ? 8 : 11);
            Candidate prior=row.size()>=12 ? row.get(11) : null;
            showEnding(row,origin,hit,offers.code,slot,before,true);
            nativeCount++;
            if (prior!=null && row.size()>12 && row.get(12)==prior && !prior.completion
                    && !WordPack.suppressedWords.contains(prior.text))
                retainDirect(row,prior,keep,offers.code.length(),scores);
        }
        for (int i=0;i<offers.extra.length;i++) {
            PredictionModel.Ending hit=offers.extra[i];
            if (hit==null) break;
            if (SemanticOffers.repeats(context,hit.word,endings)) continue;
            if (i>0 && hit.weight<SemanticOffers.mass(-1.3)) break;
            if (i>0 && firstKey && offers.topEvidence>1.2 && nativeCount==3 && hit.weight<SemanticOffers.mass(2.)) break;
            int slot=i>0 ? 10 : sharedThird ? 2 : hit.weight>SemanticOffers.mass(.25) ? 4 : 7;
            slot=Math.max(slot,keep);
            if (slot==4 && row.size()>4) {
                Candidate c=row.get(4);
                if (c.completion || protectChoice(c) || scores.weight(c.text)>.001) slot=6;
            }
            boolean present=false;
            for (int j=0;j<Math.min(12,row.size());j++) {
                Candidate c=row.get(j);
                if (c.consumed==offers.code.length() && c.text.equals(hit.word)) {present=true;break;}
            }
            int loss=-1;
            if (!present && row.size()>=12) {
                if (i>0 && nativeCount==3 && hit.weight<SemanticOffers.mass(-.5)) break;
                double limit=i>0 ? .00045 : sharedThird ? 1 : .003;
                if (firstKey && wasVisible(before,hit,12)) limit=Math.max(limit,.007);
                loss=displacement(row,scores,keep,limit);
                if (loss<0 && i==0 && offers.canReplaceInitials(t9)) {
                    for (int j=11;j>=Math.max(6,keep);j--) {
                        if (catalogInitials(row.get(j),offers.code,scores)) { loss=j; break; }
                    }
                }
                if (loss<0) break;
            }
            Candidate removed=loss<0 ? null : row.get(loss);
            showEnding(row,origin,hit,offers.code,slot,before,true);
            if (removed!=null && row.size()>12 && row.get(slot).text.equals(hit.word)) {
                int at=row.indexOf(removed);
                if (at>=0 && at<12) row.add(12,row.remove(at));
            }
        }
        if (calibrate) {
            balanceChoices(row,offers,scores,keep,5);
            balanceChoices(row,offers,scores,keep,12);
        }
    }

    // A new suggestion displaces at most one path beyond the twelfth slot.
    // Prefer a complete dictionary word to a concatenation of characters.
    private void retainDirect(List<Candidate> row, Candidate prior, int keep, int length, DailyWords.Scores scores) {
        if (length>1) {
            if (prior.consumed!=length || prior.corrected
                    || prior.entries.length!=1 && prior.extra==null && !protectChoice(prior)) return;
            for (int j=11;j>=Math.max(keep,7);j--) {
                Candidate c=row.get(j);
                if (c.completion || c.classic || c.isSymbol() || c.partialPick || c.continued
                        || c.entries.length<2 || c.extra!=null || protectChoice(c)) continue;
                row.add(12,row.remove(j));
                return;
            }
            return;
        }
        // On a single key, compare likely direct characters at the boundary.
        int at=-1;
        double least=scores.weight(prior.text);
        for (int j=Math.max(5,keep);j<12;j++) {
            Candidate c=row.get(j);
            if (c.completion || c.rare || c.classic || c.isSymbol() || c.text.length()!=1
                    || c.consumed!=1 || c.partialPick || c.continued || protectChoice(c)) continue;
            double evidence=scores.weight(c.text)*Math.exp(.18*(11-j));
            if (evidence<least) { at=j; least=evidence; }
        }
        if (at>=0) row.add(12,row.remove(at));
    }

    private List<Candidate> completions(String code, List<Candidate> actual, DailyWords.Scores scores,
                                        List<Integer> shortlist) {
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
        if (scores != null && (code.length()==1 || scores.length >= 3)) {
            // A word outside the first 32 predictions may become very likely
            // once a letter is known. Restrict by actual reading before ranking.
            double minimum=code.length()==1 ? .005 : .0002;
            int bin=completionBin(code.charAt(0));
            DailyBin entries=bin>=0 && dailyReadings!=null ? dailyReadings[bin] : null;
            if (entries!=null) for (int i=0;i<entries.size;i++) {
                int id=entries.entry[i];
                if (!continues(id,code)) continue;
                double weight=scores.indexedWeight(entries.label[i]);
                if (shortlist!=null && weight>=SEMANTIC_MIN) shortlist.add(i);
                if (weight<minimum) continue;
                String word=words.get(id);
                if (seen.contains(word) || hidden(id) || rareHidden(id)) continue;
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
        if (code.length()==1 && !next.isEmpty()) {
            next.get(0).phraseInput=code;
            if (next.size()>1) next.subList(1,next.size()).clear();
        }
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

    private enum InitialOrder { OPENING, INTERNAL, TERM, COMPOUND, PREFIX, PAIR }

    // A less frequent compound can be a stronger match than two common
    // characters: compare its count to the geometric mean of those counts.
    // Only use this for the independent short-word list, never the beam.
    private double association(int id) {
        String word = words.get(id);
        double mean = 0;
        for (int i = 0; i < word.length(); i++) {
            int ch = word.charAt(i) - '一';
            if (ch < 0 || ch >= componentFrequency.length) return 0;
            mean += componentFrequency[ch] & 255;
        }
        double relative = Math.log(Math.max(1, freq[id])) - mean / (8 * word.length());
        return Math.max(-7., Math.min(3., relative));
    }

    private static final class InitialShortlist {
        final int[] ids;
        final double[] weights;
        int size;

        InitialShortlist(int limit) {
            ids = new int[limit];
            weights = new double[limit];
        }

        void offer(int id, double score) {
            if (size == ids.length && score <= weights[size - 1]) return;
            int at = Math.min(ids.length - 1, size);
            while (at > 0 && weights[at - 1] < score) {
                weights[at] = weights[at - 1];
                ids[at] = ids[at - 1];
                at--;
            }
            weights[at] = score;
            ids[at] = id;
            size = Math.min(size + 1, ids.length);
        }
    }

    private int[] initialWords(String digits, InitialOrder order) {
        boolean opening = order == InitialOrder.OPENING;
        boolean compounds = order == InitialOrder.COMPOUND;
        boolean prefix = order == InitialOrder.PREFIX;
        boolean pair = order == InitialOrder.PAIR;
        boolean dictionary = compounds || prefix || pair || order == InitialOrder.TERM;
        String key = preferChat ? (opening ? "+" + digits : digits) : "-" + digits;
        if (dictionary) key = (pair ? "!" : prefix ? "^" : compounds ? "~" : "=") + key;
        int[] cached = bridgeCache.get(key);
        if (cached != null) return cached;
        int[] ids = (t9 ? byInitT9 : byInit).get(digits);
        if (ids == null) return null;
        int limit = DIGIT_WORDS + (digits.length() == 3 ? 4 : 0);
        InitialShortlist best = new InitialShortlist(prefix ? 48 : compounds ? limit : 24);
        InitialShortlist terms = compounds ? new InitialShortlist(DIGIT_COMPOUNDS) : null;
        double logTotal = pair ? Math.log(Math.max(1, totalFreq)) : 0;
        boolean fixed = true;
        for (int id : ids) {
            if (syls.get(id).length != digits.length()) continue;
            if (userOnly.get(id) || rareIds.get(id) || dead.get(id)) fixed = false;
            if (hidden(id) || rareHidden(id)) continue;
            String word = words.get(id);
            if (dictionary && (id >= bundledEntries || word.length() != digits.length())) continue;
            double base = uniCache[id] + (dictionary ? .3 : 1.) * defaultGain(id);
            double score = base + readCache[id];
            if (preferChat && !dictionary) score += chat.bonus(word, base, opening);
            if (pair) {
                // A rare first glyph can be much more likely inside one
                // compound than on its own. Compare calibrated log priors.
                int ch = word.charAt(0) - '一';
                if (ch < 0 || ch >= calibratedComponent.length || calibratedComponent[ch] == 0) continue;
                double first = (calibratedComponent[ch] & 255) / 8. - 6 - logTotal;
                double prior = charPrior(id);
                if (first < -14.4 && prior > first + 1) best.offer(id, 1.4 * prior - first);
            } else if (prefix) best.offer(id, score + association(id));
            else if (!dictionary || id < baseEntries) best.offer(id, score);
            // In the busiest digit buckets an everyday compound can be
            // uncommon by raw count. Reserve later slots for characters
            // that occur together more often than their individual priors
            // predict. Both shortlists are static and built in one pass.
            if (terms != null)
                terms.offer(id, score + sentence.score(0, word) - sentence.frequencyOverlap(word));
        }
        int[] result = java.util.Arrays.copyOf(best.ids, best.size + (terms == null ? 0 : terms.size));
        if (terms != null) {
            // Keep the strongest twelve and the six collocations in
            // their current slots. Retain a few more common words for
            // later pages of crowded three-digit initial codes.
            int split = Math.min(DIGIT_WORDS, best.size);
            System.arraycopy(best.ids, split, result, split + terms.size, best.size - split);
            System.arraycopy(terms.ids, 0, result, split, terms.size);
        }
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
                int[] ids = initialWords(input.substring(i,j), i == 0 ? InitialOrder.OPENING : InitialOrder.INTERNAL);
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

    // The search walks backwards, so the final word comes first. If
    // the beam's top path already repaired it, another common homophone
    // of that same repair need not compete with a new typo hypothesis.
    private boolean sameRepair(List<Edge> path, Candidate head) {
        if (!head.corrected || head.entries.length != path.size()) return false;
        int last = path.get(0).entry, top = head.entries[head.entries.length - 1];
        if (last < 0 || top < 0 || last == top || words.get(last).length() < 2 || freq[last] < 64
                || !java.util.Arrays.equals(syls.get(last), syls.get(top))) return false;
        for (int j = 1; j < path.size(); j++)
            if (head.entries[path.size() - 1 - j] != path.get(j).entry || path.get(j).cost != 0) return false;
        return true;
    }

    // Allow one repair just below the beam's output quota. For clean
    // spellings, require strong evidence over a literal parse. Beyond
    // two words only a missing retroflex h on the last word qualifies.
    private boolean viableRepair(List<Edge> path, boolean parsable, double lm, double leading,
                                 List<Candidate> proposed, String in) {
        if (parsable && path.size() >= 3 && path.get(0).cost > 0 && lm + 4 >= leading
                && !proposed.isEmpty() && sameRepair(path, proposed.get(0))) return true;
        if (in.length() > WordRepair.MAX_LENGTH || parsable && lm < leading) return false;
        if (parsable && path.size() > 2) {
            Edge last = path.get(0);
            if (last.cost == 0 || last.entry < 0 || lm < leading + 3.5) return false;
            String py = sylNames.get(syls.get(last.entry)[0]);
            int at = path.get(1).end;
            if (py.length() < 3 || py.charAt(1) != 'h' || !in.startsWith(py.substring(2), at+1)) return false;
        }
        int changed = -1, length = 0;
        boolean anchor = false;
        for (Edge part : path) {
            if (part.entry < 0 || part.nAbbrev != 0 || part.tail || part.alternate != null
                    || part.cost > 1.3 || freq[part.entry] < 16) return false;
            if (part.cost > 0) {
                if (changed >= 0) return false;
                changed = part.entry;
            } else if (freq[part.entry] >= 3500) anchor = true;
            length += words.get(part.entry).length();
        }
        if (changed < 0 || length == path.size() || parsable && (!anchor || lm < -5.25 * length))
            return false;
        // A one-character correction or a two-part path generates many
        // near-identical variants. Leave room for another syllable split.
        if (parsable && path.size() > 2 && (length < 5 || words.get(changed).length() == 1)) return false;
        if (path.size() == 2 || words.get(changed).length() == 1) {
            int copies = 0;
            for (Candidate old : proposed) {
                if (!old.corrected) continue;
                for (int id : old.entries)
                    if (id == changed && ++copies >= 2) return false;
            }
        }
        return true;
    }

    private ArrayList<Candidate> queryCore(Lattice graph, LastInitial last, DailyWords.Scores scores,
                                           WordRepair.Query edits, boolean abbreviatedOpening, Prefixes prefixes) {
        String in = graph.input;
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
        buildLattice(graph);
        @SuppressWarnings("unchecked") ArrayList<Edge>[] edges = new ArrayList[n + 1];
        for (int i = 0; i <= n; i++) edges[i] = new ArrayList<>();
        ArrayList<Seg> segs = new ArrayList<>();
        WordPack[] packs = privacy ? new WordPack[]{general.terms}
                : new WordPack[]{general.terms, queryPack, personal.terms};
        for (int s = 0; s < n; s++) if (in.charAt(s) != '\'') {
            edges[s] = edgesFrom(graph, s, segs, phrase);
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
                && (t9 || parsable || !shortAlignment(graph.rows)) ? (mixedNine ? .67 : SENTENCE) : 0;
        // A chat-trained character backoff can turn well-attested
        // terms into a chain of individually common syllables. Let the
        // dictionary carry more of the score on complete readings.
        boolean wholeNine = blend > 0 && t9 && !mixedNine && fullNineSpelling(in);
        if (blend > 0 && (parsable || wholeNine)) blend = wholeNine ? .41 : .31;
        double lengthBonus=mixedNine ? .90 : !parsable && !t9 ? MIXED_CHAR : FULL_CHAR;
        if (phrase && blend==0) {
            blend=curPure ? .73 : .69;
            lengthBonus=curPure ? 1.80 : 2.50;
        }
        @SuppressWarnings("unchecked") ArrayList<St>[] dp = new ArrayList[n + 1];
        for (int i = 0; i <= n; i++) dp[i] = new ArrayList<>();
        dp[0].add(new St(0, 0, -1, -1, null));
        EndScores finish = n >= 2 && in.charAt(0) != '\'' && sentenceLimit <= EndScores.BUCKETS
                ? new EndScores(sentenceLimit, width) : null;
        String[] previous = new String[width];
        int[] same = new int[width];
        double[][] step = new double[width][2];
        Left[] states=new Left[width];
        for (int j=0;j<width;j++) states[j]=new Left();
        ensureCaches();
        for (int i = 0; i < n; i++) {
            if (dp[i].isEmpty()) continue;
            // All paths to this cut are settled, even at an explicit separator.
            // A linked last initial can earn an extra slot beyond the quota.
            LastInitial ending = null;
            if (last != null) {
                if (i == last.cut) ending = last;
                else if (last.retro != null && i == last.retro.cut) ending = last.retro;
            }
            if (ending != null) anchor(ending, dp);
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
            if (finish != null) finish.startCut();
            PredictionModel.Bucket links = t9 && preferChat && ending != null
                    ? dialogue.transitions(ending.text) : null;
            for (Edge e : edges[i]) {
                if (Double.isInfinite(suf[e.end])) continue;
                // Every incoming path uses the same reading and unigram.
                double base=e.overlay==null ? spellingPrior(e,singleCode && (i>0 || e.end<n)) : 0;
                // Only multi-word paths count towards the sentence quota.
                boolean finalWord = e.end == n && i > 0 && finish != null;
                boolean linked = finalWord && links != null && e.tail && e.entry >= 0
                        && links.count(words.get(e.entry)) > 0;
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
                            if (wholeNine && e.nAbbrev == 0 && !e.tail && term.length() >= 2) {
                                ws[0] += multiWordBonus;
                                // A shared character at a boundary can be
                                // intentional (学校 + 校长). Require two
                                // independent words and repeated key groups.
                                String left = previous[k];
                                if (e.end == n && i > 0 && left != null && left.length() == 2
                                        && term.length() == 2 && !left.equals(term) && context.isEmpty()
                                        && term.charAt(0) == left.charAt(1) && freq[e.entry] >= 32) {
                                    String first = sylDigits.get(syls.get(e.entry)[0]);
                                    if (first.length() >= 3 && in.startsWith(first, i-first.length()))
                                        ws[0] += 1.8;
                                }
                            }
                            double lm = sentence.score(st.history, term);
                            double interpolation = blend;
                            if (wholeNine || parsable) {
                                if (term.length() == 1) {
                                    interpolation = .56;
                                    ws[0] -= .65;
                                }
                                if (i > 0 && e.cost == 0 && lm > ws[1]) {
                                    double support = Math.max(0., Math.min(1., (lm / term.length() + 5.) * .5));
                                    interpolation += support * (SENTENCE - interpolation);
                                }
                            }
                            double change = interpolation * (lm - ws[1]);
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
                    double score = st.score + ws[0];
                    if (finalWord) {
                        if (k == 0) finish.sample(word(e), score);
                        if (!finish.retain(k, score, linked)) continue;
                    }
                    push(width, dp[e.end], e.end == n, score, st.lm + ws[1], i, k, e);
                }
            }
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
        // The standalone word repair index stops at MAX_LENGTH. A
        // longer beam can still have an already repaired final word.
        boolean repairedTail = n > WordRepair.MAX_LENGTH && parsable && correction && fuzzyLattice
                && assistTyping() && !dp[n].isEmpty() && dp[n].get(0).via != null && dp[n].get(0).via.cost > 0;
        int repairs = !privacy && !t9 && !curPure && (edits != null || repairedTail) && n >= 6 && !longPath ? 2 : 0;
        int inspected = 0;
        boolean checkLiteral = parsable && exactWords != null;
        for (St st : dp[n]) {
            inspected++;
            ent.clear();
            St cur = st;
            while (true) {
                if (cur.via != null) ent.add(cur.via);
                if (cur.bi < 0) break;
                cur = dp[cur.bi].get(cur.bk);
            }
            if (ent.isEmpty()) continue;
            // dp[n] is sorted. Beyond the quota retain the first path per
            // unseen edge and at most two high-confidence one-edit repairs.
            Edge first=ent.get(ent.size()-1);
            boolean repair = repairs > 0 && seenSent.size() >= sentenceLimit && inspected <= REPAIR_WINDOW
                    && ent.size() >= 2 && st.score >= dp[n].get(0).score - 10
                    && viableRepair(ent, parsable, st.lm, dp[n].get(0).lm, cands, in);
            if (repair && checkLiteral) {
                checkLiteral = false;
                if (!exactWords.lookup(in, false).isEmpty()) {
                    repairs = 0;
                    repair = false;
                }
            }
            if (!repair && seenSent.size()>=limit && (first.entry<0 || bestByFirst.containsKey(first))) continue;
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
            if ((ent.size() > 1 || extension) && (repair || seenSent.size()<sentenceLimit || t9 && preferChat && last!=null
                    && seenSent.size()<nbest+5 && linkedEnding(last,st,text)) && seenSent.add(text)) {
                if (repair) repairs--;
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
            double partial = e.end < n ? partialPenalty : 0;
            String w = words.get(e.entry);
            Object[] p = bestByFirst.get(e);
            double est; String evalText; double lmPart;
            if (p != null) { est = (Double) p[0]; evalText = (String) p[1]; lmPart = (Double) p[2]; }
            else {
                double[] ws = wordScore(prev0, e, now, singleCode && e.end < n);
                est = ws[0] + suf[e.end] - gap;
                evalText = w;
                lmPart = ws[1];
            }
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

    // Keep these entry points for existing evaluation tools.
    public static double keyDistance(char a, char b) { return KeyGeometry.distance(a, b); }
    public static float[] keyPos(char c) {
        KeyGeometry.Center p = KeyGeometry.center(c);
        return p == null ? null : new float[]{p.x, p.y};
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
            String adjacent = KeyGeometry.neighbours(c);
            for (int j = 0; j < adjacent.length(); j++) {
                char d = adjacent.charAt(j);
                double dist = KeyGeometry.distance(c, d);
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
                Short id = sylId.get(piece);
                // IDs reserved for expansion do not create ordinary word
                // edges. A spurious full parse (den + hai + zi) would
                // otherwise suppress real alternatives and typo repairs.
                // Where interjections are allowed, a vowel-free syllable
                // like hng still enables a medial repair (sahng → shang).
                if (id != null && (id < rareStart || id >= rareEnd || i == 0 && j == n
                        || in.indexOf('\'') >= 0 || allowInterjection && isVowelless(piece))
                        && (allowInterjection || !isVowelless(piece))) reach[j] = true;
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
            String adjacent = KeyGeometry.neighbours(c);
            for (int j = 0; j < adjacent.length(); j++) {
                char d = adjacent.charAt(j);
                double dist = KeyGeometry.distance(c, d);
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

    private void buildSylPrefixFreq(int priorSyllables) {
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
        // Optional character-only readings have no key frequencies.
        // Smoothing them would change the next key for e.g. nu vs nv.
        for (int i = 0; i < priorSyllables; i++) {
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
        for (int i = 0; i < priorSyllables; i++) {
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

    private static final HashSet<String> T9_INIT = new HashSet<>();
    static { for (String s : "2 3 4 5 6 7 8 9 94 24 74".split(" ")) T9_INIT.add(s); }
    private final ArrayList<String> sylDigits = new ArrayList<>();
    private final HashSet<String> t9Codes = new HashSet<>();
    private final HashSet<String> t9Prefixes = new HashSet<>();
    private final HashMap<String, int[]> byInitT9 = new HashMap<>();
    private final HashMap<String, ArrayList<String>> t9SylByCode = new HashMap<>();
    private final HashMap<String, int[]> byCodeT9 = new HashMap<>();

    private String digitCode(Seg part) {
        if (part.digits) return part.text;
        // A locked syllable can be a letter segment in numeric mode.
        return part.sid >= 0 ? sylDigits.get(part.sid) : toT9(part.text);
    }

    // Used both during the initial build and when a personal word is
    // learned. A forgotten path can leave bits set, never a false miss.
    private String indexDigitCode(short[] reading) {
        StringBuilder key = new StringBuilder();
        int full = 1, initials = 7;
        for (int i = 0; i < reading.length; i++) {
            if (i > 0) key.append('\'');
            String digits = sylDigits.get(reading[i]);
            key.append(digits);
            if (i + 1 == reading.length) break;
            full = full * 521 + digits.hashCode();
            initials = initials * 31 + digits.charAt(0);
            longerDigits.set(digitBit(full));
            longerDigits.set(digitBit(initials));
        }
        return key.toString();
    }

    static boolean isDigit(char c) { return KeyGeometry.isDigit(c); }
    static char t9Digit(char c) { return KeyGeometry.t9Digit(c); }
    public static String toT9(String s) { return KeyGeometry.toT9(s); }

    // Search the existing dictionary by its syllable-separated key. Stop
    // conservatively at the work limit. Callers pass validated digits.
    private boolean literalNineWord(String code, int from, String prefix, int[] remaining) {
        if (--remaining[0]<0) return true;
        for (int j=Math.min(from+maxSylLen,code.length()); j>from; --j) {
            String part=code.substring(from,j);
            if (!t9Codes.contains(part)) continue;
            String path=from==0 ? part : prefix+"'"+part;
            if (j==code.length() ? byCodeT9.containsKey(path) : literalNineWord(code,j,path,remaining))
                return true;
        }
        return false;
    }

    // Complete syllables are protected, even after lexical beam pruning.
    // Only implausible long assemblies can also request aligned alternatives.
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
        prefixMatch.clear();
        matches.clear();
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
            String k = indexDigitCode(syls.get(id));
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
        String keys = literalKeys(raw);
        return t9 ? keys : foldUmlaut(keys);
    }

    private String literalKeys(String raw) {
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
            if (TypingRules.DIGITS.charAt(i) == d.charAt(0) && seen.add(String.valueOf(c))) out.add(String.valueOf(c));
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

    private List<Candidate> secondaryReadings(String code) {
        return code.length() == 4 && assistTyping() && preferChat && offerNext && offerStarters
                && pending.isEmpty() && context.isEmpty() && isPureInitials(code)
                ? new ArrayList<>(4) : null;
    }

    // A four-letter abbreviation may also spell an idiom. Leave the
    // idiom, exact terms, personal choices and cuts where they are.
    private void shareLetters(List<Candidate> row, List<Candidate> extra, Origin origin) {
        if (extra.isEmpty() || row.size() < 9 || maxCandidates < 9) return;
        // Keep the usual last slot unless a quotation also takes up space.
        boolean classic = false;
        for (int i = 0; i < 7; i++) if (row.get(i).classic) classic = true;
        int slot = -1;
        for (int i = classic ? 8 : 7; i >= 4; i--) {
            Candidate p = row.get(i);
            if (p.consumed != 4 || p.omitted != 4 || p.text.length() != 4 || p.entries.length <= 1
                    || p.classic || p.chatRank || p.extra != null || p.exactTail != null || p.isSymbol()
                    || p.completion || p.corrected || p.continued || protectChoice(p) || frequency(p.text) > 0
                    || p.text.regionMatches(0, p.text, 2, 2)) continue;
            slot = i;
            break;
        }
        if (slot < 0) return;
        next: for (Candidate c : extra) {
            if (!ReviewHistory.eligible(c.text) || protectChoice(c)) continue;
            for (int i = 0; i < row.size(); i++) {
                Candidate old = row.get(i);
                if (!old.text.equals(c.text)) continue;
                if (i < 9 || old.consumed != 4 || old.corrected || old.completion || old.classic
                        || old.exactTail != null || protectChoice(old)) continue next;
                Collections.swap(row, slot, i);
                return;
            }
            if (row.size() >= maxCandidates + MAX_EXACT_TAIL) return;
            c.origin = origin;
            c.alternative = true;
            c.score = row.get(slot).score;
            Candidate displaced = row.set(slot, c);
            row.add(9, displaced);
            return;
        }
    }

    private boolean rankAligned(String code, List<Candidate> list, boolean backup, List<Candidate> extra) {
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
        if (left.isEmpty() && !offerStarters || backup && sensitiveContext(left)) return false;
        Candidate head=list.get(0);
        if (compactReading(code,head)) return false;
        ArrayList<String> seeds=new ArrayList<>();
        boolean classic = false;
        for (int i=0;i<Math.min(8,list.size());i++) {
            Candidate c=list.get(i);
            if (extra != null && c.classic && c.text.length() == 4 && c.omitted == 4 && c.consumed == 4
                    && !protectChoice(c)) {
                classic = true;
                continue;
            }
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
        if (classic) {
            // Reuse the aligned scores without a second word model pass.
            // The original ranking, including the leading idiom, is final.
            if (pool.get(0).score >= -21) extra.add(pool.get(0));
            return false;
        }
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
            if (extra != null) {
                for (Candidate c : pool) if (c.score >= -21) extra.add(c);
            }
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
        // A common three-syllable word followed by a question or modal
        // particle can be absent from the independent sentence encoder.
        // Keep it visible. Only a frequent short question supported by
        // the character model can displace a generated combination.
        Candidate spoken = null;
        if (left.isEmpty() && code.length() >= 4 && code.length() <= 6) {
            for (int i = 0; i < Math.min(5, list.size()); i++) {
                Candidate c = list.get(i);
                if (c.corrected || c.completion || c.entries.length != 2 || c.consumed != code.length()
                        || c.text.length() != code.length() || c.omitted != code.length()) continue;
                int first = c.entries[0];
                if (words.get(first).length() == code.length() - 1 && freq[first] >= 32
                        && endsWithParticle(c.text) && !protectChoice(c)) {
                    spoken = c;
                    break;
                }
            }
        }
        // Both scores are log probabilities, but over different spaces.
        // Keep the old tail in order below the promoted shortlist.
        double floor=pool.get(n-1).score, lead=head.score;
        for (int j=0;j<n;j++) {
            Candidate c=pool.get(j);
            for (int i=list.size()-1;i>=0;i--) if (list.get(i).text.equals(c.text)) list.remove(i);
            c.score=lead+(c.score-floor);
            list.add(j,c);
        }
        if (spoken != null) {
            int old = 0;
            while (old < list.size() && !list.get(old).text.equals(spoken.text)) old++;
            Candidate top = list.get(0);
            boolean question = freq[spoken.entries[0]] >= 128
                    && "吗呢吧".indexOf(spoken.text.charAt(spoken.text.length() - 1)) >= 0
                    && top.entries.length >= 2 && !endsWithParticle(top.text) && frequency(top.text) == 0
                    && sentence != null && sentence.score(0, spoken.text) >= sentence.score(0, top.text);
            int slot = question ? 0 : 2;
            if (old > slot && old < list.size()) {
                Candidate c = list.remove(old);
                c.score = question ? Math.nextUp(list.get(0).score) : list.get(1).score;
                list.add(slot, c);
            }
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
        // A confident, fully spelled ending is stronger than several
        // unrelated short homophones on the same digits. The daily model
        // can still disambiguate the words preceding that ending.
        Candidate ending = t9 && full.isEmpty() && preferChat && !privacy && k > 1
                && cands.get(0).score - cands.get(1).score >= 1 && longEnding(cands.get(0))
                ? cands.get(0) : null;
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
        Candidate original = cands.get(0);
        Collections.sort(cands.subList(0, k), BY_CAND);
        if (paths && daily!=null && offerNext && preferChat && !privacy && leader==null && habitual==null)
            rerankPaths(cands,k,full,profile!=null && (!profile.blank || full.isEmpty() && profile.pure)
                    && assistTyping());
        // Distinguish genuine corrections from homophones of the same
        // repair. Avoid flipping between the two async passes on a near
        // tie where the initial two-character word has stronger support.
        Candidate winner = cands.get(0);
        if (leader == null && !t9 && full.isEmpty() && !privacy && preferChat && sentence != null
                && original != winner && original.corrected && winner.corrected
                && original.score + .3 >= winner.score && original.consumed == winner.consumed
                && original.entries.length == 1 && winner.entries.length == 1
                && original.text.length() == 2 && winner.text.length() == 2
                && !protectChoice(winner) && !protectChoice(original)
                && sentence.score(0, original.text) >= sentence.score(0, winner.text) + .75
                && pinyinOf(original).equals(pinyinOf(winner))) leader = original;
        // When scores are almost tied and the user habitually abbreviates, keep the
        // first on-screen whole-word match stable across the asynchronous rerank.
        if (habitual != null && habitual.score + .42*profile.habit >= cands.get(0).score)
            leader = habitual;
        if (ending != null && ending != cands.get(0) && ending.score + 3 >= cands.get(0).score
                && !longEnding(cands.get(0)) && !protectChoice(cands.get(0)))
            leader = ending;
        if (leader != null && leader != cands.get(0)) {
            leader.score = Math.nextUp(cands.get(0).score);
            cands.remove(leader);
            cands.add(0, leader);
        }
    }

    // Structural particles are much less frequent than 的. Allow the
    // usual frequency adjustment if the enabled dictionary confirms
    // the construction. Never substitute text or force this reading.
    private boolean supportedParticle(String head, String text) {
        int i = 0;
        while (i < head.length() && head.charAt(i) == text.charAt(i)) i++;
        if (i == 0 || i >= head.length() - 1 || head.charAt(i) != '的'
                || !head.regionMatches(i + 1, text, i + 1, head.length() - i - 1)) return false;
        if (text.charAt(i) == '地')
            return i >= 2 && compound(text.substring(i - 2, i + 1));
        return text.charAt(i) == '得' && compound(text.substring(i - 1, i + 1))
                && compound(text.substring(i, i + 2));
    }

    private boolean longEnding(Candidate c) {
        if (c.entries.length == 0 || c.omitted != 0 || c.corrected || c.completion
                || c.extra != null || c.entered != null || c.classic || protectChoice(c)) return false;
        int id = c.entries[c.entries.length - 1];
        return id < baseEntries && words.get(id).length() >= 4 && freq[id] >= 32;
    }

    // Keep spelling, correction and learning evidence. The path model
    // compares existing choices only. Completions are inserted separately.
    private void rerankPaths(List<Candidate> cands,int k,String full,boolean initials) {
        if (full.isEmpty() && !offerStarters) return;
        int n=Math.min(k,initials ? DailyPaths.MAX_PATHS : 8);
        // Even when the first syllable has no left context, words after
        // the edit can distinguish homophones of the same repair. Compare
        // only that reading. A different spelling must not steal its rank.
        boolean repaired = full.isEmpty() && !t9 && cands.get(0).corrected;
        if (repaired) {
            if (cands.get(0).text.length() < 3 || n < 2) return;
            String reading = pinyinOf(cands.get(0));
            if (reading.isEmpty() || protectChoice(cands.get(0))) return;
            int same = 1;
            while (same < n && cands.get(same).corrected && reading.equals(pinyinOf(cands.get(same)))
                    && !protectChoice(cands.get(same))) same++;
            n = same;
        }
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
        if (repaired) weight = .9;
        double scale = Math.min(1, alpha / .3);
        double mix = weight * scale;
        int first = 0;
        for (int i = 0; i < n; i++) {
            Candidate c = cands.get(i);
            c.score += mix * (scores[i] + (initials ? 4.5 : 4) * c.evalText.length());
            if (c.score > cands.get(first).score) first = i;
        }
        Candidate lead = cands.get(first);
        // The lexical beam and both language models already count common
        // characters. Discount the overlap only between readings of equal
        // length. On nine keys, settle the spelling before comparing
        // homophones so another reading cannot take a free bonus.
        int length = lead.evalText.length();
        if (sentence != null && !initials && length >= 3 && lead.omitted == 0
                && lead.entries.length > 1 && !protectChoice(lead)) {
            // At a cold start neither model should lose to a rare
            // homophone on frequency alone. Compare their unadjusted log
            // scores. Allow four nats per character in each model (as in
            // the length adjustment above) and a 20-nat margin for the
            // phrase. Keep the wider search for unfamiliar technical terms.
            double evidence = !repaired && full.isEmpty()
                    ? scores[first] + sentence.score(0, lead.evalText) : Double.NEGATIVE_INFINITY;
            boolean familiar = evidence >= -8. * length - 20.;
            double prior = sentence.frequencyOverlap(lead.evalText);
            double gain = scale * (full.isEmpty() ? .85 : .7);
            String reading = t9 ? pinyinOf(lead) : null;
            for (int i = 0; i < n; i++) {
                Candidate c = cands.get(i);
                if (c == lead || c.omitted != 0 || c.evalText.length() != length
                        || t9 && !reading.equals(pinyinOf(c))) continue;
                double discount = prior - sentence.frequencyOverlap(c.evalText);
                if (discount > 0 && familiar) {
                    if (endsWithParticle(lead.evalText) && lead.evalText.regionMatches(
                            0, c.evalText, 0, length - 1)) continue;
                    if (c.entries.length >= lead.entries.length
                            && scores[i] + sentence.score(0, c.evalText) <= evidence
                            && !supportedParticle(lead.evalText, c.evalText)) continue;
                }
                c.score += gain * discount;
            }
        }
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
        SelectResult result = selectDeferred(raw, c, learn, adjust && t9);
        if (adjust && result.receipt != null) {
            String code = norm(raw);
            result.receipt.choiceKind = choiceKind(code, mayBeIncomplete(code));
        }
        acknowledge(result);
        return result;
    }

    SelectResult selectDeferred(String raw, Candidate c, boolean learn) {
        return selectDeferred(raw, c, learn, false);
    }

    private SelectResult selectDeferred(String raw, Candidate c, boolean learn, boolean choseDigits) {
        drainOps();
        String typed = literalKeys(raw);
        String in = t9 ? typed : foldUmlaut(typed);
        if (c.isSymbol()) {
            if (!current(c) || !in.equals(c.symbolInput) || in.length() != raw.length())
                return new SelectResult(null, typed);
            // 保留此前分段点选的汉字，但不把“字词 + 符号”造词或写进训练历史。
            String value = pendingText() + c.text;
            cancelPending();
            pushContext(value, null);
            return new SelectResult(value, "");
        }
        if (c.prediction) {
            if (!raw.isEmpty() || !current(c) || !pending.isEmpty()
                    || !predictionAllowed(context))
                return new SelectResult(null, typed);
            SelectResult result = new SelectResult(c.text, "");
            if (learn && !privacy)
                result.receipt = new Receipt(conversation.generation(),context, learnPrev(), scene, c.text,
                        c.semantic && c.extra!=null ? c.extra : inferReading(c.text),
                        Collections.singletonList(c.text), false);
            sessionWord = c.text;
            setContext(context + c.text);
            return result;
        }
        if (in.isEmpty() || (c.completion || c.chatRank || c.partialPick || c.continued
                || c.origin != null && (c.origin.picked != null || pendingPick != null)) && !current(c)
                || c.partialPick && c.consumed >= in.length()
                || c.nineInput!=null && !raw.equals(c.nineInput)
                || c.exactTail!=null && c.phraseInput!=null && (!current(c) || c.origin.nine!=t9)
                || c.phraseInput!=null && (!in.equals(c.phraseInput) || raw.length()!=in.length()))
            return new SelectResult(null, typed);
        int start=pending.size();
        if (c.rare) {
            if (!current(c) || !rareInitial(c, in) && new WordPack.Term(c.text,c.extra,1).matchFull(in,0,t9)<0)
                return new SelectResult(null, typed);
            pending.add(selectedRare(c));
        } else {
            if ((c.extra != null || c.completion) && c.consumed != in.length()) return new SelectResult(null, typed);
            for (int id : c.entries) pending.add(id);
        }
        String remaining = PinyinDraft.remaining(in, c.consumed);
        if (!remaining.isEmpty()) {
            pendingPick = new PendingPick(this, start, c, remaining, in);
            // The next decode uses the canonical reading. The editor and
            // undo history must keep the letters the user actually typed.
            return new SelectResult(null, typed.substring(in.length() - remaining.length()));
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
        // A dictionary term offered via several aligned paths is still
        // one choice. Store its ordinary count, not a new custom phrase.
        if (choseDigits && pendingPick == null && selected.size() > 1 && in.length() >= 3 && in.length() <= 8
                && keypadDigits(in) && !c.continued && c.text.contentEquals(text) && alignedChoice(c, in)
                && ReviewHistory.eligible(c.text) && !WordPack.suppressedWords.contains(c.text)
                && (fields != null && fields.contains(c.text) || phrases != null && phrases.contains(c.text)
                || exactWords != null && listedTerm(exactWords.lookup(pinyinOf(c), false), c.text))) {
            selected = Collections.singletonList(c.text);
        }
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

    private void replaceContext(String text) {
        contextRevision++;
        context = text.length() > CONTEXT_CHARS ? text.substring(text.length() - CONTEXT_CHARS) : text;
        contextSensitive = null;
        if (semanticFocus!=null) semanticFocus.selection.clearEvidence();
        semanticFocus=null;
        semanticQuery=null;
        semanticLead=null;
    }

    private void pushContext(String text, String last) {
        replaceContext(context + text);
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
        if (text == null) text = "";
        if (text.isEmpty() && daily != null) daily.clear();
        replaceContext(text);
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
        if (k>=12 && out.size()>=12 && scores!=null && semantics!=null && queryPack.after(context).isEmpty()) {
            SemanticOffers offers=semantic("",scores,out,null);
            if (offers!=null) {
                balanceNext(out,scores,offers.zero());
                semanticLead=out.get(0).text;
            }
        }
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
            double score = Math.log(mass) + userGain(prev,word,lm,now,null,scores.length>4 ? mass : 0);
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
                double score=Math.min(ceiling,Math.log(mass)+userGain(prev,word,lm,now,null,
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
