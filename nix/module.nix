{
  config,
  lib,
  pkgs,
  ...
}:
let
  inherit (lib) mkIf mkOption types;
  im = config.i18n.inputMethod;
  cfg = im.prelude;
  independent = cfg.backend == "global";
  packages = import ./packages.nix pkgs;
  ini = (pkgs.formats.ini { }).type;
  mkKeyValue = lib.generators.mkKeyValueDefault {
    mkValueString =
      value:
      if builtins.isBool value then
        (if value then "True" else "False")
      else
        lib.generators.mkValueStringDefault { } value;
  } "=";
  toIni = lib.generators.toINI { inherit mkKeyValue; };
  addonIni = lib.generators.toINIWithGlobalSection { inherit mkKeyValue; };
  safeName = name: name != "." && name != ".." && builtins.match "[^/[:cntrl:]]+" name != null;
  # Check the final keys after submodule substitution. A check on the
  # enclosing attrsOf type can be lost when its element type is rebuilt.
  namedOption =
    type: description:
    mkOption {
      inherit description;
      type = types.attrsOf type;
      default = { };
      apply =
        attrs:
        let
          invalid = lib.filter (name: !safeName name) (builtins.attrNames attrs);
        in
        if invalid == [ ] then
          attrs
        else
          throw "Prelude expects plain filenames for addons and quick phrases, got ${builtins.toJSON invalid}.";
    };
  option =
    type: description:
    mkOption {
      inherit type description;
      default = { };
    };
  catalog = builtins.fromJSON (builtins.readFile ../platforms/linux/desktop/theme/catalog.json);
  presets = builtins.fromJSON (builtins.readFile ../platforms/linux/desktop/theme/presets.json);
  desktopOption =
    type: description:
    mkOption {
      type = types.nullOr type;
      default = null;
      inherit description;
    };
  desktop = lib.filterAttrs (_: value: value != null) cfg.settings.desktop;
  desktopJSON =
    desktop
    // {
      version = 1;
    }
    // lib.optionalAttrs (desktop ? theme) {
      theme =
        {
          system = 0;
          light = 1;
          dark = 2;
        }
        .${desktop.theme};
    };
  phrase =
    key: value:
    let
      escaped = builtins.replaceStrings [ "\\" "\n" "\"" ] [ "\\\\" "\\n" "\\\"" ] value;
    in
    ''${key} "${escaped}"'';
  phraseAddons =
    lib.optional (cfg.quickPhrase != { }) (
      pkgs.writeTextDir "share/fcitx5/data/QuickPhrase.mb" (
        lib.concatStringsSep "\n" (lib.mapAttrsToList phrase cfg.quickPhrase) + "\n"
      )
    )
    ++ lib.optional (cfg.quickPhraseFiles != { }) (
      pkgs.linkFarm "prelude-quick-phrases" (
        lib.mapAttrs' (
          name: file: lib.nameValuePair "share/fcitx5/data/quickphrase.d/${name}.mb" file
        ) cfg.quickPhraseFiles
      )
    );

  basePackage = cfg.package.unwrapped or cfg.package;
  configured =
    if cfg.desktopData == null then
      basePackage
    else
      basePackage.override {
        dataDir = cfg.desktopData;
        desktop = true;
        spelling = true;
      };
  package =
    if independent then
      configured
    else
      packages.prelude-with-addons.override {
        prelude = configured;
        inherit (cfg) ignoreUserConfig;
        addons = (cfg.package.addons or [ ]) ++ cfg.addons ++ phraseAddons;
      };
  # Honour packages narrowed by the caller. A local or direct-only
  # package has no desktop launcher or globally discoverable input method.
  hasSession = !independent || (package.withGlobal or true);
  refresh = im.enable && hasSession && cfg.autoStart && cfg.autoReload;
  # Install dormant prompt hooks. Each user selects automatic input in
  # Prelude, without changing any login shell or writing dotfiles.
  shellHook =
    name:
    mkIf (im.enable && (configured.withLocal or false)) (
      lib.mkAfter (
        builtins.replaceStrings [ "@CMAKE_INSTALL_FULL_BINDIR@" ] [ "/run/current-system/sw/bin" ] (
          builtins.readFile (../platforms/linux/shell + "/prelude.${name}.in")
        )
      )
    );
  # A shell or Plasma process can outlive many system generations. Its
  # children should resolve plugin paths through the currently active one.
  plugins = "/run/current-system/sw/lib/prelude";
  qtPaths =
    lib.optional (package.withDirect or true) "${plugins}/qt6"
    ++ lib.optional (package.withQt5 or false) "${plugins}/qt5";
  useToolkits = cfg.toolkitModules && (!independent || qtPaths != [ ]);
  useGtk = useToolkits && (package.withDirect or true) && cfg.gtkDirect;
  compatQt = "${package}/${pkgs.qt6.qtbase.qtPluginPrefix}";
  serviceEntry =
    if independent then
      "org.wenxian.Prelude.Wayland.desktop"
    else
      "org.wenxian.Prelude.InputMethod.desktop";
  sessionConfig = pkgs.writeText "prelude-session.json" (
    builtins.toJSON {
      inherit (cfg) backend waylandFrontend;
      inherit serviceEntry;
      package = toString package;
      qt = if independent then lib.optionals useToolkits qtPaths else [ compatQt ];
      gtk = lib.optional (independent && useGtk) "${plugins}/gtk-4.0";
      # Only IM-related variables, including any explicit NixOS overrides.
      variables = lib.genAttrs [
        "QT_IM_MODULE"
        "QT_IM_MODULES"
        "GTK_IM_MODULE"
        "GTK_IM_MODULE_FILE"
        "XMODIFIERS"
        "SDL_IM_MODULE"
      ] (name: config.environment.variables.${name} or "");
    }
  );
  # Only KWin hands the service its Wayland socket here. Do not suppress
  # XDG autostart for another compositor on the same machine.
  start = pkgs.writeShellScript "prelude-autostart" ''
    ${lib.optionalString (!independent && cfg.waylandFrontend) ''
      if [[ "$XDG_SESSION_TYPE" == wayland && ":$XDG_CURRENT_DESKTOP:" == *:KDE:* ]]; then
        exit 0
      fi
    ''}
    exec ${package}/bin/${if independent then "prelude-session start" else "prelude-service"}
  '';
in
{
  options.i18n.inputMethod = {
    # Merge with the stock enum, retaining its defaults and all other IMEs.
    type = mkOption { type = types.nullOr (types.enum [ "prelude" ]); };
    prelude = {
      backend = mkOption {
        type = types.enum [
          "compat"
          "global"
        ];
        default = "global";
        description = ''
          Use the independent Wayland, XIM and socket service by default.
          Select compat for a private Fcitx runtime with third-party addons.
        '';
      };
      package = mkOption {
        type = types.package;
        default =
          if !independent then
            packages.prelude-compat
          else if cfg.toolkitModules then
            packages.prelude
          else
            packages.prelude.override { withDirect = false; };
        defaultText = lib.literalMD "The package matching `backend` and `toolkitModules`.";
        description = "Base package for the selected Prelude backend.";
      };
      cjkFont = mkOption {
        type = types.nullOr types.package;
        default = if config.fonts.enableDefaultPackages then null else pkgs.noto-fonts-cjk-sans;
        defaultText = lib.literalExpression "if config.fonts.enableDefaultPackages then null else pkgs.noto-fonts-cjk-sans";
        description = ''
          Extra Chinese font for the independent desktop when the system
          font bundle is disabled. Set to null to use your own fonts.
        '';
      };
      desktopData = mkOption {
        type = types.nullOr types.path;
        default = null;
        example = lib.literalExpression "inputs.preludeData.outPath";
        description = ''
          Directory containing desktop.bin, spelling.bin, lexicon.tsv, bigram.tsv,
          wubi.tsv, en_words.tsv and en_bigram.tsv. Set this to require the full
          desktop and spelling models independently of the source flake.
          By default the package chooses the models included with its source.
        '';
      };
      addons = mkOption {
        type = types.listOf types.package;
        default = [ ];
        example = lib.literalExpression "with pkgs; [ fcitx5-rime qt6Packages.fcitx5-chinese-addons ]";
        description = "Additional engines or data for the private Fcitx 5 runtime. Prelude is built in.";
      };
      waylandFrontend = mkOption {
        type = types.bool;
        default = config.services.desktopManager.plasma6.enable;
        defaultText = lib.literalExpression "config.services.desktopManager.plasma6.enable";
        description = "Let KWin start Prelude for native Wayland text input. Other sessions use XDG autostart.";
      };
      toolkitModules = mkOption {
        type = types.bool;
        default = true;
        description = ''
          Install toolkit integration for the selected backend. Disable for
          compositor input and XIM alone. Qt can fall back to Wayland when
          the direct plugin is unavailable in a sandbox.
        '';
      };
      gtkDirect = mkOption {
        type = types.bool;
        default = !cfg.waylandFrontend && !config.programs.sway.enable;
        defaultText = lib.literalExpression "!waylandFrontend && !config.programs.sway.enable";
        description = ''
          Select Prelude's private GTK registry when toolkitModules is enabled
          with the global backend. Leave it off for native Wayland input in GTK
          and Flatpak. Enable on X11 or without a compositor input method.
        '';
      };
      autoStart = mkOption {
        type = types.bool;
        default = true;
        description = "Register an XDG login entry. With waylandFrontend, KWin manages startup in KDE Wayland sessions.";
      };
      autoReload = mkOption {
        type = types.bool;
        default = true;
        description = ''
          Let running terminal frontends pick up compatible upgrades between
          edits. With autoStart, also refresh the graphical user's activation
          environment and reload outdated Prelude services on a NixOS switch.
          Never change the virtual keyboard selection or close applications.
        '';
      };
      ignoreUserConfig = lib.mkEnableOption "ignoring user Fcitx profiles and dictionaries in the compatibility runtime";
      quickPhrase = option (types.addCheck (types.attrsOf types.str) (
        v: lib.all (k: builtins.match "[^[:space:]]+" k != null) (builtins.attrNames v)
      )) "Fcitx quick phrases, indexed by trigger without spaces. Contents are public in the Nix store.";
      quickPhraseFiles = namedOption types.path "Extra quick phrase files, indexed by basename without .mb.";
      settings = {
        globalOptions = option ini "Fcitx global defaults (config).";
        inputMethod = option ini "Input method groups and order (profile). The service adds prelude if missing.";
        addons = namedOption (types.submodule {
          options = {
            globalSection = option (types.attrsOf (
              types.oneOf [
                types.str
                types.bool
                types.int
                types.float
              ]
            )) "Top-level keys of this addon.";
            sections = option ini "Named INI sections of this addon.";
          };
        }) "Compatibility addon settings, indexed by basename without .conf.";
        desktop = {
          theme = desktopOption (types.enum [
            "system"
            "light"
            "dark"
          ]) "Initial color scheme.";
          style = desktopOption (types.enum (
            map (item: item.id) (catalog.styles ++ presets.styles)
          )) "Initial material from the Prelude catalog.";
          accent = desktopOption (types.enum (
            map (item: item.id) catalog.accents
          )) "Initial accent from the Prelude catalog.";
          fontSize = desktopOption (types.ints.between 10 22) "Candidate font size in points.";
          vertical = desktopOption types.bool "Use a vertical candidate list.";
          nativePanel = desktopOption types.bool "Use the Prelude candidate panel.";
          reduceTransparency = desktopOption types.bool "Reduce transparent surfaces.";
          quiet = desktopOption types.bool "Use the quiet appearance.";
        };
      };
    };
  };

  config = mkIf (im.type == "prelude") {
    # A shared mkDefault false should not collide with selecting Prelude.
    # An explicit enable = false still disables all installation effects.
    i18n.inputMethod.enable = lib.mkOverride 900 true;
    i18n.inputMethod.package = mkIf im.enable package;
    programs.bash.interactiveShellInit = shellHook "bash";
    programs.zsh.interactiveShellInit = shellHook "zsh";
    programs.fish.interactiveShellInit = shellHook "fish";
    # Supply Chinese glyphs on a new system. Respect a user-managed font
    # set and leave fontconfig's preferred families unchanged.
    fonts.packages = mkIf (im.enable && independent && hasSession && cfg.cjkFont != null) (
      lib.mkAfter [ cfg.cjkFont ]
    );
    warnings =
      lib.optional
        (
          im.enable
          && independent
          && (
            cfg.ignoreUserConfig
            || cfg.addons != [ ]
            || cfg.quickPhrase != { }
            || cfg.quickPhraseFiles != { }
            || cfg.settings.globalOptions != { }
            || cfg.settings.inputMethod != { }
            || cfg.settings.addons != { }
          )
        )
        "Prelude global ignores Fcitx options. Set i18n.inputMethod.prelude.backend = \"compat\" to load addons, quick phrases and compatibility profiles.";
    environment.pathsToLink = mkIf (im.enable && hasSession && independent && useToolkits) [
      "/lib/prelude"
    ];
    # switch-to-configuration restarts nixos-activation in each user manager,
    # even on an unchanged switch. Queue the check after it, off the switch
    # path. Never connect to a user's compositor from the system activation.
    system.userActivationScripts.prelude = mkIf refresh ''
      ${pkgs.systemd}/bin/systemctl --user --no-block start prelude-refresh.service || \
        echo "Prelude: could not schedule session refresh" >&2
    '';
    systemd.user.services.prelude-refresh = mkIf refresh {
      description = "Refresh Prelude input services and toolkit environment after a NixOS switch";
      after = [ "nixos-activation.service" ];
      partOf = [ "graphical-session.target" ];
      restartIfChanged = false;
      unitConfig.ConditionUser = "!@system";
      path = [
        pkgs.systemd
        pkgs.dbus
        pkgs.coreutils
      ]
      ++ lib.optional cfg.waylandFrontend pkgs.kdePackages.kconfig;
      serviceConfig = {
        Type = "oneshot";
        TimeoutStartSec = "35s";
        UMask = "0077";
        NoNewPrivileges = true;
        ExecStart = "${pkgs.python3}/bin/python3 -I -B ${./refresh-session.py} ${sessionConfig}";
      };
    };
    environment.variables = mkIf (im.enable && hasSession) (
      if independent then
        {
          XMODIFIERS = lib.mkDefault "@im=prelude";
        }
        // lib.optionalAttrs useToolkits {
          QT_PLUGIN_PATH = qtPaths;
          QT_IM_MODULE = lib.mkDefault "prelude-local";
        }
        // lib.optionalAttrs useGtk {
          GTK_IM_MODULE = lib.mkDefault "prelude-local";
          GTK_IM_MODULE_FILE = lib.mkDefault "${plugins}/immodules.cache";
          GTK_PATH = [ "${plugins}/gtk-4.0" ];
        }
      else
        {
          XMODIFIERS = "@im=fcitx";
          QT_PLUGIN_PATH = [ compatQt ];
        }
        // lib.optionalAttrs useToolkits {
          GTK_IM_MODULE = lib.mkDefault "fcitx";
          QT_IM_MODULE = lib.mkDefault "fcitx";
        }
        // lib.optionalAttrs (!cfg.waylandFrontend) {
          SDL_IM_MODULE = "fcitx";
        }
    );

    # Some KDE applications find an unmodified fcitx plugin in their own
    # closure first. Prefer our distinct key without masking Qt overrides.
    # extraInit runs after /etc/set-environment has resolved every module.
    environment.extraInit = mkIf (im.enable && hasSession && useToolkits) (
      if independent then
        ''
          if [ "''${QT_IM_MODULE-}" = prelude-local ] && [ -z "''${QT_IM_MODULES+x}" ]; then
            export QT_IM_MODULES='prelude-local;wayland'
          fi
        ''
      else
        ''
          if [ "''${QT_IM_MODULE-}" = fcitx ] && [ -z "''${QT_IM_MODULES+x}" ]; then
            export QT_IM_MODULES='prelude;fcitx'
          fi
        ''
    );

    environment.etc = mkIf im.enable (
      let
        write =
          name: text:
          lib.optionalAttrs (text != "") {
            "xdg/prelude/${name}".text = text;
          };
      in
      lib.optionalAttrs (!independent) (
        write "compat/config" (toIni cfg.settings.globalOptions)
        // write "compat/profile" (toIni cfg.settings.inputMethod)
        // lib.concatMapAttrs (
          name: value: write "compat/conf/${name}.conf" (addonIni value)
        ) cfg.settings.addons
      )
      // lib.optionalAttrs (desktop != { }) (write "desktop.json" (builtins.toJSON desktopJSON))
      # Follow the selected generation, never a binary on a mutable PATH.
      // lib.optionalAttrs (cfg.autoReload && (configured.withLocal or false)) {
        "prelude/tui-runtime".source = "${package}/bin/prelude-local";
      }
      // lib.optionalAttrs (hasSession && cfg.autoStart && cfg.waylandFrontend) {
        # KConfig cascades this default below the user's own kwinrc. Do
        # not edit home directories or record a generation-specific path.
        "xdg/kwinrc".text = lib.mkDefault ''
          [Wayland]
          InputMethod=/run/current-system/sw/share/applications/${serviceEntry}
        '';
      }
      // lib.optionalAttrs (hasSession && cfg.autoStart) {
        "xdg/autostart/org.wenxian.Prelude.desktop".text = ''
          [Desktop Entry]
          Type=Application
          Name=Prelude Input Method
          Name[zh_CN]=闻弦输入法
          Exec=${start}
          X-Prelude-Backend=${cfg.backend}
          NoDisplay=true
          Terminal=false
        '';
      }
    );
  };
}
