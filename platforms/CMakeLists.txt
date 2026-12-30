cmake_minimum_required(VERSION 3.20)
project(PreludeNative VERSION 0.1.0 LANGUAGES CXX)
include(GNUInstallDirs)
include(CTest)
find_package(Python3 3.9 COMPONENTS Interpreter REQUIRED)
find_program(CARGO cargo REQUIRED)
get_filename_component(ROOT "${CMAKE_CURRENT_SOURCE_DIR}/.." ABSOLUTE)
set(PRELUDE_DATA "${ROOT}/data" CACHE PATH "Source dictionaries")
set(PRELUDE_RUST_TARGET "" CACHE STRING "Optional Rust target triple for cross compilation")
set(PRELUDE_DESKTOP_MODEL "" CACHE FILEPATH "Optional pinned WX05 file (default auto)")
option(PRELUDE_LIGHT "Use the small Android WX01 model" OFF)
option(PRELUDE_SPELLING "Enable the bidirectional desktop spelling model when present" ON)
set(ASSETS "${CMAKE_CURRENT_BINARY_DIR}/resources")
if(WIN32)
  set(ASSETS "${CMAKE_CURRENT_BINARY_DIR}/data")
endif()
set(RUST_TARGET_DIR "${CMAKE_CURRENT_BINARY_DIR}/cargo")
set(RUST_OUT "${RUST_TARGET_DIR}")
if(PRELUDE_RUST_TARGET)
  set(TRIPLE --target "${PRELUDE_RUST_TARGET}")
  set(RUST_OUT "${RUST_OUT}/${PRELUDE_RUST_TARGET}")
endif()
set(RUST_OUT "${RUST_OUT}/release")
set(SETTINGS_CLI "${RUST_OUT}/prelude-settings${CMAKE_EXECUTABLE_SUFFIX}")
if(MSVC)
  set(RUST_LIB "${RUST_OUT}/prelude_platform.lib")
  add_compile_options("$<$<COMPILE_LANGUAGE:CXX>:/utf-8;/W4>")
else()
  set(RUST_LIB "${RUST_OUT}/libprelude_platform.a")
  add_compile_options("$<$<COMPILE_LANGUAGE:CXX>:-Wall;-Wextra>")
endif()
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
# Locked Rust verifier and separate opt-in downloader. No ONNX runtime or
# networking is linked into an input method.
file(GLOB RUST_SOURCES CONFIGURE_DEPENDS "${ROOT}/engine/src/*.rs" "${ROOT}/engine/src/native/*.rs"
     "${ROOT}/platforms/src/*.rs")
add_custom_command(OUTPUT "${RUST_LIB}" ${SETTINGS_CLI}
  COMMAND "${CMAKE_COMMAND}" -E env --unset=MAKEFLAGS --unset=MFLAGS "${CARGO}" build --locked --release
          --manifest-path "${ROOT}/platforms/Cargo.toml" --target-dir "${RUST_TARGET_DIR}" ${TRIPLE}
  DEPENDS ${RUST_SOURCES} src/ui.tsv Cargo.toml Cargo.lock core/Cargo.toml
          "${ROOT}/android/models/en-slots.bin" "${ROOT}/prediction/exclusions.txt" "${ROOT}/prediction/syllables.txt"
          "${ROOT}/prediction/homophones.txt"
          "${ROOT}/prediction/words.tsv" "${ROOT}/prediction/context.tsv"
  VERBATIM)
add_custom_target(rust_core ALL DEPENDS "${RUST_LIB}" ${SETTINGS_CLI})
if(WIN32)
  install(PROGRAMS "${SETTINGS_CLI}" DESTINATION .)
else()
  install(PROGRAMS "${SETTINGS_CLI}" DESTINATION "${CMAKE_INSTALL_BINDIR}")
endif()
add_library(prelude_core INTERFACE)
add_dependencies(prelude_core rust_core)
target_include_directories(prelude_core INTERFACE "${ROOT}/engine/include")
target_link_libraries(prelude_core INTERFACE "${RUST_LIB}")
if(WIN32)
  target_link_libraries(prelude_core INTERFACE ws2_32 userenv bcrypt ntdll advapi32 synchronization
      kernel32 user32 shell32 ole32 oleaut32 uuid)
  if(MINGW)
    target_link_options(prelude_core INTERFACE -static -static-libgcc -static-libstdc++)
  endif()
else()
  target_link_libraries(prelude_core INTERFACE dl pthread m)
endif()

if(NOT PRELUDE_LIGHT)
  if(NOT PRELUDE_DESKTOP_MODEL AND EXISTS "${PRELUDE_DATA}/desktop.bin")
    set(PRELUDE_DESKTOP_MODEL "${PRELUDE_DATA}/desktop.bin")
  endif()
  if(PRELUDE_DESKTOP_MODEL)
    set(MODEL_ARGS --desktop "${PRELUDE_DESKTOP_MODEL}")
    set(MODEL_DEP "${PRELUDE_DESKTOP_MODEL}" "${ROOT}/prediction/daily-zh.bin")
    message(STATUS "Desktop character model: ${PRELUDE_DESKTOP_MODEL}")
    if(PRELUDE_SPELLING AND EXISTS "${PRELUDE_DATA}/spelling.bin")
      list(APPEND MODEL_ARGS --spelling "${PRELUDE_DATA}/spelling.bin")
      list(APPEND MODEL_DEP "${PRELUDE_DATA}/spelling.bin" "${ROOT}/prediction/aligned-zh.bin" "${ROOT}/prediction/dialogue-split.onnx")
      set(SPELLING_DEP "${ASSETS}/spelling.bin" "${ASSETS}/initials.bin" "${ASSETS}/dialogue-keys.bin")
    endif()
  else()
    message(STATUS "Using WX01. Run training/desktop/train.py to enable WX05.")
  endif()
endif()
file(GLOB NOTICES CONFIGURE_DEPENDS "${ROOT}/licenses/*.txt")
set(RESOURCE_FILES "${ASSETS}/pinyin.bin" "${ASSETS}/sentence.bin" "${ASSETS}/wubi.tsv"
    "${ASSETS}/links.tsv" "${ASSETS}/rare.tsv" "${ASSETS}/english.bin" "${ASSETS}/dialogue-zh.bin"
    "${ASSETS}/exact-zh.bin" "${ASSETS}/fields-zh.bin" "${ASSETS}/dialogue-next.bin" "${ASSETS}/classics.bin" "${ASSETS}/shapes.tsv" "${ASSETS}/assist.tsv"
    "${ASSETS}/ink.bin" "${ASSETS}/hand-readings.tsv")
if(MODEL_DEP)
  list(APPEND RESOURCE_FILES "${ASSETS}/words.bin" ${SPELLING_DEP})
endif()
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/model.txt" CONTENT "@PRELUDE_DATA@ @MODEL_DEP@")
add_custom_command(OUTPUT ${RESOURCE_FILES}
  COMMAND "${Python3_EXECUTABLE}" "${CMAKE_CURRENT_SOURCE_DIR}/prepare.py" "${ASSETS}"
          --data "${PRELUDE_DATA}" --utilities ${MODEL_ARGS}
  DEPENDS prepare.py assist.py ink.py words.py
          "${ROOT}/android/models/hwcnn.onnx" "${ROOT}/android/models/hwcnn_chars.txt"
          "${ROOT}/android/emoji/emoji-catalog.tsv" "${ROOT}/android/emoji/emoji-readings.tsv"
          "${ROOT}/android/emoji/emoji-en.tsv" "${ROOT}/android/emoji/emoji.tsv"
          "${ROOT}/android/src/com/shurufa/ime/SymbolCandidates.java"
          "${ROOT}/android/src/com/shurufa/ime/SymbolNames.java"
          "${ROOT}/android/src/com/shurufa/ime/Kaomoji.java"
          "${ROOT}/prediction/shapes.tsv" "${ROOT}/prediction/hand-readings.tsv"
          "${ROOT}/prediction/aligned-zh.bin" "${ROOT}/prediction/dialogue-split.onnx"
          "${CMAKE_CURRENT_BINARY_DIR}/model.txt"
          "${PRELUDE_DATA}/lexicon.tsv" "${PRELUDE_DATA}/bigram.tsv" "${PRELUDE_DATA}/wubi.tsv"
          "${ROOT}/android/models/prediction.sha256" "${ROOT}/prediction/sentence.bin"
          "${ROOT}/prediction/dialogue-zh.bin" "${ROOT}/prediction/fields-zh.bin" "${ROOT}/prediction/dialogue-next.bin" "${ROOT}/prediction/classics.bin"
          "${ROOT}/prediction/chat-spellings.bin" "${ROOT}/prediction/frequency-zh.bin"
          "${ROOT}/prediction/daily-en.bin" "${ROOT}/android/models/keys.onnx"
          "${ROOT}/android/models/en-slots.bin" "${ROOT}/training/languages/english_pack.py"
          "${PRELUDE_DATA}/en_words.tsv" "${PRELUDE_DATA}/en_bigram.tsv"
          "${ROOT}/prediction/context.tsv" "${ROOT}/prediction/words.tsv"
          "${ROOT}/prediction/official.tsv" "${ROOT}/prediction/spellings.tsv"
          "${ROOT}/prediction/rare.tsv" "${ROOT}/prediction/common.tsv" "${ROOT}/prediction/exact-zh.bin"
          "${ROOT}/LICENSE" "${ROOT}/THIRD_PARTY_NOTICES.md" ${NOTICES} ${MODEL_DEP}
  VERBATIM)
add_custom_target(resources ALL DEPENDS ${RESOURCE_FILES})
if(BUILD_TESTING)
  add_executable(session-test tests/session.cpp)
  if(SPELLING_DEP)
    target_compile_definitions(session-test PRIVATE PRELUDE_TEST_INITIALS)
  endif()
  target_link_libraries(session-test PRIVATE prelude_core)
  add_dependencies(session-test resources)
  add_executable(features-test tests/features.cpp)
  target_link_libraries(features-test PRIVATE prelude_core)
  add_dependencies(features-test resources)
  add_test(NAME desktop-features COMMAND features-test "${ASSETS}")
  add_test(NAME desktop-labels COMMAND "${Python3_EXECUTABLE}" "${CMAKE_CURRENT_SOURCE_DIR}/tests/check-labels.py")
  add_test(NAME native-session COMMAND session-test "${ASSETS}")
endif()
if(WIN32)
  add_subdirectory(windows)
elseif(CMAKE_SYSTEM_NAME STREQUAL "Linux")
  add_subdirectory(linux)
else()
  message(FATAL_ERROR "For macOS and iOS use the projects in platforms/apple")
endif()
