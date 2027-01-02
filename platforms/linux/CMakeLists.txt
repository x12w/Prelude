option(PRELUDE_INTEGRATION "Test the staged Linux install with real frameworks" OFF)
# One public command for GUI and headless installs. Dispatch within this
# prefix even if another Prelude installation appears earlier in PATH.
# A self-contained terminal build may be copied to a different computer.
# Keep absolute paths for desktop packages and the system login hooks.
set(PRELUDE_SHELL_BINDIR "${CMAKE_INSTALL_FULL_BINDIR}")
if(PRELUDE_LOCAL_ONLY AND PRELUDE_RUST_TARGET)
  set(PRELUDE_SHELL_BINDIR "__PRELUDE_BIN__")
  file(RELATIVE_PATH PRELUDE_PORTABLE_LIBEXEC "${CMAKE_INSTALL_FULL_BINDIR}" "${CMAKE_INSTALL_FULL_LIBEXECDIR}")
  file(RELATIVE_PATH PRELUDE_PORTABLE_DATA "${CMAKE_INSTALL_FULL_BINDIR}" "${CMAKE_INSTALL_FULL_DATADIR}")
endif()
configure_file(prelude.in prelude @ONLY)
install(PROGRAMS "${CMAKE_CURRENT_BINARY_DIR}/prelude" DESTINATION "${CMAKE_INSTALL_BINDIR}" COMPONENT tools)
foreach(shell bash zsh fish)
  configure_file("prelude.${shell}.in" "prelude.${shell}" @ONLY)
endforeach()
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/prelude.bash" COMPONENT tools
        DESTINATION "${CMAKE_INSTALL_DATADIR}/bash-completion/completions" RENAME prelude)
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/prelude.zsh" COMPONENT tools
        DESTINATION "${CMAKE_INSTALL_DATADIR}/zsh/site-functions" RENAME _prelude)
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/prelude.fish" COMPONENT tools
        DESTINATION "${CMAKE_INSTALL_DATADIR}/fish/vendor_completions.d")
# Use fixed absolute paths. Never look up an executable in the editor's PATH.
find_program(PRELUDE_WL_PASTE wl-paste)
find_program(PRELUDE_XCLIP xclip)
add_compile_definitions(PRELUDE_WL_PASTE="${PRELUDE_WL_PASTE}" PRELUDE_XCLIP="${PRELUDE_XCLIP}")

# Plugin packages may also ship the full settings app without bringing up
# a second input framework. Keep headless builds available on minimal systems.
if(PRELUDE_DESKTOP)
  set(PRELUDE_SETTINGS_GUI ON)
elseif(PRELUDE_SETTINGS_GUI STREQUAL "" AND (PRELUDE_GLOBAL OR PRELUDE_FCITX5 OR PRELUDE_IBUS))
  find_package(Qt6 6.4 QUIET COMPONENTS Gui Qml Quick QuickControls2 DBus)
  find_package(nlohmann_json QUIET)
  find_package(PkgConfig QUIET)
  if(Qt6_FOUND AND nlohmann_json_FOUND AND PkgConfig_FOUND)
    pkg_check_modules(GUI_DEPS QUIET pangocairo xkbcommon)
    if(GUI_DEPS_FOUND)
      set(PRELUDE_SETTINGS_GUI ON)
    endif()
  endif()
endif()
prelude_default(PRELUDE_SETTINGS_GUI OFF)
if(PRELUDE_SETTINGS_GUI)
  set(settings_program "${CMAKE_INSTALL_FULL_BINDIR}/prelude")
  add_compile_definitions(PRELUDE_GUI="${settings_program}")
  set(IBUS_SETUP "<setup>&quot;${settings_program}&quot;</setup>")
endif()

if(PRELUDE_NEEDS_CLIENT)
  add_subdirectory(direct)
endif()
set(DATA_PATH "${CMAKE_INSTALL_FULL_DATADIR}/prelude")
if(PRELUDE_GLOBAL)
  add_subdirectory(global)
endif()
install(DIRECTORY "${ASSETS}/" DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude" COMPONENT data)
if(PRELUDE_LOCAL)
  foreach(shell bash zsh fish)
    configure_file("shell/prelude.${shell}.in" "shell/prelude.${shell}" @ONLY)
    install(FILES "${CMAKE_CURRENT_BINARY_DIR}/shell/prelude.${shell}"
            DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/shell" COMPONENT local)
  endforeach()
  install(FILES console/unifont-18.0.02.hex.gz
          DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/console" RENAME unifont.hex.gz COMPONENT local)
endif()
install(FILES "${ROOT}/android/res/mipmap-mdpi/ic_launcher.png"
        DESTINATION "${CMAKE_INSTALL_DATADIR}/icons/hicolor/48x48/apps" RENAME prelude.png COMPONENT data)
install(FILES "${ROOT}/android/res/mipmap-xhdpi/ic_launcher.png"
        DESTINATION "${CMAKE_INSTALL_DATADIR}/icons/hicolor/96x96/apps" RENAME prelude.png COMPONENT data)
if(PRELUDE_SETTINGS_GUI)
  add_subdirectory(desktop)
endif()
if(PRELUDE_FCITX5)
  find_package(Fcitx5Core 5.0.20 REQUIRED)
  set(PRELUDE_ADDONDIR "${CMAKE_INSTALL_LIBDIR}/fcitx5" CACHE STRING "Fcitx 5 shared library directory")
  add_library(prelude MODULE fcitx5.cpp)
  target_link_libraries(prelude PRIVATE Fcitx5::Core prelude_core)
  target_compile_definitions(prelude PRIVATE PRELUDE_DATA_DIR="${DATA_PATH}")
  target_link_options(prelude PRIVATE -Wl,--exclude-libs,ALL)
  add_dependencies(prelude resources)
  install(TARGETS prelude LIBRARY DESTINATION "${PRELUDE_ADDONDIR}" COMPONENT fcitx5)
  foreach(kind addon inputmethod)
    configure_file("${kind}.conf" "fcitx5/${kind}/prelude.conf" COPYONLY)
    install(FILES "${kind}.conf" DESTINATION "${CMAKE_INSTALL_DATADIR}/fcitx5/${kind}" RENAME prelude.conf COMPONENT fcitx5)
  endforeach()
endif()
if(PRELUDE_IBUS)
  find_package(PkgConfig REQUIRED)
  pkg_check_modules(IBUS REQUIRED IMPORTED_TARGET ibus-1.0>=1.5.26)
  configure_file(prelude.xml.in prelude.xml @ONLY)
  add_executable(ibus-engine-prelude ibus.cpp)
  target_link_libraries(ibus-engine-prelude PRIVATE prelude_core PkgConfig::IBUS)
  target_compile_definitions(ibus-engine-prelude PRIVATE PRELUDE_DATA_DIR="${DATA_PATH}")
  add_dependencies(ibus-engine-prelude resources)
  install(TARGETS ibus-engine-prelude RUNTIME DESTINATION "${CMAKE_INSTALL_LIBEXECDIR}" COMPONENT ibus)
  install(FILES "${CMAKE_CURRENT_BINARY_DIR}/prelude.xml" DESTINATION "${CMAKE_INSTALL_DATADIR}/ibus/component" COMPONENT ibus)
endif()

if(BUILD_TESTING)
  add_test(NAME linux-cli COMMAND "${Python3_EXECUTABLE}" -B
           "${CMAKE_CURRENT_SOURCE_DIR}/../tests/linux-cli.py"
           "${CMAKE_CURRENT_SOURCE_DIR}/prelude.in" "${SETTINGS_CLI}" ${LOCAL_CLI})
  add_test(NAME linux-options COMMAND "${Python3_EXECUTABLE}" -B
           "${CMAKE_CURRENT_SOURCE_DIR}/../tests/linux-options.py"
           --cmake "${CMAKE_COMMAND}" --generator "${CMAKE_GENERATOR}")
endif()

# These load the installed addon/IBus XML. Use only in an isolated test prefix.
if(BUILD_TESTING AND PRELUDE_INTEGRATION AND PRELUDE_FCITX5)
  add_executable(fcitx-test ../tests/fcitx.cpp)
  target_link_libraries(fcitx-test PRIVATE Fcitx5::Core)
  add_test(NAME fcitx-session COMMAND fcitx-test "${CMAKE_INSTALL_PREFIX}"
    "${PRELUDE_ADDONDIR}" "${CMAKE_INSTALL_DATADIR}/fcitx5")
endif()
if(BUILD_TESTING AND PRELUDE_INTEGRATION AND PRELUDE_IBUS)
  add_executable(ibus-test ../tests/ibus.cpp)
  target_link_libraries(ibus-test PRIVATE PkgConfig::IBUS)
  add_test(NAME ibus-session COMMAND dbus-run-session -- bash
    "${CMAKE_CURRENT_SOURCE_DIR}/../tests/ibus-test.sh"
    "${CMAKE_INSTALL_FULL_DATADIR}/ibus/component" $<TARGET_FILE:ibus-test>)
  set_tests_properties(ibus-session PROPERTIES TIMEOUT 30)
endif()

# Use the install rules themselves as the package inventory. In particular
# there is no separate list of optional backends or login files in the DEB.
get_cmake_property(components COMPONENTS)
message(STATUS "Prelude Linux install components: ${components}")
list(JOIN components "\n" components)
file(CONFIGURE OUTPUT "install-components.txt" CONTENT "@components@\n" @ONLY)
