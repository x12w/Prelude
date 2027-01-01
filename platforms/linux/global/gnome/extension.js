// A GNOME session may opt into native Clutter text input. Only the current
// text focus is served. No global key binding, device hook or surrounding
// text is needed. Keys, panel rendering and hit testing stay in Prelude.
import Clutter from 'gi://Clutter';
import Cogl from 'gi://Cogl';
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import GObject from 'gi://GObject';
import Mtk from 'gi://Mtk';
import St from 'gi://St';
import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';

const [RESET, KEY, VIEW, PRESS, RELEASE, PAGE, HOVER] = [0, 1, 2, 3, 4, 5, 6];
const TEXT = 1;
const IMAGE = 2;
const OBJECT = '/org/wenxian/Prelude/Panel';
const INTERFACE = 'org.wenxian.Prelude.Panel1';
const resultType = new GLib.VariantType('(bssuuuuuuay)');
const pixelFormat = new Uint8Array(new Uint32Array([1]).buffer)[0] === 1
    ? Cogl.PixelFormat.BGRA_8888_PRE : Cogl.PixelFormat.ARGB_8888_PRE;

// The default Clutter backend moved to the stage context in newer Shells.
function shellBackend() {
    return global.stage.context?.get_backend() ?? Clutter.get_default_backend();
}

class Panel {
    constructor(send) {
        this._send = send;
        this._actor = new St.Widget({reactive: true, visible: false});
        this._rect = {x: 0, y: 0, height: 0};
        for (const [signal, op] of [['button-press-event', PRESS],
            ['button-release-event', RELEASE], ['motion-event', HOVER]]) {
            this._actor.connect(signal, (actor, event) => {
                if (op !== HOVER && event.get_button() !== 1)
                    return Clutter.EVENT_PROPAGATE;
                const [x, y] = event.get_coords();
                const [left, top] = actor.get_transformed_position();
                this._send(op, Math.floor((x - left) / this.factor), Math.floor((y - top) / this.factor));
                return Clutter.EVENT_STOP;
            });
        }
        this._actor.connect('leave-event', () => {
            this._send(HOVER, -1, -1);
            return Clutter.EVENT_PROPAGATE;
        });
        this._actor.connect('scroll-event', (_actor, event) => {
            const direction = event.get_scroll_direction();
            if (direction === Clutter.ScrollDirection.UP || direction === Clutter.ScrollDirection.DOWN)
                this._send(PAGE, direction === Clutter.ScrollDirection.DOWN ? 1 : 0);
            return Clutter.EVENT_STOP;
        });
        Main.layoutManager.addTopChrome(this._actor);
    }

    // Shell coordinates can already be scaled. Keep the logical layout,
    // texture scale and pointer hit tests in their respective units.
    get factor() {
        return St.ThemeContext.get_for_stage(global.stage).scale_factor;
    }

    get monitor() {
        const {x, y, height} = this._rect;
        const rect = new Mtk.Rectangle({x, y, width: 1, height: Math.max(1, height)});
        const index = global.display.get_monitor_index_for_rect(rect);
        return Main.layoutManager.monitors[index] ?? Main.layoutManager.focusMonitor ?? Main.layoutManager.primaryMonitor;
    }

    get width() {
        return Math.floor((this.monitor?.width ?? 752) / this.factor);
    }

    get scale() {
        const monitor = this.monitor;
        const scale = monitor ? global.display.get_monitor_scale(monitor.index) : 1;
        return Math.round(120 * Math.max(scale, this.factor));
    }

    setCursor(rect) {
        this._rect = {x: rect.get_x(), y: rect.get_y(), height: rect.get_height()};
        if (this._actor.visible)
            this._position();
    }

    _position() {
        const {x, y, height} = this._rect;
        const area = this.monitor;
        if (!area)
            return;
        const right = area.x + area.width - this._actor.width;
        const bottom = area.y + area.height - this._actor.height;
        const below = y + height + 2;
        const top = below <= bottom ? below : y - this._actor.height - 2;
        this._actor.set_position(Math.max(area.x, Math.min(Math.floor(x), right)),
            Math.max(area.y, Math.min(Math.floor(top), bottom)));
    }

    paint(w, h, pw, ph, bytes) {
        if (!w || !h) {
            this.hide();
            return;
        }
        if (w > 1024 || h > 4096 || !pw || !ph || pw > 4 * w || ph > 4 * h ||
            bytes.get_size() !== pw * ph * 4)
            throw new Error('Invalid Prelude panel extent');
        const content = St.ImageContent.new_with_preferred_size(w, h);
        const args = [bytes, pixelFormat, pw, ph, pw * 4];
        // The newer St.ImageContent API takes the Cogl context as well.
        if (content.set_bytes.length > args.length)
            args.unshift(shellBackend().get_cogl_context());
        content.set_bytes(...args);
        this._actor.content = content;
        this._actor.set_size(w * this.factor, h * this.factor);
        this._position();
        this._actor.show();
        this._timer ??= GLib.timeout_add(GLib.PRIORITY_DEFAULT, 140, () => {
            this._send(VIEW);
            return GLib.SOURCE_CONTINUE;
        });
    }

    hide() {
        if (this._timer) {
            GLib.Source.remove(this._timer);
            this._timer = null;
        }
        this._actor.hide();
        this._actor.content = null;
    }

    destroy() {
        this.hide();
        this._actor.destroy();
    }
}

class PreludeInputMethod extends Clutter.InputMethod {
    _init(connection, failed) {
        super._init();
        this._connection = connection;
        this._failed = failed;
        this._panel = new Panel((...args) => this._send(...args));
        this._generation = 0;
        this._requests = [];
        this._focused = false;
        this._protected = false;
        this._hidden = false;
    }

    get _allowed() {
        return this._focused && !this._protected && !this._hidden &&
            !Main.sessionMode.isLocked && !Main.sessionMode.isGreeter;
    }

    _reset() {
        this._generation++;
        this._preedit = '';
        this._caret = 0;
        this._panel.hide();
        this._send(RESET);
    }

    vfunc_focus_in() {
        this._focused = true;
        this._protected = this._hidden = false;
        this._reset();
    }

    vfunc_focus_out() {
        this._focused = false;
        this._reset();
    }

    vfunc_reset() {
        this._reset();
    }

    vfunc_set_cursor_location(rect) {
        this._panel.setCursor(rect);
    }

    vfunc_set_surrounding() {}
    vfunc_set_handled_actions() {}

    vfunc_update_content_hints(hints) {
        const flags = Clutter.InputContentHintFlags;
        const hidden = Boolean(hints & (flags.HIDDEN_TEXT | flags.SENSITIVE_DATA));
        if (hidden !== this._hidden) {
            this._hidden = hidden;
            this._reset();
        }
    }

    vfunc_update_content_purpose(purpose) {
        const types = Clutter.InputContentPurpose;
        const protect = [types.PASSWORD, types.PIN, types.NUMBER, types.DIGITS].includes(purpose);
        if (protect !== this._protected) {
            this._protected = protect;
            this._reset();
        }
    }

    vfunc_filter_key_event(event) {
        if (!this._connection || !this._allowed)
            return false;
        this._send(KEY, event.get_key_code() - 8, event.get_key_symbol(), event);
        return true;
    }

    _send(op, code = 0, symbol = 0, event = null) {
        if (!this._connection || (op !== RESET && !this._allowed))
            return;
        if ((op === VIEW || op === HOVER) && this._requests.length)
            return;
        const generation = this._generation;
        // Clutter requires completion in key order. Preserve one pending
        // request per key, including releases, even during a typing burst.
        const state = event?.get_state() ?? 0;
        const release = event?.type() === Clutter.EventType.KEY_RELEASE;
        const scale = this._panel.scale;
        const args = new GLib.Variant('(uuuubuu)', [op, code >>> 0, symbol >>> 0,
            state >>> 0, release, this._panel.width, scale]);
        const item = {event, generation};
        this._requests.push(item);
        this._connection.call(null, OBJECT, INTERFACE, 'Update', args, resultType,
            Gio.DBusCallFlags.NO_AUTO_START, 500, null, (connection, result) => {
                if (this._connection !== connection)
                    return;
                try {
                    const reply = connection.call_finish(result);
                    if (this._requests[0] !== item)
                        throw new Error('Unexpected Prelude response order');
                    this._requests.shift();
                    if (generation !== this._generation || !this._allowed)
                        return;
                    const get = i => reply.get_child_value(i).deepUnpack();
                    const changes = get(4);
                    if (changes & TEXT) {
                        const [commit, text, caret] = [get(1), get(2), get(3)];
                        if (commit)
                            this.commit(commit);
                        if (text !== this._preedit || caret !== this._caret || (commit && text)) {
                            this._preedit = text;
                            this._caret = caret;
                            this.set_preedit_text(text || null, caret, caret, Clutter.PreeditResetMode.CLEAR);
                        }
                    }
                    if (event)
                        this.notify_key_event(event, get(0));
                    if (changes & IMAGE)
                        this._panel.paint(get(5), get(6), get(7), get(8), reply.get_child_value(9).get_data_as_bytes());
                } catch (error) {
                    this._failed(error);
                }
            });
    }

    disconnectService() {
        this._connection = null;
        this._panel.hide();
        if (this._allowed) {
            if (this._preedit)
                this.set_preedit_text(null, 0, 0, Clutter.PreeditResetMode.CLEAR);
            for (const {event, generation} of this._requests) {
                if (event && generation === this._generation)
                    this.notify_key_event(event, false);
            }
        }
        this._requests = [];
    }

    destroy() {
        this._panel.destroy();
    }
}

// Only Shell 51 has this virtual method. GJS rejects unknown vfuncs at registration.
if (!Clutter.InputActionFlags)
    delete PreludeInputMethod.prototype.vfunc_set_handled_actions;
const InputMethod = GObject.registerClass(PreludeInputMethod);

export default class PreludeExtension extends Extension {
    enable() {
        this._cancellable = new Gio.Cancellable();
        this._connect();
    }

    _connect() {
        const cancellable = this._cancellable;
        const path = GLib.build_filenamev([GLib.get_user_runtime_dir(), 'prelude', 'shell-v1.sock']);
        Gio.DBusConnection.new_for_address(`unix:path=${Gio.dbus_address_escape_value(path)}`,
            Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT, null, cancellable, (_source, result) => {
                if (cancellable.is_cancelled())
                    return;
                try {
                    const connection = Gio.DBusConnection.new_for_address_finish(result);
                    const backend = shellBackend();
                    if (backend.get_input_method() !== Main.inputMethod) {
                        connection.close(null, null);
                        return;
                    }
                    connection.set_exit_on_close(false);
                    this._connection = connection;
                    this._closed = connection.connect('closed', () => this._lost());
                    this._method = new InputMethod(connection, () => this._lost());
                    backend.set_input_method(this._method);
                } catch (_error) {
                    this._lost();
                }
            });
    }

    _lost() {
        this._detach();
        if (!this._cancellable || this._retry)
            return;
        this._retry = GLib.timeout_add_seconds(GLib.PRIORITY_DEFAULT, 3, () => {
            this._retry = null;
            this._connect();
            return GLib.SOURCE_REMOVE;
        });
    }

    _detach() {
        if (this._method) {
            this._method.disconnectService();
            const backend = shellBackend();
            if (backend.get_input_method() === this._method)
                backend.set_input_method(Main.inputMethod);
            this._method.destroy();
            this._method = null;
        }
        if (this._connection) {
            this._connection.disconnect(this._closed);
            if (!this._connection.is_closed())
                this._connection.close(null, null);
            this._connection = null;
        }
    }

    disable() {
        this._cancellable.cancel();
        this._cancellable = null;
        if (this._retry) {
            GLib.Source.remove(this._retry);
            this._retry = null;
        }
        this._detach();
    }
}
