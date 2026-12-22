"""
ClipSync - the look of the settings window: Sun Valley, and what it leaves to be done.
"""
import ctypes
import ctypes.wintypes as wt
from tkinter import ttk
import tkinter.font as tkfont

from clipsync.ui import text


PAD = 6


def dark_mode() -> bool:
    """Whether Windows is set to dark mode for apps, the same switch every other app follows."""
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                            r'Software\Microsoft\Windows\CurrentVersion\Themes\Personalize') as key:
            return winreg.QueryValueEx(key, 'AppsUseLightTheme')[0] == 0
    except OSError:
        return False


# Semantic colours, keyed to what the colour MEANS, so the main form and the pairing dialogs share
# one style per meaning. The light set is Material's, matching the Android app; the dark set is its
# dark counterpart, readable on Sun Valley's dark background.
_COLOURS = {
    False: {'muted': '#49454f', 'error': '#b3261e', 'success': '#1a5e20', 'placeholder': '#79747e'},
    True: {'muted': '#cac4d0', 'error': '#f2b8b5', 'success': '#a5d6a7', 'placeholder': '#938f99'},
}


def title_bar(win, dark: bool):
    """Dark title bar for a dark window. DWMWA_USE_IMMERSIVE_DARK_MODE is 20 on Windows 11 and on
    Windows 10 from 20H1; an older build ignores it, which leaves the light bar it already had."""
    if not dark:
        return
    try:
        hwnd = ctypes.windll.user32.GetParent(win.winfo_id())
        value = ctypes.c_int(1)
        ctypes.windll.dwmapi.DwmSetWindowAttribute(hwnd, 20, ctypes.byref(value), ctypes.sizeof(value))
    except (AttributeError, OSError):
        pass


def ems(widget, count: float) -> int:
    """`count` times the size of the body type, in pixels: a width that holds the same amount of text on
    every display, which one in pixels does not."""
    size = tkfont.nametofont('SunValleyBodyFont', widget).cget('size')
    return int((-size if size < 0 else widget.winfo_fpixels('%dp' % size)) * count)


def work_area(widget=None) -> wt.RECT:
    """The monitor `widget` is on, or without one the monitor the pointer is on, less its taskbar. Left of
    and above the primary monitor the coordinates are negative."""
    try:
        user32 = ctypes.windll.user32
        user32.MonitorFromPoint.restype = user32.MonitorFromWindow.restype = ctypes.c_void_p
        if widget is not None:
            monitor = user32.MonitorFromWindow(wt.HWND(widget.winfo_id()), 2)     # MONITOR_DEFAULTTONEAREST
        else:
            point = wt.POINT()
            user32.GetCursorPos(ctypes.byref(point))
            monitor = user32.MonitorFromPoint(point, 2)

        class MONITORINFO(ctypes.Structure):
            _fields_ = [('cbSize', wt.DWORD), ('rcMonitor', wt.RECT), ('rcWork', wt.RECT),
                        ('dwFlags', wt.DWORD)]

        info = MONITORINFO(cbSize=ctypes.sizeof(MONITORINFO))
        if user32.GetMonitorInfoW(ctypes.c_void_p(monitor), ctypes.byref(info)):
            return info.rcWork
    except (AttributeError, OSError):
        pass
    user32 = ctypes.windll.user32
    return wt.RECT(0, 0, user32.GetSystemMetrics(0), user32.GetSystemMetrics(1))


def _press(event) -> str:
    event.widget.invoke()
    return 'break'


def apply_theme(root) -> ttk.Style:
    """
    Sun Valley (sv-ttk), the Windows 11 look for ttk, in the light or dark variant Windows is set to,
    with a dark title bar to match when dark. The typeface is the one Windows uses for the display
    language: Segoe UI, or Microsoft YaHei UI for Chinese, whose CJK glyphs Segoe UI lacks.
    """
    import sv_ttk
    dark = dark_mode()
    sv_ttk.set_theme('dark' if dark else 'light', root)
    # Sun Valley lays its colours on in a <<ThemeChanged>> handler, so they exist only once the
    # event loop has run; the canvas below reads the background from the style.
    root.update()
    family = 'Microsoft YaHei UI' if text.CHINESE else 'Segoe UI'
    # Sun Valley sizes its fonts in pixels, which Tk does not scale, so on a 125% display its 14 px
    # body text would be drawn at 14 physical pixels, a fifth smaller than every other app's.
    scale = root.winfo_fpixels('1i') / 96
    for name in tkfont.names(root):
        if name.startswith(('SunValley', 'Tk')) and name != 'TkFixedFont':
            font = tkfont.nametofont(name, root)
            size = font.cget('size')
            font.configure(family=family, size=-round(-size * scale) if size < 0 else size)
    # Entries draw in TkTextFont rather than a style font; typed values match the text around them.
    tkfont.nametofont('TkTextFont', root).configure(size=tkfont.nametofont('SunValleyBodyFont', root).cget('size'))
    style = ttk.Style(root)
    colours = _COLOURS[dark]
    style.configure('Muted.TLabel', foreground=colours['muted'])
    style.configure('Error.TLabel', foreground=colours['error'])
    style.configure('Success.TLabel', foreground=colours['success'])
    style.configure('Placeholder.TLabel', foreground=colours['placeholder'])
    style.configure('Section.TLabel', font='SunValleySubtitleFont')
    # A switch with no text of its own, named by the label beside it. Without the padding the theme
    # gives a switch for its text, its right edge lines up with the entries and buttons above it.
    style.configure('Bare.Switch.TCheckbutton', padding=0)
    # Enter presses the button that has the focus, as it does everywhere else in Windows. ttk has only
    # Space do that, and the key would go on to the window, whose default answer may be the opposite.
    root.bind_class('TButton', '<Return>', _press)
    root.update_idletasks()
    title_bar(root, dark)
    return style


def entry_background(entry) -> str:
    """
    The colour inside an entry, for text laid over it. Sun Valley draws its entries from images, so
    the style has no field colour to look up; these are the two colours its images are filled with.
    """
    dark = ttk.Style(entry).theme_use().endswith('dark')
    return '#292929' if dark else '#fdfdfd'


def flat_tree_style(widget) -> str:
    """A Treeview style for a flat list: the theme's item layout without the expand indicator, which
    Sun Valley draws on every row whether or not it has children."""
    style = ttk.Style(widget)

    def strip(layout):
        return [(name, {**opts, 'children': strip(opts['children'])} if 'children' in opts else opts)
                for name, opts in layout if 'indicator' not in name]

    style.layout('Flat.Treeview.Item', strip(style.layout('Treeview.Item')))
    # The theme fixes its row height from the body font as the theme loads, before apply_theme
    # scales that font for the display, so the rows are measured again here.
    font = tkfont.nametofont('SunValleyBodyFont', widget)
    style.configure('Flat.Treeview', rowheight=font.metrics('linespace') + PAD * 2)
    return 'Flat.Treeview'
