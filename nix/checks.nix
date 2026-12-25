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
    environment.variables.QT_IM_MODULE = "wayland";
    environment.etc."xdg/kwinrc".text = "[Wayland]\nInputMethod=custom.desktop\n";
  };
  other = plasmaHost {
    i18n.inputMethod = {
      type = "fcitx5";
      enable = true;
    };
  };
  disabled = host (standalone // { enable = false; });
  wayland = host (
    standalone
    // {
      prelude = {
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
  file = name: wayland.environment.etc."xdg/prelude/${name}".text;
in
{
  # Evaluate the real NixOS modules without building or booting a VM.
  module =
    assert packages.prelude.withDesktop && !packages.prelude.withIBus && !packages.prelude.withFcitx5;
    assert packages.fcitx5-prelude.withFcitx5 && !packages.fcitx5-prelude.withIBus;
    assert packages.ibus-prelude.withIBus && !packages.ibus-prelude.withFcitx5;
    assert base.i18n.inputMethod.package.drvPath == packages.default.drvPath;
    # Missing files must be rejected at evaluation. The offline export
    # includes both models, so selecting it explicitly must give the same build.
    assert !(builtins.tryEval (desktopPackage ./.).drvPath).success;
    assert
      (builtins.pathExists ../data/desktop.bin && builtins.pathExists ../data/spelling.bin)
      -> (desktopPackage (toString ../data)).drvPath == packages.default.drvPath;
    assert base.environment.variables.GTK_IM_MODULE == "fcitx";
    assert base.environment.variables.QT_IM_MODULE == "fcitx";
    assert base.environment.etc ? ${startup};
    assert !(base.environment.etc ? "xdg/prelude/compat/profile");
    assert !(base.environment.etc ? "xdg/kwinrc");
    assert plasma.i18n.inputMethod.enable && plasma.i18n.inputMethod.prelude.waylandFrontend;
    assert plasma.i18n.inputMethod.package.drvPath == packages.default.drvPath;
    assert sharedDefaults.i18n.inputMethod.package.drvPath == packages.default.drvPath;
    assert plasma.environment.variables.QT_IM_MODULE == "fcitx";
    assert plasma.environment.variables.GTK_IM_MODULE == "fcitx";
    assert plasma.environment.etc ? ${startup};
    assert (host { type = "prelude"; }).i18n.inputMethod.package.drvPath == packages.default.drvPath;
    assert custom.environment.variables.QT_IM_MODULE == "wayland";
    assert custom.environment.etc."xdg/kwinrc".text == "[Wayland]\nInputMethod=custom.desktop\n";
    assert other.i18n.inputMethod.type == "fcitx5";
    assert !(other.environment.etc ? ${startup});
    assert nixpkgs.lib.hasInfix
      "InputMethod=/run/current-system/sw/share/applications/org.wenxian.Prelude.InputMethod.desktop"
      plasma.environment.etc."xdg/kwinrc".text;
    assert disabled.i18n.inputMethod.package == null && !(disabled.environment.etc ? ${startup});
    assert !(disabled.environment.variables ? GTK_IM_MODULE);
    assert !(disabled.environment.variables ? QT_IM_MODULE);
    assert !(wayland.environment.variables ? GTK_IM_MODULE);
    assert !(wayland.environment.variables ? QT_IM_MODULE);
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
        ${packages.default}/bin/prelude-service >service.log 2>&1 &
        pid=$!
        trap 'kill "$pid" 2>/dev/null || true; wait "$pid" || true' EXIT
        for n in {1..100}; do
          kill -0 "$pid" || break
          if dbus-send --session --dest=org.wenxian.Prelude.Service --print-reply \
            /controller org.fcitx.Fcitx.Controller1.FullInputMethodGroupInfo string: >result 2>/dev/null; then
            sed -n '2p' result | grep -q 'string "System"'
            sed -n '3p' result | grep -q 'string "keyboard-de"'
            grep -q 'string "prelude"' result
            exit 0
          fi
          sleep 0.05
        done
        cat service.log >&2
        exit 1
        TEST
        touch "$out"
      '';

  packages = pkgs.runCommand "prelude-packages-check" { } ''
    root=${packages.default}
    test -x "$root/bin/prelude"
    test -x "$root/bin/prelude-settings"
    test -x "$root/bin/prelude-service"
    grep -qx 'ActiveByDefault=True' "$root/share/prelude/defaults/config"
    test -f "$root/share/applications/org.wenxian.Prelude.InputMethod.desktop"
    test -d "$root/lib/gtk-3.0"
    test -d "$root/${pkgs.qt6.qtbase.qtPluginPrefix}/platforminputcontexts"
    test -f "$root/lib/libprelude-panel.so.1"
    # A stock plugin at any one of these paths silently restores a
    # different candidate style in just that application's toolkit.
    for plugin in \
      "${packages.default.server}/lib/fcitx5/libclassicui.so" \
      "$root"/lib/qt-5*/plugins/platforminputcontexts/libfcitx5platforminputcontextplugin.so \
      "$root/${pkgs.qt6.qtbase.qtPluginPrefix}/platforminputcontexts/libfcitx5platforminputcontextplugin.so" \
      "$root"/lib/gtk-3.0/*/immodules/im-fcitx5.so \
      "$root"/lib/gtk-4.0/*/immodules/libim-fcitx5.so; do
      ${pkgs.patchelf}/bin/patchelf --print-needed "$plugin" | grep -Fx 'libprelude-panel.so.1'
    done
    test -x "$root/bin/fcitx5-remote"
    test ! -e "$root/bin/fcitx5"
    test ! -e "$root/share/dbus-1/services/org.fcitx.Fcitx5.service"
    test ! -e "$root/lib/fcitx5/libprelude.so"
    test -f ${packages.fcitx5-prelude}/lib/fcitx5/libprelude.so
    test -f ${packages.ibus-prelude}/share/ibus/component/prelude.xml
    test -x ${packages.ibus-prelude}/libexec/ibus-engine-prelude
    touch "$out"
  '';
}
