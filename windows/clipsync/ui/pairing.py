"""
ClipSync - pairing from the settings window.
"""
import os
import re
import socket
import threading
import time
import tkinter as tk
from tkinter import ttk

from clipsync.config.checks import check_port, check_psk
from clipsync.config.settings import DEFAULTS, key_text, stored_key, stored_port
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
            except RuntimeError as e:
                notice(self.root, t('pair_join_title'), t('pair_cannot_open', e))
                return
            if found:
                break
            if not confirm(self.root, t('pair_join_title'), t('pair_none_found'), t('pair_search_again'),
                           t('pair_cancel')):
                return

        own_name = socket.gethostname().split('.')[0]
        joined = self._join_dialog(found, pairing.CODE_DIGITS,
                                   lambda addrs, salt, code: pairing.join(addrs, salt, code, own_name))
        if joined is None:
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

    def _join_dialog(self, found, digits, check):
        """
        Which device, when more than one offers, and the code it shows, in one window as on Android.
        One of another version is listed with the reason under it, and cannot be picked; with no other to
        pick, the list is all there is.  `check(addresses, salt, code)` tries the code and returns what the
        device answers, or raises.
        Returns (name, answer), the answer holding a usable key, or None if cancelled.

        The window stays while the code is checked, and after a failure, because the other device goes
        on waiting: one wrong digit is then put right here, without looking for the devices again.
        Cancelling during a check leaves it to end by itself, and nobody takes its answer.

        The count of digits has to be exact before anything is sent: the code is the whole
        authentication, and a field that accepted one digit short would spend one of the provider's
        five attempts on a typo this can catch. The other device shows the code grouped, as
        "123 456 789", so every space is taken back out before counting; nothing downstream ever sees
        the grouping, because a key derived from the spaced string would fail as a wrong code.
        """
        win = open_dialog(self.root, t('pair_join_title'))
        out = {'value': None, 'checking': False}
        row = 0
        box = None
        usable = [str(i) for i, f in enumerate(found) if not f.other_version]
        if len(found) > 1 or not usable:
            ttk.Label(win, text=t('pair_pick')).grid(row=row, column=0, sticky='w', padx=PAD * 2,
                                                     pady=(PAD * 2, 0))
            # ttk has no listbox; a Treeview showing only its tree column is one, drawn in the
            # theme's own selection colour.
            box = ttk.Treeview(win, columns=(), show='tree', height=min(6, 2 * len(found) - len(usable)),
                               selectmode='browse', style=flat_tree_style(win))
            box.column('#0', width=text_width(win), stretch=True)
            box.tag_configure('off', foreground=ttk.Style(win).lookup('Muted.TLabel', 'foreground'))
            for i, f in enumerate(found):
                box.insert('', 'end', iid=str(i), text=f.name, open=True, tags=('off',) if f.other_version else ())
                if f.other_version:
                    box.insert(str(i), 'end', text=t('pair_other_version'), tags=('off',))
            box.selection_set(usable[:1])
            box.grid(row=row + 1, column=0, sticky='ew', padx=PAD * 2, pady=(PAD, 0))
            row += 2
        prompt = ttk.Label(win, wraplength=text_width(win))
        prompt.grid(row=row, column=0, sticky='w', padx=PAD * 2, pady=(PAD * 2, 0))
        var = tk.StringVar()
        entry = ttk.Entry(win, textvariable=var, font=('Consolas', 16), width=digits + 6)
        entry.grid(row=row + 1, column=0, sticky='w', padx=PAD * 2, pady=(PAD, 0))
        hint = ttk.Label(win, text=t('pair_code_hint'), style='Muted.TLabel', wraplength=text_width(win))
        hint.grid(row=row + 2, column=0, sticky='w', padx=PAD * 2)

        picked = usable[0] if usable else None

        def chosen():
            return found[int(picked)]

        def update_prompt(*_):
            nonlocal picked
            if box is not None:
                now = box.selection()
                if now and now[0] in usable:
                    picked = now[0]
                elif now:
                    box.selection_set((picked,) if picked else ())
            if picked is not None:
                prompt.configure(text=t('pair_enter_code', chosen().name))

        if box is not None:
            box.bind('<<TreeviewSelect>>', update_prompt)
        update_prompt()

        def set_checking(on):
            out['checking'] = on
            for widget in (entry, connect):
                widget.state(['disabled' if on else '!disabled'])
            if box is not None:
                box.configure(selectmode='none' if on else 'browse')

        def failed(text):
            set_checking(False)
            hint.configure(text=text, style='Error.TLabel')
            entry.focus_set()
            entry.selection_range(0, 'end')

        def ended(name, answer, error):
            if not win.winfo_exists():
                return                      # cancelled in the meantime
            bad = None if error else check_psk(answer.get('psk', ''))
            if error:
                failed(failure_text(error))
            elif bad is not None:
                failed(problem_text(bad))
            else:
                out['value'] = name, answer
                win.destroy()

        def ok():
            if out['checking']:
                return                      # Enter, which does not ask whether the button is disabled
            # All whitespace, not just U+0020: a code pasted from a chat message can carry a newline
            # or a non-breaking space.
            code = re.sub(r'\s+', '', var.get())
            if not re.fullmatch(r'\d{%d}' % digits, code):
                hint.configure(text=t('pair_code_length'), style='Error.TLabel')
                return
            name, addrs, salt, _ = chosen()
            set_checking(True)
            hint.configure(text=t('pair_checking'), style='Muted.TLabel')

            def run():
                answer = error = None
                try:
                    answer = check(addrs, salt, code)
                except Exception as e:              # noqa: BLE001 - every failure is the user's to read
                    error = e
                _post(win, lambda: ended(name, answer, error))

            threading.Thread(target=run, name='clipsync-pair-join', daemon=True).start()

        connect = add_buttons(win, row + 3, (t('pair_cancel'), win.destroy), (t('pair_connect'), ok))
        win.bind('<Escape>', lambda _e: win.destroy())
        if usable:
            win.bind('<Return>', lambda _e: ok())
        else:
            for widget in (prompt, entry, hint):
                widget.grid_remove()
            connect.state(['disabled'])
        show_modal(win, self.root, entry if usable else box)
        return out['value']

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

        win = open_dialog(self.root, t('pair_offer_title'))
        state = {'provider': None, 'tick': None, 'over': False, 'dismissed': False, 'given': []}
        ttk.Label(win, wraplength=text_width(win), justify='left', text=t('pair_offer_hint')).grid(
            row=0, column=0, sticky='w', padx=PAD * 2, pady=(PAD * 2, 0))
        # Big, monospaced and grouped three-and-three: it is read across a room and typed on a phone
        # in the other hand. Greyed placeholder digits until the real code exists, the same length
        # in the same font so the window does not resize, and the same digits the Android sheet
        # shows in that state.
        code_label = ttk.Label(win, text=t('pair_code_placeholder'), font=('Consolas', 28),
                               style='Placeholder.TLabel')
        code_label.grid(row=1, column=0, padx=PAD * 2, pady=(PAD * 2, 0))
        status = ttk.Label(win, text=t('pair_opening'), style='Muted.TLabel')
        status.grid(row=2, column=0, padx=PAD * 2, pady=(0, PAD))
        # One line per device, kept while the window stays open for the next one.
        given = ttk.Label(win, text='', style='Success.TLabel', justify='left')
        given.grid(row=3, column=0, sticky='w', padx=PAD * 2)

        def finish(message):
            state['over'] = True
            if state['tick'] is not None:
                win.after_cancel(state['tick'])
                state['tick'] = None
            status.config(text=message)
            code_label.config(text='')

        def close():
            state['dismissed'] = True
            if state['provider'] is not None:
                state['provider'].close()
            if state['tick'] is not None:
                win.after_cancel(state['tick'])
            win.destroy()

        add_buttons(win, 4, (t('pair_close'), close))
        win.protocol('WM_DELETE_WINDOW', close)

        # Callbacks arrive on the provider's own thread; `after(0, ...)` hands them to tk, which has
        # exactly one and does not forgive being touched from another.
        def gave(name):
            state['given'].append(name)
            given.config(text='\n'.join(t('pair_offer_gave', d) for d in state['given']))

        def paired(name, _type):
            win.after(0, lambda: gave(name))

        def ask(name, kind):
            """Runs on the provider's thread; the question needs tk's, so it is posted there and
            this waits for the answer, which is a refusal if nobody gives one in time."""
            answer = {'ok': False}
            done = threading.Event()

            def prompt():
                try:
                    answer['ok'] = confirm(win, t('pair_ask_give_title', name),
                                           t('pair_ask_detail', name, kind),
                                           t('pair_ask_yes'), t('pair_ask_refuse'),
                                           timeout=pairing.ASK_TIMEOUT)
                finally:
                    done.set()
                    if win.winfo_exists():
                        win.grab_set()      # the question took it, and gives it back to nobody

            try:
                win.after(0, prompt)
            except tk.TclError:
                return False            # the window has been closed: there is nobody to approve
            if not done.wait(pairing.ASK_TIMEOUT + 1):
                return False
            return answer['ok']

        # Failed attempts are not shown one by one, as the pairing rules in
        # clipsync/network/channel.py say, so no on_attempt is passed; `closed` says when wrong codes
        # ended the window.
        def closed(burned):
            win.after(0, lambda: finish(
                t('pair_burned') if burned else t('pair_offer_over') if state['given'] else t('pair_expired')))

        def tick():
            left = max(0.0, state['provider'].closes_at - time.monotonic())
            # Rounded UP and scheduled to the boundary: a truncating countdown skips a second on its
            # first tick, and a flat one-second interval drifts against the real deadline.
            secs = int(left) + (1 if left % 1 else 0)
            status.config(text=t('pair_waiting_for', secs))
            if secs <= 0 or state['over']:
                return
            state['tick'] = win.after(int((left - (secs - 1)) * 1000), tick)

        def opened(p):
            # A dialog closed while the window was opening leaves nobody to show the code to.
            if state['dismissed']:
                p.close()
                return
            state['provider'] = p
            # format_code and not p.code: the spaces are for this label only; the channel key was
            # derived from the bare digits.
            code_label.config(text=pairing.format_code(p.code), style='TLabel')
            tick()

        def failed(e):
            if not state['dismissed']:
                finish(t('pair_cannot_open', e))

        # The saved port, like the saved key: the service listens on it, and the pairing range the
        # firewall opens follows it, both in install.ps1 and on every Apply that moves the port. A
        # port typed here and not applied is one nothing serves and the firewall has not opened.
        saved = stored_port()
        base = saved if saved is not None and check_port(str(saved)) is None else DEFAULTS['port']
        own_name = socket.gethostname().split('.')[0]

        def open_window():
            # Off tk's thread: the key derivation, the port search and the mDNS name probe take about
            # a second between them, which would hold the dialog frozen on its "opening" line.
            try:
                p = pairing.Provider(stored_key, base, own_name, ask, paired, closed)
            except Exception as e:                  # noqa: BLE001 - the message is the user's to read
                _post(win, lambda err=e: failed(err))
                return
            if not _post(win, lambda: opened(p)):
                p.close()

        threading.Thread(target=open_window, name='clipsync-pair-open', daemon=True).start()
        show_modal(win, self.root)
