#!/usr/bin/env python3
"""Synthetic plain and hidden entries for the isolated toolkit tests."""
import gi
import os
import sys

version = sys.argv[1]
gi.require_version('Gtk', version + '.0')
from gi.repository import Gtk, GLib

window = Gtk.Window(title="Prelude GTK test")
if os.path.exists("/.flatpak-info"):
    # This isolated fixture has no portal bus for title bar icon loaders.
    window.set_decorated(False)
box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
text, password = Gtk.Entry(), Gtk.Entry()
password.set_visibility(False)
password.set_input_purpose(Gtk.InputPurpose.PASSWORD)
if version == '3':
    window.add(box)
    box.add(text)
    box.add(password)
else:
    window.set_child(box)
    box.append(text)
    box.append(password)
window.set_default_size(700, 220)
path = os.path.join(os.environ['HOME'], 'result')
def draft(widget, text):
    if text:
        open(path + '.draft', 'w').close()
        open(path + '.inline', 'w').close()
    elif os.path.exists(path + '.inline'):
        os.remove(path + '.inline')
entry = text if version == '3' else text.get_delegate()
entry.connect('preedit-changed', draft)

# GTK binds Ctrl+; to its emoji picker. Record delivery to the application
# but keep the popup from grabbing the next test keystroke.
def insert_emoji(entry):
    entry.stop_emission_by_name('insert-emoji')
    with open(path + '.emoji', 'w') as out:
        out.write('application')

if version == '3':
    text.connect('insert-emoji', insert_emoji)

hidden = password if version == '3' else password.get_delegate()
def snapshot():
    # Signal focus from the event loop, after GTK has notified the IM.
    if hidden.has_focus() and not os.path.exists(path + '.focus'):
        open(path + '.focus', 'w').close()
    with open(path + '.tmp', 'w') as out:
        out.write(text.get_text() + ('|direct' if password.get_text() == 'nihao' else '|'))
    os.replace(path + '.tmp', path)
    return True

loop = GLib.MainLoop()
if version == '3':
    window.show_all()
else:
    window.present()
text.grab_focus()
GLib.timeout_add(50, snapshot)
# Only a watchdog. The parent stops this client on every exit path. Combining
# learning, panel clicks and the settings launcher can take over a minute.
GLib.timeout_add_seconds(120, loop.quit)
loop.run()
