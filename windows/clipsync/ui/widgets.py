"""
ClipSync - the building blocks of the settings page.
"""
import tkinter as tk
from tkinter import ttk

from clipsync.config.checks import check_peer, normalise_peer
from clipsync.ui.problems import problem_text
from clipsync.ui.text import t
from clipsync.ui.theme import PAD, entry_background


class Rows:
    """
    One section's settings, laid out the way the Windows Settings app reads: each row has its name,
    with one line of small print under it, on the left, and its control on the right. Every name then
    starts on one edge and every control ends on the other, whatever the length of the text; an entry
    too long for the right side gets the full width on the line below its name.

    A thin rule separates rows, so a row's small print is plainly its own and not the next row's.
    Text wraps to the room the row has left beside its control, which changes with the window, so
    the wrap width is worked out again whenever the rows are resized.
    """

    def __init__(self, parent, row):
        self.frame = ttk.Frame(parent)
        self.frame.grid(row=row, column=0, sticky='ew')
        self.frame.columnconfigure(0, weight=1)
        self.row = 0
        self.texts = []         # (grid row, labels) for the left side of each row
        self.controls = {}      # grid row: the control beside those labels
        self.spans = []         # labels as wide as the rows
        self.frame.bind('<Configure>', self._wrap)

    def _wrap(self, event):
        for row, labels in self.texts:
            control = self.controls.get(row)
            room = event.width - (control.winfo_reqwidth() + PAD * 4 if control else 0)
            for label in labels:
                label.configure(wraplength=max(room, 1))
        for label in self.spans:
            label.configure(wraplength=max(event.width, 1))

    def next(self, rows=1) -> int:
        self.rule = None
        if self.row:
            self.rule = ttk.Separator(self.frame)
            self.rule.grid(row=self.row, column=0, columnspan=2, sticky='ew')
            self.row += 1
        row = self.row
        self.row += rows
        return row

    def text(self, row, title, help=None, below=False):
        """The left side of a row: its name, and a note line that holds the help text or a problem.
        `below` says the row continues on the next grid line, which then owns the bottom padding."""
        box = ttk.Frame(self.frame)
        box.grid(row=row, column=0, sticky='w', pady=(PAD * 2, PAD if below else PAD * 2))
        name = ttk.Label(box, text=title, justify='left')
        name.pack(anchor='w')
        note = ttk.Label(box, text='', style='Muted.TLabel', justify='left')
        self.texts.append((row, (name, note)))
        if help:
            note.configure(text=help)
            note.pack(anchor='w')
        return name, note

    def control(self, row, widget):
        # In the same cell as the text rather than a column of its own: a shared column would be as
        # wide as the widest control on the page, and every row's text would wrap short of it. The
        # wrap width keeps the text clear of this row's own control instead.
        widget.grid(row=row, column=0, columnspan=2, sticky='e')
        self.controls[row] = widget
        return widget

    def span(self, label):
        self.spans.append(label)
        return label

    def wide(self, row, widget, pady=(0, PAD * 2)):
        widget.grid(row=row, column=0, columnspan=2, sticky='ew', pady=pady)
        return widget


class Field:
    """
    A setting typed into an entry. The note under its name is the problem when there is one and the
    help text otherwise, as on the Android page, so a field never shows two lines of small print.

    Numbers get a short entry at the control edge, right-aligned as numbers are; text gets the full
    width below the name. `placeholder` is greyed text at the end of an empty entry, for the fields
    where empty is itself a value (no limit, forever, no delay). `extras` builds controls that sit at
    the control edge of a full-width field's name row.
    """

    def __init__(self, rows, title, *, help=None, placeholder=None, numeric=False,
                 secret=False, extras=None):
        self.var = tk.StringVar()
        self.help = help
        row = rows.next(1 if numeric else 2)
        self.label, self.note = rows.text(row, title, help, below=not numeric)
        self.entry = ttk.Entry(rows.frame, textvariable=self.var, show='•' if secret else '',
                               width=12 if numeric else 20, justify='right' if numeric else 'left')
        if numeric:
            rows.control(row, self.entry)
        else:
            rows.wide(row + 1, self.entry)
            if extras is not None:
                rows.control(row, extras(rows.frame))
        self.placeholder = None
        if placeholder:
            # Inside the entry, at its end, and only while it is empty. A click on the greyed text
            # lands in the entry rather than on a label that would swallow it.
            self.placeholder = ttk.Label(self.entry, text=placeholder, style='Placeholder.TLabel',
                                         background=entry_background(self.entry))
            self.placeholder.bind('<Button-1>', lambda _e: self.entry.focus_set())
            self.var.trace_add('write', lambda *_: self._placeholder())
        self.show(None)

    def _placeholder(self):
        if self.var.get():
            self.placeholder.place_forget()
        else:
            self.placeholder.place(relx=1.0, rely=0.5, x=-10, anchor='e')

    def show(self, problem) -> bool:
        text = problem or self.help
        self.note.configure(text=text or '', style='Error.TLabel' if problem else 'Muted.TLabel')
        if text:
            self.note.pack(anchor='w')
        else:
            self.note.pack_forget()
        return problem is None

    def get(self) -> str:
        return self.var.get().strip()

    def set(self, value):
        self.var.set('' if value is None else str(value))
        if self.placeholder is not None:
            self._placeholder()


def inputs(widget):
    """Every widget under `widget` that takes input, leaving out the dialogs, which are windows of
    their own."""
    for child in widget.winfo_children():
        if isinstance(child, (ttk.Button, ttk.Checkbutton, ttk.Entry)):
            yield child
        elif not isinstance(child, tk.Toplevel):
            yield from inputs(child)


class _AddressRow:
    """One address, with its own remove button and its own error line, because the list is edited one
    entry at a time and an error belongs to the entry that caused it."""

    def __init__(self, parent, value, on_change, on_remove):
        self.frame = ttk.Frame(parent)
        self.var = tk.StringVar(value=value)
        self.var.trace_add('write', lambda *_: on_change())
        self.entry = ttk.Entry(self.frame, textvariable=self.var)
        self.entry.grid(row=0, column=0, sticky='ew')
        self.button = ttk.Button(self.frame, text=t('peer_remove'), command=lambda: on_remove(self))
        self.button.grid(row=0, column=1, padx=(PAD, 0))
        self.error = ttk.Label(self.frame, text='', style='Error.TLabel', justify='left')
        self.frame.bind('<Configure>', lambda e: self.error.configure(wraplength=max(e.width, 1)))
        self.error.grid(row=1, column=0, columnspan=2, sticky='w')
        self.error.grid_remove()
        self.frame.columnconfigure(0, weight=1)

    def show(self, problem) -> bool:
        self.error.configure(text=problem or '')
        (self.error.grid if problem else self.error.grid_remove)()
        return problem is None

    def get(self) -> str:
        return self.var.get().strip()

    def destroy(self):
        self.frame.destroy()


class AddressList:
    """
    A list of addresses with add, per-row remove and per-row errors: the peer list and the
    own-addresses list, which are the same widget used twice.

    They accept exactly the same things and must not drift into accepting different ones, which is
    why the differences are parameters. `keeps_one` is the one that shapes the widget: the peer list
    always keeps a row, because that row is where "enter an address" has to be said while Direct
    connection is on; the own list may be emptied completely, the same as on Android.
    """

    def __init__(self, parent, *, keeps_one: bool, on_change, button_parent=None):
        self.keeps_one = keeps_one
        self.on_change = on_change
        self.rows = []
        self.box = ttk.Frame(parent)
        self.box.columnconfigure(0, weight=1)
        self.add_button = ttk.Button(button_parent or parent, text=t('peer_add'),
                                     command=lambda: self.add('', True))
        self.enabled = True

    def add(self, value='', focus=False):
        row = _AddressRow(self.box, value, self.on_change, self.remove)
        row.frame.grid(row=len(self.rows), column=0, sticky='ew', pady=(0, PAD))
        self.rows.append(row)
        if focus:
            row.entry.focus_set()
        self._refresh()
        self.on_change()

    def remove(self, row):
        if self.keeps_one and len(self.rows) <= 1:      # the button is disabled, but be certain
            return
        row.destroy()
        self.rows.remove(row)
        self._regrid()
        self._refresh()
        self.on_change()

    def set_values(self, values):
        for row in list(self.rows):
            row.destroy()
        self.rows.clear()
        values = list(values)
        for value in values or ([''] if self.keeps_one else []):
            self.add(value)
        self._refresh()

    def values(self):
        """Blank rows dropped: a blank is either an error the user is looking at or a lone row
        standing in for an empty list, and neither belongs in the file."""
        return [v for v in (row.get() for row in self.rows) if v]

    def set_enabled(self, enabled: bool):
        self.enabled = enabled
        if not enabled:
            # Blank rows go when the list goes out of use, keeping one. Filled ones stay: preserving
            # them is the entire point of having a switch rather than deleting the list.
            for row in list(self.rows):
                if not row.get() and len(self.rows) > 1:
                    row.destroy()
                    self.rows.remove(row)
            self._regrid()
        self._refresh()

    def validate(self, *, own=frozenset(), empty_message=None) -> bool:
        """
        Per row, with a repeat reported on the second one; the first is not wrong, and marking both
        would leave no clue which to change.

        `own` is this device's declared addresses; an entry matching one is refused here rather than
        dialled. `empty_message` is what a blank row says when the list may not be empty.
        """
        if not self.enabled:
            for row in self.rows:
                row.show(None)
            return True
        ok = True
        seen = []
        for row in self.rows:
            value = row.get()
            if not value:
                problem = empty_message
            else:
                problem = problem_text(check_peer(value))
                normal = normalise_peer(value)
                if problem is None and normal in seen:
                    problem = t('peer_duplicate')
                elif problem is None and normal in own:
                    problem = t('peer_is_self')
                if problem is None:
                    seen.append(normal)
            ok &= row.show(problem)
        return ok

    def _regrid(self):
        for i, row in enumerate(self.rows):
            row.frame.grid_configure(row=i)

    def _refresh(self):
        removable = len(self.rows) > 1 or not self.keeps_one
        for row in self.rows:
            row.entry.configure(state='normal' if self.enabled else 'disabled')
            row.button.configure(state='normal' if self.enabled and removable else 'disabled')
        self.add_button.configure(state='normal' if self.enabled else 'disabled')
