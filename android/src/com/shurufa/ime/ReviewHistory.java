package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Only an explicit choice on an unchanged, eligible row authorizes batch learning.
 * The containing UserModel owns the lock. Identity is stable even when the IME appends rows. */
final class ReviewHistory {
    static final int MAX_SELECTED = LearningRules.REVIEW_LIMIT;
    static final long DAY = LearningPolicy.DAY_MILLIS;

    static boolean sensitive(String text) { return DecoderBackend.LEARNING.sensitive(text); }
    static boolean eligible(String text) { return DecoderBackend.LEARNING.eligible(text); }

    static final class Row {
        // Only unlinking a neighbour preserves this in-memory identity. A user
        // edit, approval, import or replacement always gets a new identity.
        final Object origin;
        final String text;
        // Slash separates chosen words, spaces separate syllables. Never accept another row's spelling.
        final String reading;
        final long approvedAt;
        // Only adjacency is saved. Never copy the surrounding text of an editor to disk.
        final boolean follows;
        Row(String text, String reading, long approvedAt) { this(text, reading, approvedAt, false); }
        Row(String text, String reading, long approvedAt, boolean follows) {
            this(text,reading,approvedAt,follows,new Object());
        }
        private Row(String text,String reading,long approvedAt,boolean follows,Object origin) {
            this.origin=origin;
            this.text = text;
            this.follows = follows;
            this.reading = reading != null && !reading.isEmpty()
                    && SpellingMatcher.validReading(text, reading.replace('/', ' ')) ? reading : "";
            this.approvedAt = approvedAt > 0 && eligible(text) ? approvedAt : 0;
        }
        boolean approved() { return approvedAt > 0; }
    }

    static final class Snapshot {
        final List<Row> selected;
        final long trainedAt;
        final Map<Row, Row> preceding;
        Snapshot(List<Row> selected, long at) {
            this(selected, at, Collections.<Row, Row>emptyMap());
        }
        Snapshot(List<Row> selected, long at, Map<Row, Row> preceding) {
            // A link cannot authorize a row. Keep only explicit edges whose
            // two immutable identities belong to this grant, even after edits.
            this.selected = Collections.unmodifiableList(new ArrayList<>(selected));
            trainedAt = at;
            if (preceding.isEmpty()) {
                this.preceding = Collections.emptyMap();
                return;
            }
            HashSet<Row> granted = new HashSet<>(selected);
            Map<Row, Row> links = new HashMap<>();
            for (Row row : selected) {
                Row previous = preceding.get(row);
                if (row.follows && row.approved() && previous != null && previous != row
                        && previous.approved() && granted.contains(previous)) links.put(row, previous);
            }
            this.preceding = Collections.unmodifiableMap(links);
        }
    }

    final ArrayList<Row> rows = new ArrayList<>();
    volatile Snapshot snapshot = new Snapshot(Collections.<Row>emptyList(), 0);

    void add(Row row, int limit) {
        rows.add(row);
        boolean affected = false;
        while (rows.size() > limit) affected |= rows.remove(0).approved();
        if (affected) refresh(System.currentTimeMillis());
    }

    void edit(Row row, String replacement) {
        int i = rows.indexOf(row);
        if (i == -1) return;
        boolean remove = replacement == null || replacement.trim().isEmpty();
        if (!remove && row.text.equals(replacement.trim())) return;
        // Deletion must not create a link between new neighbours.
        boolean rebuild = row.approved();
        if (i + 1 < rows.size() && rows.get(i + 1).follows) {
            Row next = rows.get(i + 1);
            rows.set(i + 1, new Row(next.text, next.reading, next.approvedAt,false,next.origin));
            rebuild |= next.approved();
        }
        if (remove) rows.remove(i);
        else rows.set(i, new Row(replacement.trim(), "", 0));
        if (rebuild) refresh(System.currentTimeMillis());
    }

    boolean decide(Collection<Row> chosen, boolean approve, long now) {
        if (chosen.isEmpty() || now <= 0) return false;
        HashSet<Row> ids = new HashSet<>(chosen);
        if (approve && ids.size() + snapshot.selected.size() > MAX_SELECTED) return false;
        int found = 0;
        for (Row row : rows) if (ids.contains(row)) {
            if (row.approved() == approve || (approve && !eligible(row.text))) return false;
            found++;
        }
        if (found != ids.size()) return false; // edited/deleted while the review sheet was visible
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (ids.contains(r)) rows.set(i, new Row(r.text, r.reading, approve ? now : 0, r.follows));
        }
        refresh(now);
        return true;
    }

    void forget(String word) {
        ArrayList<Row> stale = new ArrayList<>();
        for (Row row : snapshot.selected) if (row.text.contains(word)) stale.add(row);
        if (!stale.isEmpty()) decide(stale, false, System.currentTimeMillis());
    }

    void clear() {
        rows.clear();
        snapshot = new Snapshot(Collections.<Row>emptyList(), 0);
    }

    void refresh(long time) {
        ArrayList<Row> selected = new ArrayList<>();
        for (int i = rows.size() - 1; i >= 0; i--) {
            Row row = rows.get(i);
            if (!row.approved()) continue;
            if (selected.size() >= MAX_SELECTED || !eligible(row.text))
                rows.set(i, new Row(row.text, row.reading, 0, row.follows));
            else selected.add(row);
        }
        Map<Row, Row> preceding = new HashMap<>();
        for (int i = 1; i < rows.size(); ++i) {
            Row current = rows.get(i), previous = rows.get(i - 1);
            if (current.follows && current.approved()) preceding.put(current, previous);
        }
        snapshot = new Snapshot(selected, selected.isEmpty() ? 0 : time, preceding);
    }

    static boolean due(long last, int days, long now) {
        return (days == 1 || days == 7 || days == 30)
                && (last <= 0 || last > now || now - last >= days * DAY);
    }
}
