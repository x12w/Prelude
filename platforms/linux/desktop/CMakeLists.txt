# The GUI shares icons and examples with the data package. Keep
# the private Fcitx runtime out of the independent distribution.
set(CMAKE_INSTALL_DEFAULT_COMPONENT_NAME data)
find_package(PkgConfig REQUIRED)
find_package(nlohmann_json REQUIRED)
pkg_check_modules(XKBCOMMON REQUIRED IMPORTED_TARGET xkbcommon)
if(PRELUDE_DESKTOP)
set(CMAKE_INSTALL_DEFAULT_COMPONENT_NAME compat)
# The desktop service links libFcitx5Core directly. The distribution's keyboard
# engine normally lives in the fcitx5 executable (not in the public library).
find_package(Fcitx5Core 5.1.14 REQUIRED)
find_package(Fcitx5Module REQUIRED COMPONENTS Spell Notifications Emoji QuickPhrase XCB DBus Wayland)
enable_language(C)
pkg_check_modules(PANEL REQUIRED IMPORTED_TARGET wayland-client>=1.22 wayland-cursor pangocairo)
pkg_get_variable(protocols wayland-protocols pkgdatadir)
find_program(WAYLAND_SCANNER wayland-scanner REQUIRED)
set(protocol "${protocols}/unstable/input-method/input-method-unstable-v1.xml")
add_custom_command(OUTPUT input-method-client.h input-method-client.c
  COMMAND "${WAYLAND_SCANNER}" client-header "${protocol}" input-method-client.h
  COMMAND "${WAYLAND_SCANNER}" private-code "${protocol}" input-method-client.c
  DEPENDS "${protocol}" VERBATIM)
find_package(EXPAT REQUIRED)
pkg_check_modules(XKBCONFIG REQUIRED xkeyboard-config)
pkg_check_modules(ISOCODES REQUIRED iso-codes)
set(PRELUDE_FCITX_SOURCE "" CACHE PATH "Unpacked source matching the installed Fcitx5Core")
set(PRELUDE_COMPAT_PREFIX "" CACHE PATH "Optional prefix with compatibility modules and their data")
if(NOT EXISTS "${PRELUDE_FCITX_SOURCE}/src/im/keyboard/keyboard.cpp")
  message(FATAL_ERROR "Set PRELUDE_FCITX_SOURCE to the fcitx5 ${Fcitx5Core_VERSION} source tree")
endif()
file(STRINGS "${PRELUDE_FCITX_SOURCE}/CMakeLists.txt" fcitx_project REGEX "^project\\(fcitx VERSION ")
string(REGEX MATCH "[0-9]+\\.[0-9]+\\.[0-9]+" keyboard_version "${fcitx_project}")
if(NOT keyboard_version VERSION_EQUAL Fcitx5Core_VERSION)
  message(FATAL_ERROR "Keyboard ${keyboard_version} does not match libFcitx5Core ${Fcitx5Core_VERSION}")
endif()

pkg_get_variable(XKEYBOARDCONFIG_XKBBASE xkeyboard-config xkb_base)
pkg_get_variable(XKEYBOARDCONFIG_DATADIR xkeyboard-config datadir)
set(ISOCODES_ISO639_JSON "${ISOCODES_PREFIX}/share/iso-codes/json/iso_639-3.json")
set(DEFAULT_XKB_RULES evdev)
set(ENABLE_KEYBOARD ON)
set(ENABLE_X11 ON)
set(HAVE_PIPE2 ON)
configure_file("${PRELUDE_FCITX_SOURCE}/config.h.in" config.h @ONLY)
set(keyboard_files keyboard.cpp isocodes.cpp xkbrules.cpp xmlparser.cpp longpress.cpp compose.cpp)
list(TRANSFORM keyboard_files PREPEND "${PRELUDE_FCITX_SOURCE}/src/im/keyboard/")
set(wayland_core "${PRELUDE_FCITX_SOURCE}/src/lib/fcitx-wayland/core")
add_library(prelude-keyboard SHARED ${keyboard_files} "${wayland_core}/wl_surface.cpp" "${wayland_core}/wl_callback.cpp")
target_include_directories(prelude-keyboard PRIVATE "${CMAKE_CURRENT_BINARY_DIR}" "${PRELUDE_FCITX_SOURCE}/src/lib")
target_compile_definitions(prelude-keyboard PRIVATE FCITX_GETTEXT_DOMAIN="fcitx5")
target_link_libraries(prelude-keyboard PRIVATE Fcitx5::Core Fcitx5::Module::Spell
  Fcitx5::Module::Notifications Fcitx5::Module::QuickPhrase Fcitx5::Module::Emoji
  Fcitx5::Module::XCB EXPAT::EXPAT PkgConfig::XKBCOMMON PkgConfig::PANEL nlohmann_json::nlohmann_json)
install(TARGETS prelude-keyboard LIBRARY DESTINATION "${CMAKE_INSTALL_LIBDIR}")
install(DIRECTORY "${PRELUDE_FCITX_SOURCE}/LICENSES/" DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/licenses/fcitx5")
install(FILES "${protocol}" DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/licenses/wayland-protocols")
file(CONFIGURE OUTPUT "fcitx5-source.txt" CONTENT
  "Fcitx @Fcitx5Core_VERSION@ (LGPL-2.1-or-later)\nhttps://github.com/fcitx/fcitx5/tree/@Fcitx5Core_VERSION@\nsrc/im/keyboard and src/lib/fcitx-wayland/core\n" @ONLY)
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/fcitx5-source.txt" DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/licenses/fcitx5")

else()
  pkg_check_modules(PANEL REQUIRED IMPORTED_TARGET pangocairo)
endif()

include(theme/catalog.cmake)
add_library(prelude-preferences STATIC preferences.cpp)
target_include_directories(prelude-preferences PUBLIC "${CMAKE_CURRENT_BINARY_DIR}")
add_library(prelude-ribbon STATIC ribbon.cpp)
target_include_directories(prelude-ribbon PUBLIC "${ROOT}/engine/include")
target_link_libraries(prelude-ribbon PUBLIC prelude-preferences PkgConfig::PANEL)
target_link_libraries(prelude-preferences PRIVATE nlohmann_json::nlohmann_json)
if(PRELUDE_DESKTOP)
add_executable(prelude-service service.cpp ../fcitx5.cpp candidate_panel.cpp
  input-method-client.c input-method-client.h)
include(wayland.cmake)
target_sources(prelude-service PRIVATE panel_blur.cpp panel_input.cpp)
prelude_scale(prelude-service)
prelude_protocol(prelude-service effect PRELUDE_EXT_BLUR
  "${protocols}/staging/ext-background-effect/ext-background-effect-v1.xml" wayland-protocols)
find_package(PlasmaWaylandProtocols QUIET)
if(PlasmaWaylandProtocols_FOUND)
  prelude_protocol(prelude-service blur PRELUDE_KWIN_BLUR "${PLASMA_WAYLAND_PROTOCOLS_DIR}/blur.xml" plasma-wayland-protocols)
endif()
target_include_directories(prelude-service PRIVATE "${CMAKE_CURRENT_BINARY_DIR}" "${wayland_core}")
target_compile_definitions(prelude-service PRIVATE PRELUDE_EMBEDDED PRELUDE_DATA_DIR="${DATA_PATH}"
  PRELUDE_SHARE="${CMAKE_INSTALL_FULL_DATADIR}" PRELUDE_COMPAT="${PRELUDE_COMPAT_PREFIX}")
target_link_libraries(prelude-service PRIVATE prelude_core prelude-keyboard prelude-ribbon
  Fcitx5::Core Fcitx5::Module::DBus Fcitx5::Module::Wayland PkgConfig::PANEL)
target_link_options(prelude-service PRIVATE -Wl,--exclude-libs,ALL)
file(RELATIVE_PATH relative_libdir "${CMAKE_INSTALL_FULL_LIBEXECDIR}" "${CMAKE_INSTALL_FULL_LIBDIR}")
set_property(TARGET prelude-service APPEND PROPERTY INSTALL_RPATH "$ORIGIN/${relative_libdir}")
add_dependencies(prelude-service resources)
install(TARGETS prelude-service RUNTIME DESTINATION "${CMAKE_INSTALL_LIBEXECDIR}")

# This private addon directory must precede any legacy plugin metadata.
file(READ ../addon.conf addon)
string(REPLACE "Type=SharedLibrary" "Type=StaticLibrary" addon "${addon}")
string(REPLACE "Library=libprelude" "Library=prelude" addon "${addon}")
file(CONFIGURE OUTPUT "builtin.conf" CONTENT "@addon@" @ONLY)
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/builtin.conf"
  DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/compat/fcitx5/addon" RENAME prelude.conf)
install(FILES ../inputmethod.conf
  DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/compat/fcitx5/inputmethod" RENAME prelude.conf)

# The private service uses this only if no user, administrator or legacy
# Fcitx config was found. It must never affect a separate Fcitx installation.
file(CONFIGURE OUTPUT "config" CONTENT "[Behavior]\nActiveByDefault=True\n")
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/config"
  DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/defaults")

set(service_entry "org.wenxian.Prelude.InputMethod.desktop")
configure_file("${service_entry}.in" "${service_entry}" @ONLY)
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/${service_entry}" DESTINATION "${CMAKE_INSTALL_DATADIR}/applications")

endif()

set(integration_source integration.cpp)
set(service_binary prelude-service)
set(standalone ${PRELUDE_DESKTOP})
if(PRELUDE_GLOBAL)
  set(standalone ON)
  set(service_entry "org.wenxian.Prelude.Wayland.desktop")
  set(integration_source session_integration.cpp)
  set(service_binary prelude-global)
endif()

find_package(Qt6 6.4 REQUIRED COMPONENTS Gui Qml Quick QuickControls2 DBus)
add_compile_definitions(PRELUDE_SETTINGS_CLI="${CMAKE_INSTALL_FULL_LIBEXECDIR}/prelude-settings")
set(settings_sources controller.cpp library.cpp trial.cpp integration.h input_module.cpp ${integration_source} ribbon_view.cpp)
add_executable(prelude-app main.cpp ${settings_sources})
set_target_properties(prelude-app PROPERTIES OUTPUT_NAME prelude-gui AUTOMOC ON)
target_link_libraries(prelude-app PRIVATE ${CMAKE_DL_LIBS} Qt6::Gui Qt6::Qml Qt6::Quick Qt6::QuickControls2
  Qt6::DBus PkgConfig::XKBCOMMON prelude_core prelude-ribbon)
target_compile_definitions(prelude-app PRIVATE PRELUDE_STANDALONE=$<BOOL:${standalone}> PRELUDE_GLOBAL_HOST=$<BOOL:${PRELUDE_GLOBAL}> PRELUDE_DATA_DIR="${DATA_PATH}"
  PRELUDE_SESSION="${CMAKE_INSTALL_FULL_LIBEXECDIR}/prelude-session"
  PRELUDE_ENTRY="${CMAKE_INSTALL_FULL_DATADIR}/applications/${service_entry}"
  PRELUDE_SERVICE="${CMAKE_INSTALL_FULL_LIBEXECDIR}/${service_binary}")
set(icon "${ROOT}/android/res/mipmap-xxxhdpi/ic_launcher.png")
set_source_files_properties("${icon}" PROPERTIES QT_RESOURCE_ALIAS "ic_launcher.png")
file(GLOB backgrounds RELATIVE "${CMAKE_CURRENT_SOURCE_DIR}" CONFIGURE_DEPENDS "theme/*.jpg")
file(GLOB settings_pages RELATIVE "${CMAKE_CURRENT_SOURCE_DIR}" CONFIGURE_DEPENDS "*.qml")
set(settings_assets ${settings_pages} ${backgrounds} "${icon}")
qt_add_resources(prelude-app ui PREFIX "/prelude" FILES ${settings_assets})
add_dependencies(prelude-app resources)
install(TARGETS prelude-app RUNTIME DESTINATION "${CMAKE_INSTALL_LIBEXECDIR}" COMPONENT gui)
# The desktop picker accepts only the candidate-window style documents.
install(FILES "${ROOT}/extensions/examples/apricot.tsv" "${ROOT}/extensions/examples/lagoon.tsv"
  DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/extensions")
install(FILES "${icon}" DESTINATION "${CMAKE_INSTALL_DATADIR}/icons/hicolor/192x192/apps" RENAME prelude.png)
configure_file(org.wenxian.Prelude.desktop.in org.wenxian.Prelude.desktop @ONLY)
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/org.wenxian.Prelude.desktop"
        DESTINATION "${CMAKE_INSTALL_DATADIR}/applications" COMPONENT gui)
if(BUILD_TESTING)
  add_executable(prelude-desktop-test ../../tests/desktop.cpp trial.cpp)
  set_target_properties(prelude-desktop-test PROPERTIES AUTOMOC ON)
  target_include_directories(prelude-desktop-test PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
  target_compile_definitions(prelude-desktop-test PRIVATE PRELUDE_DATA_DIR="${ASSETS}")
  target_link_libraries(prelude-desktop-test PRIVATE Qt6::Core Qt6::DBus PkgConfig::XKBCOMMON prelude_core prelude-ribbon)
  add_dependencies(prelude-desktop-test resources)
  add_test(NAME desktop-session COMMAND prelude-desktop-test)
  add_executable(prelude-ribbon-test ../../tests/ribbon.cpp)
  target_include_directories(prelude-ribbon-test PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
  target_link_libraries(prelude-ribbon-test PRIVATE prelude-ribbon)
  add_test(NAME desktop-appearance COMMAND prelude-ribbon-test "${CMAKE_CURRENT_BINARY_DIR}/themes")
  add_executable(prelude-client-test ../../tests/panel-client.cpp client/prelude-panel.cpp)
  target_include_directories(prelude-client-test PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
  target_link_libraries(prelude-client-test PRIVATE prelude-ribbon)
  add_test(NAME desktop-client-panels COMMAND prelude-client-test)
endif()
if(BUILD_TESTING AND PRELUDE_INTEGRATION)
  add_executable(prelude-ui-test ../../tests/desktop-ui.cpp ${settings_sources})
  set_target_properties(prelude-ui-test PROPERTIES AUTOMOC ON)
  target_include_directories(prelude-ui-test PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
  target_link_libraries(prelude-ui-test PRIVATE ${CMAKE_DL_LIBS} Qt6::Gui Qt6::Qml Qt6::Quick Qt6::QuickControls2
    Qt6::DBus PkgConfig::XKBCOMMON prelude_core prelude-ribbon)
  target_compile_definitions(prelude-ui-test PRIVATE PRELUDE_STANDALONE=$<BOOL:${standalone}> PRELUDE_GLOBAL_HOST=$<BOOL:${PRELUDE_GLOBAL}>
    PRELUDE_TEST_CLI="${SETTINGS_CLI}"
    PRELUDE_DATA_DIR="${ASSETS}" PRELUDE_SESSION="/nonexistent" PRELUDE_ENTRY="/nonexistent" PRELUDE_SERVICE="/nonexistent")
  qt_add_resources(prelude-ui-test ui_test PREFIX "/prelude" FILES ${settings_assets})
  add_dependencies(prelude-ui-test resources)
  add_test(NAME desktop-settings COMMAND prelude-ui-test)
  find_package(Qt6 REQUIRED COMPONENTS Widgets)
  add_executable(prelude-qt-test ../../tests/qt-client.cpp)
  target_link_libraries(prelude-qt-test PRIVATE Qt6::Widgets)
  if(PRELUDE_GLOBAL AND PRELUDE_WAYLAND AND NOT PRELUDE_DESKTOP)
    enable_language(C)
    find_package(PlasmaWaylandProtocols QUIET)
    find_program(WAYLAND_SCANNER wayland-scanner REQUIRED)
    pkg_check_modules(TEST_WL REQUIRED IMPORTED_TARGET wayland-client)
  endif()
  if((PRELUDE_DESKTOP OR (PRELUDE_GLOBAL AND PRELUDE_WAYLAND)) AND PlasmaWaylandProtocols_FOUND)
    set(test_xml "${PLASMA_WAYLAND_PROTOCOLS_DIR}/fake-input.xml")
    add_custom_command(OUTPUT test-input-client.h test-input-client.c
      COMMAND "${WAYLAND_SCANNER}" client-header "${test_xml}" test-input-client.h
      COMMAND "${WAYLAND_SCANNER}" private-code "${test_xml}" test-input-client.c
      DEPENDS "${test_xml}" VERBATIM)
    add_executable(prelude-kwin-keys ../../tests/kwin-keys.cpp test-input-client.h test-input-client.c)
    target_include_directories(prelude-kwin-keys PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
    target_link_libraries(prelude-kwin-keys PRIVATE $<TARGET_NAME_IF_EXISTS:PkgConfig::PANEL> $<TARGET_NAME_IF_EXISTS:PkgConfig::TEST_WL>)
  endif()
endif()
