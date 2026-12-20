// Closed vocabulary of clause openings and immediately following segmented words.
// Process train.lines in memory one line at a time. Output consists of indices and counts.
#include <cstdint>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

using namespace std;
using Index = unordered_map<string, int>;

struct Vote {
    uint32_t count = 0, last = 0;
    void record(uint32_t line) {
        if (last != line) {
            ++count;
            last = line;
        }
    }
};

struct Head {
    Vote onward;
    unordered_map<int, Vote> words;
};

static void count_clause(string_view clause, const Index& heads, const Index& words,
                         vector<Head>& result, uint32_t line) {
    string key;
    int pending = -1;
    size_t at = 0;
    while (at < clause.size()) {
        if (clause[at] == ' ') { ++at; continue; }
        auto end = clause.find(' ', at);
        if (end == string_view::npos) end = clause.size();
        auto part = clause.substr(at, end - at);
        if (part.size()%3) throw runtime_error("unexpected encoding");
        if (pending >= 0) {
            auto& head = result.at(pending);
            head.onward.record(line);
            if (part.size() <= 12) {
                auto found = words.find(string(part));
                if (found != words.end()) head.words[found->second].record(line);
            }
        }
        if (key.size() + part.size() > 24) break;
        key.append(part);
        auto hit = heads.find(key);
        pending = hit == heads.end() ? -1 : hit->second;
        at = end;
    }
}

int main(int argc, char** argv) {
    if (argc != 2) return 2;
    Index heads, words;
    string kind, text;
    while (cin >> kind >> text) {
        if (kind != "p" && kind != "w") return 2;
        Index& table = kind == "p" ? heads : words;
        if (!table.emplace(text, static_cast<int>(table.size())).second) return 2;
    }
    ifstream train(argv[1]);
    if (!train || heads.empty() || words.empty()) return 2;
    vector<Head> result(heads.size());
    uint32_t line = 0;
    while (getline(train, text)) {
        ++line;
        string_view rest(text);
        while (!rest.empty()) {
            auto end = rest.find("，");
            count_clause(rest.substr(0, end), heads, words, result, line);
            if (end == string_view::npos) break;
            rest.remove_prefix(end+3);
        }
    }
    if (!train.eof()) return 3;
    cout << line << '\n';
    for (size_t i=0; i<result.size(); ++i) {
        const auto& block = result[i];
        for (auto &item : block.words) {
            cout << i << '\t' << item.first << '\t' << item.second.count
                 << '\t' << block.onward.count << '\n';
        }
    }
}
