#!/bin/bash
# 审计回归（改自 2026-12-12 审计证据包的 ImeProbe / EngineProbe）：
# 在合成编辑器里驱动真实 ShurufaIME，检查密码框、学习权限、上屏顺序、手写撤销、剪贴板；再测造词隔离与衰减。
# 用法：android/jvmtest/audit/run.sh <data 目录> <onnxruntime-1.20.0.jar（桌面版，Maven Central）>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); S=$HERE/../../src/com/shurufa/ime
DATA=$(cd "${1:-$HERE/../../../data}" && pwd); J=${2:-$HERE/../onnxruntime-1.20.0.jar}
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT; mkdir -p $W/cls $W/private $W/jvm
bash "$HERE/decoder-layers.sh"
source "$HERE/../../stage-assets.sh"
stage_prelude_characters "$HERE/../../../prediction/rare.tsv" "$W/jvm"
javac --release 8 -Xlint:-options -nowarn -encoding UTF-8 -cp "$J" -d $W/cls \
  "$HERE/../DecoderParityTest.java" "$HERE/../PredictionEval.java" "$HERE/../DialogueModelTest.java" "$HERE/../ContextContinuationTest.java" "$HERE/../SemanticModelTest.java" "$HERE/../TopicIndexTest.java" \
  $S/{InterestCatalog,InterestLexicon,KeyboardSplit,FloatingText,FloatingSize,DeletePreview,EditorRelocation,EnglishEdit}.java $HERE/WindowTests.java $HERE/DeleteTests.java $HERE/DragAndTapTests.java \
  $S/{ShurufaIME,CommitQueue,CandidateRow,SettingsTab,ExtensionFiles,ExtensionSpec,KeyboardExtension,KeyboardShelf,KeyboardOverlay,ClipboardHistory,ChineseResources,DecoderResources,DecoderOptions,ShapeResources,HandwritingCandidates,HandwritingWorker,PredictionDelivery,PredictionFiles,PredictionSpec,LocalPrediction,ModelAssets,BundledData,BundledCodecs,BundledLzma,BundledCache,KeyModels,MixedCandidates,PendingSave,LocalRecords,HabitStore,KeyboardLabels,CompositionExit,PredictionPrefs,InputChoices,ModeSwipe,LanguageSession,PinyinDraft,PinyinCandidates,ShapeCandidates,KeyGeometry,TypingRules,ScriptInput,LanguageProfile,LanguageEngine,LanguageArchive,LanguageNetwork,RecurrentNetwork,DailyCompact,DailyWords,DailyAttention,DailyPaths,DailyLinks,DailyReuse,DailyTails,DailyLetters,WordContext,PinyinLine,KeyboardMotion,KeyboardSize,KeyboardTools,KeyboardFill,UpdateBulletin,KeyboardLayout,KeyboardConsistency,SeparatorKey,LanguageKey,KeyboardEdit,KeyboardFlow,KeyboardDrafts,KeyboardGuideState,KeyboardSymbols,ShiftState,SpellingRules,TrialTyping,InputHabits,KeyCounts,KeyPredictor,Engine,DecoderBackend,SpellingMatcher,JavaSpelling,LearningPolicy,JavaLearning,ExactWords,JavaWords,RustDecoder,IncompleteRanker,AlignedInitials,NineOrder,ChatSpellings,SpokenModel,DialogueModel,KeySegments,ContinuationModel,SemanticModel,SemanticOffers,TopicIndex,PrefixModel,ChatPrior,SentencePrior,ConversationWindow,Classics,ShapeIndex,DecimalExpression,SpecialInput,VerificationCode,FreshPaste,WordRepair,SymbolData,SymbolCandidates,SymbolNames,SymbolPalette,EnglishArchive,EnglishEngine,EnglishChat,EnglishCandidates,Neural,UserModel,ReviewHistory,LearningRules,RecordArchive,RecordTransfer,PredictionModel,WordPack,Handwriting,TouchModel,TouchCalibration,WubiTable,Syllables,CodeKeys,DoublePinyin,Bopomofo,StrokeTable,JamoKeys,SpeechEngine,SpeechModels,SpeechFeatures,SpeechModel,SpeechPhrases,VoiceInput,Emoji,Kaomoji,ExpressionHistory,ExpressionPages,EmojiSuggestions,HwCnn,QuickText,TextEditing,EditorActions,EditorDeletion,CommitTrail,DeleteSwipe,CursorSwipe,KeyboardFit,KeyboardPacking,KeyboardLibrary}.java \
  $(find $HERE/stubs -name '*.java' | sort) $HERE/ImeProbe.java $HERE/CommitQueueTests.java $HERE/CandidateRowTests.java $HERE/RuntimeTests.java $HERE/ExtensionTests.java $HERE/EngineProbe.java $HERE/PredictionProbe.java $HERE/EnglishCandidateTests.java $HERE/LiteralInputTests.java $HERE/LanguageIsolationTests.java $HERE/InputChoiceTests.java $HERE/HandwritingTests.java $HERE/PredictionTests.java $HERE/FrequencyTests.java $HERE/CustomizationTests.java $HERE/KeyboardLayoutTests.java $HERE/KeyboardBatchTests.java $HERE/KeyboardBoardTests.java $HERE/SymbolCandidateTests.java $HERE/EditingTests.java $HERE/ExpandedCandidateTests.java $HERE/InitialsTests.java $HERE/IncompleteTests.java $HERE/ChatTests.java $HERE/EmojiTests.java $HERE/PinyinLineTests.java $HERE/ToolsTests.java $HERE/DualPredictionTests.java $HERE/FreshPasteTests.java $HERE/VerificationTests.java $HERE/RecordTransferTests.java $HERE/CodeKeyboardTests.java $HERE/VoiceTests.java $HERE/SpeechTests.java
# The same backend must exercise IME, editor privacy and runtime reloads too.
vm=(-Dstdout.encoding=UTF-8)
case "${PRELUDE_TEST_DECODER:-auto}" in
  rust)
    PRELUDE_DECODER=rust bash "$HERE/../../decoder/build.sh" "$W/decoder" host
    vm+=(-Dprelude.decoder=rust "-Djava.library.path=$W/decoder") ;;
  java) vm+=(-Dprelude.decoder=java) ;;
  auto) ;;
  *) echo "Unknown PRELUDE_TEST_DECODER" >&2; exit 2 ;;
esac
audit_java() { java "${vm[@]}" "$@"; }
cd $W/jvm
audit_java -Xmx128m -cp "$W/cls" com.shurufa.ime.CommitQueueTests
audit_java -Xmx128m -cp "$W/cls:$J" com.shurufa.ime.CandidateRowTests
audit_java -Xmx256m -cp "$W/cls:$J" com.shurufa.ime.ExtensionTests "$HERE/../../../extensions" "$W/extensions"
audit_java -Xmx256m -cp "$W/cls:$J" com.shurufa.ime.RecordTransferTests "$W"
echo "=== IME ==="; audit_java -Xmx2g -cp $W/cls:"$J" -Ddata="$DATA" -Dprediction=$HERE/../../../prediction -Dmodels=$HERE/../../models -Demoji=$HERE/../../emoji -Dsandbox=$W/private com.shurufa.ime.ImeProbe
echo "=== 引擎 ==="; audit_java -Xmx2g -cp $W/cls:"$J" com.shurufa.ime.EngineProbe "$DATA" $W
echo "=== 中文对话、混拼与接续 ==="
if [[ "${PRELUDE_TEST_DECODER:-}" == rust ]]; then
  audit_java -Xcheck:jni -Xmx512m -cp "$W/cls:$J" com.shurufa.ime.DecoderParityTest "$HERE/../../../prediction"
fi
audit_java -Xmx2g -cp "$W/cls:$J" com.shurufa.ime.DialogueModelTest "$DATA" "$HERE/../../../prediction"
audit_java -Xmx2g -cp "$W/cls:$J" com.shurufa.ime.ContextContinuationTest "$DATA" "$HERE/../../../prediction"
audit_java -Xmx2g -cp "$W/cls:$J" com.shurufa.ime.SemanticModelTest "$DATA" "$HERE/../../../prediction"
audit_java -Xmx2g -cp "$W/cls:$J" com.shurufa.ime.TopicIndexTest "$DATA" "$HERE/../../../prediction"
mkdir -p "$W/forecast"
echo "=== 预测与授权 ==="
audit_java -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/forecast" com.shurufa.ime.PredictionProbe

mkdir "$W/deletion"
audit_java -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/deletion" com.shurufa.ime.DeleteTests

mkdir "$W/literal"
audit_java -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/literal" com.shurufa.ime.LiteralInputTests

mkdir "$W/choices"
audit_java -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/choices" com.shurufa.ime.InputChoiceTests

mkdir "$W/codes"
echo "=== 双拼、笔画、注音与韩文、假名键盘 ==="
audit_java -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/codes" com.shurufa.ime.CodeKeyboardTests

mkdir "$W/voice"
echo "=== 语音键盘 ==="
audit_java -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/voice" com.shurufa.ime.VoiceTests
# 有模型包时再核对特征、张量和解码：SPEECH_PACK=<包目录>
audit_java -Xmx2g -cp "$W/cls:$J" com.shurufa.ime.SpeechTests ${SPEECH_PACK:+"$SPEECH_PACK"}

if [[ -n "${LANGUAGE_WORK:-}" ]]; then
  mkdir "$W/languages"
  javac --release 8 -nowarn -encoding UTF-8 -d "$W/cls" -cp "$W/cls:$J" \
    "$HERE/../languages/LanguageTest.java" "$HERE/LanguageServiceTest.java"
  audit_java -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
    -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/languages" \
    com.shurufa.ime.LanguageServiceTest "$LANGUAGE_WORK"
fi

mkdir "$W/runtime"
audit_java -Xmx2g -cp "$W/cls:$J" -Ddata="$DATA" -Dprediction="$HERE/../../../prediction" \
  -Dmodels="$HERE/../../models" -Demoji="$HERE/../../emoji" -Dsandbox="$W/runtime" com.shurufa.ime.RuntimeTests
