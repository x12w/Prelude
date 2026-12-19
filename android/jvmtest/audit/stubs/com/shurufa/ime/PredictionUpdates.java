package com.shurufa.ime;
import android.content.Context;
// The desktop harness uses no Android document provider or scheduler.
final class PredictionUpdates {
    static void onUse(Context context) {}
    static void attach(Context context, Engine engine) {}
    static InterestCatalog.Selection readyInterests() { return InterestCatalog.Selection.NONE; }
    static InterestCatalog.Selection interests(Context context) { return InterestCatalog.Selection.NONE; }
}
