package com.shurufa.ime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Replay the actual engine without history. Include unknown words and emoji slots. */
public final class KoreanEval {
    private final LanguageEngine engine;
    private final LanguageProfile profile;
    private final String[] none = {};
    private final LanguageEval.Rate opening = new LanguageEval.Rate(),
            first = new LanguageEval.Rate(), rest = new LanguageEval.Rate(),
            any = new LanguageEval.Rate(), initials = new LanguageEval.Rate(), full = new LanguageEval.Rate(),
            warm = new LanguageEval.Rate(), next = new LanguageEval.Rate();

    private KoreanEval(LanguageEngine e) {
        engine = e;
        profile = LanguageProfile.forCode("ko").get(0);
    }

    private int rank(String keys, String[] context, String target) {
        return LanguageEval.rank(engine.predict(profile,keys,context,Collections.<String,Integer>emptyMap(),
                true,true,false).words,target);
    }

    private void replay(String[] words, int at, Random gates) {
        String target = words[at];
        String[] context = java.util.Arrays.copyOfRange(words,Math.max(0,at-8),at);
        if (at>0) next.add(rank("",context,target));
        String keys = ScriptInput.fold("ko",target);
        if (keys.length()<3) return;
        String part = keys.substring(0,(keys.length()+1)/2);
        (at==0 ? first : rest).add(rank(part,none,target));
        // Unlike the half-prefix measure this also includes one-key starts and near-complete inputs.
        int cut = 1 + gates.nextInt(keys.length()-1);
        any.add(rank(keys.substring(0,cut),none,target));
        full.add(rank(keys,none,target));
        String initial = ScriptInput.initials(target);
        if (initial.length()>=2 && initial.length()<=9) initials.add(rank(initial,none,target));
        if (at>0) warm.add(rank(part,context,target));
    }

    private void evaluate(String name, Path folder) throws Exception {
        List<String> lines = Files.readAllLines(folder.resolve(name + ".lines"));
        Random rng = new Random(310693), gates = new Random(410673);
        Collections.shuffle(lines,rng);
        for (String line : lines) {
            String[] words = line.split(" ");
            for (int i=0; i<words.length; i++) words[i]=words[i].split(":")[0];
            opening.add(rank("",none,words[0]));
            replay(words,0,gates);
            replay(words,1+rng.nextInt(words.length-1),gates);
        }
        LanguageEval.Rate key = new LanguageEval.Rate();
        LanguageEval.keys(folder, name, engine, new LanguageEval.Rate(), key);
        System.out.println(name+"\t"+first+"\t"+rest+"\t"+any+"\t"+initials+"\t"+full+"\t"+warm+"\t"+next+"\t"+key+"\t"+opening);
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=4 || !(args[3].equals("valid") || args[3].equals("test")))
            throw new IllegalArgumentException("SHA.plp version V2_DATA valid|test");
        Path file = Paths.get(args[0]);
        String hash = file.getFileName().toString().replace(".plp","");
        LanguageArchive pack = new LanguageArchive("ko", Integer.parseInt(args[1]), hash, Files.readAllBytes(file));
        LanguageProfile.register("ko",pack.profiles);
        LanguageEngine engine = new LanguageEngine(pack);
        System.out.println("dataset\tfirst_n\tfirst1\tfirst5\trest_n\trest1\trest5\tany_n\tany1\tany5"
                +"\tinitial_n\tinitial1\tinitial5\tfull_n\tfull1\tfull5\twarm_n\twarm1\twarm5\tnext_n\tnext1\tnext5"
                +"\tkey_n\tkey1\tkey5\topen_n\topen1\topen5");
        for (String name : new String[]{args[3],"questions."+args[3],"chat."+args[3]})
            new KoreanEval(engine).evaluate(name,Paths.get(args[2]));
    }
}
