pragma Singleton
import QtQuick

// One palette and typography for all settings controls, including dialogs.
QtObject {
    readonly property font font: Qt.font({ family: "Noto Sans CJK SC", pixelSize: 15 })
    readonly property var settings: appModel.options
    readonly property int displayLanguage: appModel.uiLocale(settings.uiLanguage || 0)
    function ui(key) { return displayLanguage ? appModel.uiText(displayLanguage, key) : key }
    // Ubuntu 24.04 ships Qt 6.4. Its platform palette predates colorScheme.
    readonly property SystemPalette systemPalette: SystemPalette {}
    readonly property bool platformDark: Qt.styleHints && Qt.styleHints.colorScheme !== undefined
        ? Qt.styleHints.colorScheme === Qt.Dark : systemPalette.window.hslLightness < .5
    readonly property bool dark: settings.theme === 2 || (settings.theme === 0 && platformDark)
    // Brand palette, shared with the Android settings: neutral greys in the
    // dark theme, a light blue-grey in the light theme, Prelude blue only
    // for focus, selection and primary actions. The candidate accent picked
    // under Appearance colours the candidate window and its previews only.
    readonly property color paper: dark ? "#1c1c1e" : "#f5f7fa"
    readonly property color rail: dark ? "#161618" : "#eceff4"
    readonly property color surface: dark ? "#2c2c2e" : "#ffffff"
    readonly property color rowFill: surface
    readonly property color control: dark ? "#3a3a3c" : "#eef1f6"
    readonly property color ink: dark ? "#f2f2f7" : "#13213f"
    readonly property color muted: dark ? "#a1a1a8" : "#5b6880"
    readonly property var accents: appModel.accents
    readonly property color accent: "#2f6bff"
    readonly property color accentText: "#ffffff"
    readonly property color tint: dark ? "#2a3550" : "#e8efff"
    readonly property color accentInk: dark ? "#7fb2ff" : "#1f4fd1"
    readonly property color outline: dark ? "#3a3a3c" : "#e1e6ee"
    // Controls that sit on a surface or on the control track.
    readonly property color track: dark ? "#48484a" : "#d3dbe7"
    readonly property color raised: dark ? "#636366" : surface
    readonly property color toast: dark ? "#3a3a3c" : "#13213f"
    readonly property color success: dark ? "#70d7ba" : "#198663"
    readonly property color shadow: dark ? "#66000000" : "#1a13213f"

    // One scale for corners, type and spacing. Pages refer to these names
    // instead of numbers, so the window keeps a single rhythm.
    readonly property int radiusSmall: 8
    readonly property int radiusControl: 10
    readonly property int radiusCard: 14
    readonly property int radiusDialog: 16
    readonly property int textCaption: 12
    readonly property int textNote: 13
    readonly property int textLabel: 14
    readonly property int textBody: 15
    readonly property int textHeading: 20
    readonly property int textPage: 26
    readonly property int controlHeight: 36
    readonly property int fieldHeight: 40
    readonly property int rowHeight: 64
    readonly property int inset: 18
}
