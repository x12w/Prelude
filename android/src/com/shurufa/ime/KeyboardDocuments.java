package com.shurufa.ime;

import android.content.Context;
import android.content.res.AssetManager;
import android.net.Uri;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** Source adapters. Both a packaged example and a document from the picker
 * are parsed once, before preview, and installed through the same shelf. */
final class KeyboardDocuments {
    private KeyboardDocuments() {}

    static KeyboardExtension selected(Context context, Uri uri, KeyboardExtension.Kind kind) throws IOException {
        KeyboardExtension item = KeyboardExtension.parse(DocumentIO.read(context, uri, KeyboardExtension.LIMIT));
        if (item.kind != kind) throw new IOException("wrong extension type");
        return item;
    }

    static List<KeyboardExtension> examples(AssetManager assets) throws IOException {
        List<KeyboardExtension> items = new ArrayList<>();
        String[] paths = assets.list("extensions");
        if (paths == null) return items;
        Arrays.sort(paths);
        for (String path : paths) {
            if (!path.endsWith(".tsv")) continue;
            try (InputStream in = assets.open("extensions/" + path)) {
                items.add(KeyboardExtension.parse(ExtensionFiles.read(in, KeyboardExtension.LIMIT)));
            }
        }
        items.sort(new Comparator<KeyboardExtension>() {
            public int compare(KeyboardExtension left, KeyboardExtension right) {
                return left.kind.compareTo(right.kind);
            }
        });
        return items;
    }
}
