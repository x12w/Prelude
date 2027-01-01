package com.shurufa.ime;

/** Activity results share one namespace even when a different panel handles each result. */
final class SettingsRequest {
    private SettingsRequest() {}

    static final int UNLOCK=41, RESET=42;
    static final int IMAGE=60, SIZE=70;
    static final int WORDS=144, DIRECTORY=145, INTERESTS=146, IMPORT=147, EXPORT=148, SENTENCE=149;

    static final int LAYOUT=150, STYLE=151, EXACT=152;
    static boolean prediction(int code) { return code==WORDS || code==DIRECTORY || code==SENTENCE || code==EXACT; }
}
