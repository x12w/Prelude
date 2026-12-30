package com.shurufa.ime;

import java.io.*;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.CRC32;

import static com.shurufa.ime.PredictionProbe.check;
import static com.shurufa.ime.PredictionTests.*;

/** Validate the optional row-indexed prior, isolation, and real cold-start ordering. */
final class FrequencyTests {
    private static int crc(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return (int)crc.getValue();
    }

    private static byte[] model(byte[] lex, int... gains) throws IOException {
        byte[] data = new byte[gains.length];
        for (int i=0; i<gains.length; i++) data[i] = (byte)gains[i];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DataOutputStream stream = new DataOutputStream(out)) {
            stream.writeBytes("PFQ1");
            stream.writeInt(data.length);
            stream.writeInt(crc(lex));
            stream.writeInt(crc(data));
            stream.write(data);
        }
        return out.toByteArray();
    }

    private static Engine load(byte[] lex, byte[] weights) throws IOException {
        Engine engine = new Engine();
        engine.load(new ByteArrayInputStream(lex), new ByteArrayInputStream(new byte[0]), weights==null ? null : new ByteArrayInputStream(weights));
        return engine;
    }

    private static void files() throws IOException {
        byte[] lex = bytes("灏\thao\t500\n好\thao\t100\n");
        byte[] ok = model(lex, -64, 16);
        Engine tuned = load(lex,ok);
        check(typed(tuned,"hao").text.equals("好"),"strong rare discount");
        check(tuned.unigram("灏") > tuned.unigram("好"),"specialist statistics unchanged");
        tuned.preferChat=false;
        check(typed(tuned,"hao").text.equals("灏"),"formal mode opts out of negative gains too");
        byte[] damaged = ok.clone();
        damaged[damaged.length-1] ^= 32;
        for (byte[] bad : new byte[][]{null, new byte[0], damaged, Arrays.copyOf(ok,ok.length-1),
                Arrays.copyOf(ok,ok.length+1), model(lex,-97,0), model(lex,0,33), model(lex,-64),
                model(bytes("好\thao\t100\n灏\thao\t500\n"),-64,16)}) {
            check(typed(load(lex,bad),"hao").text.equals("灏"),"fall back without partial calibration");
        }
        byte[] pair = bytes("假期\tjia qi\t120\n加气\tjia qi\t100\n");
        Engine e = load(pair,model(pair,0,16));
        check(typed(e,"jiaqi").text.equals("加气"),"ordinary exact word");
        e.preferChat=false;
        check(typed(e,"jiaqi").text.equals("假期"),"live formal preference");
        e.preferChat=true;
        check(typed(e,"jiaqi").text.equals("加气"),"no stale spelling cache");
    }

    private static void order(List<Engine.Candidate> row, String common, String rare) {
        List<String> values = text(row);
        check(values.contains(common) && values.indexOf(common)<values.indexOf(rare),
                "retain "+rare+" after "+common+" "+values.subList(0,Math.min(12,values.size())));
    }

    /** One character can have more than one pronunciation on the same T9 code. */
    private static void exact(Engine e, boolean nine) throws IOException {
        Map<String,Set<String>> codes=new TreeMap<>();
        Map<String,Set<String>> readings=new TreeMap<>();
        try (BufferedReader in=new BufferedReader(new InputStreamReader(
                new FileInputStream(new File(System.getProperty("data"),"lexicon.tsv")), "UTF-8"))) {
            String line;
            while ((line=in.readLine())!=null) {
                if (line.indexOf('	')!=1) continue;
                String name=line.substring(2,line.indexOf('	',2));
                String key=nine ? Engine.toT9(name) : name;
                String character=line.substring(0,1);
                codes.computeIfAbsent(key,k->new HashSet<>()).add(character);
                readings.computeIfAbsent(nine ? Engine.ueSpelling(name) : name,k->new HashSet<>()).add(character);
            }
        }
        e.t9=nine;
        int variants=0;
        for (Map.Entry<String,Set<String>> group:codes.entrySet()) {
            String code=group.getKey();
            e.resetSession("");
            List<Engine.Candidate> first=e.query(code,false);
            List<Engine.Candidate> ranked=e.rerankCopy(first);
            for (List<Engine.Candidate> row:Arrays.asList(first,ranked)) {
                Set<String> full=new HashSet<>();
                for (Engine.Candidate c:row) if (c.consumed==code.length() && c.text.length()==1)
                    check(full.add(c.text),"duplicate full character "+code+" "+c.text);
                Set<String> missing=new HashSet<>(group.getValue());
                missing.removeAll(full);
                check(missing.isEmpty(),"full spelling lost "+code+" "+missing);
            }
            // A single T9 code may merge two pronunciations of one character.
            // Each exact reading tab must independently restore that character.
            for (Engine.Group tab : e.expandPrefixes(code,ranked)) {
                if (!code.equals(nine ? Engine.toT9(tab.label) : tab.label)) continue;
                Set<String> expected=readings.remove(tab.label);
                if (expected==null) continue;
                Set<String> seen=new HashSet<>();
                for (Engine.Candidate item:tab.items) {
                    check(seen.add(item.text),"duplicate in "+tab.label+" "+item.text);
                    expected.remove(item.text);
                }
                check(expected.isEmpty(),"missing from "+tab.label+" "+expected);
            }
            variants+=group.getValue().size();
        }
        check(readings.isEmpty(),"unreachable exact tabs "+readings.keySet());
        System.out.println((nine ? "Nine-key" : "Pinyin")+" exact coverage "+codes.size()+" codes, "+variants+" characters");
    }

    // -DallReadings=true checks every single-character reading in both
    // shipped tables. The regular audit covers boundaries and collisions.
    private static void firstReadings(Engine e) throws IOException {
        Map<String,Set<String>> readings = new TreeMap<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new FileInputStream(new File(System.getProperty("data"),"lexicon.tsv")), "UTF-8"))) {
            for (String line; (line = in.readLine()) != null;) {
                if (line.indexOf('\t') != 1) continue;
                String key = line.substring(2,line.indexOf('\t',2));
                readings.computeIfAbsent(key,k -> new HashSet<>()).add(line.substring(0,1));
            }
        }
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new FileInputStream(new File(System.getProperty("prediction"),"rare.tsv")), "UTF-8"))) {
            for (String line; (line = in.readLine()) != null;) {
                int end = line.indexOf('\t'), space = line.indexOf(' ');
                if (end < 1 || space >= 0 && space < end) continue;
                readings.computeIfAbsent(line.substring(0,end),k -> new HashSet<>())
                        .addAll(Arrays.asList(line.substring(end + 1).split(" ")));
            }
        }
        // Both spellings must also expose characters found only in rare.tsv.
        for (String key : new String[]{"lve","nve"})
            readings.computeIfAbsent(Engine.ueSpelling(key),k -> new HashSet<>()).addAll(readings.get(key));
        if (!Boolean.getBoolean("allReadings")) readings.keySet().retainAll(Arrays.asList(
                "a","e","o","shi","xi","chua","lue","nue","den","eng","fiao","hng","len","nun"));
        int before = e.entryCount(), checked = 0;
        for (int mode = 0; mode < 5; mode++) {
            e.t9 = mode >= 2;
            String rest = e.t9 ? Engine.toT9("yige") : "yige";
            for (Map.Entry<String,Set<String>> reading : readings.entrySet()) {
                e.resetSession("");
                String label = e.t9 ? Engine.ueSpelling(reading.getKey()) : reading.getKey();
                String key = mode == 2 || mode == 3 ? Engine.toT9(label) : label;
                String code = key + (mode == 0 || mode == 2 ? "" : "'") + rest;
                List<Engine.Candidate> row = e.query(code,false);
                check(!row.isEmpty(), "no way to open the grid for " + code);
                Set<String> seen = new HashSet<>(), missing = new HashSet<>(reading.getValue());
                for (Engine.Group group : e.expandPrefixes(code,row)) if (group.label.equals(label)) {
                    for (Engine.Candidate item : group.items) {
                        int end = item.consumed;
                        if (end < code.length() && code.charAt(end) == '\'') end++;
                        check(e.current(item) && seen.add(item.text) && end == code.length() - rest.length(),
                                "stale, duplicate or misaligned " + code + " " + item.text);
                        missing.remove(item.text);
                    }
                }
                check(missing.isEmpty(), "missing first reading " + code + " " + label + " " + missing);
                checked += reading.getValue().size();
            }
        }
        check(e.entryCount() == before, "browsing reading tabs must not add dictionary entries");
        System.out.println("First readings " + readings.size() + " spellings, " + checked + " character checks");
    }

    static void run(Engine e) throws Exception {
        files();
        e.user.clear();
        e.resetSession("");
        firstReadings(e);
        for (boolean nine : new boolean[]{false,true}) {
            exact(e,nine);
            e.resetSession("");
            for (String[] test : new String[][]{{"hao","豪","灏"},{"hao","浩","灏"},{"ren","仁","紝"}}) {
                String code = nine ? Engine.toT9(test[0]) : test[0];
                List<Engine.Candidate> early=e.query(code,false);
                order(early,test[1],test[2]);
                order(e.rerankCopy(early),test[1],test[2]);
                if (!nine) order(e.expand(code).get(1).items,test[1],test[2]);
                else if ("ren".equals(test[0])) {
                    List<Engine.Candidate> all=e.expand(code).get(0).items;
                    order(all,test[1],test[2]);
                    check(all.size()>e.maxCandidates && all.size()<=e.maxCandidates+Engine.MAX_NINE_TAIL,
                            "low frequency exact nine-key characters have a bounded appendix");
                    HashSet<String> seen=new HashSet<>();
                    for (Engine.Candidate c:all) check(seen.add(c.text),"no duplicate nine-key "+c.text);
                    Engine.Candidate tail=all.get(text(all).indexOf(test[2]));
                    Engine.SelectResult chosen=e.select(code,tail,false,false);
                    check(test[2].equals(chosen.commit) && chosen.remaining.isEmpty(),"exact nine-key tail selectable");
                    e.resetSession("");
                }
            }
            if (nine) {
                for (String[] pair : new String[][]{{"nue","虐"},{"lue","略"}}) {
                    for (String input : new String[]{Engine.toT9(pair[0]), pair[0]}) {
                        boolean found=false;
                        for (Engine.Group group : e.expand(input)) {
                            if (pair[0].equals(group.label) && text(group.items).contains(pair[1])) found=true;
                        }
                        check(found,"T9 ue exact reading group "+input);
                    }
                }
                for (boolean chat : new boolean[]{false,true}) {
                    e.preferChat=chat;
                    List<Engine.Group> groups=e.expand("736");
                    Engine.Group ren=null;
                    for (Engine.Group group:groups) if ("ren".equals(group.label)) ren=group;
                    check(ren!=null && text(ren.items).contains("紝") && !text(ren.items).contains("盆"),
                            "exact nine-key reading available in either mode");
                    Engine.Candidate item=ren.items.get(text(ren.items).indexOf("紝"));
                    Engine.SelectResult selected=e.select("736",item,false,false);
                    check("紝".equals(selected.commit) && selected.remaining.isEmpty(),"nine-key group commit");
                    e.resetSession("");
                }
            }
            String code = nine ? "426" : "hao";
            e.reviewFirst=false;
            for (int i=0; i<4; i++) {
                List<Engine.Candidate> row=e.query(code);
                int pos=text(row).indexOf("灏");
                if (pos==0) break;
                check(pos>0 && "灏".equals(e.select(code,row.get(pos),true,true).commit),"choose uncommon name");
                e.resetSession("");
            }
            check("灏".equals(typed(e,code).text),"confirmed preferences can override defaults");
            e.user.clear();
            e.reviewFirst=true;
            e.resetSession("");
            check("好".equals(typed(e,code).text),"clear history restores default");
        }
        e.t9=false;
        check("挼".equals(typed(e,"rua").text),"two fragments must not get a double boost over one exact character");
        for (Engine.Group tab:e.expand("chu'a")) check(!"chua".equals(tab.label),"respect a manual syllable break");
        try (InputStream lex=new FileInputStream(new File(System.getProperty("data"),"lexicon.tsv"));
             InputStream weights=new FileInputStream(new File(System.getProperty("prediction"),"frequency-zh.bin"))) {
            Engine trial=Engine.forTrial(lex,false,null,WordPack.EMPTY,weights);
            order(trial.query("hao"),"豪","灏");
            order(trial.query("ren"),"仁","紝");
        }
    }
}
