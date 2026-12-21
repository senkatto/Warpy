"""Apply the Gecko packet adapter to a fresh Hiddify checkout in a build directory."""
import argparse
import json
from pathlib import Path
import shutil
import subprocess


def module(version):
    info = json.loads(subprocess.check_output(
        ["go", "mod", "download", "-json", "github.com/sagernet/sing-quic@" + version]
    ))
    if version == "v0.7.1" and info["Sum"] != "h1:ok17FkP6sqq6Fzwe3tJ+M49rW2rKo0Qo/FWaLfU5d0Y=":
        raise ValueError("unexpected upstream sing-quic checksum")
    return Path(info["Dir"])


def retarget(base, box, version):
    dst = base / "warpy-sing-quic"
    if "github.com/sagernet/sing-quic " + version not in (base / "go.mod").read_text():
        raise ValueError("unexpected sing-quic version")
    upstream = module("v0.7.1")
    shutil.copytree(module(version), dst)
    with (base / "go.mod").open("a") as mod:
        mod.write("\nreplace github.com/sagernet/sing-quic => ./warpy-sing-quic\n")
    hy = dst / "hysteria2"
    source = (upstream / "hysteria2/gecko.go").read_text()
    # Only the net.PacketConn implementation is used by these two revisions.
    if "type GeckoConn struct" not in source:
        raise ValueError("unexpected Gecko source layout")
    (hy / "gecko.go").write_text(source.split("type GeckoConn struct")[0].rstrip()+"\n")

    def patch(file, changes):
        code = file.read_text()
        for old, new in changes:
            if code.count(old) != 1:
                raise ValueError(f"unexpected source in {file}: {old}")
            code = code.replace(old, new)
        file.chmod(0o644)
        file.write_text(code)
        subprocess.run(["gofmt", "-w", str(file)],check=True)
    patch(hy / "client.go", [
        ("SalamanderPassword string", "SalamanderPassword string\nGeckoPassword string"),
        ("salamanderPassword string", "salamanderPassword string\ngeckoPassword string"),
        ("salamanderPassword: options.SalamanderPassword,", "salamanderPassword: options.SalamanderPassword,\ngeckoPassword: options.GeckoPassword,"),
        ('if c.salamanderPassword != "" {', 'if c.geckoPassword != "" {\npacketConn = NewGeckoConn(packetConn, []byte(c.geckoPassword), geckoDefaultMinPacketSize, geckoDefaultMaxPacketSize)\n} else if c.salamanderPassword != "" {')
    ])
    patch(box / "protocol/hysteria2/outbound.go", [
        ("var salamanderPassword string","var salamanderPassword, geckoPassword string"),
        ("case hysteria2.ObfsTypeSalamander:", "case hysteria2.ObfsTypeGecko:\ngeckoPassword = options.Obfs.Password\ncase hysteria2.ObfsTypeSalamander:"),
        ("SalamanderPassword: salamanderPassword,", "SalamanderPassword: salamanderPassword,\nGeckoPassword: geckoPassword,")
    ])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("platform", choices=("android", "windows"))
    root = Path.cwd()
    if parser.parse_args().platform == "android":
        retarget(root, root / "hiddify-sing-box", "v0.6.0-beta.11")
    else:
        retarget(root, root, "v0.6.2-0.20260412143638-8f65b6be7cd6")
