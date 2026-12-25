#pragma once
#include "win.h"
#include <iterator>
#include <utility>

namespace prelude {
// An opt-in inline draft is always a TSF composition. Never emulate one by
// inserting ordinary letters or by deleting a guessed prefix at the caret.
struct Draft {
    ComPtr<ITfComposition> span;
    std::wstring shown;

    bool start(ITfContext *ctx, TfEditCookie ec, ITfRange *selection, ITfCompositionSink *sink) {
        BOOL empty = FALSE;
        ComPtr<ITfContextComposition> host;
        if (FAILED(selection->IsEmpty(ec, &empty)) || !empty ||
            FAILED(ctx->QueryInterface(IID_ITfContextComposition, &host)) || !host)
            return false;
        // Some editors accept the call but decline ownership of a new
        // composition. Keep the unconfirmed text in our panel in that case.
        return SUCCEEDED(host->StartComposition(ec, selection, sink, &span)) && span;
    }

    bool matches(ITfRange *range, TfEditCookie ec) const {
        if (shown.empty()) {
            BOOL empty = FALSE;
            return SUCCEEDED(range->IsEmpty(ec, &empty)) && empty;
        }
        // Read only our own bounded mark. An editor can replace its range
        // between key events or while a deferred focus-out is pending.
        WCHAR text[512];
        ULONG n = 0;
        return shown.size() < std::size(text) &&
               SUCCEEDED(range->GetText(ec, 0, text, ULONG(shown.size() + 1), &n)) &&
               n == shown.size() && shown.compare(0, n, text, n) == 0;
    }

    // A null context withdraws a mark without moving the user's selection.
    bool write(ITfContext *ctx, TfEditCookie ec, std::wstring text, int cursor = -1) {
        auto active = span;
        ComPtr<ITfRange> range;
        if (!active || FAILED(active->GetRange(&range)) || !range || !matches(range.Get(), ec) ||
            span.Get() != active.Get()) return false;
        if (text != shown && FAILED(range->SetText(ec, 0, text.c_str(), LONG(text.size())))) return false;
        if (span.Get() != active.Get()) return false;
        shown = std::move(text);
        if (!ctx) return true;
        TfAnchor anchor = TF_ANCHOR_END;
        if (cursor >= 0) {
            const size_t pos = caretOffset(shown, cursor);
            LONG moved = 0;
            if (pos < shown.size() && SUCCEEDED(range->ShiftStart(ec, LONG(pos), &moved, nullptr)) &&
                moved == LONG(pos)) anchor = TF_ANCHOR_START;
        }
        if (SUCCEEDED(range->Collapse(ec, anchor))) {
            TF_SELECTION selected{range.Get(), {TF_AE_END, FALSE}};
            ctx->SetSelection(ec, 1, &selected);
        }
        return true;
    }

    bool finish(ITfContext *ctx, TfEditCookie ec, std::wstring text = {}) {
        const bool written = write(ctx, ec, std::move(text));
        auto active = std::move(span);
        shown.clear();
        if (active) active->EndComposition(ec);
        return written;
    }
};
} // namespace prelude
