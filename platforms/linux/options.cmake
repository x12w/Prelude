# Cache requests, not their derived defaults. AUTO stays in the cache across
# reconfigures. An explicit ON/OFF (including an older BOOL entry) always
# survives a change of profile, even when it matched the previous default.
function(prelude_choice name description)
  set(${name} AUTO CACHE STRING "${description} (AUTO, ON or OFF)")
  set_property(CACHE ${name} PROPERTY STRINGS AUTO ON OFF)
  string(TOUPPER "${${name}}" value)
  if(value STREQUAL "AUTO")
    # A fixed fallback can be applied immediately. Dependent options
    # remain empty until their parent profile has been resolved.
    set(${name} "${ARGV2}" PARENT_SCOPE)
  elseif(value MATCHES "^(ON|TRUE|YES|Y|1)$")
    set(${name} ON PARENT_SCOPE)
  elseif(value MATCHES "^(OFF|FALSE|NO|N|0|IGNORE|NOTFOUND|)$")
    set(${name} OFF PARENT_SCOPE)
  else()
    message(FATAL_ERROR "${name} expects AUTO, ON or OFF, got '${${name}}'")
  endif()
endfunction()

function(prelude_default name value)
  if("${${name}}" STREQUAL "")
    set(${name} "${value}" PARENT_SCOPE)
  endif()
endfunction()

prelude_choice(PRELUDE_LOCAL_ONLY "Build only the local service, terminal and CLI tools" OFF)
prelude_choice(PRELUDE_LOCAL "Build the independent stdio, socket and terminal host")
prelude_choice(PRELUDE_SESSION "Build the complete Linux session with toolkit clients")
prelude_choice(PRELUDE_GLOBAL "Build the independent Linux session service")
prelude_choice(PRELUDE_WAYLAND "Build the session's Wayland input method")
prelude_choice(PRELUDE_X11 "Build the session's X11 input method")
prelude_choice(PRELUDE_GNOME "Build the session's GNOME Shell input method")
prelude_choice(PRELUDE_SYSTEM_LOGIN "Install XDG login defaults for unconfigured desktops")
prelude_choice(PRELUDE_DIRECT "Build the standard Qt 6 and GTK clients")
prelude_choice(PRELUDE_DIRECT_QT "Build Qt 6 clients for prelude-local")
prelude_choice(PRELUDE_DIRECT_GTK3 "Build GTK 3 clients for prelude-local")
prelude_choice(PRELUDE_DIRECT_GTK4 "Build GTK 4 clients for prelude-local")
prelude_choice(PRELUDE_DIRECT_QT5 "Build the same client for Qt 5.15" OFF)
prelude_choice(PRELUDE_IBUS_CLIENT "Optional IBus client for the local service" OFF)
prelude_choice(PRELUDE_FCITX5 "Build the Fcitx 5 addon")
prelude_choice(PRELUDE_IBUS "Build the IBus component")
prelude_choice(PRELUDE_DESKTOP "Build the private Fcitx compatibility runtime")
prelude_choice(PRELUDE_SETTINGS_GUI "Install the Qt settings application")

# This preset temporarily masks other requests without changing any cache entries.
if(PRELUDE_LOCAL_ONLY)
  set(PRELUDE_LOCAL ON)
  foreach(part SESSION GLOBAL WAYLAND X11 GNOME SYSTEM_LOGIN DIRECT DIRECT_QT DIRECT_QT5
               DIRECT_GTK3 DIRECT_GTK4 IBUS_CLIENT FCITX5 IBUS DESKTOP SETTINGS_GUI)
    set(PRELUDE_${part} OFF)
  endforeach()
endif()

# Keep the original four-switch headless invocation working. In particular,
# disabling just the GUI must not disable the session on the second configure.
if(PRELUDE_DESKTOP STREQUAL "OFF" AND PRELUDE_FCITX5 STREQUAL "OFF" AND
   PRELUDE_IBUS STREQUAL "OFF" AND PRELUDE_SETTINGS_GUI STREQUAL "OFF")
  prelude_default(PRELUDE_SESSION OFF)
endif()
foreach(part DESKTOP FCITX5 IBUS)
  prelude_default(PRELUDE_${part} OFF)
endforeach()

# Requesting one host or client selects that adapter. SESSION=ON is the
# explicit way to add adapters to the full independent desktop.
if(NOT PRELUDE_GLOBAL STREQUAL "" OR PRELUDE_LOCAL STREQUAL "OFF" OR
   PRELUDE_DESKTOP OR PRELUDE_FCITX5 OR PRELUDE_IBUS OR PRELUDE_IBUS_CLIENT OR
   PRELUDE_WAYLAND OR PRELUDE_X11 OR PRELUDE_GNOME OR PRELUDE_DIRECT OR
   PRELUDE_DIRECT_QT OR PRELUDE_DIRECT_QT5 OR PRELUDE_DIRECT_GTK3 OR PRELUDE_DIRECT_GTK4)
  prelude_default(PRELUDE_SESSION OFF)
endif()
prelude_default(PRELUDE_SESSION ON)
prelude_default(PRELUDE_GLOBAL ${PRELUDE_SESSION})
foreach(part WAYLAND X11 GNOME)
  prelude_default(PRELUDE_${part} ${PRELUDE_GLOBAL})
endforeach()
if(PRELUDE_WAYLAND OR PRELUDE_X11 OR PRELUDE_GNOME)
  set(PRELUDE_GLOBAL ON)
endif()
if(NOT PRELUDE_GLOBAL)
  set(PRELUDE_SYSTEM_LOGIN OFF)
elseif(CMAKE_INSTALL_PREFIX STREQUAL "/usr")
  prelude_default(PRELUDE_SYSTEM_LOGIN ON)
else()
  prelude_default(PRELUDE_SYSTEM_LOGIN OFF)
endif()

prelude_default(PRELUDE_DIRECT ${PRELUDE_SESSION})
foreach(part QT GTK3 GTK4)
  prelude_default(PRELUDE_DIRECT_${part} ${PRELUDE_DIRECT})
endforeach()
set(PRELUDE_NEEDS_CLIENT OFF)
if(PRELUDE_GLOBAL OR PRELUDE_IBUS_CLIENT OR PRELUDE_DIRECT_QT OR PRELUDE_DIRECT_QT5 OR
   PRELUDE_DIRECT_GTK3 OR PRELUDE_DIRECT_GTK4)
  set(PRELUDE_NEEDS_CLIENT ON)
endif()

# The framework plugins embed the engine. Only the socket clients need a
# separate host, and only the full desktop or plugins probe for optional UI.
if(NOT PRELUDE_NEEDS_CLIENT AND NOT PRELUDE_DESKTOP AND (PRELUDE_FCITX5 OR PRELUDE_IBUS))
  prelude_default(PRELUDE_LOCAL OFF)
endif()
prelude_default(PRELUDE_LOCAL ON)
if(PRELUDE_NEEDS_CLIENT AND NOT PRELUDE_LOCAL)
  message(FATAL_ERROR "Linux session input and direct clients require PRELUDE_LOCAL=ON")
endif()
if(NOT PRELUDE_FCITX5 AND NOT PRELUDE_IBUS AND NOT PRELUDE_DESKTOP AND NOT PRELUDE_LOCAL)
  message(FATAL_ERROR "Enable a local host, the desktop app, Fcitx 5 or IBus")
endif()
