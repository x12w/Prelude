#pragma once
#include <fcitx/inputpanel.h>
#include <algorithm>
#include <string_view>

namespace prelude {
// Qt and KWin can commit the last client preedit themselves when a text
// input is recreated. Match Prelude's DontCommit flag for unconverted
// spelling in the optional Fcitx pinyin engines. Leave the selected prefix,
// explicit Return, candidate commits and engine-switch policy untouched.
inline void protectPinyin(fcitx::InputPanel &panel, std::string_view method, bool inPanel = false) {
    if (method != "pinyin" && method != "shuangpin") return;
    const auto &text = panel.clientPreedit();
    if (text.empty()) return;
    if (inPanel) {
        // CommitPreview already supplies the actual spelling separately.
        // ComposingPinyin may report a fake caret at byte 0 and highlight
        // the typed prefix to place the editor's popup at the start.
        if (panel.preedit().empty()) {
            auto draft = text;
            if (text.cursor() == 0 && text.formatAt(0).test(fcitx::TextFormatFlag::HighLight))
                draft.setCursor(text.stringAt(0).size());
            panel.setPreedit(draft);
        }
        panel.setClientPreedit({});
        return;
    }
    const auto raw = text.toString();
    const auto last = raw.find_last_not_of("abcdefghijklmnopqrstuvwxyz ';");
    const size_t start = last == std::string::npos ? 0 : last + 1;
    if (start == raw.size()) return;
    fcitx::Text marked;
    size_t offset = 0;
    for (size_t i = 0; i < text.size(); ++i) {
        const auto &part = text.stringAt(i);
        const auto flags = text.formatAt(i);
        const size_t keep = offset < start ? std::min(start - offset, part.size()) : 0;
        if (keep) marked.append(part.substr(0, keep), flags);
        if (keep < part.size()) marked.append(part.substr(keep), flags | fcitx::TextFormatFlag::DontCommit);
        offset += part.size();
    }
    marked.setCursor(text.cursor());
    panel.setClientPreedit(marked);
}
} // namespace prelude
