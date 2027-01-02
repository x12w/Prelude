import QtQuick
import QtQuick.Shapes

// The original Android icons use a 24 dp stroke grid.
Item {
    id: root
    property string name
    property color ink
    implicitWidth: 22
    implicitHeight: 22
    function outline(key) {
        switch (key) {
        case "terminal": return "M4.5,4H19.5Q22,4 22,6.5V17.5Q22,20 19.5,20H4.5Q2,20 2,17.5V6.5Q2,4 4.5,4Z M6.5,9L9.5,12L6.5,15 M12.5,15H17.5"
        case "copy": return "M10,8H19Q21,8 21,10V19Q21,21 19,21H10Q8,21 8,19V10Q8,8 10,8Z M16,5V4Q16,3 14,3H5Q3,3 3,5V14Q3,16 5,16"
        case "keyboard": return "M4.5,5H19.5Q22,5 22,7.5V16.5Q22,19 19.5,19H4.5Q2,19 2,16.5V7.5Q2,5 4.5,5Z M6,9h.2 M10,9h.2 M14,9h.2 M18,9h.2 M6,12h.2 M10,12h.2 M14,12h.2 M18,12h.2 M8.5,15.4h7"
        case "spark": return "M10.5,5.8C11.9,11.6 12.8,12.5 18.6,13.9C12.8,15.3 11.9,16.2 10.5,22C9.1,16.2 8.2,15.3 2.4,13.9C8.2,12.5 9.1,11.6 10.5,5.8Z M18.6,2V7.5 M15.85,4.75H21.35 M4.3,3.5V6.1 M3,4.8H5.6"
        case "correct": return "M3,16L8.4,3L13.8,16 M5,11.8H11.8 M11,19L14,22L21,14.6"
        case "tune": return "M3,7H8 M12,7H21 M3,17H13 M17,17H21 M12,7A2.5,2.5 0,1 1,7 7A2.5,2.5 0,1 1,12 7Z M17,17A2.5,2.5 0,1 1,12 17A2.5,2.5 0,1 1,17 17Z"
        case "shield": return "M12,2L20,5V11C20,16.3 16.6,19.6 12,22C7.4,19.6 4,16.3 4,11V5Z M8.5,11.8L11,14.3L15.9,9.4"
        case "book": return "M6,3H19V21H6Q3.5,21 3.5,18.5V5.5Q3.5,3 6,3Z M3.5,18.5Q3.8,16 6.2,16H19 M8.5,7H15 M8.5,10.5H13"
        case "active": return "M21.5,12A9.5,9.5 0,1 1,2.5 12A9.5,9.5 0,1 1,21.5 12Z M7.9,12L10.8,14.9L16.4,9.3"
        case "palette": return "M12,3A9,9 0,1 0,12 21Q15,21 13.8,18.3C12.9,16.2 14,15 16.4,15H17.2Q21.5,15 21.5,11C21.5,6.6 17.2,3 12,3Z M7,12.3v.25 M9,8.1v.25 M13.3,7v.25 M17.1,9.8v.25"
        case "text": return "M4,6V4H20V6 M12,4V20 M9,20H15"
        case "switch_ime": return "M5,3H19Q21.5,3 21.5,5.5V12Q21.5,14.5 19,14.5H5Q2.5,14.5 2.5,12V5.5Q2.5,3 5,3Z M6.5,7h.2 M10.1,7h.2 M13.7,7h.2 M17.3,7h.2 M9,10.7H15 M8.6,18L12,21L15.4,18"
        case "close": return "M6,6L18,18 M18,6L6,18"
        case "edit": return "M4,15L15,4Q17,2 18.8,3.8L20.2,5.2Q22,7 20,9L9,20L3,21Z M13.8,5.3L18.7,10.2 M13,20.5H21"
        case "delete": return "M3,6H21 M8.5,6V4.5Q8.5,3 10,3H14Q15.5,3 15.5,4.5V6 M5.5,6L6.3,19Q6.5,21 8.5,21H15.5Q17.5,21 17.7,19L18.5,6 M10,10V16.5 M14,10V16.5"
        case "ok": return "M4,12L9.5,17.5L20,6.5"
        case "next": return "M9,6L15,12L9,18"
        case "link": return "M10,14Q8,12 10,10L13,7Q15,5 17,7Q19,9 17,11L15.5,12.5 M14,10Q16,12 14,14L11,17Q9,19 7,17Q5,15 7,13L8.5,11.5"
        case "about": return "M21,12A9,9 0,1 1,3 12A9,9 0,1 1,21 12Z M12,11V16 M12,7.8v.1"
        case "backspace": return "M8.5,5H20Q22,5 22,7V17Q22,19 20,19H8.5L2,12Z M11.5,9.25L17,14.75 M17,9.25L11.5,14.75"
        case "layout_undo": return "M8,4L3,9L8,14M3,9H14C23,9 23,20 14,20H10"
        case "plus": return "M12 4v16M4 12h16"
        case "minus": return "M4 12h16"
        case "device": return "M4 4H20Q22 4 22 6V15Q22 17 20 17H4Q2 17 2 15V6Q2 4 4 4Z M12 17V21M8 21H16"
        case "arrow": return "M4 12H20 M14 6L20 12L14 18"
        case "refresh": return "M20 11A8 8 0 1 0 18 17 M20 5V11H14"
        case "history": return "M3 11A9 9 0 1 1 5.6 18.4 M3 5V11H9 M12 7V12L16 14"
        default: return ""
        }
    }
    Shape {
        anchors.centerIn: parent
        width: 24
        height: 24
        scale: root.width / 24
        ShapePath {
            strokeColor: root.ink
            strokeWidth: 1.85
            fillColor: "transparent"
            capStyle: ShapePath.RoundCap
            joinStyle: ShapePath.RoundJoin
            PathSvg { path: root.outline(root.name) }
        }
    }
}
