{
  nixpkgs,
  system,
  module,
  install,
  packages,
}:
let
  pkgs = nixpkgs.legacyPackages.${system};
  host =
    inputMethod:
    (nixpkgs.lib.nixosSystem {
      inherit system;
      modules = [
        module
        {
          system.stateVersion = "25.11";
          i18n.inputMethod = inputMethod;
        }
      ];
    }).config;
  standalone = {
    enable = true;
    type = "prelude";
  };
  base = host standalone;
  compat = host (standalone // { prelude.backend = "compat"; });
  global = host (
    standalone
    // {
      prelude = {
        backend = "global";
        waylandFrontend = true;
        settings.desktop.theme = "dark";
      };
    }
  );
  nativeOnly = host (
    standalone
    // {
      prelude = {
        backend = "global";
        toolkitModules = false;
        waylandFrontend = false;
      };
    }
  );
  qt5Client = packages.prelude.override { withQt5 = true; };
  qt5Desktop = host (
    standalone
    // {
      prelude.package = qt5Client.override { withGlobal = true; };
    }
  );
  terminal = host (
    standalone
    // {
      prelude.package = packages.prelude-local;
      prelude.waylandFrontend = true;
    }
  );
  plasmaHost =
    settings:
    (nixpkgs.lib.nixosSystem {
      inherit system;
      modules = [
        install
        {
          system.stateVersion = "25.11";
          services.desktopManager.plasma6.enable = true;
        }
        settings
      ];
    }).config;
  plasma = plasmaHost { };
  sharedDefaults = plasmaHost {
    i18n.inputMethod = {
      type = nixpkgs.lib.mkDefault "fcitx5";
      enable = nixpkgs.lib.mkDefault false;
    };
  };
  custom = plasmaHost {
    i18n.inputMethod.prelude.cjkFont = null;
    environment.variables.QT_IM_MODULE = "wayland";
    environment.etc."xdg/kwinrc".text = "[Wayland]\nInputMethod=custom.desktop\n";
  };
  explicitList = plasmaHost { environment.variables.QT_IM_MODULES = "wayland;fcitx"; };
  other = plasmaHost {
    i18n.inputMethod = {
      type = "fcitx5";
      enable = true;
    };
  };
  disabled = host (standalone // { enable = false; });
  manual = host (standalone // { prelude.autoReload = false; });
  wayland = host (
    standalone
    // {
      prelude = {
        backend = "compat";
        waylandFrontend = true;
        toolkitModules = false;
        autoStart = false;
        ignoreUserConfig = true;
        quickPhrase.hello = "你\"好\n";
        quickPhraseFiles.team = pkgs.writeText "team.mb" "wx 闻弦\n";
        settings = {
          globalOptions.Behavior.ShareInputState = "No";
          inputMethod = {
            "Groups/0" = {
              Name = "System";
              "Default Layout" = "us";
              DefaultIM = "keyboard-de";
            };
            "Groups/0/Items/0".Name = "keyboard-us";
            "Groups/0/Items/1".Name = "keyboard-de";
            "GroupOrder"."0" = "System";
          };
          addons.pinyin.globalSection.EmojiEnabled = false;
          addons.classicui.sections.Vertical.Enabled = true;
          desktop = {
            style = "grid";
            theme = "dark";
            fontSize = 17;
          };
        };
      };
    }
  );
  desktopPackage =
    dir: (host (standalone // { prelude.desktopData = dir; })).i18n.inputMethod.package;
  badName = host (
    standalone
    // {
      prelude.backend = "compat";
      prelude.settings.addons."../outside".globalSection.Test = true;
    }
  );
  fcitx = host {
    enable = true;
    type = "fcitx5";
    fcitx5.addons = [ packages.fcitx5-prelude ];
  };
  ibus = host {
    enable = true;
    type = "ibus";
    ibus.engines = [ packages.ibus-prelude ];
  };
  startup = "xdg/autostart/org.wenxian.Prelude.desktop";
  prefersBridge =
    host: nixpkgs.lib.hasInfix "export QT_IM_MODULES='prelude;fcitx'" host.environment.extraInit;
  file = name: wayland.environment.etc."xdg/prelude/${name}".text;
in
{
  # Evaluate the real NixOS modules without building or booting a VM.
  module =
    assert packages.default == packages.prelude && packages.prelude == packages.prelude-global;
    assert packages.prelude-compat.withDesktop && !packages.prelude-compat.withGlobal;
    assert !packages.prelude-compat.withIBus && !packages.prelude-compat.withFcitx5;
    assert packages.prelude.withLocal && packages.prelude.withDirect;
    assert packages.prelude-global.withGlobal && packages.prelude-global.withLocal;
    assert packages.prelude-global.withDirect && !packages.prelude-global.withDesktop;
    assert !packages.prelude-global.withFcitx5 && !packages.prelude-global.withIBus;
    assert global.i18n.inputMethod.package == packages.prelude-global;
    assert global.environment.variables.QT_IM_MODULE == "prelude-local";
    assert nixpkgs.lib.hasInfix "/run/current-system/sw/lib/prelude/qt6" (
      toString global.environment.variables.QT_PLUGIN_PATH
    );
    assert global.i18n.inputMethod.prelude.autoReload;
    assert
      global.environment.etc."prelude/tui-runtime".source
      == "${global.i18n.inputMethod.package}/libexec/prelude-local";
    assert !(manual.environment.etc ? "prelude/tui-runtime");
    assert !(disabled.environment.etc ? "prelude/tui-runtime");
    assert builtins.all
      (
        shell:
        nixpkgs.lib.hasInfix "tui should-start" global.programs.${shell}.interactiveShellInit
        && !nixpkgs.lib.hasInfix "tui should-start" disabled.programs.${shell}.interactiveShellInit
      )
      [
        "bash"
        "zsh"
        "fish"
      ];
    assert global.systemd.user.services.prelude-refresh.serviceConfig.Type == "oneshot";
    assert nixpkgs.lib.elem "nixos-activation.service"
      global.systemd.user.services.prelude-refresh.after;
    assert nixpkgs.lib.hasInfix "--no-block start prelude-refresh.service"
      global.system.userActivationScripts.script;
    assert compat.systemd.user.services ? prelude-refresh;
    assert !(manual.systemd.user.services ? prelude-refresh);
    assert !(manual.system.userActivationScripts ? prelude);
    assert !(disabled.systemd.user.services ? prelude-refresh);
    assert !(terminal.systemd.user.services ? prelude-refresh);
    assert !(wayland.systemd.user.services ? prelude-refresh);
    assert !(global.environment.variables ? GTK_IM_MODULE);
    assert !(global.environment.variables ? GTK_IM_MODULE_FILE);
    assert base.environment.variables.GTK_IM_MODULE == "prelude-local";
    assert base.environment.variables ? GTK_IM_MODULE_FILE;
    assert global.environment.variables.XMODIFIERS == "@im=prelude";
    assert nixpkgs.lib.hasInfix "export QT_IM_MODULES='prelude-local;wayland'"
      global.environment.extraInit;
    assert nixpkgs.lib.hasInfix "org.wenxian.Prelude.Wayland.desktop"
      global.environment.etc."xdg/kwinrc".text;
    assert global.environment.etc ? ${startup};
    assert nixpkgs.lib.hasInfix "X-Prelude-Backend=global" global.environment.etc.${startup}.text;
    assert nixpkgs.lib.hasInfix "X-Prelude-Backend=compat" compat.environment.etc.${startup}.text;
    assert nixpkgs.lib.hasInfix "X-Prelude-Backend=global" base.environment.etc.${startup}.text;
    assert compat.i18n.inputMethod.package.drvPath == packages.prelude-with-addons.drvPath;
    assert base.i18n.inputMethod.prelude.backend == "global";
    assert builtins.elem pkgs.noto-fonts-cjk-sans base.fonts.packages;
    assert builtins.elem pkgs.noto-fonts-cjk-sans plasma.fonts.packages;
    assert
      custom.fonts.enableDefaultPackages
      || !(builtins.elem pkgs.noto-fonts-cjk-sans custom.fonts.packages);
    assert global.environment.etc ? "xdg/prelude/desktop.json";
    assert !(global.environment.etc ? "xdg/prelude/compat/config");
    assert !(nativeOnly.environment.variables ? GTK_IM_MODULE);
    assert !(nativeOnly.environment.variables ? QT_IM_MODULE);
    assert nativeOnly.environment.variables.XMODIFIERS == "@im=prelude";
    assert !(nativeOnly.environment.etc ? "xdg/kwinrc");
    assert !nativeOnly.i18n.inputMethod.package.withDirect;
    assert qt5Client.withQt5 && qt5Client.withLocal && !qt5Client.withGlobal && !qt5Client.withDirect;
    assert !qt5Client.withSettings;
    assert qt5Desktop.environment.variables.QT_IM_MODULE == "prelude-local";
    assert nixpkgs.lib.hasInfix "/lib/prelude/qt5" (
      toString qt5Desktop.environment.variables.QT_PLUGIN_PATH
    );
    assert
      !(nixpkgs.lib.hasInfix "/lib/prelude/qt6" (
        toString qt5Desktop.environment.variables.QT_PLUGIN_PATH
      ));
    assert !(qt5Desktop.environment.variables ? GTK_IM_MODULE_FILE);
    assert !(terminal.environment.variables ? XMODIFIERS);
    assert !(terminal.environment.variables ? QT_IM_MODULE);
    assert !(terminal.environment.variables ? GTK_IM_MODULE);
    assert !(terminal.environment.etc ? ${startup});
    assert !(terminal.environment.etc ? "xdg/kwinrc");
    assert packages.prelude-local.withLocal && !packages.prelude-local.withDirect;
    assert !packages.prelude-local.withSettings && !packages.prelude-local.withGlobal;
    assert
      (packages.prelude.override { withGlobal = false; }).drvPath == packages.prelude-local.drvPath;
    assert packages.prelude-direct.withDirect && !packages.prelude-direct.withDesktop;
    assert !packages.prelude-direct.withGlobal && !packages.prelude-direct.withSettings;
    assert !packages.fcitx5-prelude.withLocal && !packages.fcitx5-prelude.withGlobal;
    assert !packages.ibus-prelude.withLocal && !packages.ibus-prelude.withGlobal;
    assert packages.fcitx5-prelude.withFcitx5 && !packages.fcitx5-prelude.withIBus;
    assert packages.ibus-prelude.withIBus && !packages.ibus-prelude.withFcitx5;
    assert base.i18n.inputMethod.package.drvPath == packages.default.drvPath;
    # Missing files must be rejected at evaluation. The offline export
    # includes both models, so selecting it explicitly must give the same build.
    assert !(builtins.tryEval (desktopPackage ./.).drvPath).success;
    assert
      (builtins.pathExists ../data/desktop.bin && builtins.pathExists ../data/spelling.bin)
      -> (desktopPackage (toString ../data)).drvPath == packages.default.drvPath;
    assert compat.environment.variables.GTK_IM_MODULE == "fcitx";
    assert compat.environment.variables.QT_IM_MODULE == "fcitx";
    assert prefersBridge compat;
    assert !(prefersBridge base);
    assert base.environment.variables.XMODIFIERS == "@im=prelude";
    assert base.environment.etc ? ${startup};
    assert !(base.environment.etc ? "xdg/prelude/compat/profile");
    assert !(base.environment.etc ? "xdg/kwinrc");
    assert plasma.i18n.inputMethod.enable && plasma.i18n.inputMethod.prelude.waylandFrontend;
    assert plasma.i18n.inputMethod.package.drvPath == packages.default.drvPath;
    assert sharedDefaults.i18n.inputMethod.package.drvPath == packages.default.drvPath;
    assert plasma.environment.variables.QT_IM_MODULE == "prelude-local";
    assert !(prefersBridge plasma);
    assert !(plasma.environment.variables ? GTK_IM_MODULE_FILE);
    assert !(plasma.environment.variables ? GTK_IM_MODULE);
    assert
      (plasmaHost { i18n.inputMethod.prelude.gtkDirect = true; }).environment.variables
        ? GTK_IM_MODULE_FILE;
    assert plasma.environment.etc ? ${startup};
    assert (host { type = "prelude"; }).i18n.inputMethod.package.drvPath == packages.default.drvPath;
    assert custom.environment.variables.QT_IM_MODULE == "wayland";
    assert !(custom.environment.variables ? QT_IM_MODULES);
    assert explicitList.environment.variables.QT_IM_MODULES == "wayland;fcitx";
    assert custom.environment.etc."xdg/kwinrc".text == "[Wayland]\nInputMethod=custom.desktop\n";
    assert other.i18n.inputMethod.type == "fcitx5";
    assert !(other.environment.etc ? ${startup});
    assert nixpkgs.lib.hasInfix
      "InputMethod=/run/current-system/sw/share/applications/org.wenxian.Prelude.Wayland.desktop"
      plasma.environment.etc."xdg/kwinrc".text;
    assert disabled.i18n.inputMethod.package == null && !(disabled.environment.etc ? ${startup});
    assert !(disabled.environment.variables ? GTK_IM_MODULE);
    assert !(disabled.environment.variables ? QT_IM_MODULE);
    assert !(prefersBridge disabled);
    assert !(wayland.environment.variables ? GTK_IM_MODULE);
    assert !(wayland.environment.variables ? QT_IM_MODULE);
    assert !(prefersBridge wayland);
    assert !(wayland.environment.etc ? "xdg/kwinrc");
    assert wayland.environment.variables.XMODIFIERS == "@im=fcitx";
    assert !(wayland.environment.etc ? ${startup});
    assert builtins.length wayland.i18n.inputMethod.package.addons == 2;
    assert nixpkgs.lib.hasInfix "ShareInputState=No" (file "compat/config");
    assert nixpkgs.lib.hasInfix "DefaultIM=keyboard-de" (file "compat/profile");
    assert nixpkgs.lib.hasInfix "EmojiEnabled=False" (file "compat/conf/pinyin.conf");
    assert nixpkgs.lib.hasInfix "Enabled=True" (file "compat/conf/classicui.conf");
    assert
      builtins.fromJSON (file "desktop.json") == {
        version = 1;
        style = "grid";
        theme = 2;
        fontSize = 17;
      };
    assert !(builtins.tryEval (builtins.attrNames badName.environment.etc)).success;
    assert !(fcitx.environment.etc ? ${startup}) && fcitx.i18n.inputMethod.package != null;
    assert !(ibus.environment.etc ? ${startup}) && ibus.i18n.inputMethod.package != null;
    pkgs.runCommand "prelude-module-check" { } ''
      ${pkgs.python3}/bin/python3 -I -B ${./refresh-test.py} ${./refresh-session.py}
      grep -Fx 'hello "你\"好\n"' ${builtins.elemAt wayland.i18n.inputMethod.package.addons 0}/share/fcitx5/data/QuickPhrase.mb
      grep -Fx 'wx 闻弦' ${builtins.elemAt wayland.i18n.inputMethod.package.addons 1}/share/fcitx5/data/quickphrase.d/team.mb
      touch "$out"
    '';

  # Exercise the actual manager on an isolated bus. Adding the built-in
  # engine on first login must leave a declared default and order intact.
  profile =
    pkgs.runCommand "prelude-profile-check"
      {
        nativeBuildInputs = [ pkgs.dbus ];
        profile = pkgs.writeText "profile" (file "compat/profile");
      }
      ''
        export HOME="$TMPDIR/home" XDG_RUNTIME_DIR="$TMPDIR/runtime" XDG_CONFIG_DIRS="$TMPDIR/system"
        mkdir -m 700 -p "$HOME" "$XDG_RUNTIME_DIR" "$XDG_CONFIG_DIRS/prelude/compat"
        ln -s "$profile" "$XDG_CONFIG_DIRS/prelude/compat/profile"
        dbus-run-session --config-file=${pkgs.dbus}/share/dbus-1/session.conf -- bash -eu <<'TEST'
        ${packages.prelude-with-addons}/bin/prelude service start >service.log 2>&1 &
        pid=$!
        trap 'kill "$pid" 2>/dev/null || true; wait "$pid" || true' EXIT
        for n in {1..100}; do
          kill -0 "$pid" || break
          if dbus-send --session --dest=org.wenxian.Prelude.Service --print-reply \
            /controller org.fcitx.Fcitx.Controller1.FullInputMethodGroupInfo string: >result 2>/dev/null; then
            sed -n '2p' result | grep -q 'string "System"'
            sed -n '3p' result | grep -q 'string "keyboard-de"'
            grep -q 'string "prelude"' result
            ${packages.prelude-with-addons}/bin/prelude service remote -n >active
            exit 0
          fi
          sleep 0.05
        done
        cat service.log >&2
        exit 1
        TEST
        touch "$out"
      '';

  terminal-shells = pkgs.runCommand "prelude-terminal-shell-check" { } ''
    export PATH="${
      pkgs.lib.makeBinPath [
        pkgs.bashInteractive
        pkgs.fish
        pkgs.zsh
      ]
    }:$PATH"
    ${pkgs.python3}/bin/python3 -B ${../platforms/tests/linux-shell.py} ${packages.prelude-local}/bin/prelude
    touch "$out"
  '';

  independent = pkgs.runCommand "prelude-independent-check" { } ''
    export HOME="$TMPDIR/test" XDG_RUNTIME_DIR="$TMPDIR/test/run"
    mkdir -m 700 -p "$XDG_RUNTIME_DIR"
    unset PRELUDE_SOCKET DBUS_SESSION_BUS_ADDRESS DISPLAY WAYLAND_DISPLAY WAYLAND_SOCKET
    for prefix in ${packages.default} ${packages.prelude-session}; do
      test "$(ls -A "$prefix/bin")" = prelude
      "$prefix/bin/prelude" service --help | grep -F 'reload'
      "$prefix/bin/prelude" __complete service | grep -Fx 'start'
      test -f "$prefix/share/bash-completion/completions/prelude"
      test -f "$prefix/share/zsh/site-functions/_prelude"
      test -f "$prefix/share/fish/vendor_completions.d/prelude.fish"
      test -x "$prefix/libexec/prelude-local"
      test -x "$prefix/libexec/prelude-global"
      test ! -e "$prefix/libexec/prelude-service"
      test ! -e "$prefix/libexec/prelude-ibus"
      test ! -e "$prefix/share/fcitx5"
      test -f "$prefix/share/applications/org.wenxian.Prelude.Wayland.desktop"
      test -f "$prefix/share/gnome-shell/extensions/prelude@wenxian.org/extension.js"
      for plugin in "$prefix"/lib/prelude/qt{5,6}/platforminputcontexts/libprelude-qt*.so; do
        test -f "$plugin"
        ${pkgs.glibc.bin}/bin/ldd "$plugin" > linked
        if grep -Ei 'not found|libfcitx|libibus' linked; then exit 1; fi
      done
      ${pkgs.glibc.bin}/bin/ldd "$prefix/libexec/prelude-global" > linked
      if grep -Ei 'not found|libfcitx|libibus|libgtk|libQt' linked; then exit 1; fi
      "$prefix/bin/prelude" service env | grep -q 'QT_IM_MODULE=prelude-local'
      (
        export GTK_IM_MODULE=prelude-local GTK_IM_MODULE_FILE=/missing/old.cache
        . "$prefix/share/prelude/session/wayland.sh"
        test -z "''${GTK_IM_MODULE+x}''${GTK_IM_MODULE_FILE+x}"
        test "$QT_IM_MODULES" = 'prelude-local;wayland'
        test "$XMODIFIERS" = '@im=prelude'
      )
      if grep -q '^GTK_IM_MODULE' "$prefix/share/prelude/session/wayland.conf"; then exit 1; fi
      grep -q '^GTK_IM_MODULE_FILE=' "$prefix/share/prelude/session/env.conf"
      "$prefix/bin/prelude" service enable
      test -f "$HOME/.config/autostart/org.wenxian.Prelude.Session.desktop"
      "$prefix/bin/prelude" service disable
      test ! -L "$HOME/.config/autostart/org.wenxian.Prelude.Session.desktop"
    done
    # Both backends use the same system autostart filename. Only the
    # matching backend may lock the independent edition's GUI switch.
    export XDG_CONFIG_DIRS="$HOME/sys" QT_QPA_PLATFORM=offscreen LC_ALL=C.UTF-8
    export FONTCONFIG_FILE=${pkgs.makeFontsConf { fontDirectories = [ pkgs.noto-fonts-cjk-sans ]; }}
    test -n "$(${pkgs.lib.getExe' pkgs.fontconfig "fc-list"} ':charset=4f60' family)"
    mkdir -p "$XDG_CONFIG_DIRS/autostart"
    for backend in compat global; do
      printf '[Desktop Entry]\nX-Prelude-Backend=%s\n' "$backend" > "$XDG_CONFIG_DIRS/autostart/org.wenxian.Prelude.desktop"
      managed=false
      if [ "$backend" = global ]; then managed=true; fi
      ${packages.prelude-global}/bin/prelude status --input > report
      if ${packages.prelude-global}/bin/prelude --check-input; then exit 1; fi
      grep -F "\"loginManaged\":$managed" report
    done
    touch "$out"
  '';

  packages = pkgs.runCommand "prelude-packages-check" { } ''
    root=${packages.prelude-with-addons}
    test -x "$root/bin/prelude"
    test -x "$root/libexec/prelude-settings"
    test -x "$root/libexec/prelude-service"
    test -x "$root/libexec/prelude-local"
    test -x "$root/libexec/prelude-run"
    for qt in --qt5 --qt6; do
      env -u QT_PLUGIN_PATH "$root/bin/prelude" run "$qt" -- ${pkgs.bash}/bin/bash -ec '
        [[ "$QT_IM_MODULES" = "prelude;fcitx" && "$QT_IM_MODULE" = prelude ]]
        test -e "$QT_PLUGIN_PATH/platforminputcontexts/libfcitx5platforminputcontextplugin.so"
      '
    done
    for prefix in "$root" ${packages.prelude-direct} ${packages.prelude-local}; do
      test "$(ls -A "$prefix/bin")" = prelude
    done
    direct=${packages.prelude-direct}
    test -x "$direct/libexec/prelude-run"
    test ! -e "$direct/libexec/prelude-service"
    test ! -e "$direct/bin/fcitx5"
    test -f "$direct/lib/prelude/immodules.cache"
    for plugin in \
      "$direct"/lib/prelude/qt6/platforminputcontexts/libprelude-qt-client.so \
      "$direct"/lib/prelude/gtk-3.0/*/immodules/im-prelude.so \
      "$direct"/lib/prelude/gtk-4.0/*/immodules/libim-prelude.so; do
      ${pkgs.patchelf}/bin/patchelf --print-needed "$plugin" | grep -Fx 'libprelude-input-client.so.1'
    done
    export HOME="$TMPDIR/test" XDG_RUNTIME_DIR="$TMPDIR/test/run"
    mkdir -m 700 -p "$XDG_RUNTIME_DIR"
    unset PRELUDE_SOCKET DBUS_SESSION_BUS_ADDRESS DISPLAY WAYLAND_DISPLAY
    "$direct/bin/prelude" run --temporary -- "$direct/bin/prelude" doctor --connect | grep -F socket
    for host in "$direct" ${packages.prelude-local}; do
      if ${pkgs.patchelf}/bin/patchelf --print-needed "$host/libexec/prelude-local" |
          grep -Ei 'dbus|systemd|qt[56]|gtk|fcitx|ibus|libx11|wayland'; then
        exit 1
      fi
    done
    test -x ${packages.prelude-local}/libexec/prelude-local
    test ! -e ${packages.prelude-local}/libexec/prelude-service
    test -x ${packages.prelude-local}/bin/prelude
    test ! -e ${packages.prelude-local}/libexec/prelude-gui
    ${packages.prelude-local}/bin/prelude --help | grep -F 'tui'
    ${packages.prelude-local}/bin/prelude settings --help | grep -F 'prelude settings'
    ${packages.prelude-local}/bin/prelude doctor --isolated | grep -F 'Prelude v1'
    grep -qx 'ActiveByDefault=True' "$root/share/prelude/defaults/config"
    test -f "$root/share/applications/org.wenxian.Prelude.InputMethod.desktop"
    test -d "$root/lib/gtk-3.0"
    test -d "$root/${pkgs.qt6.qtbase.qtPluginPrefix}/platforminputcontexts"
    test -f "$root/lib/libprelude-panel.so.1"
    # A stock plugin at any one of these paths silently restores a
    # different candidate style in just that application's toolkit.
    for plugin in \
      "${packages.prelude-with-addons.server}/lib/fcitx5/libclassicui.so" \
      "$root"/lib/qt-5*/plugins/platforminputcontexts/libfcitx5platforminputcontextplugin.so \
      "$root/${pkgs.qt6.qtbase.qtPluginPrefix}/platforminputcontexts/libfcitx5platforminputcontextplugin.so" \
      "$root"/lib/gtk-3.0/*/immodules/im-fcitx5.so \
      "$root"/lib/gtk-4.0/*/immodules/libim-fcitx5.so; do
      ${pkgs.patchelf}/bin/patchelf --print-needed "$plugin" | grep -Fx 'libprelude-panel.so.1'
    done
    "$root/bin/prelude" __complete service | grep -Fx remote
    test ! -e "$root/bin/fcitx5"
    test ! -e "$root/share/dbus-1/services/org.fcitx.Fcitx5.service"
    test ! -e "$root/lib/fcitx5/libprelude.so"
    test -f ${packages.fcitx5-prelude}/lib/fcitx5/libprelude.so
    test -f ${packages.ibus-prelude}/share/ibus/component/prelude.xml
    test -x ${packages.ibus-prelude}/libexec/ibus-engine-prelude
    touch "$out"
  '';
}
