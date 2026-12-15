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
            e.putString(MODES,String.join(",",KeyboardLayout.modes()));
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

    private static LinkedHashSet<String> stored(SharedPreferences p) {
        String list=p.getString(MODES,null);
        if (list==null) return new LinkedHashSet<>(Arrays.asList(KeyboardLayout.modes()));
        LinkedHashSet<String> items=new LinkedHashSet<>();
        for (String mode:list.split(",")) if (!mode.isEmpty()) items.add(mode);
        return items;
    }

    static String[] modes(SharedPreferences p) {
        Set<String> items=stored(p);
        for (String id:new ArrayList<>(items))
            if (!KeyboardLayout.known(id)) items.remove(id);
        return items.toArray(new String[0]);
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
        return KeyboardLayout.known(mode) && (!managed(p) || stored(p).contains(mode));
    }

    static boolean uses(SharedPreferences p,String code) {
        return !managed(p) || !methods(p,code).isEmpty();
    }

    static boolean uses(SharedPreferences p,String code,String option) {
        return uses(p,code) && option(p,code,option);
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
        String preferred=p.getString(code.equals("zh") ? "last_chinese" : "preferred_"+code,"");
        if (selected.contains(preferred)) return preferred;
        return selected.isEmpty() ? "" : selected.get(0);
    }

    /** A single tap cycles through selected layouts, including two variants
     * of one language. The mode panel remains available for direct jumps. */
    static String next(SharedPreferences p,String current) {
        String[] modes=modes(p);
        for (int i=0;i<modes.length;i++) if (modes[i].equals(current))
            return modes[(i+1)%modes.length];
        return primary(p);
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
        setCurrent(e,stored(p),mode);
        e.apply();
        return true;
    }

    // Shared Chinese/English assets are loaded independently on the worker.
    // Other languages do not need a Chinese engine, even for key prediction.
    static final int ZH=1, ZH_MODEL=2, EN=4, EN_MODEL=8, KEY_MODEL=16;
    static int resources(SharedPreferences p) {
        if (!managed(p)) return ZH|ZH_MODEL|EN|EN_MODEL|KEY_MODEL;
        Set<String> zh=new LinkedHashSet<>(methods(p,"zh"));
        boolean chinese=uses(p,"zh",DICTIONARY);
        boolean english=uses(p,"en",DICTIONARY);
        int flags=0;
        if (chinese) flags|=ZH;
        if (chinese && phonetic(zh) && option(p,"zh",CANDIDATES)) flags|=ZH_MODEL;
        if (english) flags|=EN;
        if (english && option(p,"en",CANDIDATES)) flags|=EN_MODEL;
        if (phonetic(zh) && option(p,"zh",KEYS) || uses(p,"en",KEYS)) flags|=KEY_MODEL;
        return flags;
    }

    static boolean requiresDictionary(String code,Set<String> layouts) {
        return "zh".equals(code) && (layouts.contains("qwerty") || layouts.contains("t9") || layouts.contains("wubi"));
    }

    static boolean handwriting(Set<String> layouts) {
        return layouts.contains("hand") || layouts.contains("fullhand");
    }

    static boolean phonetic(Set<String> layouts) {
        return layouts.contains("qwerty") || layouts.contains("t9");
    }

    static boolean supportsCandidates(String code,Set<String> layouts) {
        return !"zh".equals(code) || phonetic(layouts);
    }

    static boolean supportsKeys(String code,Set<String> layouts) {
        return !"zh".equals(code) || phonetic(layouts) || layouts.contains("wubi");
    }

    static synchronized boolean save(SharedPreferences p,String code,Set<String> layouts,
                                    boolean lexicon,boolean model,boolean keys) {
        if (layouts.isEmpty() || (model || requiresDictionary(code,layouts)) && !lexicon
                || model && !supportsCandidates(code,layouts) || keys && !supportsKeys(code,layouts)) return false;
        for (String id:layouts) if (!KeyboardLayout.known(id) || !owner(id).equals(code)) return false;
        LinkedHashSet<String> enabled=stored(p);
        String active=primary(p);
        for (String id:new ArrayList<>(enabled)) if (code.equals(owner(id)) && !layouts.contains(id)) enabled.remove(id);
        enabled.addAll(layouts);
        if (!enabled.contains(active)) active=layouts.iterator().next();
        SharedPreferences.Editor e=p.edit().putBoolean(key(code,DICTIONARY),lexicon)
                .putBoolean(key(code,CANDIDATES),model).putBoolean(key(code,KEYS),keys);
        store(p,e,enabled,active);
        return true;
    }

    /** Explicit removal only. Missing files stay selected for repair and are
     * ignored by modes() while unavailable. A new pack never opts itself in. */
    static synchronized boolean disable(SharedPreferences p,String code,boolean allowEmpty) {
        if (!managed(p)) return false;
        LinkedHashSet<String> selected=stored(p);
        int count=selected.size();
        for (String id:new ArrayList<>(selected)) if (code.equals(owner(id))) selected.remove(id);
        if (count==selected.size()) return false;
        String active=primary(p), other="";
        for (String id:selected) if (KeyboardLayout.known(id)) { other=id; break; }
        if (!allowEmpty && other.isEmpty()) return false;
        store(p,p.edit(),selected,selected.contains(active) ? active : other);
        return true;
    }

    private static void store(SharedPreferences p,SharedPreferences.Editor e,
                              LinkedHashSet<String> enabled,String active) {
        setCurrent(e,enabled,active);
        e.putString(MODES,String.join(",",enabled))
                .putInt(REVISION,p.getInt(REVISION,0)+1).apply();
    }
}
