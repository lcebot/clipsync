"""
ClipSync - where the program and its files live, and what install.ps1 recorded about them.
"""
import json
import os



# Packaged, the folder the user sees holds only the launcher, install.ps1, uninstall.ps1 and the
# received files. The runtime sits in app/, and the files the program writes for itself (config,
# log, install record) sit in data/, out of the way of anyone looking for the program. Nuitka gives
# every compiled module a __file__ below app/, so the layout follows from that one fact, and
# `__compiled__` is how Nuitka marks a compiled module. From source, windows/ takes the place of the
# folder the user sees, and the package sits directly in it.
#
#
# realpath rather than abspath, because a packaged program sees its folder in 8.3 form
# (D:\Apps\#BACKG~1\...), and the long form is the one the log should show and the one Windows
# reports for running processes.
PACKAGED = '__compiled__' in globals()
PROGRAM_DIR = os.path.dirname(os.path.dirname(os.path.dirname(os.path.realpath(__file__))))    # app/, or windows/
ROOT = os.path.dirname(PROGRAM_DIR) if PACKAGED else PROGRAM_DIR
DATA_DIR = os.path.join(ROOT, 'data')
# What the packaged ClipSync.exe is started with to run the service rather than the settings window.
# Here because the launcher, the settings window and nothing else need it, and both import this module.
SERVICE_FLAG = '--service'
CONFIG_PATH = os.path.join(DATA_DIR, 'config.json')
# What this PC's identity key is derived from, together with the id of the PC: 64 hex digits, created by
# clipsync.security.identity on first need and never sent anywhere. Secret, so it is written like
# config.json (see write_private).
IDENTITY_PATH = os.path.join(DATA_DIR, 'identity.seed')
# Which devices have connected with which key (clipsync.security.trust). Holds key ids, not keys, so
# it is not secret.
TRUST_PATH = os.path.join(DATA_DIR, 'trust.json')
LOG_PATH = os.path.join(DATA_DIR, 'clipsync.log')
# Written by install.ps1 and read by uninstall.ps1; the settings window renames firewall rules in it,
# and write_private takes the service's account from it.
STATE_PATH = os.path.join(DATA_DIR, 'install-state.json')


def install_state() -> dict:
    """
    install-state.json as install.ps1 and the settings window keep it.

    :raises OSError: when the file is missing or unreadable
    :raises ValueError: when it does not hold a JSON object
    """
    with open(STATE_PATH, encoding='utf-8') as f:
        state = json.load(f)
    if not isinstance(state, dict):
        raise ValueError('install-state.json does not hold an object')
    return state
