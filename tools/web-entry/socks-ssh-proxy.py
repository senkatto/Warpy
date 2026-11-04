#!/usr/bin/env python3
"""Connect only to the Timeweb SSH endpoint through the existing local WARP."""
import os
import select
import socket
import struct
import sys


def receive(sock, size):
    result = b""
    while len(result) < size:
        part = sock.recv(size - len(result))
        if not part:
            raise ConnectionError("SOCKS connection closed")
        result += part
    return result


family, target = {
    "premium46": (socket.AF_INET6, "2a03:6f00:6:1::b972:f54b"),
    "bitrix360": (socket.AF_INET, "185.114.245.110"),
}[sys.argv[1] if len(sys.argv) > 1 else "premium46"]

with socket.create_connection(("127.0.0.1", 40000), timeout=20) as connection:
    connection.sendall(b"\x05\x01\x00")
    if receive(connection, 2) != b"\x05\x00":
        raise ConnectionError("WARP SOCKS authentication failed")
    address_type = b"\x04" if family == socket.AF_INET6 else b"\x01"
    connection.sendall(b"\x05\x01\x00" + address_type + socket.inet_pton(family, target) + struct.pack("!H", 22))
    answer = receive(connection, 4)
    if answer[1] != 0:
        raise ConnectionError("WARP SOCKS connection rejected")
    address_size = {1: 4, 4: 16}.get(answer[3])
    if answer[3] == 3:
        address_size = receive(connection, 1)[0]
    receive(connection, address_size + 2)
    # Complete the server-first SSH greeting before relaying buffered input.
    greeting = b""
    while not greeting.endswith(b"\n"):
        greeting += receive(connection, 1)
    os.write(1, greeting)
    connection.settimeout(None)
    while True:
        ready, _, _ = select.select([connection, 0], [], [])
        if connection in ready:
            data = connection.recv(65536)
            if not data:
                break
            remaining = memoryview(data)
            while remaining:
                remaining = remaining[os.write(1, remaining):]
        if 0 in ready:
            data = os.read(0, 65536)
            if not data:
                break
            connection.sendall(data)
