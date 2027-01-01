#include "shell.h"
#include <algorithm>
#include <cstdio>
#include <sys/stat.h>
#include <unistd.h>

namespace prelude::global {
namespace {
constexpr char object[] = "/org/wenxian/Prelude/Panel";
constexpr char description[] = R"(<node><interface name="org.wenxian.Prelude.Panel1">
  <method name="Update">
    <arg direction="in" type="u" name="operation"/>
    <arg direction="in" type="u" name="code"/>
    <arg direction="in" type="u" name="symbol"/>
    <arg direction="in" type="u" name="modifiers"/>
    <arg direction="in" type="b" name="release"/>
    <arg direction="in" type="u" name="maximumWidth"/>
    <arg direction="in" type="u" name="scale120"/>
    <arg direction="out" type="b" name="handled"/>
    <arg direction="out" type="s" name="commit"/>
    <arg direction="out" type="s" name="preedit"/>
    <arg direction="out" type="u" name="caret"/>
    <arg direction="out" type="u" name="changes"/>
    <arg direction="out" type="u" name="width"/>
    <arg direction="out" type="u" name="height"/>
    <arg direction="out" type="u" name="pixelWidth"/>
    <arg direction="out" type="u" name="pixelHeight"/>
    <arg direction="out" type="ay" name="argb32"/>
  </method>
</interface></node>)";
enum Operation : guint { Reset, Key, View, Press, Release, Page, Hover };
enum Change : guint { Text = 1, Image = 2 };
} // namespace

void Shell::listen() {
    // The Rust host already checked ownership of this runtime directory
    // and acquired its exclusive lease. Never follow a custom editor path.
    if (g_getenv("PRELUDE_SOCKET") || !g_getenv("XDG_RUNTIME_DIR")) return;
    const auto path = std::string(g_getenv("XDG_RUNTIME_DIR")) + "/prelude/shell-v1.sock";
    struct stat st{};
    if (lstat(path.c_str(), &st) == 0 && (!S_ISSOCK(st.st_mode) || st.st_uid != geteuid() || unlink(path.c_str()))) return;
    info_ = g_dbus_node_info_new_for_xml(description, nullptr);
    if (!info_) return;
    auto *guid = g_dbus_generate_guid();
    auto *address = g_dbus_address_escape_value(path.c_str());
    auto *uri = g_strconcat("unix:path=", address, nullptr);
    GError *error = nullptr;
    server_ = g_dbus_server_new_sync(uri, G_DBUS_SERVER_FLAGS_AUTHENTICATION_REQUIRE_SAME_USER,
                                     guid, nullptr, nullptr, &error);
    g_free(uri);
    g_free(address);
    g_free(guid);
    if (!server_) {
        fprintf(stderr, "prelude-global: GNOME Shell connection unavailable (%s)\n", error->message);
        g_error_free(error);
        return;
    }
    g_signal_connect(server_, "new-connection", G_CALLBACK(connected), this);
    g_dbus_server_start(server_);
}

void Shell::detach() {
    if (!peer_) return;
    if (registration_) g_dbus_connection_unregister_object(peer_, std::exchange(registration_, 0));
    g_signal_handlers_disconnect_by_data(peer_, this);
    g_clear_object(&peer_);
    client_.reset();
    keys_.reset();
    visible_ = false;
}
Shell::~Shell() {
    if (server_) {
        g_signal_handlers_disconnect_by_data(server_, this);
        g_dbus_server_stop(server_);
        g_clear_object(&server_);
    }
    detach();
    if (info_) g_dbus_node_info_unref(info_);
}

gboolean Shell::connected(GDBusServer *, GDBusConnection *peer, gpointer data) {
    auto &self = *static_cast<Shell *>(data);
    if (self.active()) return false;
    self.detach();
    static const GDBusInterfaceVTable methods = [] {
        GDBusInterfaceVTable table{};
        table.method_call = [](GDBusConnection *, const gchar *, const gchar *, const gchar *, const gchar *,
                               GVariant *args, GDBusMethodInvocation *call, gpointer ptr) {
            static_cast<Shell *>(ptr)->update(args, call);
        };
        return table;
    }();
    self.registration_ = g_dbus_connection_register_object(peer, object, self.info_->interfaces[0],
                                                            &methods, data, nullptr, nullptr);
    if (!self.registration_) return false;
    self.peer_ = G_DBUS_CONNECTION(g_object_ref(peer));
    g_signal_connect(peer, "closed", G_CALLBACK(+[](GDBusConnection *, gboolean, GError *, gpointer ptr) {
        static_cast<Shell *>(ptr)->detach();
    }), data);
    return true;
}

void Shell::update(GVariant *request, GDBusMethodInvocation *call) {
    guint op, code, symbol, mask, maxWidth, scale;
    gboolean release;
    g_variant_get(request, "(uuuubuu)", &op, &code, &symbol, &mask, &release, &maxWidth, &scale);
    std::optional<Edit> edit;
    bool handled = false, redraw = false;
    switch (op) {
    case Reset:
        client_.reset();
        keys_.reset();
        visible_ = false;
        break;
    case Key:
        handled = keys_.filter(client_, code, symbol, mask, release, [&](Edit result) { edit = std::move(result); });
        break;
    case View: edit = client_.refresh(); break;
    case Press: if (visible_) client_.press(int(code), int(symbol)); break;
    case Release: if (visible_) edit = client_.click(int(code), int(symbol)); break;
    case Page: if (visible_) edit = client_.page(code != 0); break;
    case Hover: redraw = visible_ && client_.hover(int(code), int(symbol)); break;
    default:
        g_dbus_method_invocation_return_error_literal(call, G_DBUS_ERROR, G_DBUS_ERROR_INVALID_ARGS,
                                                       "Unknown panel operation");
        return;
    }
    guint changes = 0, w = 0, h = 0, pw = 0, ph = 0;
    if (edit) {
        changes |= Text;
        visible_ = client_.layout(std::clamp(maxWidth, 236u, 752u), false);
        redraw = true;
    }
    GVariant *pixels = nullptr;
    if (redraw) {
        changes |= Image;
        if (visible_) {
            scale = std::clamp(scale, 60u, 480u);
            w = client_.width();
            h = client_.height();
            pw = (w * scale + 60) / 120;
            ph = (h * scale + 60) / 120;
            const size_t bytes = size_t(pw) * ph * 4;
            auto *data = bytes <= 64 * 1024 * 1024 ? g_try_malloc(bytes) : nullptr;
            if (data && client_.paint(data, pw, ph, pw * 4, scale / 120.0)) {
                pixels = g_variant_new_from_data(G_VARIANT_TYPE("ay"), data, bytes, true, g_free, data);
            } else {
                g_free(data);
                w = h = pw = ph = 0;
                visible_ = false;
            }
        }
    }
    if (!pixels) pixels = g_variant_new_fixed_array(G_VARIANT_TYPE_BYTE, nullptr, 0, 1);
    g_dbus_method_invocation_return_value(call, g_variant_new("(bssuuuuuu@ay)",
        handled, edit ? edit->commit.c_str() : "", edit ? edit->preedit.c_str() : "",
        edit ? guint(edit->caret) : 0, changes, w, h, pw, ph, pixels));
}
} // namespace prelude::global
