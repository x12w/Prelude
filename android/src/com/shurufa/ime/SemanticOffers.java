package com.shurufa.ime;

/** A small, de-duplicated set of whole-word suggestions. Not part of the automatic beam. */
final class SemanticOffers {
    enum Pick { ORDINARY, NATIVE, SHARED }
    final String code;
    final PredictionModel.Ending[] hits=new PredictionModel.Ending[3];

    SemanticOffers(String code) { this.code=code; }

    // A phrase in the term's own definition can establish its subject
    // even when the term is absent from the general language model.
    private static int overlap(String left, String value) {
        if (value==null) return 0;
        int longest=0;
        for (int end=left.length(),stop=Math.max(0,end-16);end>=stop+2;end--) {
            char last=left.charAt(end-1), prev=left.charAt(end-2);
            if (last<'一' || last>'鿿' || prev<'一' || prev>'鿿') continue;
            int at=-1;
            while ((at=value.indexOf(prev,at+1))>=0 && at+1<value.length()) {
                if (value.charAt(at+1)!=last) continue;
                if (at>0 && end>=stop+3 && left.charAt(end-3)==value.charAt(at-1)) return 3;
                longest=2;
            }
        }
        return longest;
    }

    static double lexical(String left,WordPack.Term term) {
        int gloss=overlap(left,term.gloss), partial=overlap(left,term.word);
        return (gloss==3 ? 2.2 : gloss==2 ? 1.15 : 0)+(partial==3 ? 1.4 : partial==2 ? .55 : 0);
    }

    // Keep the original pack and daily completions in their own list.
    // A sense with two dictionary attestations has an additional prior
    // when bidding for the third tap. It cannot take over all three slots.
    private static final double SHARED_BONUS=2.8;
    final PredictionModel.Ending[] extra=new PredictionModel.Ending[2];
    private int matches, active;
    private boolean aligned, exact, sharedLeader, mentioned;
    private double spellingContext;
    private boolean spellingMentioned;
    private String leader;
    private double high=Double.NEGATIVE_INFINITY;
    private double confidence=Double.NEGATIVE_INFINITY;
    double topEvidence, keySupport;
    boolean focused;
    int start;

    PrefixModel sequence;
    boolean routing;
    private boolean priorSubject;
    private int initialMatches;
    private WordPack.Term sharedTerm;
    double onsetMass, continuation;
    private String nativeLeader;
    private int spelled, nativeMatches;
    private double nativeBest=Double.NEGATIVE_INFINITY;
    private double sharedFit, nativeFit, affinitySupport;
    private double nativeConfidence;
    private String nativeSubject;
    private double subjectLead;

    void focus(TopicIndex.Focus focus) {
        active=focus.active;
        priorSubject=focus.anchored;
        continuation=focus.continuation;
        initialMatches=focus.selection.shared(code).size();
        sequence=focus.typed ? focus.selection.prefix : null;
        if (active>1 && focus.best[0]!=null) {
            TopicIndex.Match lead=focus.best[0];
            topEvidence=evidence(lead);
            if (active>8 && code.length()==2 && sequence!=null) {
                nativeSubject=lead.topic.id;
                double next=focus.best[1]==null ? 0 : focus.best[1].evidence;
                subjectLead=clip(Math.min(lead.evidence-1.5,lead.evidence-next),0,3.);
            }
        }
    }

    private static double evidence(TopicIndex.Match subject) {
        return subject==null ? 0 : Math.min(4.5,.65*subject.evidence);
    }

    void topic(SemanticModel.Query query,DailyWords.Scores scores,WordPack.Term term,
                 String left,long frequency,TopicIndex.Match subject,boolean prefix) {
        rank(query,scores,term,left,frequency,subject,null,false,prefix);
    }

    void shared(SemanticModel.Query query,DailyWords.Scores scores,TopicIndex.Posting sense,
                String left,long frequency,boolean literal,boolean prefix) {
        rank(query,scores,sense.term,left,frequency,sense.match,sense,literal,prefix);
    }

    private void rank(SemanticModel.Query query,DailyWords.Scores scores,WordPack.Term term,
                      String left,long frequency,TopicIndex.Match subject,TopicIndex.Posting sense,
                      boolean literal,boolean prefix) {
        boolean shared=sense!=null;
        String word=term.word;
        double affinity=query.topic(term);
        if (!Double.isFinite(affinity) || !shared && affinity < -2) return;
        double local=scores.weight(word);
        double lexical=lexical(left,term);
        double topic=evidence(subject);
        if (routing && shared && (prefix || literal))
            topic=.5*topic+.5*Math.min(4.5,.65*subject.typedScore);
        double related=shared ? Math.min(4,13*sense.related(left)) : 0;
        double cue=shared && sequence!=null ? sense.strength() : 0;
        double context=affinity+lexical+(code.isEmpty() ? .22 : .55)*related;
        // With no reading constraint the prior alone should never suffice.
        if (code.isEmpty()) {
            double strength=context+(shared ? .1*topic+.36 : 0);
            if (strength<(lexical>0 ? 3.6 : 4.5) && !(local>.004 && affinity>2)) return;
        } else if (!literal) {
            double threshold=shared ? (prefix ? -6 : -3.25) : (code.length()==1 ? -.65 : -1.1);
            if (context<threshold && local<.0006) return;
        }
        // Normalize native packs relative to the best matching one. A
        // topical context need not suppress a strong daily continuation.
        double support=.11*Math.log1p(frequency)+.60*Math.log1p(6000*local);
        double score=context+support;
        if (active>1 && subject!=null)
            score+=shared ? topic : Math.max(-1.1,.7*(topic-topEvidence));
        if (shared) {
            score+=.85*lexical-.55*support+(code.isEmpty() ? 0 : .45*related);
            if (active>8 && topic<1) score-=Math.min(1.8,.6*Math.log(active/8.));
            if (prefix) score+=Math.min(4.,.85*(code.length()-1));
            if (literal) score+=12;
            matches++;
        }

        if (sequence!=null) {
            if (shared) {
                score+=1.12*cue-.12*support+.9*sense.likeness()-.22*affinity;
                if (prefix) {
                    spelled++;
                    // On a broad keypad reduce accidental matches against a
                    // sequence of initials when the typed spelling still fits.
                    score+=active>1 ? 3.9 : 2;
                }
            } else if (prefix && subject!=null && code.length()>=2) {
                nativeMatches++;
                score+=1.55;
                double lead=nativeSubject!=null && nativeSubject.equals(term.topic) ? subjectLead : 0;
                if (active>8 && code.length()==2)
                    score+=.48*subject.interest+.9*clip(topic-topEvidence,-3.,0.)+.75*lead;
                if (score>nativeBest) {
                    nativeBest=score;
                    nativeLeader=word;
                    nativeConfidence=lead;
                    nativeFit=.34*clip(affinity,-2,4)+.45*Math.min(3,lexical)+.20*Math.min(3,topic)
                            +.16*Math.min(3,support)-.30*Math.max(0,topEvidence-topic)
                            +.35*subject.interest;
                }
            }
        }
        double weight=mass(score);
        PredictionModel.Ending[] lane=shared ? extra : hits;
        if (shared && (extra[0]==null || weight>extra[0].weight)) {
            sharedTerm=term;
            aligned=prefix;
            exact=literal;
            spellingContext=context;
            spellingMentioned=subject.mentioned;
            sharedFit=.22*clip(affinity,-2.8,3)+.38*Math.min(3,related+lexical)+.19*Math.min(2,topic)
                    +.20*cue-.22*Math.max(0,topEvidence-topic)-(subject.mentioned ? .35 : 0);
            if (sequence!=null) {
                sharedFit+=.25*sense.likeness()+.38*subject.interest;
                // Centered topic and sense projections can disagree with the
                // selection. A rare prefix alone should not overrule them.
                if (code.length()==2)
                    affinitySupport=.35*clip(affinity,-3,4)+.4*related+.3*lexical
                            +.45*subject.interest+.45*sense.likeness()+.65*cue;
            }
        }
        if (lane[lane.length-1]==null || weight>lane[lane.length-1].weight)
            offer(lane,new PredictionModel.Ending(term,0,word,weight));

        double bonus=shared ? SHARED_BONUS : 0;
        if (!focused || code.length()!=1 || subject==null || score+bonus<=high) return;
        high=score+bonus;
        leader=word;
        sharedLeader=shared;
        mentioned=subject.mentioned;
        confidence=context+bonus+.45*support+Math.min(.8,topic*.4)-.5*Math.log(Math.min(8,active))
                -.3*Math.max(0,topEvidence-topic)-(shared ? 0 : .5);
        // Evidence for this particular sense can help on an ambiguous
        // key, but a weak cue shared by many packs must not dominate.
        if (shared) confidence+=Math.min(.75,related)+.1*cue;
        if (sequence!=null) confidence+=.38*subject.interest+(shared ? .36*sense.likeness() : 0);
        if (shared && active>1) {
            // When several packs compete, an unrelated term can be
            // the only match on this key. Discount its vocabulary prior
            // if the actual text favors a different subject.
            confidence-=.9*Math.max(0,topEvidence-topic);
            if (active>8) confidence-=breadthPenalty(active,sequence!=null)+Math.max(0,1-topic);
        }
    }

    // Older content has no graded evidence. Retain its original
    // calibration for large selections as well as individual packs.
    static double breadthPenalty(int active,boolean calibrated) {
        return active<=8 ? 0 : (calibrated ? .67 : .5)*Math.log(active/8.);
    }

    private static double clip(double value,double min,double max) {
        return Math.max(min,Math.min(max,value));
    }

    private boolean convincing(int n) {
        if (!spelledShared()) return false;
        if (n==3 && spelled!=1) return false;
        if (active<=8) return true;
        double demand=(n==3 ? -.68 : -1.05)+.36*Math.log1p(active/6.);
        return sharedFit+.48*continuation>=demand;
    }
    boolean convincingNative() {
        return spelledNative() && nativeFit>-1.+.45*Math.log1p(active/4.)
                +.38*Math.log(Math.max(1,nativeMatches));
    }
    boolean canReplaceInitials(boolean nine) {
        // Consonant pairs may have no literal syllable, so the two-key
        // spelling lookup alone cannot identify these competitors.
        return (routing && spelledShared()) || (active>8 && initials(nine) && sharedFit>.45);
    }
    boolean routingRisk() { return active>8 && (priorSubject || active>32); }
    boolean initials(boolean nine) {
        return sequence!=null && code.length()>1 && sharedTerm!=null && !aligned && spelled==0
                && TopicIndex.starts(sharedTerm.initials,code,nine);
    }
    boolean spelledShared() { return extra[0]!=null && aligned; }
    boolean spelledNative() {
        return hits[0]!=null && hits[0].word.equals(nativeLeader);
    }

    private double room(PrefixModel.Row r,double field,double rarity,double breadth,
                        double ordinary,double daily,boolean direct) {
        int n=r.keys;
        double room;
        if (n==2) {
            double evidence=.42*field+.46*rarity+1.5*continuation;
            double expected=.6*(r.mass+4.4)+.72*(r.support+4.6)
                    +1.12*(r.peak+2.)+.65*clip(r.lengthLog()-1.45,-.6,1.65);
            // A plausible single alternative is more informative than
            // a diffuse prefix. Keep a homophone when it is the only
            // literal reading, even if several completions scored highly.
            double keep=(direct ? .65 : 1.15)*clip(ordinary+2.55,-.7,2.4);
            room=evidence-expected-keep-.4*Math.log1p(daily/.006)
                    -.22*breadth+(r.nine ? .48 : .2)+(direct ? .36 : 0);
            if (daily>.01 && ordinary>-2.3 && !direct) room-=.45;
        } else {
            double typing=.38*field-.30*r.mass-.41*r.support-.75*r.peak-4.70;
            double cost=.55*clip(ordinary+2,-1.,2.4)+.36*Math.log1p(daily/.006);
            room=typing-cost-.65*breadth+.62*(n-2)+(r.nine ? .83 : .35);
            if (n==3) room+=.46*rarity+.9*continuation;
        }
        if (priorSubject) room-=n==2 ? 2.1 : 1.5;
        return room;
    }

    // A first-letter posting is more distinctive when few words share
    // it. On the second key the surviving spellings provide another clue.
    private double continuity(PrefixModel.Row r,double daily,double breadth) {
        int n=r.keys;
        double consistent=.74-.28*Math.log(Math.max(1,initialMatches));
        if (n==2 && !spellingMentioned && !priorSubject) consistent+=.2;
        if (spellingMentioned) consistent-=.85;
        if (n==2) {
            if (!priorSubject && daily<.015 && spelled<=2)
                consistent+=(r.nine ? .65 : .5)/Math.sqrt(Math.max(1,spelled));
            // Weak evidence is easy to find with hundreds of dictionaries.
            // Demand a more distinctive sense when many packs compete
            // or the literal head is already well supported by the context.
            consistent+=.48*clip(sharedFit-1.,-1.4,1.4)-.36*clip(r.front+5.3,-1,1.6);
            if (active>8) consistent-=(r.nine ? .25 : .39)*Math.log(active/8.);
        } else consistent+=.35*breadth;
        return consistent;
    }

    // A single surviving spelling may also be a coincidence. Combine
    // support for this sense with independent evidence against a routine
    // continuation. Bound the contribution of each context statistic.
    private double pairEvidence(PrefixModel.Row r) {
        return 1.5*continuation+.7*clip(sharedFit-1.,-1,1)-.5*clip(r.peak+1.95,-1.6,1.6)
                -.45*clip(r.lengthLog()-1.5,-1.6,1.6)-.25*clip(r.support+4.6,-1.6,1.6);
    }

    private double spellingEvidence(PrefixModel.Row r,double field,double rarity,double ordinary,double daily) {
        return .4*field+.28*rarity+1.1*continuation+.38*clip(sharedFit-1.,-1,1)
                -1.05*(r.peak+1.65)-.4*(r.support+4.9)-.5*(r.mass+4.7)
                -.4*clip(r.lengthLog()-1.55,-1.,1.)-(priorSubject ? .4 : 0)
                -.27*clip(ordinary+2,-1.6,1.6)-.35*Math.log1p(daily/.006);
    }

    private double senseSupport() {
        return affinitySupport+.55*clip(continuation,-.55,.65);
    }

    static double syllableFloor(double prior) {
        return .004*Math.exp(clip(prior,-.6,1.));
    }

    // Compare two tap-only alternatives. A distinctive first key is
    // evidence for keeping the shared sense: demand twice the ordinary
    // margin. Keep that buffer if the daily model also knows this
    // whole word. For catalog-only terms, relax it from 8 to 16 postings.
    boolean yieldsToSyllable(String word,double probability,double floor,double daily) {
        if (sequence==null || active<=8 || code.length()!=2 || code.charAt(0)<'a'
                || exact || !spelledShared() || !word.equals(extra[0].word)) return false;
        double required=Math.max(floor,syllableFloor(continuation));
        double ratio=probability/required;
        double pressure=daily>0 ? 1 : clip(initialMatches/8.,1.,2.);
        if (probability<=5*daily || ratio*pressure<2.) return false;
        return senseSupport()<1+clip(Math.log(ratio),0,2);
    }

    // A small selection has fewer competing senses. Require some
    // agreement with the text before a rare spelling can win. Two
    // initials constrain two syllables, so allow a wider margin.
    private double senseBonus(PrefixModel.Row row,double field,boolean brief,double ordinary,double daily) {
        double signal=senseSupport();
        if (signal<(brief ? -.5 : -.15)) return Double.NEGATIVE_INFINITY;
        if (priorSubject) return 0;
        if (!brief && daily>.004 && (ordinary>-1.5 || continuation<0)) return -.5;
        // A peaked daily distribution weakens the extra vote.
        double scale=clip(.9-(row.peak+1.95)+.48*field+.7*continuation,0,1);
        return clip(2.4*(signal-.6),-.3,4.)*scale*(brief ? .4 : 1);
    }

    // Only the committed left context and this input are used. A fast
    // typist and a reissued query after backspacing see the same evidence.
    Pick challenger(PrefixModel.Row r,double ordinary,double daily,boolean direct,boolean lastLiteral) {
        int n=r.keys;
        boolean brief=initials(r.nine);
        boolean useShared=spelledShared() || brief;
        boolean useNative=spelledNative();
        if (lastLiteral || !useShared && !useNative) return Pick.ORDINARY;
        // Scores represent evidence relative to an ordinary short
        // spelling. Low probability under the everyday model is useful
        // only in combination with a matching word and subject.
        double field=clip(sequence.domain(r),-3.,2.);
        double rarity=clip(Math.log((r.nine ? .14 : .055)/(.01+onsetMass)),-1.8,1.4);
        double breadth=Math.log1p(active/5.);
        double room=room(r,field,rarity,breadth,ordinary,daily,direct);
        double consistent=continuity(r,daily,breadth);
        if (useShared && n==2) {
            double fit=pairEvidence(r);
            if (active<=8) {
                double bonus=senseBonus(r,field,brief,ordinary,daily);
                if (bonus==Double.NEGATIVE_INFINITY) useShared=false;
                else {
                    consistent+=bonus;
                    fit+=.35*Math.max(0,bonus);
                }
            }
            if (fit<(active>8 ? -.25 : -1.05)
                    || daily>.003 && ordinary>-2.75 && sharedFit<.45 && continuation<=.2) useShared=false;
            consistent+=clip(fit-.35,-1.6,1.4);
            if (brief && active>8 && !r.nine && sharedFit>.6) consistent+=.28*breadth;
        } else if (useShared) {
            double strength=spellingEvidence(r,field,rarity,ordinary,daily);
            double gate=active>8 ? (n==3 ? .25 : .55) : (n==3 ? -1.65 : -1.1);
            if (strength<gate) useShared=false;
            else if (!brief && daily<(n==3 ? .0007 : .003)
                    && (convincing(n) || strength>gate+1.3 && ordinary<-.8)) return Pick.SHARED;
        }
        double extraScore=useShared ? room+(n==2 ? 1.1 : .92)*sharedFit
                +Math.max(-2.9,consistent)-.15*Math.log(Math.max(1,spelled)) : -100;
        double topicScore=useNative ? room+nativeFit-.35*Math.log(Math.max(1,nativeMatches))
                -.22*breadth-(n==2 ? 4.05 : 3.5) : -100;
        if ((direct && daily>=.02) || ordinary>=-.35 || daily>=.042) return Pick.ORDINARY;
        if (n==2 && daily>=.02 && extraScore<1.3) return Pick.ORDINARY;
        if (n>=3 && ordinary>=-1.2 && (daily>.006 || active>8)) return Pick.ORDINARY;
        if (n==2 && priorSubject && daily>.002 && ordinary>-3.) return Pick.ORDINARY;

        // A well-supported ordinary choice in a longer conversation
        // raises the minimum margin. A single feature (e.g. length)
        // should have limited influence on the decision.
        double margin=.08;
        if (n==2) {
            double support=clip(ordinary+2.45,-1,1)+clip(Math.log((daily+.002)/.006),-1,1)
                    +clip(r.support+4.7,-1,1);
            margin=Math.max(margin,.6*support+.8*clip(r.lengthLog()-1.9,-1,1));
        }
        if (brief && useShared) {
            double limit=n>2 || sharedFit>.6 && continuation>0 ? -1.2 : -1.65;
            if (n==2 && active<=8 && affinitySupport>1.4 && !priorSubject && daily<.004) limit=-.95;
            if (direct || ordinary>limit || daily>.009) extraScore=-100;
            else extraScore-=Math.max(0,(r.nine ? 2. : 1.)-.8*(n-2))+.75*Math.log(matches)+.35*breadth;
        }
        if (useShared && (exact || extraScore>=Math.max(margin,topicScore))) return Pick.SHARED;
        // Extra credit for a distinctive native subject only against
        // a weak ordinary prediction, after resolving a shared spelling.
        if (useNative && nativeConfidence>.4 && n==2 && ordinary<-1.65 && daily<.006)
            topicScore+=1.65*nativeConfidence+.35*Math.log1p(active/8.);
        return useNative && topicScore>margin ? Pick.NATIVE : Pick.ORDINARY;
    }

    int nativeLimit() {
        if (sequence==null || code.length()<2 || code.length()>5) return hits.length;
        if (active<=8) return hits.length;
        if (routing && code.length()==2) {
            if (nativeConfidence>.4 || extra[0]==null && subjectLead>.4) return hits.length;
            return nativeConfidence>0 || extra[0]==null || subjectLead>.4 ? 2 : 1;
        }
        if (routing && active>32 && extra[0]!=null && code.length()==3) return 1;
        return 2;
    }

    boolean exact() { return exact; }

    boolean specific() {
        if (extra[0]==null || code.length()<2) return false;
        // Two initials can also stand for a whole, unrelated phrase.
        // Only an actual spelling prefix may bid this early.
        if (code.length()==2 && !aligned) return false;
        if (aligned && code.length()>=4) return true;
        if (aligned) return matches==1 || extra[0].weight>=mass(2.5);
        return matches==1 && extra[0].weight>=mass(2.4);
    }

    // Compare two tap-only offers on a real two-key spelling prefix.
    // Use the same shared-sense prior as on the first key. Very strong
    // daily completions remain in front, independent of the prior.
    boolean beatsShortCompletion(double daily,double front,double peak) {
        if (daily>=.02 || extra[0]==null || !aligned) return false;
        // A second matching letter can reinforce a contextual offer. Use
        // the weaker of the semantic evidence and competition adjustment.
        double room=competition(front,peak,true,spellingMentioned,2);
        double extraFit=Math.max(-2,Math.min(spellingContext,room));
        return extra[0].weight*Math.exp(.7*(SHARED_BONUS+extraFit))>daily;
    }

    boolean sharedFirst() { return sharedLeader; }

    boolean strongerShared() {
        return sharedLeader && hits[0]!=null && hits[0].weight<extra[0].weight*Math.exp(.7*1.25);
    }

    PredictionModel.Ending zero() {
        if (extra[0]==null || hits[0]!=null && hits[0].weight>=extra[0].weight*.5) return hits[0];
        return extra[0];
    }

    // The calibrated alternative is only a challenger for third place.
    // Its low odds can mean that the first two already explain the input.
    // Discount an unrelated topic in that case, and when the user's
    // context strongly predicts a single ordinary continuation.
    static double competition(double front,double peak,boolean phrase,boolean mentioned,int keys) {
        // The two-key set is narrower. Daily probability need not be as
        // concentrated to justify retaining the existing completion.
        double ratio=front/(keys==2 ? .005 : .04);
        double pressure=2*(Math.log1p(ratio*ratio)+Math.log(Math.max(1,peak/(keys==2 ? .10 : .20))));
        // Competing phrases are tap alternatives. Preserve an ordinary
        // connector following a term that was just mentioned.
        return (mentioned ? -1 : phrase ? 2 : 0)-pressure;
    }

    boolean promote(double guard,boolean nine,int length,double front,double peak,boolean phrase) {
        // A daily completion may have since displaced the topic leader.
        if (!sharedLeader && (hits[0]==null || !hits[0].word.equals(leader))) return false;
        double demand=1.5*Math.log((.01+keySupport)/(nine ? .12 : .05));
        double shortContext=1.8*Math.max(-1,Math.min(1,(5-length)/5.0));
        double selective=0;
        if (sharedLeader) {
            selective=.7-.55*Math.log(matches)+competition(front,peak,phrase,mentioned,1);
            // A lone character gives little indication of the topic. On
            // longer contexts the direct posterior already accounts for
            // popular keys, so temper that second penalty when appropriate.
            if (active>1) selective-=Math.min(1.75,.65*Math.max(0,guard))+.25;
            if (length<2) shortContext=-.5;
            else {
                selective+=(nine ? .85 : .75)-.55*Math.max(-1,Math.min(1.25,guard));
                demand-=.65*Math.max(0,Math.min(1.8,demand));
            }
        }
        // Do not use a just-typed term twice: it identifies the topic,
        // but an ordinary connective often follows the term.
        return confidence+shortContext+selective>=5.35+guard+demand+(nine ? .35 : 0)+(mentioned ? 1.9 : 0);
    }

    // If the user already committed the beginning of this very word,
    // show its missing suffix instead of suggesting the beginning twice.
    static boolean repeats(String left, String word, PredictionModel.Endings endings) {
        if (endings==null) return false;
        for (PredictionModel.Ending suffix:endings.best) {
            if (suffix==null || suffix.prefixChars==0) continue;
            int n=suffix.prefixChars;
            if (word.length()==n+suffix.word.length() && word.endsWith(suffix.word)
                    && left.regionMatches(left.length()-n,word,0,n)) return true;
        }
        return false;
    }

    static double mass(double affinity) { return Math.exp(.7*affinity-10); }

    void offer(PredictionModel.Ending candidate) { offer(hits,candidate); }

    private static void offer(PredictionModel.Ending[] hits,PredictionModel.Ending candidate) {
        for (int i=0;i<hits.length;i++) {
            PredictionModel.Ending old=hits[i];
            if (old!=null && candidate.weight<=old.weight) {
                if (old.word.equals(candidate.word)) return;
                continue;
            }
            String text=candidate.word;
            for (;i<hits.length;i++) {
                old=hits[i];
                hits[i]=candidate;
                if (old==null || old.word.equals(text)) break;
                candidate=old;
            }
            return;
        }
    }
}
