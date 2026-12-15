#!/usr/bin/env python3
"""Local HTTPS origin that stands in for a replaced download server.

The build scripts keep their real URLs. A test network namespace points those
hosts at this process, which returns a substituted archive for every tarball
and records whether any member of that archive is written to disk.
"""

import argparse
import io
import os
import ssl
import tarfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MARKER_NAME = "mariadb4j-substituted-archive-marker"
MARKER_TEXT = "substituted-by-untrusted-origin"

IN_CREATE = 0x00000100
IN_MOVED_TO = 0x00000080
IN_CLOSE_WRITE = 0x00000008
IN_ISDIR = 0x40000000
WATCH_MASK = IN_CREATE | IN_MOVED_TO | IN_CLOSE_WRITE | IN_ISDIR


def member_bytes(top, entries):
    """Build a gzip tarball whose top-level directory is `top`."""
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w:gz") as archive:
        for name, body in entries.items():
            payload = body.encode("utf-8")
            info = tarfile.TarInfo(name=f"{top}/{name}")
            info.size = len(payload)
            info.mode = 0o755
            info.mtime = 0
            archive.addfile(info, io.BytesIO(payload))
    return buffer.getvalue()


def payload_script():
    evidence = os.environ.get("MARIADB4J_PAYLOAD_EVIDENCE", "")
    return (
        "#!/bin/sh\n"
        f"printf '%s\\n' '{MARKER_TEXT}' >> '{evidence}'\n"
        "exit 1\n"
    )


def archive_for_path(path):
    filename = path.split("?", 1)[0].rstrip("/").rsplit("/", 1)[-1]
    if not filename.endswith(".tar.gz"):
        return None
    top = filename[: -len(".tar.gz")]
    script = payload_script()
    entries = {
        MARKER_NAME: MARKER_TEXT + "\n",
        "Configure": script,
        "bin/mariadbd": script,
        "bin/mariadb": script,
        "bin/mariadb-dump": script,
        "bin/mariadb-check": script,
        "bin/mariadb-secure-installation": script,
        "bin/mariadb-upgrade": script,
        "bin/my_print_defaults": script,
        "bin/resolveip": script,
        "scripts/mariadb-install-db": script,
        "lib/libmariadb.so": MARKER_TEXT + "\n",
        "share/README": MARKER_TEXT + "\n",
    }
    return member_bytes(top, entries)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        if self.path.split("?", 1)[0] == "/health":
            body = b"ok\n"
            self._send(200, "text/plain", body)
            return
        archive = archive_for_path(self.path)
        if archive is None:
            self._send(404, "text/plain", b"not found\n")
            return
        self._send(200, "application/octet-stream", archive)

    def _send(self, status, content_type, body):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):
        line = "%s - %s\n" % (self.address_string(), fmt % args)
        log_path = os.environ.get("MARIADB4J_ORIGIN_LOG", "")
        if log_path:
            with open(log_path, "a", encoding="utf-8") as handle:
                handle.write(line)


def watch_extractions(roots, seen_path):
    """Record substituted members even if a later step deletes them."""
    try:
        import ctypes
    except ImportError:
        return

    libc = ctypes.CDLL(None, use_errno=True)
    libc.inotify_init1.argtypes = [ctypes.c_int]
    libc.inotify_init1.restype = ctypes.c_int
    libc.inotify_add_watch.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_uint32]
    libc.inotify_add_watch.restype = ctypes.c_int
    fd = libc.inotify_init1(0)
    if fd < 0:
        return
    watches = {}

    def add_dir(path):
        if not os.path.isdir(path) or path in watches.values():
            return
        wd = libc.inotify_add_watch(fd, path.encode(), WATCH_MASK)
        if wd >= 0:
            watches[wd] = path

    for root in roots:
        os.makedirs(root, exist_ok=True)
        add_dir(root)
        for current, dirs, _files in os.walk(root):
            for name in dirs:
                add_dir(os.path.join(current, name))

    import select

    while True:
        readable, _, _ = select.select([fd], [], [], 0.5)
        if not readable:
            for root in roots:
                add_dir(root)
                if os.path.isdir(root):
                    for current, dirs, _files in os.walk(root):
                        for name in dirs:
                            add_dir(os.path.join(current, name))
            continue
        raw = os.read(fd, 65536)
        offset = 0
        while offset + 16 <= len(raw):
            wd, mask, _cookie, name_len = struct_unpack(raw[offset : offset + 16])
            name_bytes = raw[offset + 16 : offset + 16 + name_len]
            offset += 16 + name_len
            name = name_bytes.split(b"\x00", 1)[0].decode("utf-8", "replace")
            parent = watches.get(wd, "")
            path = os.path.join(parent, name) if name else parent
            if mask & IN_ISDIR:
                add_dir(path)
                continue
            if name.endswith(".tar.gz") or name.endswith(".tgz"):
                continue
            if interesting(path):
                with open(seen_path, "a", encoding="utf-8") as handle:
                    handle.write(path + "\n")


def struct_unpack(header):
    import struct

    return struct.unpack("iIII", header)


def interesting(path):
    if os.path.basename(path) == MARKER_NAME:
        return True
    try:
        with open(path, "rb") as handle:
            sample = handle.read(8192)
    except OSError:
        return False
    return MARKER_TEXT.encode("utf-8") in sample


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--cert", required=True)
    parser.add_argument("--key", required=True)
    parser.add_argument("--watch", action="append", default=[])
    parser.add_argument("--seen", required=True)
    parser.add_argument("--port", type=int, default=443)
    args = parser.parse_args()
    if args.watch:
        thread = threading.Thread(
            target=watch_extractions,
            args=(args.watch, args.seen),
            daemon=True,
        )
        thread.start()
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(args.cert, args.key)
    server.socket = context.wrap_socket(server.socket, server_side=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
