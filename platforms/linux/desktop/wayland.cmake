# Build only the protocols available in the distribution's headers.
function(prelude_protocol target name definition xml license)
  if(EXISTS "${xml}")
    add_custom_command(OUTPUT ${name}-client.h ${name}-client.c
      COMMAND "${WAYLAND_SCANNER}" client-header "${xml}" ${name}-client.h
      COMMAND "${WAYLAND_SCANNER}" private-code "${xml}" ${name}-client.c
      DEPENDS "${xml}" VERBATIM)
    target_sources(${target} PRIVATE ${name}-client.h ${name}-client.c)
    target_compile_definitions(${target} PRIVATE ${definition})
    # Both the GTK 3 client and the session can use the same protocol.
    install(FILES "${xml}" DESTINATION "${CMAKE_INSTALL_DATADIR}/prelude/licenses/${license}" COMPONENT data)
  endif()
endfunction()
function(prelude_scale target)
  target_sources(${target} PRIVATE "${CMAKE_CURRENT_FUNCTION_LIST_DIR}/panel_scale.cpp")
  option(PRELUDE_FRACTIONAL_SCALE "Use fractional scale and viewport hints when available" ON)
  set(fractional_xml "${protocols}/staging/fractional-scale/fractional-scale-v1.xml")
  set(viewporter_xml "${protocols}/stable/viewporter/viewporter.xml")
  if(PRELUDE_FRACTIONAL_SCALE AND EXISTS "${fractional_xml}" AND EXISTS "${viewporter_xml}")
    prelude_protocol(${target} fractional PRELUDE_FRACTIONAL "${fractional_xml}" wayland-protocols)
    prelude_protocol(${target} viewporter PRELUDE_FRACTIONAL "${viewporter_xml}" wayland-protocols)
  endif()
endfunction()

# Used by both GTK 3 adapters. Neither GTK 4, Qt nor the service links GTK 3.
function(prelude_gtk3_layer target)
  pkg_check_modules(GTK3_WAYLAND QUIET IMPORTED_TARGET gdk-wayland-3.0 wayland-client>=1.18)
  pkg_get_variable(protocols wayland-protocols pkgdatadir)
  find_program(WAYLAND_SCANNER wayland-scanner)
  if(GTK3_WAYLAND_FOUND AND WAYLAND_SCANNER AND protocols)
    prelude_scale(${target})
    target_sources(${target} PRIVATE "${CMAKE_CURRENT_FUNCTION_LIST_DIR}/client/gtk3_layer.cpp")
    target_include_directories(${target} PRIVATE "${CMAKE_CURRENT_BINARY_DIR}" "${CMAKE_CURRENT_FUNCTION_LIST_DIR}")
    target_compile_features(${target} PRIVATE cxx_std_20)
    # Fcitx uses CMake's plain link signature. Use the caller's scope.
    target_link_libraries(${target} ${ARGN} PkgConfig::GTK3_WAYLAND)
  endif()
endfunction()
