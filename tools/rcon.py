"""Minimal RCON client for the dev server / worker.

usage: python tools/rcon.py [--port 25575] [--password dcgdev] "command" ["command" ...]
"""
import argparse
import socket
import struct
import sys


def packet(req_id: int, kind: int, body: str) -> bytes:
    payload = struct.pack("<ii", req_id, kind) + body.encode("utf-8") + b"\x00\x00"
    return struct.pack("<i", len(payload)) + payload


def read_packet(sock: socket.socket):
    def recv_exact(n):
        buf = b""
        while len(buf) < n:
            chunk = sock.recv(n - len(buf))
            if not chunk:
                raise ConnectionError("rcon connection closed")
            buf += chunk
        return buf

    (length,) = struct.unpack("<i", recv_exact(4))
    data = recv_exact(length)
    req_id, kind = struct.unpack("<ii", data[:8])
    return req_id, kind, data[8:-2].decode("utf-8", "replace")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=25575)
    ap.add_argument("--password", default="dcgdev")
    ap.add_argument("--timeout", type=float, default=600)
    ap.add_argument("commands", nargs="+")
    args = ap.parse_args()
    with socket.create_connection((args.host, args.port), timeout=args.timeout) as s:
        s.sendall(packet(1, 3, args.password))
        req_id, _, _ = read_packet(s)
        if req_id == -1:
            sys.exit("rcon auth failed")
        for i, cmd in enumerate(args.commands, start=2):
            s.sendall(packet(i, 2, cmd))
            _, _, body = read_packet(s)
            print(f"> {cmd}\n{body}")


if __name__ == "__main__":
    main()
