#!/bin/bash
# 审计回归（改自 2026-12-12 审计证据包的 ImeProbe / EngineProbe）：
# 在合成编辑器里驱动真实 ShurufaIME，检查密码框、学习权限、上屏顺序、手写撤销、剪贴板；再测造词隔离与衰减。
# 用法：android/jvmtest/audit/run.sh <data 目录> <onnxruntime-1.20.0.jar（桌面版，Maven Central）>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); S=$HERE/../../src/com/shurufa/ime
DATA=$(cd "${1:-$HERE/../../../data}" && pwd); J=${2:-$HERE/../onnxruntime-1.20.0.jar}
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT; mkdir -p $W/cls $W/private $W/jvm
source "$HERE/../../stage-assets.sh"
stage_prelude_characters "$HERE/../../../prediction/rare.tsv" "$W/jvm"
javac --release 8 -Xlint:-options -nowarn -encoding UTF-8 -cp "$J" -d $W/cls \
  "$HERE/../PredictionEval.java" "$HERE/../DialogueModelTest.java" \
  $S/{InterestCatalog,InterestLexicon,KeyboardSplit,FloatingText,FloatingSize,DeletePreview,EditorRelocation,EnglishEdit}.java $HERE/WindowTests.java $HERE/DeleteTests.java $HERE/DragAndTapTests.java \
  $S/{ShurufaIME,BundledData,CompositionExit,PredictionPrefs,InputChoices,ModeSwipe,LanguageSession,ScriptInput,LanguageProfile,LanguageEngine,LanguageArchive,LanguageNetwork,RecurrentNetwork,DailyCompact,DailyWords,DailyAttention,DailyPaths,DailyLinks,DailyReuse,DailyTails,DailyLetters,WordContext,PinyinLine,KeyboardMotion,KeyboardSize,KeyboardTools,KeyboardFill,UpdateBulletin,KeyboardLayout,KeyboardConsistency,SeparatorKey,LanguageKey,KeyboardEdit,KeyboardFlow,KeyboardDrafts,KeyboardGuideState,KeyboardSymbols,ShiftState,SpellingRules,TrialTyping,InputHabits,KeyCounts,KeyPredictor,Engine,ExactWords,IncompleteRanker,AlignedInitials,NineOrder,ChatSpellings,SpokenModel,DialogueModel,KeySegments,ContinuationModel,ChatPrior,SentencePrior,ConversationWindow,Classics,ShapeIndex,DecimalExpression,SpecialInput,VerificationCode,FreshPaste,WordRepair,SymbolCandidates,SymbolNames,SymbolPalette,EnglishArchive,EnglishEngine,EnglishChat,EnglishCandidates,Neural,UserModel,ReviewHistory,RecordArchive,RecordTransfer,PredictionModel,WordPack,Handwriting,TouchModel,TouchCalibration,WubiTable,Syllables,CodeKeys,DoublePinyin,Bopomofo,StrokeTable,JamoKeys,SpeechEngine,SpeechModels,SpeechFeatures,SpeechModel,SpeechPhrases,VoiceInput,Emoji,Kaomoji,ExpressionHistory,ExpressionPages,EmojiSuggestions,HwCnn,QuickText,TextEditing,EditorActions,EditorDeletion,CommitTrail,DeleteSwipe,CursorSwipe,KeyboardFit,KeyboardPacking,KeyboardLibrary}.java \
  $(find $HERE/stubs -name '*.java' | sort) $HERE/ImeProbe.java $HERE/EngineProbe.java $HERE/PredictionProbe.java $HERE/EnglishCandidateTests.java $HERE/LiteralInputTests.java $HERE/LanguageIsolationTests.java $HERE/InputChoiceTests.java $HERE/HandwritingTests.java $HERE/PredictionTests.java $HERE/FrequencyTests.java $HERE/CustomizationTests.java $HERE/KeyboardLayoutTests.java $HERE/KeyboardBatchTests.java $HERE/KeyboardBoardTests.java $HERE/SymbolCandidateTests.java $HERE/EditingTests.java $HERE/ExpandedCandidateTests.java $HERE/InitialsTests.java $HERE/IncompleteTests.java $HERE/ChatTests.java $HERE/EmojiTests.java $HERE/PinyinLineTests.java $HERE/ToolsTests.java $HERE/DualPredictionTests.java $HERE/FreshPasteTests.java $HERE/VerificationTests.java $HERE/RecordTransferTests.java $HERE/CodeKeyboardTests.java $HERE/VoiceTests.java $HERE/SpeechTests.java
cd $W/jvm
java -Dstdout.encoding=UTF-8 -Xmx256m -cp "$W/cls:$J" com.shurufa.ime.RecordTransferTests "$W"
echo "=== IME ==="; java -Dstdout.encoding=UTF-8 -Xmx2g -cp $W/cls:"$J" -Ddata="$DATA" -Dprediction=$HERE/../../../prediction -Dmodels=$HERE/../../models -Demoji=$HERE/../../emoji -Dsandbox=$W/private com.shurufa.ime.ImeProbe
echo "=== 引擎 ==="; java -Dstdout.encoding=UTF-8 -Xmx2g -cp $W/cls:"$J" com.shurufa.ime.EngineProbe "$DATA" $W
echo "=== 中文对话、混拼与接续 ==="
java -Dstdout.encoding=UTF-8 -Xmx2g -cp "$W/cls:$J" com.shurufa.ime.DialogueModelTest "$DATA" "$HERE/../../../prediction"
mkdir -p "$W/forecast"
echo "=== 预测与授权 ==="
java -Dstdout.encoding=UTF-8 -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/forecast" com.shurufa.ime.PredictionProbe

mkdir "$W/deletion"
java -Dstdout.encoding=UTF-8 -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/deletion" com.shurufa.ime.DeleteTests

mkdir "$W/literal"
java -Dstdout.encoding=UTF-8 -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/literal" com.shurufa.ime.LiteralInputTests

mkdir "$W/choices"
java -Dstdout.encoding=UTF-8 -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/choices" com.shurufa.ime.InputChoiceTests

mkdir "$W/codes"
echo "=== 双拼、笔画、注音与韩文、假名键盘 ==="
java -Dstdout.encoding=UTF-8 -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/codes" com.shurufa.ime.CodeKeyboardTests

mkdir "$W/voice"
echo "=== 语音键盘 ==="
java -Dstdout.encoding=UTF-8 -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/voice" com.shurufa.ime.VoiceTests
# 有模型包时再核对特征、张量和解码：SPEECH_PACK=<包目录>
java -Dstdout.encoding=UTF-8 -Xmx2g -cp "$W/cls:$J" com.shurufa.ime.SpeechTests ${SPEECH_PACK:+"$SPEECH_PACK"}

if [[ -n "${LANGUAGE_WORK:-}" ]]; then
  mkdir "$W/languages"
  javac --release 8 -nowarn -encoding UTF-8 -d "$W/cls" -cp "$W/cls:$J" \
    "$HERE/../languages/LanguageTest.java" "$HERE/LanguageServiceTest.java"
  java -Dstdout.encoding=UTF-8 -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
    -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/languages" \
    com.shurufa.ime.LanguageServiceTest "$LANGUAGE_WORK"
fi
