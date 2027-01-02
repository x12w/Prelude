set(CMAKE_INSTALL_DEFAULT_COMPONENT_NAME direct)
# Optional clients of the private Unix socket. Toolkit dependencies never
# flow into the independent host or into a different toolkit's adapter.
find_package(PkgConfig REQUIRED)
pkg_check_modules(CLIENT_DRAW REQUIRED IMPORTED_TARGET pangocairo xkbcommon)
set(PRELUDE_PANEL_ONLY ON)
include(../desktop/theme/catalog.cmake)
add_library(prelude-input-client SHARED client.cpp ../desktop/ribbon.cpp)
# Both renderers use the same compact product label, including when
# the direct tools are built without any desktop framework.
set(method_info "${CMAKE_CURRENT_SOURCE_DIR}/../inputmethod.conf")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${method_info}")
file(STRINGS "${method_info}" short_label REGEX "^Label=" ENCODING UTF-8)
string(REGEX REPLACE "^Label=" "" short_label "${short_label}")
target_compile_definitions(prelude-input-client PRIVATE PRELUDE_METHOD_LABEL="${short_label}")
target_include_directories(prelude-input-client
  PRIVATE "${CMAKE_CURRENT_BINARY_DIR}"
  PUBLIC "${ROOT}/engine/include" ../desktop)
target_link_libraries(prelude-input-client PRIVATE prelude_core PUBLIC PkgConfig::CLIENT_DRAW)
target_link_options(prelude-input-client PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections)
set_target_properties(prelude-input-client PROPERTIES SOVERSION 1
  CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
install(TARGETS prelude-input-client LIBRARY DESTINATION "${CMAKE_INSTALL_LIBDIR}/prelude")
function(prelude_toolkit target directory)
  target_link_libraries(${target} PRIVATE prelude-input-client)
  set_target_properties(${target} PROPERTIES
    CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON
    INSTALL_RPATH "${CMAKE_INSTALL_FULL_LIBDIR}/prelude")
  install(TARGETS ${target} LIBRARY DESTINATION "${directory}")
endfunction()

# One plugin source, separate Qt ABIs. Toolkit code is never linked into
# the session controller or the input service.
function(prelude_qt_client target qt minimum directory)
  find_package(${qt} ${minimum} REQUIRED COMPONENTS Gui)
  if(NOT TARGET ${qt}::GuiPrivate)
    find_package(${qt}GuiPrivate REQUIRED)
  endif()
  add_library(${target} MODULE qt.cpp)
  set_target_properties(${target} PROPERTIES AUTOMOC ON INSTALL_RPATH_USE_LINK_PATH ON)
  target_link_libraries(${target} PRIVATE ${qt}::GuiPrivate)
  prelude_toolkit(${target} "${CMAKE_INSTALL_LIBDIR}/prelude/${directory}/platforminputcontexts")
endfunction()
if(PRELUDE_DIRECT_QT)
  prelude_qt_client(prelude-qt-client Qt6 6.4 qt6)
endif()
if(PRELUDE_DIRECT_QT5)
  prelude_qt_client(prelude-qt5-client Qt5 5.15 qt5)
  if(BUILD_TESTING AND PRELUDE_INTEGRATION)
    find_package(Qt5 5.15 REQUIRED COMPONENTS Widgets)
    add_executable(prelude-qt5-test ../../tests/qt-client.cpp)
    target_link_libraries(prelude-qt5-test PRIVATE Qt5::Widgets)
  endif()
endif()

if(PRELUDE_DIRECT_GTK3)
  configure_file(immodules.cache.in immodules.cache @ONLY)
  install(FILES "${CMAKE_CURRENT_BINARY_DIR}/immodules.cache"
          DESTINATION "${CMAKE_INSTALL_LIBDIR}/prelude")
  pkg_check_modules(GTK3 REQUIRED IMPORTED_TARGET gtk+-3.0>=3.24)
  add_library(prelude-gtk3-client MODULE gtk.cpp)
  target_link_libraries(prelude-gtk3-client PRIVATE PkgConfig::GTK3)
  enable_language(C)
  include(../desktop/wayland.cmake)
  prelude_gtk3_layer(prelude-gtk3-client PRIVATE)
  set_target_properties(prelude-gtk3-client PROPERTIES PREFIX "" OUTPUT_NAME im-prelude)
  prelude_toolkit(prelude-gtk3-client "${CMAKE_INSTALL_LIBDIR}/prelude/gtk-3.0/3.0.0/immodules")
endif()

if(PRELUDE_DIRECT_GTK4)
  pkg_check_modules(GTK4 REQUIRED IMPORTED_TARGET gtk4>=4.6)
  add_library(prelude-gtk4-client MODULE gtk.cpp)
  target_link_libraries(prelude-gtk4-client PRIVATE PkgConfig::GTK4)
  set_target_properties(prelude-gtk4-client PROPERTIES OUTPUT_NAME im-prelude)
  prelude_toolkit(prelude-gtk4-client "${CMAKE_INSTALL_LIBDIR}/prelude/gtk-4.0/4.0.0/immodules")
endif()

if(PRELUDE_IBUS_CLIENT)
  pkg_check_modules(IBUS_CLIENT REQUIRED IMPORTED_TARGET ibus-1.0>=1.5.26)
  add_executable(prelude-ibus ibus.cpp)
  target_link_libraries(prelude-ibus PRIVATE prelude-input-client PkgConfig::IBUS_CLIENT)
  # Like the other two it starts the prelude-local next to itself.
  set_target_properties(prelude-ibus PROPERTIES INSTALL_RPATH "${CMAKE_INSTALL_FULL_LIBDIR}/prelude")
  install(TARGETS prelude-ibus RUNTIME DESTINATION "${CMAKE_INSTALL_LIBEXECDIR}" COMPONENT ibus-client)
  configure_file(prelude-local.xml.in prelude-local.xml @ONLY)
  install(FILES "${CMAKE_CURRENT_BINARY_DIR}/prelude-local.xml"
          DESTINATION "${CMAKE_INSTALL_DATADIR}/ibus/component" COMPONENT ibus-client)
endif()

include(session.cmake)
configure_file(prelude-run.in prelude-run @ONLY)
install(PROGRAMS "${CMAKE_CURRENT_BINARY_DIR}/prelude-run" DESTINATION "${CMAKE_INSTALL_LIBEXECDIR}")
