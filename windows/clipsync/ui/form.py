"""
ClipSync - the page of settings.
"""
import os
import time
import tkinter as tk
from tkinter import messagebox, ttk

from clipsync.config.checks import as_bool, as_list, check_all, check_psk, check_range, normalise_peer
from clipsync.config.paths import CONFIG_PATH
from clipsync.config.settings import DEFAULTS, key_text, read_config
from clipsync.ui.dialogs import confirm
from clipsync.ui.problems import problem_text
from clipsync.ui.text import t
from clipsync.ui.theme import PAD
from clipsync.ui.widgets import AddressList, Field, Rows


# The fields whose empty value means "none": nothing kept forever, no size cap, no delay. The file
# stores 0 for that, which is what the service reads; the window shows it as an empty field with a
# greyed word, the same as the Android page. Any number typed has to be at least 1.
_BLANK_IS_ZERO = {'keep_hours': 8760, 'keep_max_mb': 1024 * 1024, 'start_delay': 3600}

# Byte counts in the file, KB or MB in the window; the same trade the app makes.
_UNITS = {'max_bytes': 1024, 'max_file_bytes': 1024 * 1024, 'max_file_bytes_local': 1024 * 1024}


def _int(value):
    """A whole number where one parses, otherwise the text untouched; see collect()."""
    try:
        return int(str(value).strip())
    except ValueError:
        return str(value).strip()


def _to_unit(value: str, unit: int) -> str:
    """
    Bytes from the file into KB or MB for display, and back again losslessly.

    A byte count that is not a whole number of units is shown as a fraction rather than as the raw
    byte count. Showing the raw bytes would be a trap: the box is labelled KB, `_from_unit`
    multiplies whatever is in it, and `max_bytes = 2000` would come back as 2048000, a silent
    thousand-fold rewrite, still inside the valid range, on an Apply the user thought changed
    nothing else. repr() of the quotient round-trips exactly through float.
    """
    try:
        n = int(str(value).strip())
    except ValueError:
        return str(value)
    return str(n // unit) if n % unit == 0 else repr(n / unit)


def _from_unit(value: str, unit: int) -> str:
    """Back to bytes. Anything unparseable is passed through untouched so that check_range is the
    one that reports it."""
    s = str(value).strip()
    try:
        return str(int(round(float(s) * unit)))
    except ValueError:
        return s


class SettingsForm:
    """
    The page of settings: every field config.json has, filled from the file and checked as it is typed.

    `on_change(valid)` is called after every edit. `on_join` and `on_share` are the two pairing
    buttons, which stand first on the page.
    """

    def __init__(self, root, body, *, on_change, on_join, on_share):
        self.root, self.on_change = root, on_change
        self.saved = None
        # The key as the file held it when the form last matched the file; see _key_patch.
        self.loaded_psk = ''
        self._build(body, on_join, on_share)

    @property
    def edited(self) -> bool:
        return self.shown() != self.saved

    # ------------------------------------------------------------------ layout
    # The page is a column of sections, each a heading over its Rows. Headings, names and the status
    # bar share the left edge; every control, button and short entry ends on the right edge.
    def _section(self, body, title) -> Rows:
        top = PAD * 5 if self._row else 0
        ttk.Label(body, text=title, style='Section.TLabel').grid(
            row=self._row, column=0, sticky='w', pady=(top, PAD // 2))
        rows = Rows(body, self._row + 1)
        self._row += 2
        return rows

    def _switch(self, rows, title, variable, command, help=None):
        """A switch at the control edge, named on the left; the name toggles it too, as a label for a
        switch does in Windows."""
        row = rows.next()
        name, _ = rows.text(row, title, help)
        switch = rows.control(row, ttk.Checkbutton(rows.frame, variable=variable, command=command,
                                                   style='Bare.Switch.TCheckbutton'))
        name.bind('<Button-1>', lambda _e: switch.invoke())
        return row

    def _build(self, body, on_join, on_share):
        body.columnconfigure(0, weight=1)
        self._row = 0

        # --- Quick pair: the two ways a key moves between devices, first, as on Android.
        quick = self._section(body, t('section_quick_pair'))
        row = quick.next()
        quick.text(row, t('pair_summary'))
        buttons = ttk.Frame(quick.frame)
        ttk.Button(buttons, text=t('first_run_join_existing'), command=on_join
                   ).pack(side='left', padx=(0, PAD))
        ttk.Button(buttons, text=t('pair_button'), style='Accent.TButton', command=on_share
                   ).pack(side='left')
        quick.control(row, buttons)

        # --- Sync service
        sync = self._section(body, t('section_sync_service'))
        self.port = Field(sync, t('setting_port'), numeric=True)
        self.psk_shown = tk.BooleanVar(value=False)

        def key_tools(parent):
            box = ttk.Frame(parent)
            ttk.Checkbutton(box, text=t('psk_show'), variable=self.psk_shown, command=self._toggle_psk
                            ).pack(side='left', padx=(0, PAD * 3))
            ttk.Button(box, text=t('psk_generate'), command=self.new_psk).pack(side='left')
            return box

        self.psk = Field(sync, t('setting_key'), secret=True, extras=key_tools)
        self.start_delay = Field(sync, t('start_delay'), help=t('start_delay_help'),
                                 placeholder=t('start_delay_none'), numeric=True)
        # A single switch is the whole of the rotation UI on both platforms, and it controls less
        # than it looks like: rotation runs regardless once a successor exists, because a key set on
        # one device can rotate while the other has this off. The flag only decides whether this
        # device *initiates* a new cycle, never whether it finishes one a peer started.
        self.psk_rotate = tk.BooleanVar(value=True)
        self._switch(sync, t('psk_rotate'), self.psk_rotate, self._rotate_toggled)

        # --- Connecting devices: the two ways to find another device, and the one problem they share.
        conn = self._section(body, t('section_connect_devices'))
        # This PC advertises and does not browse, which is enough: only one of two nodes has to do
        # the finding, and Android browses. The switch turns the whole of it on or off.
        self.discovery = tk.BooleanVar(value=True)
        self._switch(conn, t('switch_discovery'), self.discovery, self.revalidate)
        self.direct = tk.BooleanVar(value=False)
        row = self._switch(conn, t('switch_direct'), self.direct, self._direct_toggled,
                           help=t('direct_help'))
        # Everything the switch governs sits below it and folds away with it, the way the Android
        # page collapses it: the addresses to dial, then this device's own addresses. The peer list
        # is checked against the own list, which is why the two sit together.
        conn.row += 1
        peers = conn.wide(row + 1, ttk.Frame(conn.frame))
        peers.columnconfigure(0, weight=1)
        self.peer_list = AddressList(peers, keeps_one=True, on_change=self.revalidate)
        self.peer_list.box.grid(row=0, column=0, sticky='ew')
        self.peer_list.add_button.grid(row=1, column=0, sticky='e', pady=(PAD, 0))
        row = conn.next(2)
        name, _ = conn.text(row, t('section_own'), t('own_help'), below=True)
        own = conn.wide(row + 1, ttk.Frame(conn.frame))
        own.columnconfigure(0, weight=1)
        self.own_list = AddressList(own, keeps_one=False, on_change=self.revalidate)
        self.own_list.box.grid(row=0, column=0, sticky='ew')
        self.own_list.add_button.grid(row=1, column=0, sticky='e')
        self.direct_widgets = (peers, conn.rule, name.master, own)
        self.paths_error = conn.span(ttk.Label(conn.frame, text=t('paths_none'),
                                               style='Error.TLabel', justify='left'))
        self.paths_error.grid(row=conn.row, column=0, columnspan=2, sticky='w', pady=(0, PAD * 2))
        conn.row += 1
        self.paths_error.grid_remove()

        # --- Transfer limits, with declining relay requests, as on Android.
        lim = self._section(body, t('section_limits'))
        self.max_bytes = Field(lim, t('setting_text_kb'), numeric=True)
        self.max_file = Field(lim, t('setting_file_mb'), numeric=True)
        self.max_file_local = Field(lim, t('setting_file_mb_local'), numeric=True)
        # The power-saving control, and it matters on a PC too: "the LAN's relay" is whichever node
        # the priority order puts first, and a PC on mains wins that every time. Declining makes the
        # service declare `persistent: false` and refuse any request that arrives regardless.
        self.relay_opt_out = tk.BooleanVar(value=False)
        self._switch(lim, t('switch_relay_opt_out'), self.relay_opt_out, self.revalidate,
                     help=t('relay_opt_out_help'))

        # --- Receiving files
        rec = self._section(body, t('section_files'))
        self.files_dir = Field(rec, t('setting_path'), help=t('path_help'))
        self.keep_hours = Field(rec, t('setting_keep_hours'), help=t('setting_keep_hours_help'),
                                placeholder=t('keep_hours_none'), numeric=True)
        self.keep_max_mb = Field(rec, t('setting_keep_mb'), help=t('setting_keep_mb_help'),
                                 placeholder=t('keep_mb_none'), numeric=True)

        self.fields = {
            'port': self.port, 'psk': self.psk,
            'max_bytes': self.max_bytes, 'max_file_bytes': self.max_file,
            'max_file_bytes_local': self.max_file_local, 'files_dir': self.files_dir,
            'keep_hours': self.keep_hours, 'keep_max_mb': self.keep_max_mb,
            'start_delay': self.start_delay,
        }
        for field in self.fields.values():
            field.var.trace_add('write', self.revalidate)

    def _toggle_psk(self):
        self.psk.entry.configure(show='' if self.psk_shown.get() else '•')

    def _rotate_toggled(self):
        if self.psk_rotate.get():
            messagebox.showinfo(t('psk_rotate_title'), t('settings_psk_rotate_body'), parent=self.root)
        self.revalidate()

    def _direct_toggled(self):
        on = self.direct.get()
        self.peer_list.set_enabled(on)
        self.own_list.set_enabled(on)
        for widget in self.direct_widgets:
            (widget.grid if on else widget.grid_remove)()
        self.revalidate()

    # ------------------------------------------------------------------ load / collect / validate
    def load(self) -> bool:
        """Fill the form from the file. True when there is no file yet."""
        fresh = not os.path.exists(CONFIG_PATH)
        try:
            raw = read_config()
        except (ValueError, OSError) as e:
            messagebox.showerror(t('read_failed_title'),
                                 t('read_failed_body', os.path.basename(CONFIG_PATH), e),
                                 parent=self.root)
            raw = dict(DEFAULTS)

        self.port.set(raw['port'])
        self.psk.set(raw['psk'])
        self.loaded_psk = key_text(self.psk.get())
        self.psk_rotate.set(as_bool(raw.get('psk_rotate', True)))
        self.discovery.set(as_bool(raw['discovery']))
        self.direct.set(as_bool(raw['direct']))
        for key, unit in _UNITS.items():
            self.fields[key].set(_to_unit(raw[key], unit))
        self.files_dir.set(raw['files_dir'])
        for key in _BLANK_IS_ZERO:
            self.fields[key].set('' if str(raw[key]).strip() == '0' else raw[key])
        self.relay_opt_out.set(as_bool(raw.get('relay_opt_out', False)))
        self.own_list.set_values(as_list(raw['own_addresses']))
        self.peer_list.set_values(as_list(raw['peers']))
        # The same call the checkbox makes, so a file loaded with direct off opens with the list
        # already collapsed.
        self._direct_toggled()
        self.saved = self.shown()
        self.revalidate()
        return fresh

    def shown(self) -> dict:
        """What is on screen, as typed, for telling an edited form from the saved one."""
        return {
            **{key: field.get() for key, field in self.fields.items()},
            'psk_rotate': bool(self.psk_rotate.get()), 'discovery': bool(self.discovery.get()),
            'direct': bool(self.direct.get()), 'relay_opt_out': bool(self.relay_opt_out.get()),
            'peers': tuple(self.peer_list.values()), 'own_addresses': tuple(self.own_list.values()),
        }

    def collect(self) -> dict:
        """
        The values in the types config.json stores them as. Numbers that do not parse are left as the
        string the user typed rather than coerced or dropped, so that validation reports them, and a
        field cannot be fixed if Apply has already silently replaced it with 0.
        """
        d = {
            'port': _int(self.port.get()),
            'psk': self.psk.get().lower(),
            'psk_rotate': bool(self.psk_rotate.get()),
            'files_dir': self.files_dir.get(),
            'discovery': bool(self.discovery.get()),
            'direct': bool(self.direct.get()),
            'peers': self.peer_list.values(),
            'own_addresses': self.own_list.values(),
            'relay_opt_out': bool(self.relay_opt_out.get()),
        }
        for key, unit in _UNITS.items():
            d[key] = _int(_from_unit(self.fields[key].get(), unit))
        for key in _BLANK_IS_ZERO:
            d[key] = _int(self.fields[key].get() or '0')
        return d

    def key_patch(self, psk: str) -> dict:
        """
        The key fields a write carries: nothing when `psk` is the key this form loaded, so that
        write_config's merge keeps whatever the file holds. The service rotates the key on its own
        while this window is open, and writing the loaded key back would revert the device to a key
        its peers are retiring.

        A key typed, generated or paired here that the file does not hold yet is a NEW key, so its
        clock starts now; without this, a fresh key written over an old activation time would be
        pre-retired within minutes.
        """
        psk = key_text(psk)
        if psk == self.loaded_psk:
            return {}
        try:
            current = key_text(read_config().get('psk', ''))
        except (ValueError, OSError):
            current = ''
        if psk == current:
            return {'psk': psk}
        return {'psk': psk, 'psk_since': int(time.time() * 1000), 'psk_next': '', 'psk_old': [],
                'psk_retire': 0, 'psk_agreed': 0}

    def reload_key(self):
        """Show the key the file holds: when the field was left alone a write omitted it, and the
        file may hold a key the service rotated to since the form loaded. The key shown is the
        saved one, so it does not count as an unapplied edit."""
        try:
            self.psk.set(read_config().get('psk', ''))
        except (ValueError, OSError):
            return
        self.loaded_psk = key_text(self.psk.get())
        if self.saved is not None:
            self.saved['psk'] = self.psk.get()

    def revalidate(self, *_):
        if self.saved is None:              # still building: the lists fire this as rows appear
            return True
        raw = self.collect()
        problems = check_all(raw, discovery=self.discovery.get(), direct=self.direct.get())
        for key, high in _BLANK_IS_ZERO.items():
            text = self.fields[key].get()
            problems[key] = None if not text else check_range(text, 1, high)
        texts = {key: problem_text(problems.get(key), _UNITS.get(key, 1)) for key in self.fields}
        # The LAN limit is at least the internet one, as on Android: a device on the LAN is never the
        # one a copy is too large for while one on the internet can take it.
        internet, lan = raw.get('max_file_bytes'), raw.get('max_file_bytes_local')
        if (not texts['max_file_bytes'] and not texts['max_file_bytes_local']
                and isinstance(internet, int) and isinstance(lan, int) and lan < internet):
            texts['max_file_bytes_local'] = t('problem_lan_below_internet',
                                              '%d MB' % (internet // (1024 * 1024)))

        ok = True
        for key, field in self.fields.items():
            ok &= field.show(texts[key])

        # The own list first: the peer list is checked against it, so it has to be current.
        own = {normalise_peer(v) for v in self.own_list.values()}
        ok &= self.own_list.validate()
        ok &= self.peer_list.validate(
            own=own,
            empty_message=t('peer_empty_last', t('switch_direct')) if len(self.peer_list.rows) == 1
            else t('peer_empty'))

        none = not self.discovery.get() and not self.direct.get()
        (self.paths_error.grid if none else self.paths_error.grid_remove)()
        ok &= not none

        self.on_change(ok)
        return ok

    def note_saved(self, written: dict):
        """Show the settings in `written` as the saved ones. Any other edit on the form stays
        unapplied, for the user to apply or revert."""
        self.reload_key()
        # Pairing writes these two without them having been edited on the form.
        self.discovery.set(written['discovery'])
        if 'port' in written:
            self.port.set(written['port'])
        form = self.shown()
        self.saved.update({key: form[key] for key in written if key in form})
        self.revalidate()

    def new_psk(self):
        """A fresh key. Asked about first when one is already there: it invalidates every other
        device at once, and a mis-click that costs re-pairing the household is not something to
        discover afterwards."""
        if check_psk(self.psk.get()) is None and not confirm(
                self.root, t('psk_replace_title'), t('settings_psk_replace_body'),
                t('psk_replace_ok'), t('pair_cancel')):
            return
        self.psk.set(os.urandom(32).hex())
        self.psk_shown.set(True)
        self._toggle_psk()
