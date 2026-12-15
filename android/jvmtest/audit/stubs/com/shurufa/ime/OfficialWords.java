package com.shurufa.ime;

final class Endpoints {
    static String BASE="https://preview.invalid",LANGUAGE_CHANNEL="beta";
}
final class OfficialWords {
    static WordPack pack = WordPack.EMPTY;
    static void attach(android.content.Context context) { }
    static WordPack words() { return pack; }
}
