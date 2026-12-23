"""
ClipSync - the life of a control link once its handshake is over, whichever end opened it.
"""
import json
import logging

from clipsync.clipboard.clip import Item
from clipsync.config.schedule import now_ms
from clipsync.config.settings import Cfg
from clipsync.network.channel import (T_ABORT, T_BYE, T_CLIP, T_HAVE, T_KEYS, T_OFFER, T_PEERS, T_PING, T_PONG,
                                      T_RELAY_ASK, T_RELAY_NO, T_RELAY_OK, T_SKIP, T_WANT)
from clipsync.network.link import LinkConnection
from clipsync.sync.state import SyncState

log = logging.getLogger('clipsync')


def _parse_clip(payload: bytes, cfg: Cfg, ch: LinkConnection):
    """(Item, frame) of a CLIP, or None for one this node does not take, which the log and the peer are told."""
    msg = json.loads(payload.decode('utf-8'))

    def skip(why):
        ch.send_json(T_SKIP, {'sha256': str(msg.get('sha256', '')), 'reason': why})

    text = msg.get('data')
    if not (isinstance(text, str) and isinstance(msg.get('ts'), int) and isinstance(msg.get('from'), str)
            and isinstance(msg.get('to'), list) and msg.get('mime') == 'text/plain'):
        log.warning('%s sent a malformed clip, dropping', ch.name)
        skip('malformed clip')
        return None
    size = len(text.encode('utf-8'))
    if size > cfg.max_bytes:
        log.warning('%s sent a text of %d bytes > %d, the limit here, dropping', ch.name, size, cfg.max_bytes)
        skip(f'{size} bytes, over the {cfg.max_bytes} this device takes')
        return None
    # The digest is always over the LF-normalised text, on both platforms and at every point that
    # computes one (Item.sha256 does the same). Line endings are a property of the clipboard the
    # text passed through, not of the clip: Windows hands back CRLF for text that arrived as LF, so
    # hashing what we hold would make the two ends disagree about a clip they both have, every
    # reconnect would re-send it, and each catch-up would decide the peer was behind again.
    item = Item('text', text=text.replace('\r\n', '\n'), sensitive=msg.get('sensitive') is True)
    if msg.get('sha256') != item.sha256:
        log.warning('hash mismatch in a clip from %s, dropping', ch.name)
        skip('hash mismatch')
        return None
    return item, msg


def _serve(ch: LinkConnection, state: SyncState):
    """
    The frame loop of one control connection, whichever end opened it.

    :return: the reason the peer gave in BYE, or None if it simply went away. A dialler must not
             redial a peer that said goodbye on purpose: that is the loop BYE exists to prevent.
    """
    while True:
        typ, payload = ch.recv()
        if ch.leaving:
            # This end has said goodbye, and the link is open only until that is out.
            raise ConnectionError('closed from here')
        if typ == T_BYE:
            reason = str(json.loads(payload.decode('utf-8')).get('reason', '')) or 'no reason given'
            log.info('%s said goodbye: %s', ch.name, reason)
            return reason
        if typ == T_PING:
            ping = json.loads(payload.decode('utf-8')) if payload else {}
            t1 = ping.get('t1', 0)
            t2 = now_ms()
            # t3 is taken as the PONG leaves, because what it waits behind in the queue is no part of
            # the way it takes.
            ch.send_json(T_PONG, lambda t1=t1, t2=t2: {'t1': t1, 't2': t2, 't3': now_ms()})
            # Answering is the whole of this end's part. The offset is computed from the PONG to
            # *our own* PING below, where all four timestamps are known; a one-way estimate taken
            # from someone else's PING is not merely coarser, it is an estimate that includes the
            # network delay with the wrong sign. Setting it here would overwrite the correct value
            # on every heartbeat.
        elif typ == T_KEYS:
            state.keys.on_keys(ch, json.loads(payload.decode('utf-8')))
        elif typ == T_CLIP:
            clip = _parse_clip(payload, state.cfg, ch)
            if clip is not None:
                state.current.on_remote_text(clip[0], ch, clip[1])
                ch.send_json(T_HAVE, {'sha256': clip[0].sha256})     # it is here, whatever became of it
        elif typ == T_OFFER:
            state.files.on_offer(json.loads(payload.decode('utf-8')), ch)
        elif typ == T_WANT:
            m = json.loads(payload.decode('utf-8'))
            state.files.pushes.wanted(str(m.get('sha256', '')), m.get('ranges'), ch)
        elif typ == T_HAVE:
            sha = str(json.loads(payload.decode('utf-8')).get('sha256', ''))
            ch.unanswered.discard(sha)
            log.info('%s has %s', ch.name, sha[:12])
        elif typ == T_SKIP:
            m = json.loads(payload.decode('utf-8'))
            sha = str(m.get('sha256', ''))
            ch.unanswered.discard(sha)
            log.info('%s skipped %s: %s', ch.name, sha[:12], m.get('reason', ''))
        elif typ == T_ABORT:
            m = json.loads(payload.decode('utf-8'))
            state.files.on_abort(str(m.get('sha256', '')), str(m.get('reason', '')), ch)
        elif typ == T_RELAY_ASK:
            state.files.relay_serving.on_ask(json.loads(payload.decode('utf-8')), ch)
        elif typ == T_RELAY_OK:
            state.files.relay_waits.on_ok(json.loads(payload.decode('utf-8')), ch)
        elif typ == T_RELAY_NO:
            state.files.relay_waits.on_no(json.loads(payload.decode('utf-8')), ch)
        elif typ == T_PEERS:
            state.links.on_roster(ch, json.loads(payload.decode('utf-8')))
        elif typ == T_PONG:
            ch.pongs += 1
            t4 = now_ms()
            pong = json.loads(payload.decode('utf-8')) if payload else {}
            t1, t2, t3 = pong.get('t1', 0), pong.get('t2', 0), pong.get('t3', 0)
            if t1 > 0 and t2 > 0 and t3 > 0:
                ch.clock_offset = ((t2 - t1) + (t3 - t4)) // 2
        else:
            log.warning('unknown frame type %d', typ)


def run_link(ch: LinkConnection, hello: dict, state: SyncState):
    """
    Everything a registered link does until it ends. `hello` is the peer's. The caller owns
    registration and cleanup.

    Whom it is told what is the same on both ends: the keys, the rosters, and whatever clip the peer is
    behind on, without which the link would deliver nothing until the next local copy.

    :return: the reason the peer gave in BYE, or None if it simply went away
    """
    state.keys.send(ch)
    state.links.broadcast_rosters()
    state.current.catch_up(ch, int(hello['clip_ts']), str(hello.get('clip_sha', '')))
    reason = _serve(ch, state)
    # Noted on whichever end dialled. The goodbye that says "I am going to sleep" very often arrives on
    # a link the peer dialled, while the thread that would redial it is one that never sees the frame.
    state.links.note_bye(ch, reason)
    return reason
