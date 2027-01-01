package com.shurufa.ime;

import android.content.SharedPreferences;

/** Translate settings at the session boundary. The host supplies the current editor permission. */
final class DecoderOptions {
    private DecoderOptions() {}

    static void english(EnglishEngine g,SharedPreferences p) {
        g.correction=PredictionPrefs.enabled(p,"en","correction");
        g.preferChat=InputChoices.option(p,"en",InputChoices.CANDIDATES)
                && p.getBoolean(PredictionPrefs.key("en","prefer_chat"),true);
    }

    static void apply(Engine e, EnglishEngine g, SharedPreferences p, boolean learnOk, InputHabits habits) {
        if (g!=null) g.privacy=!learnOk;
        if (e==null) return;
        e.privacy = !learnOk;
        e.reviewFirst = !p.getBoolean("instant_learning", true);
        e.recordHistory = p.getBoolean("record_chinese", true);
        e.conversation.configure(e.privacy || e.reviewFirst || !e.recordHistory ? 0
                : p.getInt(ConversationWindow.PREF,0));
        e.offerStarters = p.getBoolean("predict_start", true);
        e.offerEmpty = p.getBoolean("predict_empty", e.offerStarters);
        e.offerNext = p.getBoolean("predict_next", true);
        e.offerCompletions = p.getBoolean("predict_complete", true);
        e.offerClassics = p.getBoolean("predict_classics", true);
        e.offerSymbols = p.getBoolean("symbol_cand", true);
        e.alpha = InputChoices.uses(p,"zh",InputChoices.CANDIDATES) ? 0.3 : 0.0;
        e.enhanceIncomplete = p.getBoolean("incomplete_rank", true);
        e.preferChat = p.getBoolean("prefer_chat", true);
        e.correction = p.getBoolean("correction", true);
        InputHabits h = !e.privacy && p.getBoolean("habit_adapt", true) ? habits : new InputHabits();
        double fd = h.fuzzyDelta();
        e.initialPreference = h.initialPreference();
        e.initialKeyPreference = p.getBoolean("instant_learning", true) ? h.initialKeyPreference() : 0;
        e.ninePreference = h.ninePreference();
        e.fuzzyPenaltyParsable = 8.0 + fd;
        e.fuzzyPenaltyBroken = 5.0 + fd * 0.6;
        if (g!=null) english(g,p);
    }
}
