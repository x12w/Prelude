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
  package = packages.prelude-with-addons.override {
    # Force both models so an incomplete snapshot cannot fall back to WX01.
    prelude =
      if cfg.desktopData == null then
        basePackage
      else
        basePackage.override {
          dataDir = cfg.desktopData;
          desktop = true;
          spelling = true;
        };
    inherit (cfg) ignoreUserConfig;
    addons = (cfg.package.addons or [ ]) ++ cfg.addons ++ phraseAddons;
  };
  # Only KWin hands the service its Wayland socket here. Do not suppress
  # XDG autostart for another compositor on the same machine.
  start = pkgs.writeShellScript "prelude-autostart" ''
    ${lib.optionalString cfg.waylandFrontend ''
      if [[ "$XDG_SESSION_TYPE" == wayland && ":$XDG_CURRENT_DESKTOP:" == *:KDE:* ]]; then
        exit 0
      fi
    ''}
    exec ${package}/bin/prelude-service
  '';
in
{
  options.i18n.inputMethod = {
    # Merge with the stock enum, retaining its defaults and all other IMEs.
    type = mkOption { type = types.nullOr (types.enum [ "prelude" ]); };
    prelude = {
      package = mkOption {
        type = types.package;
        default = packages.prelude;
        defaultText = lib.literalExpression "prelude.packages.\${pkgs.stdenv.hostPlatform.system}.prelude";
        description = "Standalone Prelude base package with support for overriding compatAddons.";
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
          Connect GTK and Qt directly to Prelude, including on Wayland. This
          avoids the keyboard-grab gap when a text input is recreated. Disable
          this to let those toolkits use the compositor's native input path.
        '';
      };
      autoStart = mkOption {
        type = types.bool;
        default = true;
        description = "Register an XDG login entry. With waylandFrontend, KWin manages startup in KDE Wayland sessions.";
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
    environment.variables = mkIf im.enable (
      {
        XMODIFIERS = "@im=fcitx";
        QT_PLUGIN_PATH = [ "${package}/${pkgs.qt6.qtbase.qtPluginPrefix}" ];
      }
      // lib.optionalAttrs cfg.toolkitModules {
        GTK_IM_MODULE = lib.mkDefault "fcitx";
        QT_IM_MODULE = lib.mkDefault "fcitx";
      }
      // lib.optionalAttrs (!cfg.waylandFrontend) {
        SDL_IM_MODULE = "fcitx";
      }
    );

    environment.etc = mkIf im.enable (
      let
        write =
          name: text:
          lib.optionalAttrs (text != "") {
            "xdg/prelude/${name}".text = text;
          };
      in
      write "compat/config" (toIni cfg.settings.globalOptions)
      // write "compat/profile" (toIni cfg.settings.inputMethod)
      // lib.concatMapAttrs (
        name: value: write "compat/conf/${name}.conf" (addonIni value)
      ) cfg.settings.addons
      // lib.optionalAttrs (desktop != { }) (write "desktop.json" (builtins.toJSON desktopJSON))
      // lib.optionalAttrs (cfg.autoStart && cfg.waylandFrontend) {
        # KConfig cascades this default below the user's own kwinrc. Do
        # not edit home directories or record a generation-specific path.
        "xdg/kwinrc".text = lib.mkDefault ''
          [Wayland]
          InputMethod=/run/current-system/sw/share/applications/org.wenxian.Prelude.InputMethod.desktop
        '';
      }
      // lib.optionalAttrs cfg.autoStart {
        "xdg/autostart/org.wenxian.Prelude.desktop".text = ''
          [Desktop Entry]
          Type=Application
          Name=Prelude Input Method
          Name[zh_CN]=闻弦输入法
          Exec=${start}
          NoDisplay=true
          Terminal=false
        '';
      }
    );
  };
}
