"""
ClipSync - Windows settings window.

Everything config.json holds, editable without a text editor, with the same sections and the same
rules as the Android Settings page. This window is why config.json needs no comments in it.

tkinter, so there is nothing to install: it ships with Python on Windows. Built from ttk's themed
widgets in the Sun Valley theme (clipsync.ui.theme), so it looks like the settings of Windows itself
and follows the PC's light or dark mode.

**No rule is written here.** Defaults, parsing and every check_* come from clipsync.config.settings
and clipsync.config.checks, which the service imports too. A settings window that disagreed with the
service about what is valid would be worse than no settings window: it would write files the service
then refuses to start on.

Apply writes the file and restarts the service. There is no hot reload: watching the file would be a
thread running forever for an event that happens twice a year, and a restart is both simpler and
honest about what it does, because the service re-reads everything, so there is no half-applied state
to reason about.
"""
import ctypes
import os
import threading
import tkinter as tk
from tkinter import ttk

from clipsync.config.paths import PROGRAM_DIR
from clipsync.config.settings import stored_port, write_config
from clipsync.ui.apply import move_firewall, restart_service, ruled_port
from clipsync.ui.dialogs import notice
from clipsync.ui.form import SettingsForm
from clipsync.ui.pairing import Pairing
from clipsync.ui.text import t
from clipsync.ui.theme import PAD, apply_theme, ems, work_area
from clipsync.ui.widgets import inputs


# The page width, in multiples of the body type size.
_PAGE_EMS = 40


class SettingsWindow:
    """The scrolling page, the bar below it, and what Apply does.

    Not a Frame subclass: every widget below is a child of the toplevel, and an unmapped frame in
    the middle would only be one more thing for a dialog to take as its parent."""

    def __init__(self, master, style=None):
        self.root = master
        self.style = style or ttk.Style(master)
        master.title(t('win_title'))

        # The bar is packed first, before the scrollable body, so that a window shorter than the
        # form squeezes the form and not the bar. The packer hands out space in declaration order,
        # and the expanding child is the one that should absorb the loss.
        # The page is as wide as a number of lines of body text, not a share of the screen, so the
        # gap between a setting's name and its control stays one glance wide whatever the display.
        # A wider window leaves the page at that width, against the left edge.
        self.page_width = ems(master, _PAGE_EMS)
        bar = ttk.Frame(master)
        bar.pack(fill='x', side='bottom')
        ttk.Separator(master).pack(fill='x', side='bottom')
        inner = ttk.Frame(bar)
        inner.pack(fill='x')

        outer = ttk.Frame(master)
        outer.pack(fill='both', expand=True)

        # A canvas, because the form is taller than a small laptop screen and tkinter has no
        # scrolling container of its own. Its background is the theme's, so no border of tk's own
        # grey shows around the themed body inside it.
        canvas = tk.Canvas(outer, highlightthickness=0,
                           background=self.style.lookup('.', 'background'))
        scroll = ttk.Scrollbar(outer, orient='vertical', command=canvas.yview)
        body = ttk.Frame(canvas, padding=(PAD * 2, PAD, PAD * 2, PAD * 2))
        body.bind('<Configure>', lambda e: canvas.configure(scrollregion=canvas.bbox('all')))
        window = canvas.create_window((0, 0), window=body, anchor='nw')
        canvas.bind('<Configure>',
                    lambda e: canvas.itemconfigure(window, width=min(e.width, self.page_width)))

        def fit_bar(e):
            # The bar's Apply ends where the page's controls end, past neither the page nor the scrollbar.
            self.bar_width = min(e.width - scroll.winfo_width(), self.page_width)
            inner.pack_configure(padx=(0, e.width - self.bar_width))
            self._wrap_status()

        self.bar_width = self.page_width
        bar.bind('<Configure>', fit_bar)
        self.scroll = scroll
        canvas.configure(yscrollcommand=scroll.set)
        canvas.pack(side='left', fill='both', expand=True)
        scroll.pack(side='right', fill='y')

        def over_page(e):
            # bind_all is for the whole program, and the page is not to move under an open dialog. Tk sends
            # the wheel to the window under the pointer even while a dialog holds the grab, so the grab is
            # asked about as well, through Tk itself: tkinter's grab_current fails on the list of a
            # Combobox, which it has no widget for. The scrollbar scrolls the page by itself.
            return (isinstance(e.widget, tk.Misc) and e.widget.winfo_toplevel() is master
                    and e.widget is not scroll and not master.tk.call('grab', 'current', master))

        def wheel(e):
            # 120 for each notch, and more in one event when the wheel turns fast.
            if over_page(e):
                canvas.yview_scroll(-round(e.delta / 120), 'units')

        def touchpad(e):
            # Tk tells a touchpad from a wheel by a distance that is not a whole notch, and gives it in
            # pixels, both directions packed into one number.
            if over_page(e):
                _, down = master.tk.call('tk::PreciseScrollDeltas', e.delta)
                moved = master.tk.call('tk::ScaleNum', -int(down))
                canvas.yview_moveto((canvas.canvasy(0) + float(moved)) / body.winfo_height())

        canvas.bind_all('<MouseWheel>', wheel)
        canvas.bind_all('<TouchpadScroll>', touchpad)

        def follow(e):
            # The control Tab has moved to can be outside of what the canvas shows. As much again is kept
            # clear around it, for the label above it or the message below. A click needs none of this,
            # and moving the page under it would make it miss.
            if not str(e.widget).startswith(f'{body}.'):
                return
            height = e.widget.winfo_height()
            top = e.widget.winfo_rooty() - body.winfo_rooty() - height
            bottom = top + 3 * height
            shown = canvas.canvasy(0)
            if top < shown:
                canvas.yview_moveto(top / body.winfo_height())
            elif bottom > shown + canvas.winfo_height():
                canvas.yview_moveto((bottom - canvas.winfo_height()) / body.winfo_height())

        canvas.bind_all('<<TraverseIn>>', follow)

        # The bar shows the outcome of the last action until something changes, and from then on
        # what Android's bar shows: that there are unapplied changes, with Revert and Apply beside
        # it. Its widgets exist before the form, because the lists fire on_change as soon as they
        # have a row, and that reaches _form_changed.
        self.status = ttk.Label(inner, text='', justify='left')
        self.unapplied = ttk.Frame(inner)
        ttk.Label(self.unapplied, text=t('settings_unapplied')).pack(side='left')
        # Made from left to right, which is the order Tab takes, and packed from the right.
        revert = ttk.Button(self.unapplied, text=t('action_revert'), command=self.load)
        self.apply_button = ttk.Button(self.unapplied, text=t('action_apply'), style='Accent.TButton',
                                       command=self.apply)
        self.apply_button.pack(side='right')
        revert.pack(side='right', padx=(0, PAD))
        self.status.pack(side='left', fill='x', padx=PAD * 2, pady=PAD * 2)
        # Shown at the end of the bar, where Apply was, while the window waits; see busy.
        self.progress = ttk.Progressbar(inner, mode='indeterminate')

        self.form = SettingsForm(master, body, on_change=self._form_changed,
                                 on_join=lambda: self.pairing.join(), on_share=lambda: self.pairing.share())
        self.pairing = Pairing(self)
        self.load()

    def load(self):
        fresh = self.form.load()
        self._show_status(t('no_config_yet') if fresh else '')

    def _form_changed(self, valid: bool):
        self.apply_button.configure(state='normal' if valid else 'disabled')
        self._show_unapplied(self.form.edited)

    def _show_unapplied(self, dirty: bool):
        # winfo_manager rather than winfo_ismapped, which lags behind until the event loop has run.
        shown = bool(self.unapplied.winfo_manager())
        if dirty and not shown:
            self.status.pack_forget()
            self.unapplied.pack(side='left', fill='x', expand=True, padx=PAD * 2, pady=PAD * 2)
        elif not dirty and shown:
            self.unapplied.pack_forget()
            self.status.pack(side='left', fill='x', padx=PAD * 2, pady=PAD * 2)

    def _wrap_status(self):
        """Keep the message within the bar, and clear of the progress bar while that is shown. The reason a
        message gives is at its end, after a path as long as the user's folders."""
        room = self.bar_width - PAD * 4
        if self.progress.winfo_manager():
            room -= self.progress.winfo_reqwidth() + PAD * 4
        self.status.configure(wraplength=max(1, room))

    def _show_status(self, text):
        self.status.configure(text=text)

    # ------------------------------------------------------------------ actions
    def apply(self):
        # The button keeps the focus as it is put away after a save, and a key pressed once more would
        # restart the service for nothing.
        if not self.form.edited or not self.form.revalidate():
            return
        values = self.form.collect()
        values.update(self.form.key_patch(values.pop('psk')))
        self._save(values)

    def _save(self, values: dict, done_text=None, key=True) -> bool:
        """
        Write `values` over the file, move the firewall rules if the port changed, restart the
        service, and report it in the bar. `done_text` replaces the usual "saved and applied", and
        without `key` a key typed on the form stays there, unapplied. False when nothing was written.
        """
        # Read before the write, because after it there is nothing left to compare against: the
        # firewall rules name the OLD port and that name is the only handle on them. A file that cannot be
        # read does not say it, while the record of the installation does.
        old_port = stored_port() or ruled_port()
        try:
            # write_config merges its argument over the file rather than replacing it, so the key
            # rotation state this form cannot show is preserved by the function itself.
            acl = write_config(values)
        except (OSError, ValueError) as e:
            # A config.json that is not valid JSON is no error here: write_config sets it aside.
            notice(self.root, t('win_title'), t('snack_save_failed', e))
            return False
        self.form.note_saved(values, key)

        new_port = stored_port()
        port_moved = old_port is not None and new_port is not None and new_port != old_port

        def put_in_use():
            problem = move_firewall(old_port, new_port) if port_moved else ''
            try:
                return problem, restart_service(), None
            except Exception as e:                  # noqa: BLE001 - the save already succeeded
                return problem, False, e

        problem, had_task, failure = self.busy(done_text or '', put_in_use)
        if problem:
            notice(self.root, t('firewall_title'), t('firewall_body', old_port, new_port, problem))
        if failure is not None:
            notice(self.root, t('restart_failed_title'), t('restart_failed_body', failure))
            self._show_status(t('restart_failed_title'))
            return True
        text = done_text or t('snack_applied' if had_task else 'applied_no_task')
        # The ACL is reported in the bar and not in a dialog: it is worth a line, and not worth an OK
        # button in front of a save that worked.
        self._show_status(text + ('' if not acl else '\n' + t('acl_failed', acl)))
        return True

    def adopt_key(self, patch: dict, done_text) -> bool:
        """
        Save a key that pairing brought in or made, with discovery on and, when the key is new, a
        fresh rotation clock, and show it on the form as saved. Only the fields pairing owns are
        written: any other edit on the form stays unapplied, for the user to apply or revert.

        The key is NOT revealed: nobody needs to read it, and a key on screen is a shoulder and a
        screen recording away from being given away.
        """
        psk = patch.pop('psk')
        return self._save({**patch, 'discovery': True, **self.form.key_patch(psk)}, done_text)

    def turn_on_discovery(self) -> bool:
        """
        Turn local network discovery on for pairing, in the file and the service. A device that gets
        the key gets no address with it, so with discovery off the two would never connect. Every other
        edit on the form stays unapplied.
        """
        return self._save({'discovery': True}, key=False)

    def busy(self, note, work):
        """
        Run `work` off tk's thread while the bar shows `note` beside a moving progress bar, then
        return what it returned or raise what it raised.

        The event loop keeps turning meanwhile, so the window redraws and can be moved, and everything
        on it that takes input is disabled, because the caller goes on with the form as it is. Closing
        the window hides it at once and ends the program when `work` is done: a restart cut short
        would leave the service stopped.
        """
        outcome = {}

        def run():
            try:
                outcome['value'] = work()
            except BaseException as e:              # noqa: BLE001 - raised again on tk's thread
                outcome['error'] = e

        thread = threading.Thread(target=run, name='clipsync-busy', daemon=True)
        done = tk.BooleanVar(self.root, value=False)
        closing = []

        def close():
            closing.append(True)
            self.root.withdraw()

        def poll():
            if thread.is_alive():
                self.root.after(50, poll)
            else:
                done.set(True)

        status_was = self.status.cget('text')
        self._show_status(note)
        self._show_unapplied(False)
        # ttk's state() answers with the change that undoes it, and with nothing for a widget that
        # was disabled already.
        disabled = [(widget, widget.state(['disabled'])) for widget in inputs(self.root)]
        # Ahead of the note, because the packer gives a long one all the room there is left.
        self.progress.pack(side='right', padx=PAD * 2, before=self.status)
        self._wrap_status()
        self.progress.start()
        self.root.config(cursor='watch')
        self.root.protocol('WM_DELETE_WINDOW', close)
        thread.start()
        # Never called directly: wait_variable waits for a change, and would miss one made before it.
        self.root.after(50, poll)
        self.root.wait_variable(done)
        if closing:
            raise SystemExit
        self.root.protocol('WM_DELETE_WINDOW', self.root.destroy)
        self.root.config(cursor='')
        self.progress.stop()
        self.progress.pack_forget()
        self._wrap_status()
        for widget, undo in disabled:
            widget.state(undo)
        self._show_status(status_was)
        self._show_unapplied(self.form.edited)
        if 'error' in outcome:
            raise outcome['error']
        return outcome['value']


def _place(root, page_width, scrollbar):
    """
    Size the window to fit the page beside its scrollbar, and centre it in the work area of the
    monitor the pointer is on, which is the screen the user just double-clicked on. Left to itself,
    Windows puts a new window wherever its cascade happens to be.
    """
    scale = root.winfo_fpixels('1i') / 96
    area = work_area()
    width, height = area.right - area.left, area.bottom - area.top
    # Tall enough for most of the form, and never taller than the screen once the title bar and
    # the taskbar are accounted for.
    root.update_idletasks()
    w = min(page_width + scrollbar, width)
    h = min(int(760 * scale), int(height * 0.9))
    root.minsize(min(int(page_width * 0.7) + scrollbar, w), min(int(420 * scale), h))
    root.geometry('%dx%d+%d+%d' % (w, h, area.left + (width - w) // 2, area.top + (height - h) // 2))


def open_settings():
    # DPI-aware, so text is drawn at the display's resolution rather than stretched from 96 DPI and
    # blurred; Tk then reports the real pixels per inch, which the scaling and _place both use.
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(1)              # PROCESS_SYSTEM_DPI_AWARE
    except (AttributeError, OSError):
        pass
    root = tk.Tk()
    # Hidden until placed, so it never flashes up at the default position first.
    root.withdraw()
    try:
        root.tk.call('tk', 'scaling', root.winfo_fpixels('1i') / 72.0)
    except tk.TclError:
        pass
    # default= puts the icon on every window created after this one too, so each dialog and the
    # pairing window carry it. Beside the package from source, and in app/ when packaged, where
    # build.py copies it.
    try:
        root.iconbitmap(default=os.path.join(PROGRAM_DIR, 'clipsync.ico'))
    except tk.TclError:
        pass
    style = apply_theme(root)
    window = SettingsWindow(root, style)
    _place(root, window.page_width, window.scroll.winfo_reqwidth())
    root.deiconify()
    root.mainloop()
