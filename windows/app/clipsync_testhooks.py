"""Test hooks for trying several devices on one desk, active only when CLIPSYNC_TEST_HOOKS names a
JSON file. The Android test build has the same hooks (android/app/src/hooks).

{"internet": ["Pixel 9", "all", ...]} makes the links to those peers count as over the internet
although they are on one LAN, matched on the device name, since node ids change with every
process, or on the start of the id. Both ends of a link have to be told, as each judges the link for
itself. The file is read at each connection, so a change applies from the next one.

Removing the hooks takes this file and the calls to it in clipsync.py.
"""
import json
import logging
import os

log = logging.getLogger("clipsync")
_PATH = os.environ.get("CLIPSYNC_TEST_HOOKS")


def lan(peer_id: str | None, device: str | None, lan: bool) -> bool:
    """The link kind to use for a peer: as judged, or internet when the test file says so."""
    if not _PATH or not lan:
        return lan
    try:
        with open(_PATH, encoding="utf-8") as f:
            forced = json.load(f).get("internet", [])
    except (OSError, ValueError) as e:
        log.warning("test hooks: cannot read %s: %s", _PATH, e)
        return lan
    for s in forced:
        if s == "all" or (device and s.lower() == device.lower()) or (peer_id and peer_id.startswith(s)):
            log.info("test hooks: the link to %s counts as internet", device or peer_id)
            return False
    return lan
