#!/usr/bin/env bash
# Run from android/. Both build paths use the same explicit allowlist.
stage_prelude_assets() {
  local data="$1" dest="$2" name
  mkdir -p "$dest"
  # Keep both packaging paths strict even where the Python source checks are not installed.
  awk -F '\t' '
    NR==1 && $0!="# zh\ten\tja\tko\tes\tfr\tde\tpt\tru" { exit 1 }
    NF!=9 || seen[$1]++ { exit 1 }
    { for (n=1;n<=9;n++) if (!length($n)) exit 1 }
    END { if (NR<2) exit 1 }
  ' i18n/ui.tsv || { echo "检查 android/i18n/ui.tsv 的语言列和重复文案。" >&2; return 1; }
  cp i18n/ui.tsv "$dest/"
  # Only browse metadata and examples. Bodies and glossaries are requested by the user.
  python3 -B ../training/words/domains/stage_android.py "$dest/interests" --locales || return 1
  for name in lexicon.tsv bigram.tsv lm/vocab.txt wubi.tsv hw.bin en_words.tsv en_bigram.tsv; do
    cp "$data/$name" "$dest/"
  done
  cp ../prediction/candidates.onnx "$dest/model.onnx"
  cp ../prediction/dialogue-split.onnx "$dest/"
  cp ../prediction/frequency-zh.bin ../prediction/common.tsv ../prediction/hand-readings.tsv "$dest/"
  cp models/en-slots.bin "$dest/"
  cp ../prediction/shapes.tsv ../prediction/strokes.tsv ../prediction/classics.bin ../prediction/sentence.bin "$dest/"
  cp ../prediction/{daily-zh,daily-en,daily-zh-links,daily-initials,spoken,dialogue-zh,fields-zh,dialogue-next,chat-spellings,aligned-zh,nine-initials,nine-order}.bin "$dest/"
  # Keep attribution and license terms alongside the resources in both APKs.
  mkdir -p "$dest/licenses"
  cp ../licenses/{daily-en,FlagEmbedding-MIT}.txt "$dest/licenses/"
  cp ../LICENSE ../THIRD_PARTY_NOTICES.md "$dest/"
  cp ../licenses/{onnxruntime-MIT,onnxruntime-ThirdPartyNotices,zinnia-BSD}.txt \
     ../licenses/{CC-BY-4.0,CC-BY-SA-4.0,LGPL-2.1,LGPL-3.0,GPL-3.0}.txt \
     ../licenses/{THUOCL-MIT,jieba-MIT,phrase-pinyin-data-MIT,pypinyin-MIT,Unicode-License-V3}.txt \
     ../licenses/{shapes-NOTICE,han-ideographs-CC0,chaizi-CC-BY-3.0}.txt \
     ../licenses/{dictionary-MIT,poetry-MIT,CDial-GPT-MIT,androidx-autofill-Apache-2.0}.txt "$dest/licenses/"
  cp ../prediction/spoken-en.tsv ../prediction/official.tsv ../prediction/spellings.tsv ../prediction/incomplete.tsv ../prediction/chat.tsv ../prediction/chat-links.tsv ../prediction/context.tsv ../prediction/words.tsv ../prediction/rare.tsv emoji/emoji.tsv emoji/emoji-catalog.tsv emoji/emoji-readings.tsv emoji/emoji-en.tsv models/keys.onnx models/hwcnn.onnx models/hwcnn_chars.txt "$dest/"
  # Verify the staged bytes against the same pinned hashes the offline loader uses.
  check_prelude_word_asset "$dest/official.tsv" BASE_SHA || return 1
  check_prelude_word_asset "$dest/spellings.tsv" BASE_RULES || return 1
  # Vocab order, lexicon ids, and their derived tables are a single data contract.
  (cd "$dest" && sha256sum --quiet -c -) <models/prediction.sha256 || {
    echo "预测资源校验失败，请核对模型、字表、词典和索引版本。" >&2
    return 1
  }
}

check_prelude_word_asset() {
  local file="$1" pin="$2" sum
  sum=$(sha256sum < "$file")
  if ! grep -Eq "[[:space:]]${pin}[[:space:]]*=[[:space:]]*\"${sum%% *}\"[[:space:]]*;" src/com/shurufa/ime/OfficialWords.java; then
    echo "$(basename "$file") 与 OfficialWords.$pin 的校验值不一致，请核对词包和规则来源。" >&2
    return 1
  fi
}

# Use only the public style builders. The platform hosts the rendered suggestion.
prepare_prelude_autofill() {
  local aar=libs/autofill-1.3.0.aar
  printf '%s  %s\n' b5a217cee7724ea42a382965a9b22a330b988d62cb97abe1b1af50e54370c322 "$aar" | sha256sum --quiet -c - || return 1
  unzip -p "$aar" classes.jar > "$1"
}

check_prelude_runtime() {
  local expected=04a4617a9c797cf49225595e45b5546081cb34c86ac817581141577d3b7dbfe2
  local sources=e1159010e3082fcb776de4c2c006dc4c6ebdbf19b09a03993fa01c568c3d43a6
  printf '%s  %s\n%s  %s\n' "$expected" "$1" "$sources" "$2" | sha256sum --quiet -c -
}

# Release builds require an explicit service. Preview builds default to offline.
generate_prelude_endpoints() {
  local dir="$1/com/shurufa/ime" config="$2" server=""
  if [[ -n "$config" ]]; then
    [[ -f "$config" ]] || { echo "缺少 $config，请按照 endpoints.properties.example 配置服务器" >&2; return 1; }
    server=$(sed -n 's/^server=//p' "$config" | tr -d '\r')
    [[ "$server" =~ ^https://[A-Za-z0-9.-]+$ && "$server" != *example* ]] ||
      { echo "server 必须为实际的 https://域名，不带路径和结尾斜杠" >&2; return 1; }
  fi
  local channel=${PRELUDE_LANGUAGE_CHANNEL:-stable}
  [[ "$channel" == stable || "$channel" == beta ]] || { echo "Unknown language channel" >&2;return 1; }
  mkdir -p "$dir"
  cat > "$dir/Endpoints.java" <<JAVA
package com.shurufa.ime;
final class Endpoints {
    static final String BASE = "$server";
    static final String HOST = "${server#https://}";
    static final String LANGUAGE_CHANNEL = "$channel";
    private Endpoints() { }
}
JAVA
}
