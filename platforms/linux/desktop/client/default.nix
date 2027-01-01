# This renderer is loaded in toolkit processes. It has no dependency on
# the input service, dictionaries, user profile, or Rust prediction runtime.
{
  lib,
  stdenv,
  cmake,
  pkg-config,
  pango,
  fribidi,
  cairo,
  libsysprof-capture ? null,
}:
stdenv.mkDerivation {
  pname = "prelude-panel";
  version = "1";
  src = lib.fileset.toSource {
    root = ../../../..;
    fileset = lib.fileset.unions [
      ./CMakeLists.txt
      ./prelude-panel.h
      ./prelude-popup.h
      ./prelude-qt-popup.h
      ./prelude-gtk-popup.h
      ./prelude-panel.cpp
      ./style.h
      ../ribbon.cpp
      ../ribbon.h
      ../theme/catalog.cmake
      ../theme/catalog.h.in
      ../theme/catalog.json
      ../theme/presets.json
      ../../../../engine/include/prelude_art.h
      ../../../../engine/include/prelude_style.h
      ../../../../engine/include/prelude_colors.h
      ../../../../engine/include/prelude_presets.h
      ../../../../engine/include/prelude_preset_data.h
    ];
  };
  cmakeDir = "../platforms/linux/desktop/client";
  nativeBuildInputs = [
    cmake
    pkg-config
  ];
  buildInputs = [
    pango
    fribidi
    cairo
  ]
  ++ lib.optional (libsysprof-capture != null) libsysprof-capture;
}
