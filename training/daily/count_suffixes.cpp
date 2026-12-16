// Frequencies at all character positions. Includes competing continuations
// and sentence ends, for denominators in backoff.py. No hash collisions.
// Store the oldest character in the most significant 14-bit slot.
#include <algorithm>
#include <cstdint>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>
using Key = std::uint64_t;
int main(int argc, char** argv) {
    if (argc!=2) throw std::runtime_error("usage: count_suffixes WORK/zh");
    std::ios::sync_with_stdio(false);
    const std::string folder=argv[1];
    std::vector<Key> rows;
    rows.reserve(165000000);
    std::vector<unsigned char> buf(65536);
    for (int n=2;n<=4;n++) {
        rows.clear();
        Key mask=(Key(1)<<(14*n))-1;
        for (auto name:{"train","general.train","travel.train","daily.train"}) {
            std::ifstream in(folder+"/"+name+".words",std::ios::binary);
            if (!in) throw std::runtime_error("missing input");
            int length=0;
            Key v=0;
            if (in.peek()!=0) throw std::runtime_error("missing BOS");
            while (in) {
                in.read(reinterpret_cast<char*>(buf.data()),buf.size());
                if (in.gcount()%2 || in.bad()) throw std::runtime_error("bad input");
                for (int j=0;j<in.gcount()/2;j++) {
                    int id=buf[2*j]+(buf[2*j+1]<<8);
                    if (id>=16384) throw std::runtime_error("bad id");
                    if (id<2) {length=0;v=0;continue;}
                    v=((v<<14)+id)&mask;
                    if (++length>=n) rows.push_back(v);
                }
            }
        }
        std::sort(rows.begin(),rows.end());
        int total=0;
        for (size_t i=0,j;i<rows.size();i=j) {
            j=i+1;
            while (j<rows.size() && rows[j]==rows[i]) j++;
            if (j-i<8) continue;
            std::cout << n << '\t' << j-i << '\t' << rows[i] << '\n';
            ++total;
        }
        std::cerr << n << " " << rows.size() << " distinct " << total << std::endl;
    }
    if (!std::cout.flush()) throw std::runtime_error("cannot write suffixes");
}
