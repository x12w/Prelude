package com.shurufa.ime;

/** One read-only horizontal drag. Neither moving nor reversing the pointer
 * sends an editor command, schedules recognition or records a selection. */
final class DeletePreview {
    interface Source {
        Frame at(int steps);
        default boolean current() { return true; }
    }

    static final class Frame {
        final FloatingText line;
        final int count;
        final boolean selected;
        Frame(FloatingText line,int count,boolean selected) {
            this.line=line; this.count=count; this.selected=selected;
        }
    }

    private DeletePreview() { }

    static Frame line(String text,int caret,int steps) {
        int at=caret<0 ? text.length() : Math.min(caret,text.length());
        return new Frame(FloatingText.surrounding(text,at,at),steps,false);
    }

    static Frame restored(EditorDeletion.Snapshot s,EditorDeletion.Undo undo) {
        if (s==null || undo==null || !undo.guard.matches(s)) return null;
        String text=s.text.substring(0,s.from)+undo.removed+s.text.substring(s.to);
        return new Frame(FloatingText.surrounding(text,undo.a-s.offset,undo.b-s.offset),1,false);
    }

    static Source recovery(final Source original,final Frame restored) {
        return new Source() {
            public Frame at(int steps) { return steps==0 ? original.at(0) : restored; }
        };
    }

    /** The drag and its undo must show the same symbols as the composition line. */
    static Source draft(String mode,CodeKeys keys,String prefix,String raw,int caret) {
        if (keys!=null) return codes(keys,prefix,raw,caret);
        return text(prefix,"stroke".equals(mode) ? StrokeTable.faces(raw) : raw,caret,0);
    }

    static Frame restoredDraft(String mode,CodeKeys keys,String prefix,String raw,int caret) {
        Frame original=draft(mode,keys,prefix,raw,caret).at(0);
        return new Frame(original.line,1,false);
    }

    static Source editor(EditorDeletion.Snapshot s) {
        if (s==null) return null;
        if (s.selected()) return new Source() {
            public Frame at(int steps) {
                return steps==0 ? new Frame(FloatingText.surrounding(s.text,s.from,s.to),0,true)
                        : cut(s.text,s.from,s.to,1,true);
            }
        };
        // As in EditorDeletion.plan, skip a possibly truncated first cluster.
        int min=s.offset==0 ? 0 : TextEditing.move(s.text,0,1);
        return text("",s.text,s.from,min);
    }

    static Source text(final String prefix,final String raw,int caret,int min) {
        final int end=caret<0 ? raw.length() : Math.min(caret,raw.length());
        final int[] stops=TextEditing.backwards(raw,end,DeleteSwipe.MAX);
        int n=0;
        while (n+1<stops.length && stops[n+1]>=min && stops[n+1]<stops[n]) n++;
        final int max=n;
        return new Source() {
            public Frame at(int steps) {
                int count=Math.min(max,Math.max(0,steps)), start=stops[count];
                if (prefix.isEmpty()) return cut(raw,start,end,count,false);
                String kept=raw.substring(0,start)+raw.substring(end);
                return kept.isEmpty() ? line("",0,count) : line(prefix+kept,prefix.length()+start,count);
            }
        };
    }

    static Source codes(final CodeKeys keys,final String prefix,final String raw,final int caret) {
        return new Source() {
            public Frame at(int steps) {
                CodeKeys.Edit e=new CodeKeys.Edit(raw,CodeKeys.snap(raw,caret));
                int count=0;
                while (count<Math.min(steps,DeleteSwipe.MAX) && e.caret>0) { e=keys.erase(e.text,e.caret); count++; }
                return line(prefix+keys.show(e.text),prefix.length()+keys.shown(e.text,e.caret),count);
            }
        };
    }

    static Source language(final LanguageProfile profile,final String raw,final int caret) {
        return new Source() {
            private final ScriptInput.Edit[] edits=new ScriptInput.Edit[DeleteSwipe.MAX+1];
            private int ready;
            public Frame at(int steps) {
                if (edits[0]==null) edits[0]=new ScriptInput.Edit(raw,caret);
                while (ready<Math.min(steps,DeleteSwipe.MAX)) {
                    ScriptInput.Edit e=edits[ready];
                    if (e.raw.isEmpty() || e.caret==0) break;
                    edits[++ready]=ScriptInput.erase(profile,e.raw,e.caret,1);
                }
                int count=Math.min(ready,Math.max(0,steps));
                ScriptInput.Edit e=edits[count];
                return line(ScriptInput.compose(profile.code,e.raw),e.caret,count);
            }
        };
    }

    static Source ink(final int strokes) {
        return new Source() {
            public Frame at(int steps) { return new Frame(null,Math.min(strokes,steps),false); }
        };
    }

    private static Frame cut(String text,int start,int end,int steps,boolean selected) {
        String left=text.substring(Math.max(0,start-FloatingText.BEFORE),start);
        String right=text.substring(end,Math.min(text.length(),end+FloatingText.AFTER));
        return new Frame(FloatingText.parts(left,null,right,false),steps,selected);
    }
}
