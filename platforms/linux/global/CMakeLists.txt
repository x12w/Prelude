set(CMAKE_INSTALL_DEFAULT_COMPONENT_NAME session)
find_package(PkgConfig REQUIRED)
pkg_check_modules(PALETTE REQUIRED IMPORTED_TARGET gio-2.0)
add_executable(prelude-global main.cpp palette.cpp)
target_link_libraries(prelude-global PRIVATE prelude-input-client prelude_core PkgConfig::PALETTE)
target_include_directories(prelude-global PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
target_link_options(prelude-global PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections)
set_target_properties(prelude-global PROPERTIES INSTALL_RPATH "${CMAKE_INSTALL_FULL_LIBDIR}/prelude")
add_dependencies(prelude-global resources)

if(PRELUDE_GNOME AND PALETTE_VERSION VERSION_GREATER_EQUAL 2.68)
  target_sources(prelude-global PRIVATE shell.cpp)
  target_compile_definitions(prelude-global PRIVATE PRELUDE_GNOME)
  install(FILES gnome/metadata.json gnome/extension.js
          DESTINATION "${CMAKE_INSTALL_DATADIR}/gnome-shell/extensions/prelude@wenxian.org")
elseif(PRELUDE_GNOME)
  message(STATUS "Skipping GNOME Shell adapter (requires GIO >= 2.68)")
endif()

if(PRELUDE_WAYLAND)
  enable_language(C)
  pkg_check_modules(GLOBAL_WL REQUIRED IMPORTED_TARGET wayland-client>=1.22 wayland-cursor)
  pkg_get_variable(protocols wayland-protocols pkgdatadir)
  find_program(WAYLAND_SCANNER wayland-scanner REQUIRED)
  include(../desktop/wayland.cmake)
  set(input "${protocols}/unstable/input-method/input-method-unstable-v1.xml")
  if(NOT EXISTS "${input}")
    message(FATAL_ERROR "The Wayland backend requires wayland-protocols")
  endif()
  prelude_protocol(prelude-global input-method PRELUDE_WAYLAND "${input}" wayland-protocols)
  foreach(protocol input-method-unstable-v2 virtual-keyboard-unstable-v1)
    prelude_protocol(prelude-global ${protocol} PRELUDE_WAYLAND
      "${CMAKE_CURRENT_SOURCE_DIR}/../direct/protocol/${protocol}.xml" wlroots)
  endforeach()
  if(BUILD_TESTING AND PRELUDE_INTEGRATION)
    add_executable(prelude-sway-keys ../../tests/sway-keys.cpp
      virtual-keyboard-unstable-v1-client.h virtual-keyboard-unstable-v1-client.c)
    target_include_directories(prelude-sway-keys PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
    pkg_check_modules(TEST_XKB REQUIRED IMPORTED_TARGET xkbcommon)
    target_link_libraries(prelude-sway-keys PRIVATE PkgConfig::GLOBAL_WL PkgConfig::TEST_XKB)
  endif()
  prelude_scale(prelude-global)
  prelude_protocol(prelude-global layer-shell PRELUDE_WAYLAND
    "${CMAKE_CURRENT_SOURCE_DIR}/../direct/protocol/wlr-layer-shell-unstable-v1.xml" wlroots)
  prelude_protocol(prelude-global xdg-shell PRELUDE_WAYLAND "${protocols}/stable/xdg-shell/xdg-shell.xml" wayland-protocols)
  target_sources(prelude-global PRIVATE ../direct/wayland.cpp ../desktop/panel_input.cpp keyboard.cpp popup.cpp)
  target_link_libraries(prelude-global PRIVATE PkgConfig::GLOBAL_WL)
endif()

if(PRELUDE_X11)
  pkg_check_modules(GLOBAL_X REQUIRED IMPORTED_TARGET xcb-imdkit xcb xcb-shape xcb-randr xcb-xkb xkbcommon-x11)
  target_sources(prelude-global PRIVATE ../direct/x11.cpp)
  option(PRELUDE_X11_COMPAT "Allow an explicit X11 wire compatibility bridge" OFF)
  if(PRELUDE_X11_COMPAT)
    target_compile_definitions(prelude-global PRIVATE PRELUDE_X11_COMPAT)
  endif()
  target_compile_definitions(prelude-global PRIVATE PRELUDE_XIM)
  target_link_libraries(prelude-global PRIVATE PkgConfig::GLOBAL_X)
endif()

if(BUILD_TESTING)
  add_test(NAME global-session COMMAND "${Python3_EXECUTABLE}" -B
    "${CMAKE_CURRENT_SOURCE_DIR}/../../tests/global-session.py" $<TARGET_FILE:prelude-global> "${LOCAL_CLI}" "${ASSETS}"
    $<$<BOOL:${PRELUDE_WAYLAND}>:--wayland>)
  add_test(NAME session-login COMMAND "${Python3_EXECUTABLE}" -B
    "${CMAKE_CURRENT_SOURCE_DIR}/../../tests/session-login.py"
    "${CMAKE_CURRENT_SOURCE_DIR}/../direct/prelude-session.in")
  set_tests_properties(global-session session-login PROPERTIES TIMEOUT 50)
endif()

install(TARGETS prelude-global RUNTIME DESTINATION "${CMAKE_INSTALL_BINDIR}")

if(PRELUDE_WAYLAND)
  set(entry org.wenxian.Prelude.Wayland.desktop)
  configure_file("../direct/${entry}.in" "${entry}" @ONLY)
  install(FILES "${CMAKE_CURRENT_BINARY_DIR}/${entry}" DESTINATION "${CMAKE_INSTALL_DATADIR}/applications")
endif()

# Preserve the original standalone launcher names without a second daemon.
function(prelude_launcher name option)
  file(CONFIGURE OUTPUT "${name}" CONTENT [=[#!/bin/sh
if [ "${1-}" = "--help" ]; then exec '@CMAKE_INSTALL_FULL_BINDIR@/prelude-global' --help; fi
exec '@CMAKE_INSTALL_FULL_BINDIR@/prelude-global' @option@ "$@"
]=] @ONLY)
  install(PROGRAMS "${CMAKE_CURRENT_BINARY_DIR}/${name}" DESTINATION "${CMAKE_INSTALL_BINDIR}")
endfunction()
if(PRELUDE_WAYLAND)
  prelude_launcher(prelude-wayland --wayland)
endif()
if(PRELUDE_X11)
  prelude_launcher(prelude-x11 --xim)
endif()
configure_file(../direct/prelude-session.in prelude-session @ONLY)
set(login_action start)
configure_file(login.desktop.in login.desktop @ONLY)
install(PROGRAMS "${CMAKE_CURRENT_BINARY_DIR}/prelude-session" DESTINATION "${CMAKE_INSTALL_BINDIR}")
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/login.desktop" DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/session")

# System packages supply a fallback login profile. Private prefixes can
# enable it explicitly, and declarative installations provide their own.
if(PRELUDE_SYSTEM_LOGIN)
  set(login_action --login)
  configure_file(login.desktop.in system-login.desktop @ONLY)
  configure_file(system-login.sh.in system-login.sh @ONLY)
  install(FILES "${CMAKE_CURRENT_BINARY_DIR}/system-login.desktop"
          DESTINATION "${CMAKE_INSTALL_FULL_SYSCONFDIR}/xdg/autostart"
          RENAME org.wenxian.Prelude.Session.desktop)
  install(FILES "${CMAKE_CURRENT_BINARY_DIR}/system-login.sh"
          DESTINATION "${CMAKE_INSTALL_FULL_SYSCONFDIR}/xdg/plasma-workspace/env" RENAME 85-prelude-default.sh)
  if(PRELUDE_X11)
    install(FILES "${CMAKE_CURRENT_BINARY_DIR}/system-login.sh"
            DESTINATION "${CMAKE_INSTALL_FULL_SYSCONFDIR}/X11/Xsession.d" RENAME 85prelude)
  endif()
  if(PRELUDE_WAYLAND)
    file(CONFIGURE OUTPUT kwinrc CONTENT
      "[Wayland]\nInputMethod=@CMAKE_INSTALL_FULL_DATADIR@/applications/@entry@\n" @ONLY)
    install(FILES "${CMAKE_CURRENT_BINARY_DIR}/kwinrc" DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/session/xdg")
  endif()
endif()
