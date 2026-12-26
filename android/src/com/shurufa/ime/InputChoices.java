package com.shurufa.ime;

import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Installed resources describe what can be used. Only these explicit choices
 * decide which input methods are active, in which order, and with which data. */
final class InputChoices {
    static final String MODES="input_modes_v1", REVISION="input_selection_revision";
    static final String DICTIONARY="dictionary", CANDIDATES="candidate_model", KEYS="touch_prior";
    static final String ENGLISH="english";

    // Missing means one preferred layout per active language. Empty means menu only.
    static final String TAP="input_switch_order_v1";
    private static final String PAUSED="input_paused_", WRITING="input_writing_selected";
    static final String LAST_TAP="input_switch_previous_v1";

    private InputChoices() { }

    static boolean managed(SharedPreferences p) { return p.getString(MODES,null)!=null; }

    /** Called once after offline layout metadata is attached. No keyboard or
     * language choice is inferred from the system locale or setup UI language. */
    static synchronized void bootstrap(SharedPreferences p) {
        if (managed(p)) return;
        boolean upgrade=p.getBoolean("onboarded",false);
        SharedPreferences.Editor e=p.edit();
        if (upgrade) {
            // Before selection existed every installed keyboard was accessible.
            // Keep that set, including customised layouts and prediction opt-outs.
            List<String> old=new ArrayList<>(Arrays.asList(KeyboardLayout.modes()));
            old.removeAll(Arrays.asList("double","stroke","zhuyin"));
            for (LanguageProfile profile:LanguageProfile.all())
                if (profile.supplemental) old.remove(profile.mode);
            e.putString(MODES,String.join(",",old));
            for (String code:codes(p)) {
                e.putBoolean(key(code,DICTIONARY),true)
                        .putBoolean(key(code,CANDIDATES),option(p,code,CANDIDATES))
                        .putBoolean(key(code,KEYS),option(p,code,KEYS));
            }
        } else e.putString(MODES,"").remove("mode").remove("start_english").remove("last_chinese");
        e.apply();
    }

    static String owner(String mode) {
        if (ENGLISH.equals(mode)) return "en";
        if (mode!=null && mode.startsWith("ext.")) {
            int dot=mode.indexOf('.',4);
            if (dot>4) return mode.substring(4,dot);
        }
        return "zh";
    }

    static String key(String code,String option) {
        if (CANDIDATES.equals(option)) {
            if ("zh".equals(code)) return "neural";
            if ("en".equals(code)) return "en_predict";
        }
        return PredictionPrefs.key(code,option);
    }

    static boolean option(SharedPreferences p,String code,String option) {
        if (!managed(p)) {
            if (KEYS.equals(option)) return PredictionPrefs.enabled(p,code,KEYS);
            return p.getBoolean(key(code,option),true);
        }
        return p.getBoolean(key(code,option),false);
    }

    private static LinkedHashSet<String> parse(String list) {
        LinkedHashSet<String> items=new LinkedHashSet<>();
        for (String mode:list.split(",")) if (!mode.isEmpty()) items.add(mode);
        return items;
    }

    private static LinkedHashSet<String> stored(SharedPreferences p) {
        String list=p.getString(MODES,null);
        return list==null ? new LinkedHashSet<>(Arrays.asList(KeyboardLayout.modes())) : parse(list);
    }

    /** Keep the user's selection and relative order when suspending a language.
     * A missing profile (e.g. while repairing a pack) is never a usable fallback. */
    private static LinkedHashSet<String> available(SharedPreferences p,Set<String> selected,String resuming) {
        LinkedHashSet<String> live=new LinkedHashSet<>();
        for (String id:selected) {
            String code=owner(id);
            if (KeyboardLayout.known(id) && (code.equals(resuming) || !p.getBoolean(PAUSED+code,false))) live.add(id);
        }
        return live;
    }

    static String[] modes(SharedPreferences p) {
        return available(p,stored(p),null).toArray(new String[0]);
    }

    static Set<String> saved(SharedPreferences p,String code) {
        Set<String> result=new LinkedHashSet<>();
        for (String mode:stored(p)) if (KeyboardLayout.known(mode) && code.equals(owner(mode))) result.add(mode);
        return result;
    }

    static List<String> methods(SharedPreferences p,String code) {
        List<String> result=new ArrayList<>();
        for (String mode:modes(p)) if (code.equals(owner(mode))) result.add(mode);
        return result;
    }

    static Set<String> codes(SharedPreferences p) {
        Set<String> ids=new LinkedHashSet<>();
        for (String mode:modes(p)) ids.add(owner(mode));
        return ids;
    }

    static boolean enabled(SharedPreferences p,String mode) {
        return KeyboardLayout.known(mode) && !p.getBoolean(PAUSED+owner(mode),false)
                && (!managed(p) || stored(p).contains(mode));
    }

    static boolean uses(SharedPreferences p,String code) {
        return !managed(p) || !methods(p,code).isEmpty();
    }

    static boolean uses(SharedPreferences p,String code,String option) {
        if (!option(p,code,option)) return false;
        if (!managed(p)) return true;
        Set<String> layouts=new LinkedHashSet<>(methods(p,code));
        if (layouts.isEmpty()) return false;
        // Per-layout switches leave dormant options intact for re-enabling.
        if (DICTIONARY.equals(option)) return !"zh".equals(code) || requiresDictionary(code,layouts);
        if (CANDIDATES.equals(option)) return supportsCandidates(code,layouts);
        if (KEYS.equals(option)) return supportsKeys(code,layouts);
        return true;
    }

    static String primary(SharedPreferences p) {
        String wanted=p.getBoolean("start_english",false) ? ENGLISH : p.getString("mode","");
        String[] modes=modes(p);
        for (String mode:modes) if (mode.equals(wanted)) return mode;
        return modes.length==0 ? "" : modes[0];
    }

    static String preferred(SharedPreferences p,String code) {
        List<String> selected=methods(p,code);
        String current=primary(p);
        if (selected.contains(current)) return current;
        return favorite(p,code,selected);
    }

    private static String favorite(SharedPreferences p,String code,List<String> selected) {
        String preferred=p.getString(code.equals("zh") ? "last_chinese" : "preferred_"+code,p.getString("mode",""));
        if (selected.contains(preferred)) return preferred;
        return selected.isEmpty() ? "" : selected.get(0);
    }

    static boolean automatic(SharedPreferences p) {
        return p.getString(TAP,null)==null;
    }

    /** A shortcut never grants input or model access. Long press always uses modes(). */
    static List<String> quick(SharedPreferences p) {
        String order=p.getString(TAP,null);
        Set<String> live=available(p,stored(p),null);
        if (order!=null) {
            Set<String> result=parse(order);
            result.retainAll(live);
            return new ArrayList<>(result);
        }
        java.util.Map<String,List<String>> byLanguage=new java.util.LinkedHashMap<>();
        for (String id:live) {
            String code=owner(id);
            if (!byLanguage.containsKey(code)) byLanguage.put(code,new ArrayList<String>());
            byLanguage.get(code).add(id);
        }
        List<String> result=new ArrayList<>();
        String current=primary(p);
        for (String code:byLanguage.keySet()) {
            List<String> layouts=byLanguage.get(code);
            result.add(layouts.contains(current) ? current : favorite(p,code,layouts));
        }
        return result;
    }

    // Switching temporarily to automatic or menu-only must not discard a
    // hand-sorted list. Never restore a choice if all its members are unavailable.
    static boolean hasPrevious(SharedPreferences p) {
        Set<String> previous=parse(p.getString(LAST_TAP,""));
        return !java.util.Collections.disjoint(previous,Arrays.asList(modes(p)));
    }

    static synchronized boolean restoreQuick(SharedPreferences p) {
        if (!hasPrevious(p)) return false;
        p.edit().putString(TAP,p.getString(LAST_TAP,"")).remove(LAST_TAP).apply();
        return true;
    }

    /** No selection revision: editing a shortcut must not finish the current word.
     * Keep temporarily unavailable slots in place when reordering the visible ones. */
    static synchronized boolean setQuick(SharedPreferences p,List<String> modes) {
        SharedPreferences.Editor e=p.edit();
        String previous=p.getString(TAP,"");
        if (modes==null || modes.isEmpty()) {
            if (!previous.isEmpty()) e.putString(LAST_TAP,previous);
            if (modes==null) e.remove(TAP); else e.putString(TAP,"");
            e.apply();
            return true;
        }
        Set<String> live=available(p,stored(p),null);
        if (!live.containsAll(modes) || new LinkedHashSet<>(modes).size()!=modes.size()) return false;
        List<String> order=new ArrayList<>(modes);
        int index=0;
        Set<String> selected=stored(p);
        for (String id:parse(previous)) {
            if (!live.contains(id) && (KeyboardLayout.known(id) || selected.contains(id)))
                order.add(Math.min(index,order.size()),id);
            index++;
        }
        e.putString(TAP,String.join(",",order)).remove(LAST_TAP).apply();
        return true;
    }

    static String next(SharedPreferences p,String current) {
        List<String> steps=quick(p);
        if (steps.isEmpty()) return current;
        int index=steps.indexOf(current);
        if (index<0 && automatic(p)) {
            for (int i=0;i<steps.size();i++) if (owner(steps.get(i)).equals(owner(current))) index=i;
        }
        return steps.get((index+1)%steps.size());
    }

    private static void setCurrent(SharedPreferences.Editor e,Set<String> modes,String active) {
        if (active.isEmpty() || !modes.contains(active)) {
            e.remove("mode").remove("start_english");
            return;
        }
        e.putBoolean("start_english",ENGLISH.equals(active));
        if (ENGLISH.equals(active)) {
            e.remove("mode");
            for (String mode:modes) if (!ENGLISH.equals(mode)) { e.putString("mode",mode); break; }
        } else {
            e.putString("mode",active);
            String code=owner(active);
            e.putString("zh".equals(code) ? "last_chinese" : "preferred_"+code,active);
        }
    }

    static synchronized boolean activate(SharedPreferences p,String mode) {
        if (!enabled(p,mode)) return false;
        SharedPreferences.Editor e=p.edit();
        setCurrent(e,available(p,stored(p),null),mode);
        e.apply();
        return true;
    }

    // Shared Chinese/English assets are loaded independently on the worker.
    // Other languages do not need a Chinese engine, even for key prediction.
    static final int ZH=1, ZH_MODEL=2, EN=4, EN_MODEL=8, KEY_MODEL=16, ZH_NINE_MODEL=32;
    static int resources(SharedPreferences p) {
        if (!managed(p)) return ZH|ZH_MODEL|EN|EN_MODEL|KEY_MODEL|ZH_NINE_MODEL;
        Set<String> zh=new LinkedHashSet<>(methods(p,"zh"));
        boolean chinese=uses(p,"zh",DICTIONARY);
        boolean english=uses(p,"en",DICTIONARY);
        int flags=0;
        if (chinese) flags|=ZH;
        if (chinese && phonetic(zh) && option(p,"zh",CANDIDATES)) {
            flags|=ZH_MODEL;
            if (zh.contains("t9")) flags|=ZH_NINE_MODEL;
        }
        if (english) flags|=EN;
        if (english && option(p,"en",CANDIDATES)) flags|=EN_MODEL;
        if (typed(zh) && option(p,"zh",KEYS) || uses(p,"en",KEYS)) flags|=KEY_MODEL;
        return flags;
    }

    static boolean requiresDictionary(String code,Set<String> layouts) {
        return "zh".equals(code) && (phonetic(layouts) || layouts.contains("wubi") || layouts.contains("stroke"));
    }

    static boolean handwriting(Set<String> layouts) {
        return layouts.contains("hand") || layouts.contains("fullhand");
    }

    static boolean phonetic(Set<String> layouts) {
        return typed(layouts) || layouts.contains("double") || layouts.contains("zhuyin");
    }

    /** The key model was trained on these keys only. Codes have a different key order. */
    private static boolean typed(Set<String> layouts) {
        return layouts.contains("qwerty") || layouts.contains("t9");
    }

    static boolean supportsCandidates(String code,Set<String> layouts) {
        return !"zh".equals(code) || phonetic(layouts);
    }

    static boolean supportsKeys(String code,Set<String> layouts) {
        return !"zh".equals(code) || typed(layouts) || layouts.contains("wubi");
    }

    static synchronized boolean save(SharedPreferences p,String code,Set<String> layouts,
                                    boolean lexicon,boolean model,boolean keys) {
        if (layouts.isEmpty() || (model || requiresDictionary(code,layouts)) && !lexicon
                || model && !supportsCandidates(code,layouts) || keys && !supportsKeys(code,layouts)) return false;
        for (String id:layouts) if (!KeyboardLayout.known(id) || !owner(id).equals(code)) return false;
        SharedPreferences.Editor e=p.edit().putBoolean(key(code,DICTIONARY),lexicon)
                .putBoolean(key(code,CANDIDATES),model).putBoolean(key(code,KEYS),keys);
        if ("zh".equals(code)) e.putBoolean(WRITING,handwriting(layouts));
        select(p,e,code,layouts);
        return true;
    }

    private static void select(SharedPreferences p,SharedPreferences.Editor e,String code,Set<String> layouts) {
        LinkedHashSet<String> selected=new LinkedHashSet<>();
        String active=primary(p);
        // Keep related layouts together in the long-press menu, including
        // when a keyboard is re-enabled after other languages were added.
        for (String id:stored(p)) {
            if (code.equals(owner(id))) selected.addAll(layouts);
            else selected.add(id);
        }
        selected.addAll(layouts);
        if (!selected.contains(active)) active=layouts.iterator().next();
        store(p,e.remove(PAUSED+code),selected,available(p,selected,code),active);
    }

    static boolean writing(SharedPreferences p) {
        return p.getBoolean(WRITING,handwriting(saved(p,"zh")));
    }

    /** First use of a language or a required resource goes through the explicit
     * resource picker. No other layout is silently enabled alongside the chosen one. */
    static boolean needsSetup(SharedPreferences p,String id) {
        String code=owner(id);
        if (saved(p,code).isEmpty()) return true;
        Set<String> one=java.util.Collections.singleton(id);
        return requiresDictionary(code,one) && !option(p,code,DICTIONARY)
                || handwriting(one) && !writing(p);
    }

    static synchronized boolean setLayout(SharedPreferences p,String id,boolean on) {
        if (!managed(p) || !KeyboardLayout.known(id)) return false;
        if (enabled(p,id)==on) return true;
        String code=owner(id);
        LinkedHashSet<String> layouts=new LinkedHashSet<>(methods(p,code));
        if (on) {
            if (needsSetup(p,id)) return false;
            layouts.add(id);
        } else {
            layouts.remove(id);
            if (layouts.isEmpty()) return disable(p,code,false);
        }
        SharedPreferences.Editor e=p.edit();
        if ("zh".equals(code)) e.putBoolean(WRITING,writing(p));
        select(p,e,code,layouts);
        return true;
    }

    static synchronized boolean resume(SharedPreferences p,String code) {
        if (!managed(p) || saved(p,code).isEmpty() || !p.getBoolean(PAUSED+code,false)) return false;
        LinkedHashSet<String> selected=stored(p), live=available(p,selected,code);
        String active=primary(p);
        store(p,p.edit().remove(PAUSED+code),selected,live,active.isEmpty() ? live.iterator().next() : active);
        return true;
    }

    static synchronized boolean disable(SharedPreferences p,String code,boolean allowEmpty) {
        if (!managed(p)) return false;
        LinkedHashSet<String> selected=stored(p), live=available(p,selected,null);
        if (!removeLanguage(live,code) || !allowEmpty && live.isEmpty()) return false;
        store(p,p.edit().putBoolean(PAUSED+code,true),selected,live,fallback(p,live));
        return true;
    }

    private static boolean removeLanguage(Set<String> layouts,String code) {
        int count=layouts.size();
        for (String id:new ArrayList<>(layouts)) if (code.equals(owner(id))) layouts.remove(id);
        return count!=layouts.size();
    }

    /** Explicit uninstall also drops the suspended selection and shortcuts. */
    static synchronized void forget(SharedPreferences p,String code) {
        if (!managed(p)) return;
        LinkedHashSet<String> selected=stored(p);
        removeLanguage(selected,code);
        LinkedHashSet<String> live=available(p,selected,null);
        SharedPreferences.Editor e=p.edit().remove(PAUSED+code).remove("preferred_"+code)
                .remove(key(code,DICTIONARY)).remove(key(code,CANDIDATES)).remove(key(code,KEYS));
        for (String key:new String[]{TAP,LAST_TAP}) {
            Set<String> order=parse(p.getString(key,""));
            if (removeLanguage(order,code)) e.putString(key,String.join(",",order));
        }
        store(p,e,selected,live,fallback(p,live));
    }

    private static String fallback(SharedPreferences p,Set<String> live) {
        String current=primary(p);
        if (live.contains(current)) return current;
        if (live.isEmpty()) return "";
        for (String id:quick(p)) if (live.contains(id)) return id;
        return live.iterator().next();
    }

    private static void store(SharedPreferences p,SharedPreferences.Editor e,
                              Set<String> selected,Set<String> live,String active) {
        setCurrent(e,live,active);
        e.putString(MODES,String.join(",",selected))
                .putInt(REVISION,p.getInt(REVISION,0)+1).apply();
    }
}
