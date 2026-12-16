// Count whole-word continuations of recent characters and distant word cues.
// Input consists exclusively of numeric IDs in the training split, produced
// by builtin.py. Sort one order at a time to bound peak memory. C++17.
#include <algorithm>
#include <cstdint>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

using Id = std::uint16_t;
using Key = std::uint64_t;
constexpr Key MASK = (Key(1) << 46) - 1;
constexpr unsigned SIZE = 16384;

std::vector<Id> read(const std::string& filename) {
    std::ifstream f(filename, std::ios::binary | std::ios::ate);
    const auto n = f.tellg();
    if (!f || n <= 0 || n % 2) throw std::runtime_error("bad stream " + filename);
    std::vector<Id> values(n / 2);
    f.seekg(0);
    if (!f.read(reinterpret_cast<char*>(values.data()), n))
        throw std::runtime_error("truncated stream");
    const Id one = 1;
    if (!*reinterpret_cast<const char*>(&one))
        for (Id& v : values) v = (v >> 8) | (v << 8);
    for (Id v : values) if (v >= SIZE) throw std::runtime_error("invalid ID");
    return values;
}

// The last 1..5 characters alone, or the last 1..2 with a recent
// non-adjacent multi-character word. Both sides use identical integer math.
void collect(const std::vector<Id>& x, const std::vector<Id>& y,
             const std::vector<Id>& tails, int order,
             std::vector<Key>& rows) {
    const bool distant = order > 5;
    const int length = distant ? order - 5 : order;
    for (size_t i = length; i < x.size(); ++i) {
        Id target=y[i]!=0 || tails.empty() ? y[i] : tails[i];
        if (target==0) continue;
        if (!y[i] && i+1<tails.size() && tails[i+1]) {
            // A multi-character suffix need not be a word on its own. Keep
            // only the full dictionary ID and require a matching cut at runtime.
            size_t start=i;
            while (start>0 && tails[start] && i-start<5) --start;
            if (y[start]>1 && length>=int(i-start)) target=SIZE | y[start];
            else if (y[start]>1) target=1;
        }
        Key suffix = 0;
        for (int j=1; j<=length; ++j) {
            if (x[i-j]<2) { suffix=0; break; }
            suffix = (suffix * 16387 + x[i-j]) & MASK;
        }
        if (!suffix) continue;
        auto emit = [&](Key key) {
            rows.push_back((((Key(order)<<46) | key) << 15) | target);
        };
        if (!distant) { emit(suffix); continue; }
        // A word starts at j and must finish before the immediate context.
        // Exclude overlapping windows, padding, and repetitions in one history.
        Id cues[4];
        int n=0;
        size_t end=i-length;
        for (size_t j=end; j>0 && i-j<24 && n<4;) {
            --j;
            if (x[j]==0) break;
            if (y[j]==0 && x[j]!=1) continue;
            if (end-j>=2 && end-j<=5 && i-end>size_t(length) && y[j]>1) {
                Id cue=y[j];
                if (std::find(cues,cues+n,cue)==cues+n) {
                    cues[n++]=cue;
                    emit((suffix*16387 + cue) & MASK);
                }
            }
            end=j;
        }
    }
}

void count(std::vector<Key>& rows, int order) {
    std::sort(rows.begin(),rows.end());
    unsigned kept=0;
    const int threshold=order<=2 ? 16 : 10;
    for (size_t i=0; i<rows.size();) {
        const Key group=rows[i]>>15;
        size_t j=i+1;
        while (j<rows.size() && (rows[j]>>15)==group) ++j;
        // Include unknown words in the denominator, never in the proposals.
        if (j-i>=size_t(threshold)) for (size_t k=i; k<j;) {
            size_t next=k+1;
            while (next<j && rows[next]==rows[k]) ++next;
            const Id id=rows[k] & (2*SIZE-1);
            if (id>1 && next-k>=size_t(threshold)) {
                std::cout << group << '\t' << id << '\t' << next-k << '\t' << j-i << '\n';
                kept++;
            }
            k=next;
        }
        i=j;
    }
    std::cerr << "order " << order << " positions " << rows.size() << " retained " << kept << std::endl;
}

int main(int argc, char** argv) {
    const bool inside=argc==3 && std::string(argv[2])=="--inside";
    if (argc!=2 && !inside) throw std::runtime_error("usage: count_links WORK/zh [--inside]");
    std::ios::sync_with_stdio(false);
    const std::string folder=argv[1];
    std::vector<Id> x,y,tails;
    for (auto name : {"train","general.train","travel.train","daily.train"}) {
        auto a=read(folder+"/"+name+".words"), b=read(folder+"/"+name+".labels");
        if (a.size()!=b.size() || a.front()!=0) throw std::runtime_error("bad alignment");
        x.insert(x.end(),a.begin(),a.end());
        y.insert(y.end(),b.begin(),b.end());
        if (inside) {
            auto c=read(folder+"/"+name+".tails");
            if (c.size()!=a.size()) throw std::runtime_error("misaligned word suffixes");
            tails.insert(tails.end(),c.begin(),c.end());
        }
    }
    std::vector<Key> rows;
    rows.reserve(x.size());
    for (int order=1; order<=7; ++order) {
        rows.clear();
        collect(x,y,tails,order,rows);
        count(rows,order);
    }
}
