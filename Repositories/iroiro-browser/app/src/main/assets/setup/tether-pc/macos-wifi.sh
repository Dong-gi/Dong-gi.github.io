#!/bin/bash
# Start Wi-Fi Tether on macOS -- PC side of the Web app's tethering.
# See README.txt in the same zip for setup and downloads. Stop with Ctrl+C.
# Comments stay in English like windows-wifi.bat, which must be ASCII-only (cmd.exe reads it in the console code page).
# Prerequisites:
#   - Mac connected to the phone's Wi-Fi Direct hotspot (192.168.49.x, SSID DIRECT-UT-...)
#   - On the phone: turn on Tethering in Web (menu > Tethering, or the Tethering quick-settings tile)
#   - tun2proxy (macOS binary, arm64 or x86_64, renamed from tun2proxy-bin) in the same folder (see README.txt)
#   - Root (TUN interface creation requires it): run `sudo bash macos-wifi.sh`. Started without sudo,
#     it re-runs itself under sudo.

DIR="$(cd "$(dirname "$0")" && pwd)"

# --- Auto-elevate to root ---
# This used to only print "Run with sudo" and exit, which contradicted both the
# comment above it and the README. Worse, a bare `exit` returns 0, so the failure
# looked like success to anything calling this script.
# "$@" is forwarded so an explicit port survives the re-exec.
# /bin/bash runs the file explicitly: a script saved without the executable bit
# (downloaded, unzipped, copied from Windows) made "sudo $0" fail with
# "command not found" even though "bash macos-wifi.sh" had worked.
if [ "$(id -u)" -ne 0 ]; then
    echo "Re-running with sudo..."
    exec sudo /bin/bash "$0" "$@"
fi

# --- SOCKS5 port is fixed at 1080 ---
# The app no longer falls back to 1081-1089, and this script no longer probes.
# Probing accepted whichever port answered a SOCKS5 greeting, which let a malicious
# app on the phone squat 1080, answer 05 00, and become the proxy for 100% of the
# Mac's traffic. Nothing in the greeting authenticates the peer.
# If 1080 is taken the app now fails loudly and shows the reason in its UI.
PORT="${1:-1080}"

echo ""
echo "[1/1] Starting tun2proxy on socks5://192.168.49.1:$PORT ..."
# UDP ASSOCIATE is supported in Wi-Fi mode, so --dns over-tcp is not needed.
# --setup does NOT add a host route for the proxy here: 192.168.49.1 is a private
# address, and tun2proxy only adds that bypass route for a public proxy address.
# The proxy traffic stays out of the TUN interface because the Wi-Fi interface's own
# on-link route (192.168.49.0/24) is more specific than the TUN default route.
# If the Wi-Fi link drops, that route is gone and tun2proxy's connection to the phone
# loops back into the TUN interface. Nothing in this script prevents that: stop it with
# Ctrl+C, reconnect the Wi-Fi, and start it again.
# utun5: avoids utun0-utun3 commonly used by VPN software
#
# Nothing to clean up afterwards. This script adds no route and changes no DNS setting of
# its own; tun2proxy undoes its own --setup changes (routes, DNS) when it exits. An earlier
# version ran `route delete 192.168.49.1` here, removing a route that nothing had added.
#
# What --setup itself changes: besides the routes, it points the system DNS at the TUN
# gateway (it rewrites /etc/resolv.conf and sets the DNS servers of the primary network
# service) and puts both back on a normal exit (Ctrl+C). If tun2proxy is killed hard and
# name lookups keep failing afterwards, reset the DNS servers of the Wi-Fi service:
#     networksetup -setdnsservers Wi-Fi Empty
# One thing it does not put back: it turns on IP forwarding (net.inet.ip.forwarding=1),
# which stays on until the next reboot. To turn it off sooner:
#     sudo sysctl -w net.inet.ip.forwarding=0
#
# exec: tun2proxy replaces this shell, so Ctrl+C or a kill reaches it directly and it can
# undo its changes (a kill sent to a waiting shell would leave tun2proxy running).

# DNS goes to 1.0.0.1 (Cloudflare, same resolver as 1.1.1.1): some mobile carriers
# do not route 1.1.1.1 at all, and then every name lookup on the Mac fails.
exec "$DIR/tun2proxy" --tun utun5 --dns-addr 1.0.0.1 --setup --proxy socks5://192.168.49.1:$PORT
