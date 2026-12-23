"""
ClipSync - the Windows side.

Listens on [::]:PORT (dual-stack), accepts clients, dials the peers it is configured with, and
mirrors the Windows clipboard both ways.

The parts, each of which imports only from those above it:

  system     a module: running the tools of Windows, and its encodings, which stay out of the rest
  config     what the files on disk hold, and what is valid in them
  security   the cipher, the handshake, this PC's identity and the trust list
  network    the channel to a peer, the registry of links, key rotation and pairing
  files      offering a file, moving its bytes, and the files that are here
  clipboard  what a clip is, and the Windows clipboard
  sync       the current clip, the files offered for it, and relaying
  service    the process that runs from logon, which starts in service.main
  ui         the settings window, a process of its own, which starts in ui.window

Inbound and outbound connections are the same thing once the handshake is over: the same
LinkConnection, the same registry in clipsync.network.links, the same broadcast.  Only the handshake
role differs, by which end opened the socket.

Protocol (must match the Android side, see Wire.kt / SecureChannel.kt):
  handshake : Noise_XXpsk3_25519_ChaChaPoly_SHA256 (clipsync.security.noise), the dialler as initiator,
              prologue "clipsync link" ("clipsync pair" for pairing); each message is u32 BE len ||
              message, with empty payloads, so 48, 112 and 64 bytes
  keys      : Split(): the initiator sends with the first key and the responder with the second
  nonce     : 12B = 4 zero bytes || u64 big-endian counter, per direction, starts at 0
  frame     : u32 BE len || ChaCha20-Poly1305(type(1B) || payload)
  types     : numbered and described in clipsync.network.channel.  In that order:
              HELLO, BYE {reason}, PING {t1}, PONG {t1,t2,t3}, KEYS {psk,next},
              PEERS {peers: [{device,name,type,persistent,battery,lan,limit,limit_files}]},
              CLIP {ts,from,to,forwarded,mime,sha256,data,[sensitive]},
              OFFER {seq,ts,name,mime,size,sha256,from,to,forwarded,
                     [bundle,index,count,total], [limit_waived], [relayed]},
              HAVE {sha256}, SKIP {sha256,reason}, WANT {sha256,ranges},
              PULL {sha256,ranges}, CHUNK u32 index||bytes, END {sha256}, ABORT {sha256,reason},
              RELAY_ASK {sha256,size,files,from,limit_waived}, RELAY_OK {sha256},
              RELAY_NO {sha256,reason}, PAIR_ASK, PAIR_KEY {psk,port,name,type}

Text goes as CLIP (JSON, <= max_bytes; sha256 is always over the LF-normalised text, so the two
platforms agree about a clip that came from a CRLF clipboard), and is answered with HAVE or SKIP.
Files: an OFFER is answered with HAVE, SKIP, or WANT {ranges of missing chunks}; the bytes then move
over up to N parallel data connections that *one* of the two ends opens (HELLO role=data), whichever
LinkConnection.drives_transfer() names, which is the dialler when both ends can open them.  The opener
pushes CHUNKs when it holds the file and sends PULL {ranges} when it wants them.  Chunks are written
in place into a pre-sized partial file with a persisted chunk map, so a lost connection, a restart or
an ABORT (a newer clip superseded the transfer) leaves a resumable partial and the next OFFER/WANT
moves only what is missing.  Two size limits: max_file_bytes for clients on the internet,
max_file_bytes_local for clients on the LAN (the client says which in HELLO: it connected via mDNS,
or the peer address is on one of its own prefixes); and max_files, the number of files of one clip,
for either.

Received files are stored in `files_dir` (default: received/ in the program's folder, which also stands
in for a folder that cannot be used, see clipsync.files.cache). It is also the transfer cache (a file
still there is never transferred again). They are put on the clipboard as a file (CF_HDROP: Ctrl+V in
Explorer or any app that accepts dropped files); images additionally as "PNG"
and CF_DIB (converted through WIC, see clipsync.clipboard.image) so image editors and chat apps paste
them as pictures. Locally, copied files (Explorer) or an image (screenshot, browser) are offered;
text goes as CLIP. Several files copied together are one clip, a group: each member is offered with
the group's id, its place in it and the group's total, the receiver fetches the members one at a time
and puts them all on the clipboard once the last is in. The limits apply to the group as a
whole, and a group or a file whose originator lifted them (`limit_waived`) is taken up to
clipsync.config.checks.MOST. Folders are skipped.

Discovery has two independent halves, named for how a peer is found rather than for the route
taken to it.  `peers` is a list of host names or literal addresses that devices connect to
directly, whether a dynamic DNS name, a static address, or a LAN address; all the same to the code.
`discovery` advertises this PC on the LAN as _clipsync._tcp via mDNS (python-zeroconf), so a
device can find it with nothing configured at all.
A connection that leads back to this PC is told by the `device` its handshake proves.  Dialling starts
`start_delay` seconds after logon, which is 0 by default, and being reached does not wait for it.
"""
