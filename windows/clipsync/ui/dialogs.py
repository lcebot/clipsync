"""
ClipSync - dialogs in the window's own look, with buttons named for what they do.
"""
import tkinter as tk
from tkinter import ttk

from clipsync.ui.text import t
from clipsync.ui.theme import PAD, dark_mode, title_bar


def centre(win, parent):
    """
    Put a child window over the middle of its parent. `transient` alone does not place it, and
    Windows would put it at the top-left of the desktop. update_idletasks first, because a window
    that has not been laid out reports 1x1 and would be centred as though it were a point.
    """
    win.update_idletasks()
    w, h = win.winfo_width(), win.winfo_height()
    x = parent.winfo_rootx() + (parent.winfo_width() - w) // 2
    y = parent.winfo_rooty() + (parent.winfo_height() - h) // 3   # a third: above centre reads better
    win.geometry('+%d+%d' % (max(0, x), max(0, y)))


def show_modal(win, parent, focus=None):
    # Placed, then made modal, then waited on, in that order: grab_set() before the window has
    # been laid out takes the pointer to wherever it currently is, which with no placement is
    # the corner of the desktop.
    centre(win, parent)
    win.grab_set()
    if focus is not None:
        focus.focus_set()
    win.wait_window()


def open_dialog(parent, title):
    win = tk.Toplevel(parent)
    win.title(title)
    win.transient(parent)
    win.resizable(False, False)
    win.columnconfigure(0, weight=1)
    title_bar(win, dark_mode())
    return win


def add_buttons(win, row, *buttons):
    """The dialog's buttons at its bottom right, the last one the accented default, which is returned."""
    bar = ttk.Frame(win)
    bar.grid(row=row, column=0, sticky='e', padx=PAD * 2, pady=PAD * 2)
    for i, (text, command) in enumerate(buttons):
        last = i == len(buttons) - 1
        button = ttk.Button(bar, text=text, command=command, style='Accent.TButton' if last else 'TButton')
        button.pack(side='left', padx=(PAD if i else 0, 0))
    return button


def _add_body(win, text):
    ttk.Label(win, text=text, wraplength=380, justify='left').grid(
        row=0, column=0, sticky='w', padx=PAD * 2, pady=(PAD * 2, 0))


def notice(parent, title, body):
    """Something the user has to know, with one button that closes it, as do Enter and Escape."""
    win = open_dialog(parent, title)
    _add_body(win, body)
    add_buttons(win, 1, (t('ok'), win.destroy))
    for key in ('<Return>', '<Escape>'):
        win.bind(key, lambda _e: win.destroy())
    show_modal(win, parent, win)


def confirm(parent, title, body, yes, no, timeout=None) -> bool:
    """
    A question with the two answers named for what they do, as Android's dialogs name them,
    rather than OK and Cancel. Escape is a no. `timeout`, in seconds, closes it unanswered, which is
    a no too.

    Enter is a yes only without a `timeout`: a question that has one comes up by itself, and a key
    meant for something else must not answer it.
    """
    win = open_dialog(parent, title)
    out = {'yes': False}

    def answer(value):
        out['yes'] = value
        win.destroy()

    _add_body(win, body)
    add_buttons(win, 1, (no, lambda: answer(False)), (yes, lambda: answer(True)))
    win.bind('<Escape>', lambda _e: answer(False))
    if timeout:
        win.after(int(timeout * 1000), lambda: win.winfo_exists() and win.destroy())
    else:
        win.bind('<Return>', lambda _e: answer(True))
    show_modal(win, parent, win)
    return out['yes']
