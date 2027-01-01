# Initial cache for package-deb.sh only. Leave omitted environment options
# unset so a normal CMake configure and a DEB choose the same components.
cmake_minimum_required(VERSION 3.20)
set(selectors LOCAL_ONLY SESSION GLOBAL LOCAL FCITX5 IBUS IBUS_CLIENT WAYLAND X11 GNOME
              DIRECT DIRECT_QT DIRECT_QT5 DIRECT_GTK3 DIRECT_GTK4)
set(requests "")
foreach(key IN ITEMS ${selectors} SETTINGS_GUI SYSTEM_LOGIN LIGHT SPELLING FRACTIONAL_SCALE X11_COMPAT)
  set(name "PRELUDE_${key}")
  if(NOT DEFINED ENV{${name}} OR "$ENV{${name}}" STREQUAL "AUTO")
    continue()
  endif()
  if(NOT "$ENV{${name}}" MATCHES "^(ON|OFF)$")
    message(FATAL_ERROR "${name} expects ON, OFF or AUTO, got '$ENV{${name}}'")
  endif()
  set(${name} "$ENV{${name}}" CACHE BOOL "DEB build request")
  if(key IN_LIST selectors)
    list(APPEND requests "${key}")
  endif()
endforeach()

# Historical DEB shorthand. SESSION=OFF and named clients never opt into
# either framework, even if GLOBAL was disabled as well.
if(requests STREQUAL "GLOBAL" AND NOT PRELUDE_GLOBAL)
  set(PRELUDE_FCITX5 ON CACHE BOOL "Legacy DEB compatibility bundle")
  set(PRELUDE_IBUS ON CACHE BOOL "Legacy DEB compatibility bundle")
endif()
