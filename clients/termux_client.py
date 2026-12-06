#!/usr/bin/env python3
import argparse
import asyncio
import base64
import ipaddress
import json
import os
import re
import socket
import ssl
import struct
import sys
import time
import urllib.parse
import urllib.request
from typing import Dict, List, Optional, Tuple

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
)

MAGIC = b"RM"
MAX_BATCH_RAW = 10_240
MAX_STREAM_CHUNK = 1200
MAX_INFLIGHT_PKTS = 512
STREAM_RWND = 1024 * 1024
PEER_LATCH_TTL = 30.0
XMPP_PING_INTERVAL = 15.0
COLIBRI_PING_INTERVAL = 15.0

FT_LEG_PING = 1
FT_LEG_PONG = 2
FT_STREAM_SYN = 10
FT_STREAM_SYN_ACK = 11
FT_STREAM_DATA = 12
FT_STREAM_ACK = 13
FT_STREAM_FIN = 14
FT_STREAM_RST = 15
FT_UDP_DATA = 20
FT_UDP_CLOSE = 21

_B3_IV = (
    0x6A09E667, 0xBB67AE85, 0x3C6EF372, 0xA54FF53A,
    0x510E527F, 0x9B05688C, 0x1F83D9AB, 0x5BE0CD19,
)
_B3_MSG_PERM = (2, 6, 3, 10, 7, 0, 4, 13, 1, 11, 12, 5, 9, 14, 15, 8)
_B3_CHUNK_START = 1 << 0
_B3_CHUNK_END = 1 << 1
_B3_ROOT = 1 << 3
_B3_DERIVE_KEY_CONTEXT = 1 << 5
_B3_DERIVE_KEY_MATERIAL = 1 << 6
_M32 = 0xFFFFFFFF

def _rotr32(x: int, n: int) -> int:
    return ((x >> n) | ((x << (32 - n)) & _M32)) & _M32

def _b3_g(s: List[int], a: int, b: int, c: int, d: int, mx: int, my: int) -> None:
    s[a] = (s[a] + s[b] + mx) & _M32
    s[d] = _rotr32(s[d] ^ s[a], 16)
    s[c] = (s[c] + s[d]) & _M32
    s[b] = _rotr32(s[b] ^ s[c], 12)
    s[a] = (s[a] + s[b] + my) & _M32
    s[d] = _rotr32(s[d] ^ s[a], 8)
    s[c] = (s[c] + s[d]) & _M32
    s[b] = _rotr32(s[b] ^ s[c], 7)

def _b3_compress(cv: Tuple[int, ...], block: bytes, counter: int, block_len: int, flags: int) -> Tuple[int, ...]:
    padded = block.ljust(64, b"\x00")
    m = list(struct.unpack("<16I", padded))
    s = [
        cv[0], cv[1], cv[2], cv[3], cv[4], cv[5], cv[6], cv[7],
        _B3_IV[0], _B3_IV[1], _B3_IV[2], _B3_IV[3],
        counter & _M32, (counter >> 32) & _M32, block_len, flags,
    ]
    for r in range(7):
        _b3_g(s, 0, 4, 8, 12, m[0], m[1])
        _b3_g(s, 1, 5, 9, 13, m[2], m[3])
        _b3_g(s, 2, 6, 10, 14, m[4], m[5])
        _b3_g(s, 3, 7, 11, 15, m[6], m[7])
        _b3_g(s, 0, 5, 10, 15, m[8], m[9])
        _b3_g(s, 1, 6, 11, 12, m[10], m[11])
        _b3_g(s, 2, 7, 8, 13, m[12], m[13])
        _b3_g(s, 3, 4, 9, 14, m[14], m[15])
        if r < 6:
            m = [m[i] for i in _B3_MSG_PERM]
    for i in range(8):
        s[i] ^= s[i + 8]
        s[i + 8] ^= cv[i]
    return tuple(s[:8])

def blake3_derive_key(context: str, key_material: bytes) -> bytes:

    ctx_bytes = context.encode("utf-8")
    assert len(ctx_bytes) <= 64 and len(key_material) <= 64
    ctx_cv = _b3_compress(
        _B3_IV,
        ctx_bytes,
        0,
        len(ctx_bytes),
        _B3_CHUNK_START | _B3_CHUNK_END | _B3_ROOT | _B3_DERIVE_KEY_CONTEXT,
    )
    out_words = _b3_compress(
        ctx_cv,
        key_material,
        0,
        len(key_material),
        _B3_CHUNK_START | _B3_CHUNK_END | _B3_ROOT | _B3_DERIVE_KEY_MATERIAL,
    )
    return struct.pack("<8I", *out_words)

def _rotl32(v: int, c: int) -> int:
    return ((v << c) & _M32) | (v >> (32 - c))

def _chacha20_block(key_words: Tuple[int, ...], counter: int, nonce_words: Tuple[int, ...]) -> bytes:
    state = [
        0x61707865, 0x3320646E, 0x79622D32, 0x6B206574,
        key_words[0], key_words[1], key_words[2], key_words[3],
        key_words[4], key_words[5], key_words[6], key_words[7],
        counter & _M32, nonce_words[0], nonce_words[1], nonce_words[2],
    ]
    w = state[:]
    for _ in range(10):
        for a, b, c, d in (
            (0, 4, 8, 12), (1, 5, 9, 13), (2, 6, 10, 14), (3, 7, 11, 15),
            (0, 5, 10, 15), (1, 6, 11, 12), (2, 7, 8, 13), (3, 4, 9, 14),
        ):
            w[a] = (w[a] + w[b]) & _M32; w[d] = _rotl32(w[d] ^ w[a], 16)
            w[c] = (w[c] + w[d]) & _M32; w[b] = _rotl32(w[b] ^ w[c], 12)
            w[a] = (w[a] + w[b]) & _M32; w[d] = _rotl32(w[d] ^ w[a], 8)
            w[c] = (w[c] + w[d]) & _M32; w[b] = _rotl32(w[b] ^ w[c], 7)
    return struct.pack("<16I", *((w[i] + state[i]) & _M32 for i in range(16)))

def _chacha20_xor(key: bytes, counter: int, nonce: bytes, data: bytes) -> bytes:
    kw = struct.unpack("<8I", key)
    nw = struct.unpack("<3I", nonce)
    out = bytearray(len(data))
    blk_idx = 0
    for off in range(0, len(data), 64):
        ks = _chacha20_block(kw, counter + blk_idx, nw)
        chunk = data[off:off + 64]
        for i in range(len(chunk)):
            out[off + i] = chunk[i] ^ ks[i]
        blk_idx += 1
    return bytes(out)

def _poly1305_mac(key: bytes, msg: bytes) -> bytes:
    r = int.from_bytes(key[:16], "little") & 0x0FFFFFFC0FFFFFFC0FFFFFFC0FFFFFFF
    s = int.from_bytes(key[16:32], "little")
    p = (1 << 130) - 5
    acc = 0
    for off in range(0, len(msg), 16):
        blk = msg[off:off + 16]
        n = int.from_bytes(blk + b"\x01", "little")
        acc = ((acc + n) * r) % p
    acc = (acc + s) & ((1 << 128) - 1)
    return acc.to_bytes(16, "little")

class _PureChaCha20Poly1305:
    def __init__(self, key: bytes):
        self.key = key

    def _otk(self, nonce: bytes) -> bytes:
        kw = struct.unpack("<8I", self.key)
        nw = struct.unpack("<3I", nonce)
        return _chacha20_block(kw, 0, nw)[:32]

    @staticmethod
    def _mac_data(aad: bytes, ct: bytes) -> bytes:
        pad1 = b"\x00" * ((16 - (len(aad) % 16)) % 16)
        pad2 = b"\x00" * ((16 - (len(ct) % 16)) % 16)
        return aad + pad1 + ct + pad2 + struct.pack("<QQ", len(aad), len(ct))

    def encrypt(self, nonce: bytes, data: bytes, aad: bytes) -> bytes:
        ct = _chacha20_xor(self.key, 1, nonce, data)
        tag = _poly1305_mac(self._otk(nonce), self._mac_data(aad, ct))
        return ct + tag

    def decrypt(self, nonce: bytes, data: bytes, aad: bytes) -> bytes:
        if len(data) < 16:
            raise ValueError("ciphertext too short")
        ct, tag = data[:-16], data[-16:]
        exp = _poly1305_mac(self._otk(nonce), self._mac_data(aad, ct))
        if exp != tag:
            raise ValueError("invalid poly1305 tag")
        return _chacha20_xor(self.key, 1, nonce, ct)

def _make_aead(key: bytes):
    try:
        from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305
        return ChaCha20Poly1305(key), "cryptography (C/OpenSSL)"
    except ImportError:
        return _PureChaCha20Poly1305(key), "pure-python"

class SessionCrypto:
    def __init__(self, psk: bytes):
        send_key = blake3_derive_key("rtcmux-v1-client-to-server", psk)
        recv_key = blake3_derive_key("rtcmux-v1-server-to-client", psk)
        self.send_cipher, self.backend = _make_aead(send_key)
        self.recv_cipher, _ = _make_aead(recv_key)
        self.send_salt = os.urandom(4)
        self.send_counter = 0

    def seal(self, plaintext: bytes) -> bytes:
        self.send_counter += 1
        ctr_bytes = struct.pack(">Q", self.send_counter)
        header = MAGIC + self.send_salt + ctr_bytes
        nonce = self.send_salt + ctr_bytes
        ct_tag = self.send_cipher.encrypt(nonce, plaintext, header)
        return header + ct_tag

    def open(self, packet: bytes) -> bytes:
        if len(packet) < 30 or packet[:2] != MAGIC:
            raise ValueError("bad rtcmux packet header")
        header = packet[:14]
        nonce = packet[2:14]
        return self.recv_cipher.decrypt(nonce, packet[14:], header)

def parse_rtcmux_link(link: str) -> dict:
    u = urllib.parse.urlparse(link.strip())
    if u.scheme != "rtcmux":
        raise ValueError(f"Expected rtcmux:// scheme, got '{u.scheme}'")
    psk_hex = (u.username or "").strip()
    psk = bytes.fromhex(psk_hex)
    if len(psk) != 32:
        raise ValueError(f"PSK must be 32 bytes (64 hex chars), got {len(psk)}")
    carrier = (u.hostname or "ktalk").lower()
    if carrier != "ktalk":
        raise ValueError(f"Unsupported carrier '{carrier}' (expected 'ktalk')")
    qs = urllib.parse.parse_qs(u.query)
    rooms = [r.strip() for r in qs.get("room", []) if r.strip()]
    if not rooms:
        raise ValueError("rtcmux:// link has no ?room=<url> parameter")
    display_name = qs.get("name", ["Guest"])[0]
    label = urllib.parse.unquote(u.fragment) if u.fragment else "rtcmux"
    return {
        "psk": psk,
        "rooms": rooms,
        "display_name": display_name,
        "label": label,
    }

def parse_ktalk_room_url(room_url: str) -> Tuple[str, str, str, str]:
    u = urllib.parse.urlparse(room_url.strip())
    if u.scheme not in ("https", "http") or not u.hostname:
        raise ValueError(f"Invalid ktalk room URL: {room_url}")
    segs = [s for s in u.path.split("/") if s]
    if not segs:
        raise ValueError(f"Room URL missing slug: {room_url}")
    slug = segs[0]
    origin = f"{u.scheme}://{u.netloc}"
    return u.hostname, slug, origin, f"{origin}/{slug}"

def encode_target_addr(atype: int, host: str, port: int) -> bytes:
    if atype == 1:
        return b"\x01" + socket.inet_aton(host) + struct.pack(">H", port)
    if atype == 4:
        return b"\x04" + socket.inet_pton(socket.AF_INET6, host) + struct.pack(">H", port)
    hb = host.encode("utf-8")[:255]
    return b"\x03" + bytes([len(hb)]) + hb + struct.pack(">H", port)

def decode_target_addr(buf: bytes, off: int = 0) -> Tuple[int, str, int, int]:
    atype = buf[off]
    if atype == 1:
        host = socket.inet_ntoa(buf[off + 1:off + 5])
        port = struct.unpack(">H", buf[off + 5:off + 7])[0]
        return 1, host, port, 7
    if atype == 4:
        host = socket.inet_ntop(socket.AF_INET6, buf[off + 1:off + 17])
        port = struct.unpack(">H", buf[off + 17:off + 19])[0]
        return 4, host, port, 19
    if atype == 3:
        n = buf[off + 1]
        host = buf[off + 2:off + 2 + n].decode("utf-8", errors="replace")
        port = struct.unpack(">H", buf[off + 2 + n:off + 4 + n])[0]
        return 3, host, port, 4 + n
    raise ValueError(f"Invalid TargetAddr type {atype}")

def wrap_uncoded_shard(mux_frame: bytes) -> bytes:

    return struct.pack(">IBBBH", 0, 0, 1, 0, len(mux_frame)) + mux_frame

def unwrap_shard(raw: bytes) -> Optional[bytes]:
    if len(raw) < 9:
        return None
    _block_id, shard_idx, data_n, _parity_n, orig_len = struct.unpack(">IBBBH", raw[:9])
    if shard_idx >= data_n:
        return None
    payload = raw[9:]
    if orig_len > len(payload):
        return None
    return payload[:orig_len]

class AsyncWS:
    def __init__(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter):
        self.reader = reader
        self.writer = writer
        self._wlock = asyncio.Lock()
        self.closed = False

    @classmethod
    async def connect(cls, url: str, origin: str, subprotocol: Optional[str] = None, timeout: float = 12.0) -> "AsyncWS":
        u = urllib.parse.urlparse(url)
        use_tls = u.scheme == "wss"
        host = u.hostname
        port = u.port or (443 if use_tls else 80)
        path = u.path + (f"?{u.query}" if u.query else "")
        ssl_ctx = ssl.create_default_context() if use_tls else None
        reader, writer = await asyncio.wait_for(
            asyncio.open_connection(host, port, ssl=ssl_ctx, server_hostname=host if use_tls else None),
            timeout=timeout,
        )
        try:
            key = base64.b64encode(os.urandom(16)).decode("ascii")
            proto_hdr = f"Sec-WebSocket-Protocol: {subprotocol}\r\n" if subprotocol else ""
            req = (
                f"GET {path} HTTP/1.1\r\n"
                f"Host: {u.netloc}\r\n"
                f"Upgrade: websocket\r\n"
                f"Connection: Upgrade\r\n"
                f"Sec-WebSocket-Key: {key}\r\n"
                f"Sec-WebSocket-Version: 13\r\n"
                f"{proto_hdr}"
                f"Origin: {origin}\r\n"
                f"User-Agent: {USER_AGENT}\r\n\r\n"
            ).encode("ascii")
            writer.write(req)
            await writer.drain()
            hdr = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=timeout)
            status_line = hdr.split(b"\r\n", 1)[0].decode("latin1")
            if " 101 " not in status_line:
                raise ConnectionError(f"WebSocket upgrade failed: {status_line}")
            return cls(reader, writer)
        except Exception:
            writer.close()
            raise

    async def _send_frame(self, opcode: int, payload: bytes) -> None:
        if self.closed:
            raise ConnectionError("WebSocket closed")
        mask = os.urandom(4)
        n = len(payload)
        hdr = bytearray([0x80 | opcode])
        if n < 126:
            hdr.append(0x80 | n)
        elif n < 65536:
            hdr.append(0x80 | 126)
            hdr.extend(struct.pack("!H", n))
        else:
            hdr.append(0x80 | 127)
            hdr.extend(struct.pack("!Q", n))
        hdr.extend(mask)

        if n:
            pad = (4 - (n % 4)) % 4
            m_full = mask * ((n + pad) // 4)
            xored = (
                int.from_bytes(payload + b"\x00" * pad, "big")
                ^ int.from_bytes(m_full, "big")
            ).to_bytes(n + pad, "big")[:n]
        else:
            xored = b""
        async with self._wlock:
            self.writer.write(bytes(hdr) + xored)
            await self.writer.drain()

    async def send_text(self, text: str) -> None:
        await self._send_frame(0x1, text.encode("utf-8"))

    async def send_ping(self, data: bytes = b"") -> None:
        await self._send_frame(0x9, data)

    async def send_pong(self, data: bytes = b"") -> None:
        await self._send_frame(0xA, data)

    async def recv_text(self, timeout: Optional[float] = None) -> str:
        chunks = []
        while True:
            coro = self.reader.readexactly(2)
            b0, b1 = await (asyncio.wait_for(coro, timeout) if timeout else coro)
            fin = bool(b0 & 0x80)
            op = b0 & 0x0F
            masked = bool(b1 & 0x80)
            length = b1 & 0x7F
            if length == 126:
                length = struct.unpack("!H", await self.reader.readexactly(2))[0]
            elif length == 127:
                length = struct.unpack("!Q", await self.reader.readexactly(8))[0]
            mask_key = await self.reader.readexactly(4) if masked else None
            data = await self.reader.readexactly(length) if length else b""
            if mask_key:
                data = bytes(b ^ mask_key[i & 3] for i, b in enumerate(data))
            if op == 0x9:
                await self.send_pong(data)
                continue
            if op == 0xA:
                continue
            if op == 0x8:
                self.closed = True
                raise EOFError("WebSocket closed by peer")
            chunks.append(data)
            if fin:
                return b"".join(chunks).decode("utf-8", errors="replace")

    async def close(self) -> None:
        if not self.closed:
            self.closed = True
            try:
                self.writer.close()
            except Exception:
                pass

def _xml_attr(xml: str, attr: str) -> Optional[str]:
    m = re.search(rf"(?:^|\s){re.escape(attr)}=['\"]([^'\"]*)['\"]", xml)
    return m.group(1) if m else None

def _http_json_sync(url: str, origin: str, referer: str, body: Optional[dict] = None) -> dict:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(
        url,
        data=data,
        headers={
            "User-Agent": USER_AGENT,
            "Accept": "application/json",
            "Content-Type": "application/json",
            "Origin": origin,
            "Referer": referer,
        },
        method="POST" if data is not None else "GET",
    )
    with urllib.request.urlopen(req, timeout=15) as r:
        return json.loads(r.read().decode("utf-8"))

class KtalkLeg:
    def __init__(self, leg_id: int, name: str, room_url: str, display_name: str, on_packet):
        self.leg_id = leg_id
        self.name = name
        self.room_url = room_url
        self.host, self.slug, self.origin, self.referer = parse_ktalk_room_url(room_url)
        self.display_name = display_name
        self.on_packet = on_packet
        self.up = False
        self.rtt_ms = 50.0
        self.tx_queue: asyncio.Queue[bytes] = asyncio.Queue(maxsize=512)
        self._stop = False

    def enqueue(self, pkt: bytes) -> bool:
        if not self.up:
            return False
        try:
            self.tx_queue.put_nowait(pkt)
            return True
        except asyncio.QueueFull:
            return False

    async def send_async(self, pkt: bytes) -> None:
        if not self.up:
            return
        try:
            await asyncio.wait_for(self.tx_queue.put(pkt), timeout=0.3)
        except asyncio.TimeoutError:
            pass

    async def run(self) -> None:
        backoff = 1.0
        while not self._stop:
            started = time.monotonic()
            try:
                await self._run_once()
            except asyncio.CancelledError:
                break
            except Exception as e:
                print(f"[{self.name}] reconnecting after error: {e}", flush=True)
            self.up = False
            if time.monotonic() - started > 30.0:
                backoff = 1.0
            await asyncio.sleep(backoff)
            backoff = min(backoff * 2.0, 10.0)

    async def _run_once(self) -> None:
        loop = asyncio.get_running_loop()
        room_info = await loop.run_in_executor(
            None, _http_json_sync, f"{self.origin}/api/rooms/{self.slug}", self.origin, self.referer, None
        )
        if not room_info.get("allowAnonymous"):
            raise RuntimeError(f"Room '{self.slug}' does not allow anonymous guests")
        conf_id = room_info["conferenceId"]

        auth = await loop.run_in_executor(
            None,
            _http_json_sync,
            f"{self.origin}/api/authorize/session",
            self.origin,
            self.referer,
            {
                "name": self.display_name,
                "anonymousSecret": os.urandom(16).hex(),
                "consentOnCreate": False,
                "isGuest": False,
            },
        )
        token = auth["token"]

        ws_scheme = "ws" if self.origin.startswith("http://") else "wss"
        xmpp_url = f"{ws_scheme}://{self.host}/jitsi/xmpp-websocket?room={conf_id}&sessionToken={token}"
        xws = await AsyncWS.connect(xmpp_url, self.origin, subprotocol="xmpp")
        colibri_task: Optional[asyncio.Task] = None
        ping_task: Optional[asyncio.Task] = None
        try:
            await xws.send_text("<open xmlns='urn:ietf:params:xml:ns:xmpp-framing' to='meet.jitsi' version='1.0'/>")
            await xws.recv_text(12.0)
            await xws.recv_text(12.0)

            await xws.send_text("<auth xmlns='urn:ietf:params:xml:ns:xmpp-sasl' mechanism='ANONYMOUS'/>")
            sasl = await xws.recv_text(12.0)
            if "<success" not in sasl:
                raise RuntimeError(f"XMPP SASL failed: {sasl[:120]}")

            await xws.send_text("<open xmlns='urn:ietf:params:xml:ns:xmpp-framing' to='meet.jitsi' version='1.0'/>")
            await xws.recv_text(12.0)
            await xws.recv_text(12.0)

            await xws.send_text(
                "<iq id='bind1' type='set' xmlns='jabber:client'><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'/></iq>"
            )
            bind_resp = await xws.recv_text(12.0)
            m_jid = re.search(r"<jid>([^<]+)</jid>", bind_resp)
            if not m_jid:
                raise RuntimeError(f"Missing JID in bind response: {bind_resp[:120]}")
            nick = m_jid.group(1).rsplit("/", 1)[-1]

            await xws.send_text(
                f"<iq id='conf1' to='focus.meet.jitsi' type='set' xmlns='jabber:client'>"
                f"<conference xmlns='http://jitsi.org/protocol/focus' room='{conf_id}@muc.meet.jitsi'/></iq>"
            )
            await xws.send_text(
                f"<presence to='{conf_id}@muc.meet.jitsi/{nick}' xmlns='jabber:client'>"
                f"<x xmlns='http://jabber.org/protocol/muc'/>"
                f"<c xmlns='http://jabber.org/protocol/caps' hash='sha-1' node='https://jitsi.org/jitsi-meet' ver='rtcmux-py-{nick}'/>"
                f"</presence>"
            )
            print(f"[{self.name}] joined MUC ({self.host}/{self.slug}, nick={nick}), waiting for server...", flush=True)

            async def xmpp_pinger():
                seq = 0
                while True:
                    await asyncio.sleep(XMPP_PING_INTERVAL)
                    seq += 1
                    await xws.send_text(
                        f"<iq id='xp{seq}' to='meet.jitsi' type='get' xmlns='jabber:client'>"
                        f"<ping xmlns='urn:xmpp:ping'/></iq>"
                    )

            ping_task = asyncio.create_task(xmpp_pinger())
            bridge_dead = asyncio.Event()
            peer_latch = {"ep": "", "seen": 0.0}

            while not self._stop:
                recv_task = asyncio.create_task(xws.recv_text())
                dead_task = asyncio.create_task(bridge_dead.wait())
                done, pending = await asyncio.wait({recv_task, dead_task}, return_when=asyncio.FIRST_COMPLETED)
                for p in pending:
                    p.cancel()
                if dead_task in done:
                    raise ConnectionError("colibri-ws closed")
                stanza = recv_task.result()

                if "disco#info" in stanza and _xml_attr(stanza, "type") == "get":
                    iq_id = _xml_attr(stanza, "id")
                    iq_from = _xml_attr(stanza, "from")
                    node = _xml_attr(stanza, "node")
                    node_attr = f" node='{node}'" if node else ""
                    if iq_id and iq_from:
                        await xws.send_text(
                            f"<iq id='{iq_id}' to='{iq_from}' type='result' xmlns='jabber:client'>"
                            f"<query xmlns='http://jabber.org/protocol/disco#info'{node_attr}>"
                            "<feature var='urn:xmpp:jingle:1'/><feature var='urn:xmpp:jingle:apps:rtp:1'/>"
                            "<feature var='urn:xmpp:jingle:apps:rtp:audio'/><feature var='urn:xmpp:jingle:apps:rtp:video'/>"
                            "<feature var='urn:xmpp:jingle:apps:dtls:0'/><feature var='urn:xmpp:jingle:transports:ice-udp:1'/>"
                            "<feature var='urn:ietf:rfc:5761'/><feature var='urn:ietf:rfc:5888'/>"
                            "<feature var='http://jitsi.org/tcc'/><feature var='https://jitsi.org/meet/jitsi-meet-source-name'/>"
                            "<feature var='http://jitsi.org/protocol/colibri'/>"
                            "</query></iq>"
                        )
                elif "urn:xmpp:ping" in stanza and _xml_attr(stanza, "type") == "get":
                    iq_id = _xml_attr(stanza, "id")
                    iq_from = _xml_attr(stanza, "from")
                    if iq_id and iq_from:
                        await xws.send_text(f"<iq id='{iq_id}' to='{iq_from}' type='result' xmlns='jabber:client'/>")
                elif "session-initiate" in stanza:
                    iq_id = _xml_attr(stanza, "id")
                    iq_from = _xml_attr(stanza, "from")
                    if iq_id and iq_from:
                        await xws.send_text(f"<iq id='{iq_id}' to='{iq_from}' type='result' xmlns='jabber:client'/>")
                    m_ws = re.search(r"<web-socket[^>]*\burl=['\"](wss?://[^'\"]+)['\"]", stanza)
                    if m_ws:
                        colibri_url = m_ws.group(1).replace("&amp;", "&")
                        if colibri_task:
                            colibri_task.cancel()
                        peer_latch["ep"] = ""
                        colibri_task = asyncio.create_task(
                            self._run_colibri(colibri_url, nick, peer_latch, bridge_dead)
                        )
                elif "session-terminate" in stanza:
                    iq_id = _xml_attr(stanza, "id")
                    iq_from = _xml_attr(stanza, "from")
                    if iq_id and iq_from:
                        await xws.send_text(f"<iq id='{iq_id}' to='{iq_from}' type='result' xmlns='jabber:client'/>")
                    self.up = False
                    if colibri_task:
                        colibri_task.cancel()
                        colibri_task = None
                    print(f"[{self.name}] session-terminate, waiting for peer...", flush=True)
        finally:
            self.up = False
            if ping_task:
                ping_task.cancel()
            if colibri_task:
                colibri_task.cancel()
            await xws.close()

    async def _run_colibri(self, url: str, self_nick: str, peer_latch: dict, bridge_dead: asyncio.Event) -> None:
        cws = None
        try:
            cws = await AsyncWS.connect(url, self.origin)
            self.up = True
            print(f"[{self.name}] colibri-ws UP! Tunnel ready.", flush=True)

            async def tx_loop():
                while True:
                    first = await self.tx_queue.get()
                    batch = bytearray()
                    batch.extend(struct.pack(">H", len(first)))
                    batch.extend(first)

                    while True:
                        try:
                            nxt = self.tx_queue.get_nowait()
                        except asyncio.QueueEmpty:
                            break
                        if len(batch) + 2 + len(nxt) > MAX_BATCH_RAW:
                            await self._send_batch(cws, batch, peer_latch)
                            batch = bytearray()
                        batch.extend(struct.pack(">H", len(nxt)))
                        batch.extend(nxt)
                    if batch:
                        await self._send_batch(cws, batch, peer_latch)

            async def rx_loop():
                while True:
                    txt = await cws.recv_text()
                    try:
                        msg = json.loads(txt)
                    except Exception:
                        continue
                    cls = msg.get("colibriClass")
                    if cls == "EndpointMessage":
                        frm = msg.get("from", "")
                        if frm == self_nick:
                            continue
                        payload = msg.get("msgPayload")
                        if isinstance(payload, dict) and isinstance(payload.get("r"), str):
                            raw = base64.b64decode(payload["r"])
                            if frm:
                                peer_latch["ep"] = frm
                                peer_latch["seen"] = time.monotonic()
                            off = 0
                            while off + 2 <= len(raw):
                                plen = struct.unpack(">H", raw[off:off + 2])[0]
                                off += 2
                                if plen == 0 or off + plen > len(raw):
                                    break
                                self.on_packet(self.leg_id, raw[off:off + plen])
                                off += plen
                    elif cls == "EndpointExpired":
                        if msg.get("endpoint") == peer_latch["ep"]:
                            peer_latch["ep"] = ""

            async def ping_loop():
                while True:
                    await asyncio.sleep(COLIBRI_PING_INTERVAL)
                    await cws.send_ping()

            t_tx = asyncio.create_task(tx_loop())
            t_rx = asyncio.create_task(rx_loop())
            t_pg = asyncio.create_task(ping_loop())
            done, pending = await asyncio.wait({t_tx, t_rx, t_pg}, return_when=asyncio.FIRST_COMPLETED)
            for p in pending:
                p.cancel()
            for d in done:
                exc = d.exception()
                if exc:
                    raise exc
        except asyncio.CancelledError:
            pass
        except Exception as e:
            print(f"[{self.name}] colibri-ws error: {e}", flush=True)
            bridge_dead.set()
        finally:
            self.up = False
            if cws:
                await cws.close()

    @staticmethod
    async def _send_batch(cws: AsyncWS, batch: bytearray, peer_latch: dict) -> None:
        to = peer_latch["ep"] if (peer_latch["ep"] and time.monotonic() - peer_latch["seen"] <= PEER_LATCH_TTL) else ""
        b64 = base64.b64encode(batch).decode("ascii")
        frame = json.dumps({"colibriClass": "EndpointMessage", "to": to, "msgPayload": {"r": b64}}, separators=(",", ":"))
        await cws.send_text(frame)

class StreamState:
    def __init__(self, stream_id: int):
        self.stream_id = stream_id
        self.syn_future: asyncio.Future = asyncio.get_running_loop().create_future()
        self.next_tx_seq = 1
        self.tx_unacked: Dict[int, Tuple[bytes, float, int, bool]] = {}
        self.tx_space = asyncio.Event()
        self.tx_space.set()
        self.fin_sent = False

        self.next_rx_seq = 1
        self.rx_ooo: Dict[int, bytes] = {}
        self.rx_fin_seq: Optional[int] = None
        self.rx_unacked_count = 0
        self.rx_queue: asyncio.Queue[Optional[bytes]] = asyncio.Queue(maxsize=512)
        self.eof_pushed = False
        self.closed = False

    def build_sack_bits(self) -> int:
        bits = 0
        for seq in self.rx_ooo:
            if seq > self.next_rx_seq:
                d = seq - self.next_rx_seq
                if 1 <= d <= 64:
                    bits |= 1 << (d - 1)
        return bits

    def is_done(self) -> bool:
        return self.eof_pushed and self.fin_sent and not self.tx_unacked

class TunnelClient:
    def __init__(self, psk: bytes, rooms: List[str], display_name: str):
        self.crypto = SessionCrypto(psk)
        self.legs: List[KtalkLeg] = [
            KtalkLeg(i, f"ktalk-{i + 1}", url, display_name, self._on_raw_packet)
            for i, url in enumerate(rooms)
        ]
        self.rr_cursor = 0
        self.next_stream_id = 1
        self.streams: Dict[int, StreamState] = {}
        self.udp_flows: Dict[int, asyncio.Queue] = {}
        self.next_udp_flow = 1

    def _pick_leg(self, priority: bool = False) -> Optional[KtalkLeg]:
        up_legs = [l for l in self.legs if l.up]
        if not up_legs:
            return None
        if priority or len(up_legs) == 1:
            return min(up_legs, key=lambda l: l.rtt_ms)
        leg = up_legs[self.rr_cursor % len(up_legs)]
        self.rr_cursor += 1
        return leg

    def min_rtt_sec(self) -> float:
        up = [l.rtt_ms for l in self.legs if l.up]
        return (min(up) / 1000.0) if up else 0.1

    async def send_frame(self, mux_frame: bytes, priority: bool = False, leg: Optional[KtalkLeg] = None) -> None:
        target_leg = leg or self._pick_leg(priority=priority)
        if target_leg is None:
            return
        sealed = self.crypto.seal(wrap_uncoded_shard(mux_frame))
        await target_leg.send_async(sealed)

    def send_frame_nowait(self, mux_frame: bytes, priority: bool = False, leg: Optional[KtalkLeg] = None) -> None:
        target_leg = leg or self._pick_leg(priority=priority)
        if target_leg is None:
            return
        sealed = self.crypto.seal(wrap_uncoded_shard(mux_frame))
        target_leg.enqueue(sealed)

    def _on_raw_packet(self, leg_id: int, pkt: bytes) -> None:
        try:
            plain = self.crypto.open(pkt)
            raw_frame = unwrap_shard(plain)
            if not raw_frame:
                return
            self._handle_frame(leg_id, raw_frame)
        except Exception:
            pass

    def _handle_frame(self, leg_id: int, raw: bytes) -> None:
        ft = raw[0]
        body = raw[1:]
        if ft == FT_LEG_PING and len(body) >= 9:
            lid = body[0]
            ts = struct.unpack(">Q", body[1:9])[0]
            pong = struct.pack(">BBQI", FT_LEG_PONG, lid, ts, 0)
            self.send_frame_nowait(pong, priority=True, leg=self.legs[leg_id])
        elif ft == FT_LEG_PONG and len(body) >= 13:
            ts = struct.unpack(">Q", body[1:9])[0]
            now_us = int(time.time() * 1_000_000)
            if now_us > ts:
                rtt = (now_us - ts) / 1000.0
                if rtt < 10_000:
                    leg = self.legs[leg_id]
                    leg.rtt_ms = rtt if leg.rtt_ms == 50.0 else (leg.rtt_ms * 0.8 + rtt * 0.2)
        elif ft == FT_STREAM_SYN_ACK and len(body) >= 5:
            sid = struct.unpack(">I", body[:4])[0]
            ok = body[4] != 0
            st = self.streams.get(sid)
            if st and not st.syn_future.done():
                st.syn_future.set_result(ok)
        elif ft == FT_STREAM_DATA and len(body) >= 8:
            sid, seq = struct.unpack(">II", body[:8])
            payload = body[8:]
            st = self.streams.get(sid)
            if not st:
                return
            if seq == st.next_rx_seq:
                self._push_rx(st, payload)
                st.next_rx_seq = (st.next_rx_seq + 1) & 0xFFFFFFFF or 1
                while st.next_rx_seq in st.rx_ooo:
                    nxt = st.rx_ooo.pop(st.next_rx_seq)
                    self._push_rx(st, nxt)
                    st.next_rx_seq = (st.next_rx_seq + 1) & 0xFFFFFFFF or 1
            elif seq > st.next_rx_seq and len(st.rx_ooo) < 1024:
                st.rx_ooo[seq] = payload

            if st.rx_fin_seq is not None and st.next_rx_seq == st.rx_fin_seq and not st.eof_pushed:
                st.next_rx_seq = (st.next_rx_seq + 1) & 0xFFFFFFFF or 1
                st.eof_pushed = True
                self._push_rx(st, None)

            st.rx_unacked_count += 1
            if st.rx_unacked_count >= 4 or st.eof_pushed:
                st.rx_unacked_count = 0
                ack = struct.pack(">BIIQI", FT_STREAM_ACK, sid, st.next_rx_seq, st.build_sack_bits(), STREAM_RWND)
                self.send_frame_nowait(ack, priority=True)
            if st.is_done():
                self.streams.pop(sid, None)
        elif ft == FT_STREAM_FIN and len(body) >= 8:
            sid, seq = struct.unpack(">II", body[:8])
            st = self.streams.get(sid)
            if not st:
                return
            st.rx_fin_seq = seq
            if st.next_rx_seq == seq and not st.eof_pushed:
                st.next_rx_seq = (st.next_rx_seq + 1) & 0xFFFFFFFF or 1
                st.eof_pushed = True
                self._push_rx(st, None)
            ack = struct.pack(">BIIQI", FT_STREAM_ACK, sid, st.next_rx_seq, st.build_sack_bits(), STREAM_RWND)
            self.send_frame_nowait(ack, priority=True)
            if st.is_done():
                self.streams.pop(sid, None)
        elif ft == FT_STREAM_ACK and len(body) >= 20:
            sid, ack_seq, sack_bits, _rwnd = struct.unpack(">IIQI", body[:20])
            st = self.streams.get(sid)
            if not st:
                return
            for s in list(st.tx_unacked.keys()):
                if s < ack_seq:
                    del st.tx_unacked[s]
            if sack_bits:
                for bit in range(64):
                    if sack_bits & (1 << bit):
                        s = ack_seq + 1 + bit
                        if s in st.tx_unacked:
                            f, t, r, _ = st.tx_unacked[s]
                            st.tx_unacked[s] = (f, t, r, True)
            if len(st.tx_unacked) < MAX_INFLIGHT_PKTS:
                st.tx_space.set()
            if st.is_done():
                self.streams.pop(sid, None)
        elif ft == FT_STREAM_RST and len(body) >= 4:
            sid = struct.unpack(">I", body[:4])[0]
            st = self.streams.pop(sid, None)
            if st:
                st.closed = True
                if not st.syn_future.done():
                    st.syn_future.set_result(False)
                if not st.eof_pushed:
                    st.eof_pushed = True
                    self._push_rx(st, None)
        elif ft == FT_UDP_DATA and len(body) >= 5:
            fid = struct.unpack(">I", body[:4])[0]
            q = self.udp_flows.get(fid)
            if q:
                try:
                    atype, host, port, used = decode_target_addr(body, 4)
                    payload = body[4 + used:]
                    q.put_nowait((atype, host, port, payload))
                except Exception:
                    pass

    @staticmethod
    def _push_rx(st: StreamState, item: Optional[bytes]) -> None:
        try:
            st.rx_queue.put_nowait(item)
        except asyncio.QueueFull:
            pass

    async def open_stream(self, atype: int, host: str, port: int) -> StreamState:
        if not any(l.up for l in self.legs):
            raise ConnectionError("No Kontur.Talk carrier leg is UP yet")
        sid = self.next_stream_id
        self.next_stream_id += 2
        st = StreamState(sid)
        self.streams[sid] = st
        syn = struct.pack(">BI", FT_STREAM_SYN, sid) + encode_target_addr(atype, host, port)
        await self.send_frame(syn, priority=True)
        try:
            ok = await asyncio.wait_for(st.syn_future, timeout=10.0)
        except asyncio.TimeoutError:
            self.streams.pop(sid, None)
            raise TimeoutError("StreamSynAck timeout")
        if not ok:
            self.streams.pop(sid, None)
            raise ConnectionRefusedError(f"Remote refused {host}:{port}")
        return st

    async def write_stream(self, st: StreamState, data: bytes) -> None:
        off = 0
        while off < len(data):
            if st.closed:
                raise ConnectionError("stream reset")
            while len(st.tx_unacked) >= MAX_INFLIGHT_PKTS and not st.closed:
                st.tx_space.clear()
                try:
                    await asyncio.wait_for(st.tx_space.wait(), timeout=0.05)
                except asyncio.TimeoutError:
                    pass
            chunk = data[off:off + MAX_STREAM_CHUNK]
            off += len(chunk)
            seq = st.next_tx_seq
            st.next_tx_seq = (st.next_tx_seq + 1) & 0xFFFFFFFF or 1
            frame = struct.pack(">BII", FT_STREAM_DATA, st.stream_id, seq) + chunk
            st.tx_unacked[seq] = (frame, time.monotonic(), 0, False)
            await self.send_frame(frame)

    async def finish_stream(self, st: StreamState) -> None:
        if st.fin_sent or st.closed:
            return
        st.fin_sent = True
        seq = st.next_tx_seq
        st.next_tx_seq = (st.next_tx_seq + 1) & 0xFFFFFFFF or 1
        frame = struct.pack(">BII", FT_STREAM_FIN, st.stream_id, seq)
        st.tx_unacked[seq] = (frame, time.monotonic(), 0, False)
        await self.send_frame(frame, priority=True)

    async def reset_stream(self, sid: int) -> None:
        st = self.streams.pop(sid, None)
        if st:
            st.closed = True
        await self.send_frame(struct.pack(">BI", FT_STREAM_RST, sid), priority=True)

    async def maintenance_loop(self) -> None:
        last_ping = 0.0
        while True:
            await asyncio.sleep(0.03)
            now = time.monotonic()

            if now - last_ping >= 2.0:
                last_ping = now
                ts_us = int(time.time() * 1_000_000)
                for leg in self.legs:
                    if leg.up:
                        self.send_frame_nowait(
                            struct.pack(">BBQ", FT_LEG_PING, leg.leg_id, ts_us),
                            priority=True,
                            leg=leg,
                        )

            base_rto = min(max(self.min_rtt_sec() * 4.0, 0.35), 3.0)
            for sid, st in list(self.streams.items()):
                if st.rx_unacked_count > 0:
                    st.rx_unacked_count = 0
                    ack = struct.pack(">BIIQI", FT_STREAM_ACK, sid, st.next_rx_seq, st.build_sack_bits(), STREAM_RWND)
                    self.send_frame_nowait(ack, priority=True)
                for seq, (frame, sent_at, retries, sacked) in list(st.tx_unacked.items()):
                    if not sacked and now - sent_at >= base_rto * (1 + min(retries, 4)):
                        if retries >= 20:
                            await self.reset_stream(sid)
                            break
                        st.tx_unacked[seq] = (frame, now, retries + 1, False)
                        self.send_frame_nowait(frame)

async def handle_socks5_client(reader: asyncio.StreamReader, writer: asyncio.StreamWriter, tunnel: TunnelClient) -> None:
    try:
        ver, nmethods = await asyncio.wait_for(reader.readexactly(2), timeout=10.0)
        if ver != 5:
            return
        await reader.readexactly(nmethods)
        writer.write(b"\x05\x00")
        await writer.drain()

        ver, cmd, _rsv, atyp = await asyncio.wait_for(reader.readexactly(4), timeout=10.0)
        if ver != 5:
            return
        if atyp == 1:
            host = socket.inet_ntoa(await reader.readexactly(4))
        elif atyp == 3:
            n = (await reader.readexactly(1))[0]
            host = (await reader.readexactly(n)).decode("utf-8", errors="replace")
        elif atyp == 4:
            host = socket.inet_ntop(socket.AF_INET6, await reader.readexactly(16))
        else:
            writer.write(b"\x05\x08\x00\x01\x00\x00\x00\x00\x00\x00")
            await writer.drain()
            return
        port = struct.unpack(">H", await reader.readexactly(2))[0]

        if cmd == 1:
            try:
                st = await tunnel.open_stream(atyp, host, port)
            except Exception:
                writer.write(b"\x05\x05\x00\x01\x00\x00\x00\x00\x00\x00")
                await writer.drain()
                return
            writer.write(b"\x05\x00\x00\x01\x00\x00\x00\x00\x00\x00")
            await writer.drain()

            async def tcp_to_mux():
                try:
                    while True:
                        chunk = await reader.read(32768)
                        if not chunk:
                            break
                        await tunnel.write_stream(st, chunk)
                except Exception:
                    pass
                finally:
                    await tunnel.finish_stream(st)

            async def mux_to_tcp():
                try:
                    while True:
                        chunk = await st.rx_queue.get()
                        if chunk is None:
                            break
                        writer.write(chunk)
                        await writer.drain()
                except Exception:
                    pass
                finally:
                    try:
                        if writer.can_write_eof():
                            writer.write_eof()
                    except Exception:
                        pass

            await asyncio.gather(tcp_to_mux(), mux_to_tcp())

        elif cmd == 3:
            loop = asyncio.get_running_loop()
            flow_id = tunnel.next_udp_flow
            tunnel.next_udp_flow += 1
            rx_q: asyncio.Queue = asyncio.Queue(maxsize=256)
            tunnel.udp_flows[flow_id] = rx_q
            client_udp_addr = {"addr": None}

            class UdpRelayProto(asyncio.DatagramProtocol):
                def connection_made(self, transport):
                    self.transport = transport

                def datagram_received(self, data: bytes, addr):
                    if len(data) < 7 or data[2] != 0:
                        return
                    client_udp_addr["addr"] = addr
                    try:
                        u_atyp, u_host, u_port, used = decode_target_addr(data, 3)
                        payload = data[3 + used:]
                        frame = struct.pack(">BI", FT_UDP_DATA, flow_id) + encode_target_addr(u_atyp, u_host, u_port) + payload
                        tunnel.send_frame_nowait(frame)
                    except Exception:
                        pass

            bind_ip = writer.get_extra_info("sockname")[0]
            transport, _ = await loop.create_datagram_endpoint(UdpRelayProto, local_addr=(bind_ip, 0))
            udp_port = transport.get_extra_info("sockname")[1]
            ip_obj = ipaddress.ip_address(bind_ip)
            if ip_obj.version == 4:
                writer.write(b"\x05\x00\x00\x01" + ip_obj.packed + struct.pack(">H", udp_port))
            else:
                writer.write(b"\x05\x00\x00\x04" + ip_obj.packed + struct.pack(">H", udp_port))
            await writer.drain()

            async def udp_rx_pump():
                while True:
                    u_atyp, u_host, u_port, payload = await rx_q.get()
                    if client_udp_addr["addr"]:
                        pkt = b"\x00\x00\x00" + encode_target_addr(u_atyp, u_host, u_port) + payload
                        transport.sendto(pkt, client_udp_addr["addr"])

            pump_task = asyncio.create_task(udp_rx_pump())
            try:
                while await reader.read(64):
                    pass
            finally:
                pump_task.cancel()
                transport.close()
                tunnel.udp_flows.pop(flow_id, None)
                tunnel.send_frame_nowait(struct.pack(">BI", FT_UDP_CLOSE, flow_id), priority=True)
        else:
            writer.write(b"\x05\x07\x00\x01\x00\x00\x00\x00\x00\x00")
            await writer.drain()
    except Exception:
        pass
    finally:
        try:
            writer.close()
        except Exception:
            pass

async def run_client(link: str, listen: str) -> None:
    cfg = parse_rtcmux_link(link)
    tunnel = TunnelClient(cfg["psk"], cfg["rooms"], cfg["display_name"])
    print(f"rtcmux Termux client ({cfg['label']}) | legs={len(cfg['rooms'])} | crypto={tunnel.crypto.backend}", flush=True)
    if tunnel.crypto.backend == "pure-python":
        print("Tip: run 'pkg install python-cryptography' in Termux for 20x higher speed!", flush=True)

    host, port_s = listen.rsplit(":", 1)
    server = await asyncio.start_server(lambda r, w: handle_socks5_client(r, w, tunnel), host, int(port_s))
    print(f"SOCKS5 (TCP+UDP) listening on {host}:{port_s}", flush=True)

    tasks = [asyncio.create_task(leg.run()) for leg in tunnel.legs]
    tasks.append(asyncio.create_task(tunnel.maintenance_loop()))
    async with server:
        await asyncio.gather(*tasks)

def main() -> None:
    p = argparse.ArgumentParser(description="rtcmux Termux Python SOCKS5 client")
    p.add_argument("link", help="Shareable rtcmux://... URI")
    p.add_argument("-l", "--listen", default="127.0.0.1:1080", help="Local SOCKS5 bind address (default: 127.0.0.1:1080)")
    args = p.parse_args()
    try:
        asyncio.run(run_client(args.link, args.listen))
    except KeyboardInterrupt:
        print("\nStopped.")

if __name__ == "__main__":
    main()
