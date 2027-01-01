package com.shurufa.ime;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Immutable catalog for one extension type. The active ID and the content
 * it names are validated, saved and published in a single transaction. */
final class KeyboardShelf {
    static final int CAPACITY = ExtensionSpec.MAX_ENTRIES;
    private static final int LIMIT = (KeyboardExtension.LIMIT + 1) * CAPACITY + 128;
    final KeyboardExtension.Kind kind;
    final Map<String, KeyboardExtension> installed;
    final KeyboardExtension active;
    final boolean damaged;

    private KeyboardShelf(KeyboardExtension.Kind kind, Map<String, KeyboardExtension> entries,
                          KeyboardExtension active, boolean damaged) {
        this.kind = kind;
        installed = Collections.unmodifiableMap(entries);
        this.active = active;
        this.damaged = damaged;
    }

    static KeyboardShelf empty(KeyboardExtension.Kind kind) {
        return new KeyboardShelf(kind, Collections.emptyMap(), null, false);
    }

    private static void valid(boolean condition) throws IOException {
        if (!condition) throw new IOException("键盘扩展库损坏");
    }

    private static File file(File root, KeyboardExtension.Kind kind) {
        return new File(root, "keyboard-" + kind.key + ".v1");
    }

    static KeyboardShelf read(File root, KeyboardExtension.Kind kind) {
        File file = file(root, kind);
        try {
            if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return empty(kind);
            valid(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && file.length() <= LIMIT);
            try (InputStream in = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                return parse(kind, ExtensionFiles.read(in, LIMIT));
            }
        } catch (IOException | SecurityException bad) {
            return new KeyboardShelf(kind, Collections.emptyMap(), null, true);
        }
    }

    private static KeyboardShelf parse(KeyboardExtension.Kind kind, byte[] encoded) throws IOException {
        valid(encoded.length <= LIMIT);
        String source = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(encoded)).toString();
        valid(source.length() > 65 && source.charAt(64) == '\n');
        String body = source.substring(65);
        valid(ExtensionFiles.hash(body.getBytes(StandardCharsets.UTF_8)).equals(source.substring(0, 64)));
        int end = body.indexOf('\n');
        valid(end > 0);
        String selected = body.substring(0, end);
        Map<String, KeyboardExtension> entries = new LinkedHashMap<>();
        if (end + 1 < body.length()) {
            String[] docs = body.substring(end + 1).split("\n\n", CAPACITY + 1);
            valid(docs.length <= CAPACITY);
            for (int i = 0; i < docs.length; i++) {
                String doc = i + 1 == docs.length ? docs[i] : docs[i] + "\n";
                KeyboardExtension entry = KeyboardExtension.parse(doc.getBytes(StandardCharsets.UTF_8));
                valid(entry.kind == kind && entries.put(entry.id, entry) == null);
            }
        }
        valid("-".equals(selected) || entries.containsKey(selected));
        return new KeyboardShelf(kind, entries, entries.get(selected), false);
    }

    private byte[] encode() {
        StringBuilder body = new StringBuilder(active == null ? "-" : active.id).append('\n');
        int count = 0;
        for (KeyboardExtension value : installed.values()) {
            if (count++ > 0) body.append('\n');
            body.append(value.document);
        }
        String hash = ExtensionFiles.hash(body.toString().getBytes(StandardCharsets.UTF_8));
        return (hash + "\n" + body).getBytes(StandardCharsets.UTF_8);
    }

    KeyboardShelf install(KeyboardExtension entry) throws IOException {
        valid(!damaged && entry.kind == kind);
        KeyboardExtension current = installed.get(entry.id);
        if (current == null && installed.size() >= CAPACITY) throw new IOException("扩展数量已达上限");
        if (current != null && (entry.version < current.version ||
                entry.version == current.version && !entry.digest.equals(current.digest)))
            throw new IOException("版本较旧或同版本内容不同");
        if (entry == active) return this;
        Map<String, KeyboardExtension> entries = new LinkedHashMap<>(installed);
        entries.put(entry.id, entry);
        return new KeyboardShelf(kind, entries, entry, false);
    }

    KeyboardShelf select(String id) throws IOException {
        valid(!damaged && (id == null || installed.containsKey(id)));
        return new KeyboardShelf(kind, installed, installed.get(id), false);
    }

    KeyboardShelf remove(String id) throws IOException {
        valid(!damaged && installed.containsKey(id));
        Map<String, KeyboardExtension> entries = new LinkedHashMap<>(installed);
        KeyboardExtension removed = entries.remove(id);
        return new KeyboardShelf(kind, entries, removed == active ? null : active, false);
    }

    void save(File root) throws IOException {
        valid(!damaged);
        File target = file(root, kind);
        if (installed.isEmpty()) {
            Files.deleteIfExists(target.toPath());
            return;
        }
        byte[] data = encode();
        valid(data.length <= LIMIT);
        ExtensionFiles.replace(target, null, data);
    }
}
