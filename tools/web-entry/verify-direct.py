#!/usr/bin/env python3
"""Verify the web entry over physical Windows Ethernet, leaving VPN connected."""
import hashlib
import http.client
import json
import socket
import ssl
import struct
import time

TARGET = '185.114.245.75'
HOST = 'auroom.one'


def request(path, method='GET', headers=None, host=HOST, tls=True):
    started = time.monotonic()
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.IPPROTO_IP, 31, struct.pack('!I', 15))
    sock.bind(('192.168.1.2', 0))
    sock.settimeout(20)
    sock.connect((TARGET, 443 if tls else 80))
    if tls:
        sock = ssl.create_default_context().wrap_socket(sock, server_hostname=host)
    connection = http.client.HTTPConnection(host)
    connection.sock = sock
    connection.request(method, path, headers={'Host': host, **(headers or {})})
    response = connection.getresponse()
    body = response.read()
    result = {'path': path, 'method': method, 'status': response.status,
              'bytes': len(body), 'seconds': round(time.monotonic() - started, 3),
              'type': response.getheader('Content-Type'),
              'location': response.getheader('Location'),
              'sha256': hashlib.sha256(body).hexdigest()}
    connection.close()
    return result, body


if __name__ == '__main__':
    paths = ['/', '/assets/styles-5CIOW4GP.css', '/assets/client-GGQNYSRH.js',
             '/images/auroom-logo.png', '/fonts/manrope-cyrillic.woff2',
             '/shkafy-kupe-vstraivaemye/', '/contact-us/',
             '/robots.txt', '/sitemap.xml', '/__missing_web_entry_check__']
    for path in paths:
        print(json.dumps(request(path)[0], ensure_ascii=False))
    print(json.dumps(request('/', method='HEAD')[0]))
    print(json.dumps(request('/contact-us/?entry-check=1', tls=False)[0]))
    print(json.dumps(request('/', host='www.auroom.one')[0]))
