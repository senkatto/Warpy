# Warpy Gecko core builds

The cores keep their pinned Hiddify revisions and gain the outbound UDP packet adapter from [sing-quic v0.7.1](https://github.com/SagerNet/sing-quic/blob/v0.7.1/hysteria2/gecko.go) under GPL-3.0-or-later. The adapter uses the upstream packet size defaults of 512 and 1200 bytes. Existing Salamander connections use the original path.

Use Go 1.25.6, Python 3 and fresh checkouts with all submodules initialized. Run the patch script once in the checkout root. It fetches versioned Go modules into the module cache and edits only the build checkout. Keep Go checksum verification enabled.

## Windows

Use [hiddify-sing-box at d7555775](https://github.com/hiddify/hiddify-sing-box/tree/d75557751415634cff6a8b101360d219404a60af) on Windows amd64. Set `WARPY` to the Warpy source directory.

```powershell
python "$env:WARPY/tools/gecko/prepare.py" windows
$env:CGO_ENABLED = "0"
go build -tags 'with_gvisor,with_quic,with_dhcp,with_wireguard,with_utls,with_acme,with_clash_api,with_ccm,with_ocm,with_naive_outbound,with_purego,with_awg' -trimpath -ldflags '-w -s -checklinkname=0 -buildid=' -o sing-box.exe ./cmd/sing-box
```

The packaged binary and Cronet library are listed in [Windows provenance](../../desktop-tauri/src-tauri/bin/CORE_PROVENANCE.md). Recheck the file size and SHA-256 against the pins in `vpn_engine.rs` before bundling.

## Android

Use [Hiddify Core at c9d6f0f0](https://github.com/hiddify/hiddify-core/tree/c9d6f0f00b2eda34e4fb71863e4e0a62b3e931a0) with the submodule and tool versions in [Android provenance](../../app/libs/CORE_PROVENANCE.md). Set the Android SDK, NDK, JDK and gomobile paths as for the original core.

```powershell
python "$env:WARPY/tools/gecko/prepare.py" android
$env:CGO_LDFLAGS = "-Wl,-z,max-page-size=16384"
gomobile bind -androidapi 23 -javapkg com.hiddify.core -libname hiddify-core -tags 'with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,with_grpc,with_awg,tfogo_checklinkname0,with_naive_outbound,with_conntrack' -trimpath -ldflags '-w -s -checklinkname=0 -buildid=' -target android/arm64 -o gecko.aar github.com/sagernet/sing-box/experimental/libbox ./platform/mobile
```

Verify the AAR hash in `app/build.gradle.kts` and check for the arm64 native library. Test both obfuscation modes with a real server before releasing either binary. Do not include private profiles in the checkout.
