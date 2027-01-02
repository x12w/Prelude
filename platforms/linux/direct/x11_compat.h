#pragma once
#include "editor.h"
#include <gio/gio.h>
#include <algorithm>
#include <csignal>
#include <cstring>
#include <map>
#include <memory>
#include <unistd.h>
#include <vector>

namespace prelude::direct {
// The part of the IBus bus protocol that programs use. The clients find
// the bus in a file named after the display. A sandbox asks the portal.
class Bus {
    static constexpr char Path[] = "/org/freedesktop/IBus";
    Editor &editor_;
    GDBusConnection *bus_ = nullptr;
    GDBusNodeInfo *info_ = nullptr;
    std::string address_;
    std::vector<std::string> files_;
    unsigned last_ = 0;

    struct Context final : Field {
        Bus &bus;
        std::string owner, path;
        guint object = 0, service = 0, watch = 0;
        uint32_t capabilities = 0;
        bool keep = false, shown = false;
        Rect at;
        Context(Bus &b, std::string o, std::string p) : bus(b), owner(std::move(o)), path(std::move(p)) {}
        ~Context() override {
            bus.editor_.leave(this);
            if (watch) g_bus_unwatch_name(watch);
            for (const guint id : {object, service}) if (id) g_dbus_connection_unregister_object(bus.bus_, id);
        }
        void emit(const char *signal, GVariant *args) {
            g_dbus_connection_emit_signal(bus.bus_, owner.c_str(), path.c_str(),
                                          "org.freedesktop.IBus.InputContext", signal, args, nullptr);
        }
        // IBus wraps its objects in a name and an empty dictionary.
        static GVariant *text(const std::string &value, bool underline) {
            GVariantBuilder attributes;
            g_variant_builder_init(&attributes, G_VARIANT_TYPE("av"));
            if (underline) // type 1 is underline, value 1 a single line
                g_variant_builder_add(&attributes, "v", g_variant_new("(sa{sv}uuuu)", "IBusAttribute", nullptr,
                    1u, 1u, 0u, uint32_t(g_utf8_strlen(value.c_str(), -1))));
            return g_variant_new("(sa{sv}sv)", "IBusText", nullptr, value.c_str(),
                                 g_variant_new("(sa{sv}av)", "IBusAttrList", nullptr, &attributes));
        }
        Rect caret() override { return at; }
        void commit(const std::string &value) override {
            emit("CommitText", g_variant_new("(v)", text(value, false)));
        }
        void preedit(const std::string &value, int position) override {
            if (!(capabilities & 1)) return;
            if (value.empty() && !shown) return;
            shown = !value.empty();
            if (keep) emit("UpdatePreeditTextWithMode", g_variant_new("(vubu)", text(value, shown), position, shown, 0u));
            else emit("UpdatePreeditText", g_variant_new("(vub)", text(value, shown), position, shown));
        }
        void surrounding(GVariant *value, uint32_t cursor, uint32_t anchor) {
            const uint32_t end = std::min(cursor, anchor);
            const char *all = nullptr;
            GVariant *content = nullptr;
            if (g_variant_is_of_type(value, G_VARIANT_TYPE("(sa{sv}sv)"))) content = g_variant_get_child_value(value, 2);
            if (content) all = g_variant_get_string(content, nullptr);
            std::string next;
            if (all && end <= size_t(g_utf8_strlen(all, -1))) {
                const char *first = g_utf8_offset_to_pointer(all, end > 200 ? end - 200 : 0);
                next.assign(first, static_cast<const char *>(g_utf8_offset_to_pointer(first, std::min(end, 200u))));
                if (const auto line = next.rfind('\n'); line != next.npos) next.erase(0, line + 1);
            }
            if (content) g_variant_unref(content);
            if (next != before) fresh = true;
            before = std::move(next);
        }
        void call(std::string_view method, GVariant *args, GDBusMethodInvocation *reply) {
            GVariant *result = nullptr;
            if (method == "ProcessKeyEvent") {
                uint32_t sym = 0, code = 0, state = 0;
                g_variant_get(args, "(uuu)", &sym, &code, &state);
                // The upper bits include IBus flags of its own.
                const bool handled = bus.editor_.key(this, sym, state & 0x1c0000ff, state & (1u << 30));
                result = g_variant_new("(b)", handled);
            } else if (method == "SetCursorLocation" || method == "SetCursorLocationRelative") {
                Rect next;
                g_variant_get(args, "(iiii)", &next.x, &next.y, &next.width, &next.height);
                const bool same = !std::memcmp(&next, &at, sizeof at);
                at = next;
                if (!same) bus.editor_.moved(this);
            } else if (method == "FocusIn") {
                bus.editor_.enter(this);
                if (capabilities & 32) emit("RequireSurroundingText", nullptr);
            } else if (method == "FocusOut") {
                bus.editor_.leave(this);
            } else if (method == "Reset") {
                bus.editor_.reset(this);
            } else if (method == "SetCapabilities") {
                g_variant_get(args, "(u)", &capabilities);
            } else if (method == "SetSurroundingText") {
                GVariant *value = nullptr;
                uint32_t cursor = 0, anchor = 0;
                g_variant_get(args, "(vuu)", &value, &cursor, &anchor);
                surrounding(value, cursor, anchor);
                g_variant_unref(value);
            } else if (method == "GetEngine") {
                result = g_variant_new("(v)", bus.engine());
            } else if (method == "Destroy") {
                g_dbus_method_invocation_return_value(reply, nullptr);
                bus.remove(path);
                return;
            }
            g_dbus_method_invocation_return_value(reply, result);
        }
        void property(std::string_view name, GVariant *value) {
            if (name == "ContentType" && g_variant_is_of_type(value, G_VARIANT_TYPE("(uu)"))) {
                uint32_t purpose = 0, hints = 0;
                g_variant_get(value, "(uu)", &purpose, &hints);
                const bool hidden = purpose == 8 || purpose == 9;
                if (hidden && !secret) bus.editor_.reset(this);
                secret = hidden;
                discreet = hints & (1u << 11);
            } else if (name == "ClientCommitPreedit" && g_variant_is_of_type(value, G_VARIANT_TYPE("(b)"))) {
                g_variant_get(value, "(b)", &keep);
            }
        }
    };
    std::map<std::string, std::unique_ptr<Context>> fields_;
    void remove(const std::string &path) { fields_.erase(path); }

    static GVariant *engine() {
        return g_variant_new("(sa{sv}ssssssssusssssss)", "IBusEngineDesc", nullptr, "prelude", "Prelude", "", "zh",
            "", "", "", "default", 0u, "", "", "", "", "", "", "");
    }

    static constexpr char Interfaces[] = R"(<node>
<interface name='org.freedesktop.IBus'>
 <method name='CreateInputContext'><arg type='s' direction='in'/><arg type='o' direction='out'/></method>
 <method name='GetAddress'><arg type='s' direction='out'/></method>
 <method name='GetGlobalEngine'><arg type='v' direction='out'/></method>
 <method name='ListEngines'><arg type='av' direction='out'/></method>
 <method name='IsGlobalEngineEnabled'><arg type='b' direction='out'/></method>
 <method name='GetUseGlobalEngine'><arg type='b' direction='out'/></method>
 <property name='Address' type='s' access='read'/>
 <property name='Engines' type='av' access='read'/>
 <property name='GlobalEngine' type='v' access='read'/>
</interface>
<interface name='org.freedesktop.IBus.Portal'>
 <method name='CreateInputContext'><arg type='s' direction='in'/><arg type='o' direction='out'/></method>
</interface>
<interface name='org.freedesktop.IBus.Service'><method name='Destroy'/></interface>
<interface name='org.freedesktop.IBus.InputContext'>
 <method name='ProcessKeyEvent'><arg type='u' direction='in'/><arg type='u' direction='in'/><arg type='u' direction='in'/><arg type='b' direction='out'/></method>
 <method name='SetCursorLocation'><arg type='i' direction='in'/><arg type='i' direction='in'/><arg type='i' direction='in'/><arg type='i' direction='in'/></method>
 <method name='SetCursorLocationRelative'><arg type='i' direction='in'/><arg type='i' direction='in'/><arg type='i' direction='in'/><arg type='i' direction='in'/></method>
 <method name='ProcessHandWritingEvent'><arg type='ad' direction='in'/></method>
 <method name='CancelHandWriting'><arg type='u' direction='in'/></method>
 <method name='FocusIn'/><method name='FocusOut'/><method name='Reset'/>
 <method name='SetCapabilities'><arg type='u' direction='in'/></method>
 <method name='PropertyActivate'><arg type='s' direction='in'/><arg type='u' direction='in'/></method>
 <method name='SetEngine'><arg type='s' direction='in'/></method>
 <method name='GetEngine'><arg type='v' direction='out'/></method>
 <method name='SetSurroundingText'><arg type='v' direction='in'/><arg type='u' direction='in'/><arg type='u' direction='in'/></method>
 <signal name='CommitText'><arg type='v'/></signal>
 <signal name='ForwardKeyEvent'><arg type='u'/><arg type='u'/><arg type='u'/></signal>
 <signal name='UpdatePreeditText'><arg type='v'/><arg type='u'/><arg type='b'/></signal>
 <signal name='UpdatePreeditTextWithMode'><arg type='v'/><arg type='u'/><arg type='b'/><arg type='u'/></signal>
 <signal name='RequireSurroundingText'/>
 <property name='ContentType' type='(uu)' access='write'/>
 <property name='ClientCommitPreedit' type='(b)' access='write'/>
 <property name='EffectivePostProcessKeyEvent' type='(b)' access='write'/>
 <property name='PostProcessKeyEvent' type='(a(yv))' access='read'/>
</interface></node>)";

    void create(GDBusConnection *bus, const char *sender, GDBusMethodInvocation *reply) {
        // One program cannot exhaust the service of the others.
        const auto held = std::ranges::count_if(fields_, [&](auto &f) { return f.second->owner == sender; });
        if (held >= 512) return g_dbus_method_invocation_return_dbus_error(
            reply, "org.freedesktop.DBus.Error.LimitsExceeded", "Too many input contexts");
        const std::string path = std::string(Path) + "/InputContext_" + std::to_string(++last_);
        auto field = std::make_unique<Context>(*this, sender, path);
        static const GDBusInterfaceVTable table{
            [](GDBusConnection *, const char *sender, const char *, const char *, const char *method, GVariant *args,
               GDBusMethodInvocation *reply, void *self) {
                auto &field = *static_cast<Context *>(self);
                if (field.owner != sender) return g_dbus_method_invocation_return_dbus_error(
                    reply, "org.freedesktop.DBus.Error.AccessDenied", "This context belongs to another program");
                field.call(method, args, reply);
            },
            [](GDBusConnection *, const char *, const char *, const char *, const char *, GError **, void *) {
                return g_variant_new("(a(yv))", nullptr);
            },
            [](GDBusConnection *, const char *sender, const char *, const char *, const char *name, GVariant *value,
               GError **, void *self) -> gboolean {
                auto &field = *static_cast<Context *>(self);
                if (field.owner == sender) field.property(name, value);
                return true;
            }, {}};
        field->object = g_dbus_connection_register_object(bus, path.c_str(),
            g_dbus_node_info_lookup_interface(info_, "org.freedesktop.IBus.InputContext"), &table, field.get(), nullptr, nullptr);
        field->service = g_dbus_connection_register_object(bus, path.c_str(),
            g_dbus_node_info_lookup_interface(info_, "org.freedesktop.IBus.Service"), &table, field.get(), nullptr, nullptr);
        field->watch = g_bus_watch_name_on_connection(bus, sender, G_BUS_NAME_WATCHER_FLAGS_NONE, nullptr,
            [](GDBusConnection *, const char *, void *self) {
                auto &field = *static_cast<Context *>(self);
                field.bus.remove(std::string(field.path));
            }, field.get(), nullptr);
        fields_[path] = std::move(field);
        g_dbus_method_invocation_return_value(reply, g_variant_new("(o)", path.c_str()));
    }

    static std::string value(const std::string &file, const char *key) {
        char *text = nullptr;
        if (!g_file_get_contents(file.c_str(), &text, nullptr, nullptr)) return {};
        const std::string all = std::string("\n") + text, start = std::string("\n") + key + "=";
        g_free(text);
        const auto at = all.find(start);
        if (at == all.npos) return {};
        const auto from = at + start.size();
        return all.substr(from, all.find('\n', from) - from);
    }

    // libibus and Qt compute the same names.
    static std::vector<std::string> names() {
        char *machine = nullptr;
        if (!g_file_get_contents("/etc/machine-id", &machine, nullptr, nullptr) &&
            !g_file_get_contents("/var/lib/dbus/machine-id", &machine, nullptr, nullptr)) return {};
        const std::string id = g_strstrip(machine);
        g_free(machine);
        const std::string start = std::string(g_get_user_config_dir()) + "/ibus/bus/" + id + "-";
        std::vector<std::string> list;
        if (const char *display = std::getenv("DISPLAY"); display && *display) {
            const std::string_view all = display;
            const auto colon = all.rfind(':');
            const std::string host(all.substr(0, colon == all.npos ? 0 : colon));
            std::string number(colon == all.npos ? "0" : all.substr(colon + 1));
            number.erase(std::min(number.find('.'), number.size()));
            list.push_back(start + (host.empty() ? "unix" : host) + "-" + number);
        }
        if (const char *display = std::getenv("WAYLAND_DISPLAY"); display && *display) {
            const std::string_view all = display;
            list.push_back(start + "unix-" + std::string(all.substr(all.rfind('/') + 1)));
        }
        return list;
    }

public:
    explicit Bus(Editor &editor) : editor_(editor) {}
    ~Bus() {
        fields_.clear();
        for (const auto &file : files_)
            if (value(file, "IBUS_DAEMON_PID") == std::to_string(getpid())) unlink(file.c_str());
    }

    bool open() {
        for (const auto &file : names()) {
            const int pid = std::atoi(value(file, "IBUS_DAEMON_PID").c_str());
            if (pid > 0 && pid != getpid() && kill(pid, 0) == 0 && other(pid)) {
                std::fputs("prelude service: IBus or Fcitx is running. Serving XIM programs only.\n", stderr);
                return false;
            }
        }
        char *address = g_dbus_address_get_for_bus_sync(G_BUS_TYPE_SESSION, nullptr, nullptr);
        if (!address) return false;
        address_ = address;
        g_free(address);
        bus_ = g_bus_get_sync(G_BUS_TYPE_SESSION, nullptr, nullptr);
        if (!bus_) return false;
        g_dbus_connection_set_exit_on_close(bus_, false);
        info_ = g_dbus_node_info_new_for_xml(Interfaces, nullptr);
        static const GDBusInterfaceVTable table{
            [](GDBusConnection *bus, const char *sender, const char *, const char *, const char *method, GVariant *,
               GDBusMethodInvocation *reply, void *self) {
                auto &m = *static_cast<Bus *>(self);
                const std::string_view name = method;
                if (name == "CreateInputContext") return m.create(bus, sender, reply);
                GVariant *result = name == "GetAddress" ? g_variant_new("(s)", m.address_.c_str())
                    : name == "ListEngines" ? g_variant_new("(av)", nullptr)
                    : name == "GetGlobalEngine" ? g_variant_new("(v)", engine()) : g_variant_new("(b)", true);
                g_dbus_method_invocation_return_value(reply, result);
            },
            [](GDBusConnection *, const char *, const char *, const char *, const char *name, GError **, void *self) {
                const std::string_view property = name;
                return property == "Address" ? g_variant_new_string(static_cast<Bus *>(self)->address_.c_str())
                    // GNOME Shell asks whoever answers as IBus.
                    : property == "Engines" ? g_variant_new("av", nullptr)
                                                          : g_variant_new_variant(engine());
            }, nullptr, {}};
        for (const char *name : {"org.freedesktop.IBus", "org.freedesktop.IBus.Portal"})
            g_dbus_connection_register_object(bus_, Path, g_dbus_node_info_lookup_interface(info_, name),
                                              &table, this, nullptr, nullptr);
        if (!request("org.freedesktop.IBus")) {
            std::fputs("prelude service: another program owns org.freedesktop.IBus. Serving XIM programs only.\n", stderr);
            return false;
        }
        request("org.freedesktop.portal.IBus");
        for (const auto &file : names()) publish(file);
        return true;
    }

private:
    // A recycled process id must not disable the interface for good.
    static bool other(int pid) {
        char *name = nullptr;
        if (!g_file_get_contents(("/proc/" + std::to_string(pid) + "/comm").c_str(), &name, nullptr, nullptr)) return false;
        const std::string_view comm = name;
        const bool result = comm.starts_with("ibus") || comm.starts_with(".ibus") || comm.starts_with("fcitx") ||
            comm.starts_with(".fcitx") || comm.starts_with("prelude-") || comm.starts_with(".prelude-");
        g_free(name);
        return result;
    }
    bool request(const char *name) {
        uint32_t got = 0;
        if (auto *reply = g_dbus_connection_call_sync(bus_, "org.freedesktop.DBus", "/org/freedesktop/DBus",
                "org.freedesktop.DBus", "RequestName", g_variant_new("(su)", name, 4u), G_VARIANT_TYPE("(u)"),
                G_DBUS_CALL_FLAGS_NONE, 3000, nullptr, nullptr)) {
            g_variant_get(reply, "(u)", &got);
            g_variant_unref(reply);
        }
        return got == 1;
    }
    void publish(const std::string &file) {
        char *folder = g_path_get_dirname(file.c_str());
        g_mkdir_with_parents(folder, 0700);
        g_free(folder);
        const std::string text = "# Written by prelude-x11, which answers the IBus protocol\nIBUS_ADDRESS=" + address_ +
            "\nIBUS_DAEMON_PID=" + std::to_string(getpid()) + "\n";
        if (g_file_set_contents_full(file.c_str(), text.data(), gssize(text.size()), G_FILE_SET_CONTENTS_CONSISTENT, 0600, nullptr))
            files_.push_back(file);
    }
};
} // namespace prelude::direct
