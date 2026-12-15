package com.shurufa.ime;

import android.content.Context;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** App chrome only. Never localize input, candidates, examples, history or clipboard text. */
final class I18n {
    static final String PREF="ui_language";
    static final String[] CODES={"zh","en","ja","ko","es","fr","de","pt","ru"};
    static final String[] NATIVE={"简体中文","English","日本語","한국어","Español","Français","Deutsch","Português","Русский"};
    private static final class Dictionary {
        final String language;
        final Map<String,String> table;
        final Map<Character,List<String>> parts=new HashMap<>();
        Dictionary(String code, Map<String,String> labels) {
            language=code;
            table=labels;
            for (String label:labels.keySet()) {
                // Counts in status messages are variable. A setting named “50 条” must not
                // consume the first half of a rule count such as “50 条拼音适配”.
                if (label.isEmpty() || label.indexOf('%')>=0 || Character.isDigit(label.charAt(0))) continue;
                char first=label.charAt(0);
                List<String> words=parts.get(first);
                if (words==null) parts.put(first,words=new ArrayList<>());
                words.add(label);
            }
            Comparator<String> longerFirst=new Comparator<String>() {
                public int compare(String a,String b) { return Integer.compare(b.length(),a.length()); }
            };
            for (List<String> keys:parts.values()) Collections.sort(keys,longerFirst);
        }
    }
    private static volatile Dictionary dictionary=new Dictionary("",Collections.emptyMap());

    static int index(String code) {
        for (int i=0; i<CODES.length; i++) if (CODES[i].equals(code)) return i;
        return -1;
    }

    static String name(String code) {
        int index=index(code);
        return index>=0 ? NATIVE[index] : LanguageProfile.nativeName(code);
    }

    static String current() {
        String code=dictionary.language;
        return code.isEmpty() ? "zh" : code;
    }

    private static String decode(String value) {
        return value.replace("\\n","\n").replace("\\s"," ");
    }

    static synchronized void load(Context context) {
        String pref=context.getSharedPreferences("settings",Context.MODE_PRIVATE).getString(PREF,"");
        int column=index(pref);
        if (column<0) column=index(context.getResources().getConfiguration().getLocales().get(0).getLanguage());
        if (column<0) column=1;
        if (dictionary.language.equals(CODES[column])) return;
        Map<String,String> next=new HashMap<>();
        if (column!=0) {
            try (BufferedReader in=new BufferedReader(new InputStreamReader(
                    context.getAssets().open("ui.tsv"),StandardCharsets.UTF_8))) {
                String line;
                while ((line=in.readLine())!=null) {
                    if (line.startsWith("#") || line.isEmpty()) continue;
                    String[] cells=line.split("\t",-1);
                    if (cells.length!=CODES.length) throw new IOException("ui table");
                    String value=cells[column].isEmpty() ? cells[1] : cells[column];
                    if (!value.isEmpty()) next.put(decode(cells[0]),decode(value));
                }
            } catch (IOException bad) { return; }
        }
        dictionary=new Dictionary(CODES[column],next);
    }

    static String t(String source) {
        if (source==null || source.isEmpty()) return source;
        String v=dictionary.table.get(source);
        return v==null ? source : v;
    }

    /** For local diagnostics composed of fixed fragments and counters in legacy code.
     * Never use on a user-entered value, a server message or an exception. */
    static String status(String source) {
        Dictionary d=dictionary;
        if (d.table.isEmpty() || source==null || source.isEmpty()) return source;
        String exact=d.table.get(source);
        if (exact!=null) return exact;
        StringBuilder result=new StringBuilder();
        for (int i=0;i<source.length();) {
            List<String> keys=d.parts.get(source.charAt(i));
            String match=null;
            if (keys!=null) for (String key:keys) {
                if (source.startsWith(key,i)) { match=key; break; }
            }
            if (match==null) result.append(source.charAt(i++));
            else {
                result.append(d.table.get(match));
                i+=match.length();
            }
        }
        return result.toString();
    }

    static String diagnostic(String source) {
        if (source==null) return null;
        int end=source.indexOf('：')+1;
        return end==0 ? t(source) : t(source.substring(0,end))+source.substring(end);
    }

    /** Keep exception details and release notes verbatim. Only generated metadata is localized. */
    static String updateMessage(String source) {
        if (source==null || dictionary.table.isEmpty()) return source;
        String exact=t(source);
        if (!source.equals(exact)) return exact;
        for (String part:new String[]{"模型检查失败，","词包检查失败，"}) {
            if (source.startsWith(part)) return status(part)+updateMessage(source.substring(part.length()));
        }
        for (String part:new String[]{"清单缺少 ","清单数值越界 "})
            if (source.startsWith(part)) return t(part)+source.substring(part.length());
        if (source.length()<160 && source.matches("[\\u4e00-\\u9fff0-9 ：·，。;（）…%/.:\\n-]+"))
            return status(source);
        return source;
    }

    static String updateSummary(String source,String notes,String issue) {
        String suffix="";
        if (!issue.isEmpty() && source.endsWith("\n"+issue)) {
            suffix="\n"+updateMessage(issue);
            source=source.substring(0,source.length()-issue.length()-1);
        }
        int at=notes.isEmpty() ? -1 : source.indexOf("\n"+notes);
        if (at<0) return status(source)+suffix;
        return status(source.substring(0,at))+"\n"+notes+status(source.substring(at+notes.length()+1))+suffix;
    }

    static String format(String source,Object... args) {
        return String.format(Locale.ROOT,t(source),args);
    }

    static String[] titles(String[] items) {
        String[] names=new String[items.length];
        for (int i=0;i<items.length;i++) names[i]=t(items[i]);
        return names;
    }

    static void change(Context c,String code) {
        c.getSharedPreferences("settings",Context.MODE_PRIVATE).edit().putString(PREF,code).apply();
        load(c);
    }
}
