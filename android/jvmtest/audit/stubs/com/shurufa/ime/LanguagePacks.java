package com.shurufa.ime;
import android.content.Context;
final class LanguagePacks {
    static final String REVISION="language_revision";
    static LanguageEngine testing;
    static String mode(Context c){ return c.getSharedPreferences("settings",0).getString("mode","qwerty"); }
    static void select(Context c, LanguageProfile p){c.getSharedPreferences("settings",0).edit().putString("mode",p.mode).apply();}
    static String preferred(Context c,String code){
        for(LanguageProfile p:LanguageProfile.all()) if(p.code.equals(code))return p.mode;
        return "";
    }
    static LanguageEngine engine(Context c,String code) throws java.io.IOException {
        if(testing==null || !testing.code.equals(code))throw new java.io.IOException();
        return testing;
    }
}
