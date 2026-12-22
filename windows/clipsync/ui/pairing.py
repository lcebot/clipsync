"""
ClipSync - pairing from the settings window.
"""
import os
import re
import threading
import time
import tkinter as tk
from tkinter import ttk

from clipsync.config.checks import check_port, check_psk
from clipsync.config.settings import DEFAULTS, key_text, stored_discovery, stored_key, stored_port
from clipsync.ui.dialogs import add_buttons, confirm, notice, open_dialog, show_modal, text_width
from clipsync.ui.problems import failure_text, problem_text
from clipsync.ui.text import t
from clipsync.ui.theme import PAD, flat_tree_style


def _post(win, fn) -> bool:
    """Run `fn` on tk's thread, from another one. False when the settings window itself has gone."""
    try:
        win.after(0, fn)
        return True
    except (tk.TclError, RuntimeError):
        return False


class _JoinDialog:
    """
    Which device, when more than one offers, and the code it shows, in one window as on Android.
    One of another version is listed with the reason under it, and cannot be picked; with no other to
    pick, the list is all there is.  "Look again" is always there, because the device that is wanted may
    have been offered too late to be among those found.  `check(addresses, salt, code)` tries the code
    and returns what the device answers, or raises.

    The window stays while the code is checked, and after a failure, because the other device goes
    on waiting: one wrong digit is then put right here, without looking for the devices again.
    Cancelling during a check leaves it to end by itself, and nobody takes its answer.

    The count of digits has to be exact before anything is sent: the code is the whole
    authentication, and a field that accepted one digit short would spend one of the provider's
    five attempts on a typo this can catch. The other device shows the code grouped, as
    "123 456 789", so every space is taken back out before counting; nothing downstream ever sees
    the grouping, because a key derived from the spaced string would fail as a wrong code.
    """

    def __init__(self, root, found, digits, check):
        self.root, self.found, self.digits, self.check = root, found, digits, check
        self.result = None              # (name, answer), once an answer holds a usable key
        self.again = False              # whether the user asked for another search
        self.checking = False
        # The rows of `found` that can be picked, by their id in the list, and the one that is.
        self.usable = [str(i) for i, f in enumerate(found) if not f.other_version]
        self.picked = self.usable[0] if self.usable else None

        self.win = win = open_dialog(root, t('pair_join_title'))
        listed = len(found) > 1 or not self.usable
        self.box = self._device_list() if listed else None
        row = 2 if listed else 0
        self.prompt = ttk.Label(win, wraplength=text_width(win))
        self.prompt.grid(row=row, column=0, sticky='w', padx=PAD * 2, pady=(PAD * 2, 0))
        self.code = tk.StringVar()
        self.entry = ttk.Entry(win, textvariable=self.code, font=('Consolas', 16), width=digits + 6)
        self.entry.grid(row=row + 1, column=0, sticky='w', padx=PAD * 2, pady=(PAD, 0))
        self.hint = ttk.Label(win, text=t('pair_code_hint'), style='Muted.TLabel', wraplength=text_width(win))
        self.hint.grid(row=row + 2, column=0, sticky='w', padx=PAD * 2)
        self.search, _, self.connect = add_buttons(
            win, row + 3, (t('pair_search_again'), self._look_again), (t('pair_cancel'), win.destroy),
            (t('pair_connect'), self._ok))
        win.bind('<Escape>', lambda _e: win.destroy())
        if self.usable:
            self._ask_for_code()
            win.bind('<Return>', lambda _e: self._ok())
        else:
            for widget in (self.prompt, self.entry, self.hint):
                widget.grid_remove()
            self.connect.state(['disabled'])

    def show(self):
        """:return: (name, answer), the answer holding a usable key, or None if cancelled or `again`"""
        show_modal(self.win, self.root, self.entry if self.usable else self.box)
        return self.result

    def _look_again(self):
        self.again = True
        self.win.destroy()

    def _device_list(self):
        win, found = self.win, self.found
        ttk.Label(win, text=t('pair_pick')).grid(row=0, column=0, sticky='w', padx=PAD * 2, pady=(PAD * 2, 0))
        # ttk has no listbox; a Treeview showing only its tree column is one, drawn in the
        # theme's own selection colour.
        box = ttk.Treeview(win, columns=(), show='tree', height=min(6, 2 * len(found) - len(self.usable)),
                           selectmode='browse', style=flat_tree_style(win))
        box.column('#0', width=text_width(win), stretch=True)
        box.tag_configure('off', foreground=ttk.Style(win).lookup('Muted.TLabel', 'foreground'))
        for i, f in enumerate(found):
            box.insert('', 'end', iid=str(i), text=f.name, open=True, tags=('off',) if f.other_version else ())
            if f.other_version:
                box.insert(str(i), 'end', text=t('pair_other_version'), tags=('off',))
        box.selection_set(self.usable[:1])
        box.grid(row=1, column=0, sticky='ew', padx=PAD * 2, pady=(PAD, 0))
        box.bind('<<TreeviewSelect>>', self._pick)
        return box

    def _pick(self, _event):
        now = self.box.selection()
        if now and now[0] in self.usable:
            if now[0] != self.picked:
                # A code typed for one device, and what that device said to it, mean nothing to another.
                self.code.set('')
                self.hint.configure(text=t('pair_code_hint'), style='Muted.TLabel')
            self.picked = now[0]
        elif now:
            self.box.selection_set((self.picked,) if self.picked else ())
        if self.usable:
            self._ask_for_code()

    def _chosen(self):
        return self.found[int(self.picked)]

    def _ask_for_code(self):
        self.prompt.configure(text=t('pair_enter_code', self._chosen().name))

    def _set_checking(self, on):
        self.checking = on
        for widget in (self.entry, self.search, self.connect):
            widget.state(['disabled' if on else '!disabled'])
        if self.box is not None:
            self.box.configure(selectmode='none' if on else 'browse')

    def _ok(self):
        if self.checking:
            return                      # Enter, which does not ask whether the button is disabled
        # All whitespace, not just U+0020: a code pasted from a chat message can carry a newline
        # or a non-breaking space.
        code = re.sub(r'\s+', '', self.code.get())
        # An input method in its full-width mode types ４ for 4, which a person cannot tell apart.
        code = ''.join(str(int(c)) if c.isdecimal() else c for c in code)
        if not re.fullmatch(r'[0-9]{%d}' % self.digits, code):
            self.hint.configure(text=t('pair_code_length'), style='Error.TLabel')
            return
        name, addrs, salt, _ = self._chosen()
        self._set_checking(True)
        self.hint.configure(text=t('pair_checking'), style='Muted.TLabel')

        def run():
            answer = error = None
            try:
                answer = self.check(addrs, salt, code)
            except Exception as e:              # noqa: BLE001 - every failure is the user's to read
                error = e
            _post(self.win, lambda: self._ended(name, answer, error))

        threading.Thread(target=run, name='clipsync-pair-join', daemon=True).start()

    def _ended(self, name, answer, error):
        if not self.win.winfo_exists():
            return                      # cancelled in the meantime
        bad = None if error else check_psk(answer.get('psk', ''))
        if error:
            self._failed(failure_text(error))
        elif bad is not None:
            self._failed(problem_text(bad))
        else:
            self.result = name, answer
            self.win.destroy()

    def _failed(self, text):
        self._set_checking(False)
        self.hint.configure(text=text, style='Error.TLabel')
        self.entry.focus_set()
        self.entry.selection_range(0, 'end')


# The phases of an _OfferDialog, each after the one before: no code yet, a code to enter, the end of the
# pairing window with its outcome still on show, and the dialog gone.
_OPENING, _OPEN, _OVER, _GONE = range(4)


class _OfferDialog:
    """
    The code another device enters to get this PC's key, and who has got it so far.

    `pairing` is clipsync.network.pairing, whose Provider reports on a thread of its own. tk has exactly
    one and does not forgive being touched from another, so every report is posted there, and checked
    against `phase` when its turn comes: the dialog may have been closed in between.
    """

    def __init__(self, root, pairing, base_port, note=None):
        self.root, self.pairing, self.base_port = root, pairing, base_port
        self.phase = _OPENING
        self.provider = None
        self.timer = None               # the countdown's next step
        self.served = []                # the names of the devices that got the key

        self.win = win = open_dialog(root, t('pair_offer_title'))
        ttk.Label(win, wraplength=text_width(win), justify='left', text=t('pair_offer_hint')).grid(
            row=0, column=0, sticky='w', padx=PAD * 2, pady=(PAD * 2, 0))
        # Big, monospaced and grouped three-and-three: it is read across a room and typed on a phone
        # in the other hand. Greyed placeholder digits until the real code exists, the same length
        # in the same font so the window does not resize, and the same digits the Android sheet
        # shows in that state.
        self.code = ttk.Label(win, text=t('pair_code_placeholder'), font=('Consolas', 28),
                              style='Placeholder.TLabel')
        self.code.grid(row=1, column=0, padx=PAD * 2, pady=(PAD * 2, 0))
        self.status = ttk.Label(win, text=t('pair_opening'), style='Muted.TLabel',
                                wraplength=text_width(win), justify='center')
        self.status.grid(row=2, column=0, padx=PAD * 2, pady=(0, PAD))
        # One line per device, kept while the window stays open for the next one.
        self.given = ttk.Label(win, text='', style='Success.TLabel', wraplength=text_width(win), justify='left')
        self.given.grid(row=3, column=0, sticky='w', padx=PAD * 2)
        if note:
            ttk.Label(win, text=note, style='Muted.TLabel', wraplength=text_width(win), justify='left').grid(
                row=4, column=0, sticky='w', padx=PAD * 2, pady=(PAD, 0))
        add_buttons(win, 5, (t('pair_close'), self.close))
        win.bind('<Escape>', lambda _e: self.close())
        win.protocol('WM_DELETE_WINDOW', self.close)

    def show(self):
        threading.Thread(target=self._open, name='clipsync-pair-open', daemon=True).start()
        show_modal(self.win, self.root, self.win)

    def close(self):
        self.phase = _GONE
        self._stop_countdown()
        self.win.destroy()
        if self.provider is not None:
            self.provider.close()

    # -- on the provider's threads --
    def _open(self):
        # Off tk's thread: the port search and the mDNS name probe take a moment, which would hold the
        # dialog frozen on its "opening" line.
        try:
            p = self.pairing.Provider(stored_key, self.base_port, self._ask, self._paired, self._closed)
        except Exception as e:                  # noqa: BLE001 - the message is the user's to read
            _post(self.win, lambda err=e: self._finish(t('pair_cannot_open', err)))
            return
        if not _post(self.win, lambda: self._opened(p)):
            p.close()

    def _paired(self, name, _kind):
        _post(self.win, lambda: self._gave(name))

    # Failed attempts are not shown one by one, as the pairing rules in clipsync/network/channel.py
    # say, so no on_attempt is passed; this says when wrong codes ended the window.
    def _closed(self, burned):
        _post(self.win, lambda: self._finish(
            t('pair_burned') if burned else t('pair_offer_over') if self.served else t('pair_expired')))

    def _ask(self, name, kind):
        """May this device have the key? The question needs tk's thread, so it is posted there and this
        waits for the answer, which is a refusal if nobody gives one in time."""
        answer = {'ok': False}
        done = threading.Event()

        def prompt():
            try:
                if self.phase != _GONE:
                    answer['ok'] = confirm(self.win, t('pair_ask_give_title', name),
                                           t('pair_ask_detail', name, kind),
                                           t('pair_ask_yes'), t('pair_ask_refuse'),
                                           timeout=self.pairing.ASK_TIMEOUT)
            finally:
                done.set()
                if self.phase != _GONE:
                    self.win.grab_set()     # the question took it, and gives it back to nobody

        if not _post(self.win, prompt):
            return False                    # the window has been closed: there is nobody to approve
        return done.wait(self.pairing.ASK_TIMEOUT + 1) and answer['ok']

    # -- on tk's thread --
    def _opened(self, provider):
        # A dialog closed while the window was opening leaves nobody to show the code to.
        if self.phase != _OPENING:
            provider.close()
            return
        self.phase, self.provider = _OPEN, provider
        # format_code and not provider.code: the spaces are for this label only, and the key of each
        # caller's channel is derived from the bare digits.
        self.code.config(text=self.pairing.format_code(provider.code), style='TLabel')
        self._tick()

    def _tick(self):
        left = max(0.0, self.provider.closes_at - time.monotonic())
        # Rounded UP and scheduled to the boundary: a truncating countdown skips a second on its
        # first tick, and a flat one-second interval drifts against the real deadline.
        secs = int(left) + (1 if left % 1 else 0)
        self.status.config(text=t('pair_waiting_for', secs))
        self.timer = self.win.after(int((left - (secs - 1)) * 1000), self._tick) if secs > 0 else None

    def _stop_countdown(self):
        if self.timer is not None:
            self.win.after_cancel(self.timer)
            self.timer = None

    def _gave(self, name):
        if self.phase == _GONE:
            return
        self.served.append(name)
        self.given.config(text='\n'.join(t('pair_offer_gave', d) for d in self.served))

    def _finish(self, message):
        """The pairing window is over, or never opened."""
        if self.phase == _GONE:
            return
        self.phase = _OVER
        self._stop_countdown()
        self.status.config(text=message)
        self.code.config(text='')


class Pairing:
    """
    Both ends of pairing as the window shows them: taking the key from another device, and offering
    this PC's. `window` is the SettingsWindow, which waits, saves and reports for it.
    """

    def __init__(self, window):
        self.window, self.root, self.form = window, window.root, window.form

    def join(self):
        """
        Take the key from a device that offers it, and put it to use at once, as Android does.

        Three things here take seconds. For the four-second browse the bar says what the window is
        waiting for (see SettingsWindow.busy); the key derivation, and the wait while somebody at the
        other device decides whether to send the key, which can take ASK_TIMEOUT, are the dialog's.
        """
        if check_psk(self.form.psk.get()) is None and not confirm(
                self.root, t('replace_pc_key_title'), t('replace_pc_key_body'),
                t('psk_replace_ok'), t('pair_cancel')):
            return
        try:
            from clipsync.network import pairing
        except (ImportError, OSError) as e:         # pragma: no cover - a broken install
            notice(self.root, t('pair_join_title'), t('pair_cannot_open', e))
            return

        while True:
            try:
                found = self.window.busy(t('pair_searching'), pairing.find)
            except Exception as e:              # noqa: BLE001 - the message is the user's to read
                notice(self.root, t('pair_join_title'), t('pair_cannot_open', e))
                return
            if found:
                dialog = _JoinDialog(self.root, found, pairing.CODE_DIGITS, pairing.join)
                joined = dialog.show()
                if joined is not None:
                    break
                if not dialog.again:
                    return
            elif not confirm(self.root, t('pair_join_title'), t('pair_none_found'), t('pair_search_again'),
                             t('pair_cancel')):
                return

        name, answer = joined
        # Saved straight away, like Android.
        patch = {'psk': answer['psk'].strip().lower()}
        # The port comes with the key, and is taken only if it is one: a provider that sends nonsense
        # must not be able to point this PC at a port nothing is listening on.
        shared = str(answer.get('port', '')).strip()
        if shared and check_port(shared) is None:
            patch['port'] = int(shared)
        self.window.adopt_key(patch, t('pair_join_done', answer.get('name', name)))

    def share(self):
        """
        Offer this PC's saved key and port to devices that do not have them, as Android's "Pair new
        devices" does. They are the ones the service and every paired device run on, so an edit in
        either field that has not been applied is not what goes out. With no key anywhere yet,
        one is made and saved first.

        Each device that enters the right code is shown by name, and the key is sent only after the
        person here agrees; an unanswered question is a refusal, so a caller cannot hold the key
        hostage while nobody is at the PC.
        """
        if key_text(self.form.psk.get()) == self.form.loaded_psk:
            # An untouched field follows a key the service rotated to since the form loaded, so it
            # shows the key that is about to be offered.
            self.form.reload_key()
            self.form.revalidate()
        psk = stored_key()
        if not psk:
            if key_text(self.form.psk.get()):
                # A key typed here is offered once it is applied, and so running.
                notice(self.root, t('pair_offer_title'), t('pair_no_key'))
                return
            # The first device, as Android's "Create a new key": make a key, save it and restart the
            # service on it, then offer it like any other device would.
            psk = os.urandom(32).hex()
            if not self.window.adopt_key({'psk': psk}, None):
                return
        try:
            from clipsync.network import pairing
        except (ImportError, OSError) as e:         # pragma: no cover - a broken install
            notice(self.root, t('pair_offer_title'), t('pair_cannot_open', e))
            return
        note = None
        if not stored_discovery():
            # Said in the dialog, because the bar shows the unapplied changes when there are any.
            note = t('pair_turned_discovery_on')
            if not self.window.turn_on_discovery():
                return

        # The saved port, like the saved key: the service listens on it, and the pairing range the
        # firewall opens follows it, both in install.ps1 and on every Apply that moves the port. A
        # port typed here and not applied is one nothing serves and the firewall has not opened.
        saved = stored_port()
        base = saved if saved is not None and check_port(str(saved)) is None else DEFAULTS['port']
        _OfferDialog(self.root, pairing, base, note).show()
