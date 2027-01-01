package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One candidate strip, including the mapping back to the original list.
 * Only inserted choices need metadata. Identical labels can have different
 * actions, and multiple source candidates can have the same spelling.
 */
final class CandidateRow {
    enum Kind { ORIGINAL, ENGLISH, EMOJI, SYMBOL, SHORTCUT }

    static final class Choice {
        final Kind kind;
        final String value;
        final int sourceIndex;

        private Choice(Kind kind, String value, int sourceIndex) {
            this.kind = kind;
            this.value = value;
            this.sourceIndex = sourceIndex;
        }
    }

    private static final class Insert {
        int position;
        final Kind kind;

        Insert(int position, Kind kind) {
            this.position = position;
            this.kind = kind;
        }
    }

    private List<String> labels, hints;
    private boolean shared;
    private ArrayList<Insert> extras;

    // The renderer may borrow a decoder result. Copy only when adding a slot.
    static CandidateRow borrow(List<String> labels, List<String> hints) {
        CandidateRow row = new CandidateRow(labels, hints);
        row.shared = true;
        return row;
    }

    static CandidateRow empty() {
        return borrow(Collections.<String>emptyList(), null);
    }

    // Takes ownership of mutable output lists, e.g. trial labels and hints.
    CandidateRow(List<String> labels, List<String> hints) {
        this.labels = labels;
        this.hints = hints;
    }

    List<String> labels() { return labels; }
    List<String> hints() { return hints; }
    int size() { return labels.size(); }

    void insert(int at, Kind kind, String value) {
        if (kind == Kind.ORIGINAL) throw new IllegalArgumentException("original candidate");
        if (at < 0 || at > size()) throw new IndexOutOfBoundsException();
        boolean pad = hints != null && (!hints.isEmpty() || labels.isEmpty());
        if (shared) {
            labels = new ArrayList<>(labels);
            if (pad) hints = new ArrayList<>(hints);
            shared = false;
        }
        if (pad) hints.add(Math.min(at, hints.size()), "");
        labels.add(at, value);
        if (extras == null) extras = new ArrayList<>(4);
        int i = extras.size();
        while (i > 0 && extras.get(i - 1).position >= at) extras.get(--i).position++;
        extras.add(i, new Insert(at, kind));
    }

    int count(Kind kind) {
        if (kind == Kind.ORIGINAL) return size() - (extras == null ? 0 : extras.size());
        int n = 0;
        if (extras != null) for (Insert item : extras) if (item.kind == kind) n++;
        return n;
    }

    // Also translates a boundary just beyond the last visible source word.
    int displayIndex(int source) {
        int position = source;
        if (extras != null) for (Insert item : extras) {
            if (item.position > position) break;
            position++;
        }
        return position;
    }

    Choice choice(int position) {
        if (position < 0 || position >= size()) return null;
        int source = position;
        if (extras != null) for (Insert item : extras) {
            if (item.position > position) break;
            if (item.position == position) return new Choice(item.kind, labels.get(position), -1);
            source--;
        }
        return new Choice(Kind.ORIGINAL, labels.get(position), source);
    }
}
