#pragma once
#include "keys.h"
#include <gio/gio.h>

namespace prelude::global {
// An optional GNOME Shell adapter speaks peer-to-peer GDBus over an owned
// Unix socket. No well-known name, session daemon, IBus or process launcher.
class Shell {
public:
    Shell() = default;
    Shell(const Shell &) = delete;
    ~Shell();
    void listen();
    bool active() const { return peer_ && !g_dbus_connection_is_closed(peer_); }
private:
    GDBusServer *server_ = nullptr;
    GDBusConnection *peer_ = nullptr;
    GDBusNodeInfo *info_ = nullptr;
    guint registration_ = 0;
    Client client_;
    Keys keys_;
    bool visible_ = false;
    void detach();
    void update(GVariant *request, GDBusMethodInvocation *call);
    static gboolean connected(GDBusServer *, GDBusConnection *, gpointer data);
};
} // namespace prelude::global
