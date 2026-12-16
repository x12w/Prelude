package com.shurufa.ime;
import android.content.Context;
final class LanguagePacks {
    static final String REVISION="language_revision";
    static LanguageEngine testing;
    static final java.util.Map<String,LanguageEngine> installed=new java.util.HashMap<>();
    static void prepare(Context c) { }
    static void trim() { }
    static volatile String testEnglish="";
    static String englishToken(Context c) { return testEnglish; }
    static EnglishArchive.Assets assets(Context c) { return c.getAssets()::open; }
    static EnglishArchive readEnglish(Context c,String sha) throws java.io.IOException {
        if (sha.equals("local-test")) return new EnglishArchive(assets(c));
        throw new java.io.IOException("no downloaded English fixture");
    }
    static void englishFailed(Context c,String sha) { throw new AssertionError("unexpected English download"); }
    static String mode(Context c){
        android.content.SharedPreferences p=c.getSharedPreferences("settings",0);
        return InputChoices.managed(p) ? InputChoices.primary(p) : p.getString("mode","qwerty");
    }
    static void select(Context c, LanguageProfile p){c.getSharedPreferences("settings",0).edit().putString("mode",p.mode).putBoolean("start_english",false).apply();}
    static String preferred(Context c,String code){
        for(LanguageProfile p:LanguageProfile.all()) if(p.code.equals(code))return p.mode;
        return "";
    }
    static LanguageEngine engine(Context c,String code) throws java.io.IOException {
        if(testing!=null && testing.code.equals(code))return testing;
        if(installed.containsKey(code))return installed.get(code);
        throw new java.io.IOException();
    }
}
