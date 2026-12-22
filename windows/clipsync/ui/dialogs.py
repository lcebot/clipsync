"""
ClipSync - dialogs in the window's own look, with buttons named for what they do.
"""
import tkinter as tk
from tkinter import ttk

from clipsync.ui.text import t
from clipsync.ui.theme import PAD, dark_mode, ems, title_bar, work_area


# The width of the text in a dialog, in multiples of the body type size.
_TEXT_EMS = 28


def text_width(win) -> int:
    """How wide the text of a dialog runs before it wraps, in pixels."""
    return ems(win, _TEXT_EMS)


def _centre(win, parent):
    """
    Put a window that is not shown yet over the middle of its parent, and on the parent's monitor.
    `transient` alone does not place it, and Windows would put it at the top-left of the desktop.
    update_idletasks first, because a window asks for no size before it has been laid out.
    """
    win.update_idletasks()
    w, h = win.winfo_reqwidth(), win.winfo_reqheight()
    x = parent.winfo_rootx() + (parent.winfo_width() - w) // 2
    y = parent.winfo_rooty() + (parent.winfo_height() - h) // 3   # a third: above centre reads better
    area = work_area(parent)
    win.geometry('+%d+%d' % (max(area.left, min(x, area.right - w)), max(area.top, min(y, area.bottom - h))))


def show_modal(win, parent, focus=None):
    # Placed, then shown, then made modal, in that order: shown first, it would appear in one spot and jump
    # to another, and grab_set() needs a window that is on the screen.
    _centre(win, parent)
    title_bar(win, dark_mode())     # here, because Tk makes the window that has the bar with the first layout
    win.deiconify()
    win.grab_set()
    if focus is not None:
        focus.focus_set()
    win.wait_window()


def open_dialog(parent, title):
    """A dialog that is not on the screen yet: show_modal puts it there once it has its content."""
    win = tk.Toplevel(parent)
    win.withdraw()
    win.title(title)
    win.transient(parent)
    win.resizable(False, False)
    win.columnconfigure(0, weight=1)
    return win


def add_buttons(win, row, *buttons):
    """The dialog's buttons at its bottom right, the last one the accented default."""
    bar = ttk.Frame(win)
    bar.grid(row=row, column=0, sticky='e', padx=PAD * 2, pady=PAD * 2)
    made = []
    for i, (text, command) in enumerate(buttons):
        last = i == len(buttons) - 1
        button = ttk.Button(bar, text=text, command=command, style='Accent.TButton' if last else 'TButton')
        button.pack(side='left', padx=(PAD if i else 0, 0))
        made.append(button)
    return made


def _add_body(win, text):
    ttk.Label(win, text=text, wraplength=text_width(win), justify='left').grid(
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
    meant for something else must not answer it. On a button that has the focus it presses that one
    either way, see apply_theme.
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
