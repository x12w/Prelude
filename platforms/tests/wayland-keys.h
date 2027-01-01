#pragma once
#include <chrono>
#include <filesystem>
#include <initializer_list>
#include <linux/input-event-codes.h>
#include <string>
#include <thread>
#include <wayland-client.h>

// Identical, fixed synthetic text for the two isolated compositor tests.
template<class Send>
int exercise(wl_display *display, const char *home, Send emit) {
    using namespace std::chrono_literals;
    // Keep the device alive while the test window acquires keyboard focus.
    for (int i = 0; !std::filesystem::exists(std::filesystem::path(home) / "ready"); ++i) {
        if (i == 200) return 6;
        std::this_thread::sleep_for(100ms);
    }
    // A round trip to the compositor is not an acknowledgement by the
    // IME. Wait until the private controller has observed each transition.
    const auto base = std::filesystem::path(home);
    auto stroke = [&](int key, bool control = false) {
        if (control) emit(KEY_LEFTCTRL, 1);
        emit(key, 1);
        emit(key, 0);
        if (control) emit(KEY_LEFTCTRL, 0);
        return wl_display_roundtrip(display) >= 0;
    };
    auto focus = [&](const char *window) {
        for (int i = 0; i != 200; ++i) {
            if (std::filesystem::exists(base / window)) return true;
            std::this_thread::sleep_for(50ms);
        }
        return false;
    };
    // One KWin instance and one keyboard throughout the cross-application
    // scenario. The harness advances only once the next app has focus.
    if (std::filesystem::exists(base / "handoff")) {
        auto type = [&](std::initializer_list<int> keys) {
            for (int key : keys) {
                if (!stroke(key)) return false;
                std::this_thread::sleep_for(65ms);
            }
            return true;
        };
        if (!stroke(KEY_SPACE, true) || !focus("konsole-focused") ||
            !type({KEY_N, KEY_I, KEY_H, KEY_A, KEY_O, KEY_SPACE, KEY_LEFTSHIFT, KEY_N, KEY_I})) return 13;
        std::filesystem::create_directory(base / "draft");
        if (!focus("foot-focused") || !type({KEY_N, KEY_I, KEY_H, KEY_A, KEY_O, KEY_SPACE}) ||
            !stroke(KEY_SPACE, true)) return 14;
        if (!focus("kate-focused") || !type({KEY_A, KEY_B, KEY_C}) || !stroke(KEY_S, true)) return 15;
        if (!focus("before-tui") || !stroke(KEY_LEFTSHIFT)) return 16;
        if (!focus("tui-focused") || !type({KEY_LEFTSHIFT, KEY_A, KEY_B, KEY_C, KEY_SPACE}) ||
            !stroke(KEY_RIGHTBRACE, true)) return 16;
        std::this_thread::sleep_for(150ms);
        if (!type({KEY_N, KEY_I, KEY_H, KEY_A, KEY_O})) return 16;
        std::filesystem::create_directory(base / "tui-draft");
        if (!focus("other-focused") || !type({KEY_N, KEY_I, KEY_H, KEY_A, KEY_O, KEY_SPACE})) return 17;
        if (!focus("tui-confirm") || !stroke(KEY_SPACE) || !stroke(KEY_SPACE, true) ||
            !type({KEY_A, KEY_B, KEY_C, KEY_SPACE})) return 18;
        if (!focus("after-tui") || !type({KEY_N, KEY_I, KEY_H, KEY_A, KEY_O, KEY_SPACE})) return 19;
        return 0;
    }
    const bool dolphin = std::filesystem::exists(base / "dolphin");
    const bool search = dolphin || std::filesystem::exists(base / "systemsettings");
    if (search) {
        std::this_thread::sleep_for(500ms);
        if (!stroke(dolphin ? KEY_L : KEY_F, true)) return 12;
        std::this_thread::sleep_for(400ms);
        if (!stroke(KEY_A, true)) return 12;
        std::this_thread::sleep_for(100ms);
    }
    const bool local = std::filesystem::exists(base / "local");
    const bool capture = std::filesystem::exists(base / "capture");
    int transition = 0;
    for (auto key : {KEY_SPACE, KEY_SPACE, KEY_LEFTSHIFT, KEY_LEFTSHIFT}) {
        if (!stroke(key, key == KEY_SPACE)) return 9;
        const auto step = std::to_string(++transition);
        if (local) {
            // There is no controller on this path. Allow both edges of
            // the shortcut to reach the client before taking a screenshot.
            std::this_thread::sleep_for(100ms);
            if (!capture) continue;
            std::filesystem::create_directory(base / ("stroke-" + step));
        }
        const auto ack = base / ("switched-" + step);
        for (int i = 0; !std::filesystem::exists(ack); ++i) {
            if (i == 200) return 10;
            std::this_thread::sleep_for(25ms);
        }
    }
    const bool kate = std::filesystem::exists(base / "kate");
    int typed = 0;
    for (const auto key : {KEY_N, KEY_I, KEY_H, KEY_A, KEY_O, KEY_SPACE,
                           KEY_N, KEY_I, KEY_H, KEY_A, KEY_O, KEY_LEFT, KEY_ENTER,
                           KEY_R, KEY_E, KEY_N, KEY_G, KEY_O, KEY_N, KEY_G, KEY_SPACE,
                           KEY_1, KEY_SPACE, KEY_TAB, KEY_N, KEY_I, KEY_H, KEY_A, KEY_O}) {
        emit(key, 1);
        if (wl_display_roundtrip(display) < 0) return 7;
        std::this_thread::sleep_for(35ms);
        emit(key, 0);
        if (wl_display_roundtrip(display) < 0) return 7;
        std::this_thread::sleep_for(65ms);
        // Tab is forwarded to another process. A compositor roundtrip
        // cannot tell whether the client has changed its input purpose.
        if (key == KEY_TAB && std::filesystem::exists(base / "wait-focus") &&
            !focus("result.focus")) return 17;
        if (++typed == 5) {
            // Leave nihao in preedit while the service reloads each look.
            std::filesystem::create_directory(base / "composing");
            for (int i = 0; !std::filesystem::exists(base / "restyled"); ++i) {
                if (i == 200) return 8;
                std::this_thread::sleep_for(100ms);
            }
        } else if (typed == 6) {
            // No gap between edits, cancellation and the next confirmation.
            // A leaked key or stale conversion changes the client's result.
            for (const auto fast : {KEY_J, KEY_I, KEY_N, KEY_T, KEY_I, KEY_A, KEY_N,
                                    KEY_W, KEY_A, KEY_N, KEY_S, KEY_H, KEY_A, KEY_N,
                                    KEY_G, KEY_ESC, KEY_N, KEY_I, KEY_H, KEY_A, KEY_O, KEY_SPACE}) {
                emit(fast, 1);
                emit(fast, 0);
            }
            if (wl_display_roundtrip(display) < 0) return 7;
            if (search) {
                std::this_thread::sleep_for(400ms);
                if (!stroke(KEY_A, true)) return 12;
                std::this_thread::sleep_for(100ms);
                if (!stroke(KEY_C, true)) return 12;
                std::this_thread::sleep_for(300ms);
                break;
            }
            if (kate) {
                std::this_thread::sleep_for(250ms);
                if (!stroke(KEY_S, true)) return 11;
                break;
            }
        }
    }
    return 0;
}
