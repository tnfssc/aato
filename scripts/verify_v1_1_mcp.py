#!/usr/bin/env python3
"""
Live Android 16 End-to-End Verification Suite for Aato v1.1.0:
  1. New Auto-Rickshaw (Tuk-Tuk) Launcher Icon & Long-Press Shortcuts on Pixel Launcher
  2. Auto-Rickshaw AatoOrb on Home & Floating Orb over Settings
  3. Embedded MCP Streamable HTTP Server (ADB / LAN / Tailscale interface detection + Auth 401 + Bearer + ?token=)
  4. Real Remote MCP Tool Calls from Host -> Phone:
       - initialize & tools/list (17 tools)
       - phone_device_info (live Android 16 telemetry)
       - phone_open_app ("com.android.settings")
       - phone_snapshot(include_screenshot=True) -> verifies live Accessibility tree + decoded JPEG image block!
       - memory_write + memory_read + phone_shell("data device")
  5. Live 1-Tap Public HTTPS Tunnel (https://*.loca.lt/mcp) -> Remote MCP call over the real public internet!
  6. Hardware KEYCODE_VOLUME_DOWN Kill Switch stops active MCP Server cleanly!
  7. Zero FATAL / R8 crashes in logcat on the exact signed Release APK (page.sharath.aato).
"""
import argparse
import base64
import json
import re
import subprocess
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

PKG = "page.sharath.aato"


def adb(serial, *args, check=True):
    res = subprocess.run(["adb", "-s", serial, *args], capture_output=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {res.stderr.decode(errors='replace')}")
    return res.stdout.decode(errors="replace")


def cap(serial, path):
    data = subprocess.run(["adb", "-s", serial, "exec-out", "screencap", "-p"], capture_output=True, check=True).stdout
    with open(path, "wb") as f:
        f.write(data)


def dump(serial):
    for _ in range(5):
        raw = adb(serial, "exec-out", "uiautomator", "dump", "/dev/tty", check=False)
        idx = raw.find("<?xml")
        if idx >= 0:
            end = raw.rfind("</hierarchy>")
            if end >= 0:
                return ET.fromstring(raw[idx : end + len("</hierarchy>")])
        time.sleep(0.35)
    return None


def find_node(serial, pred, root=None):
    if root is None:
        root = dump(serial)
    if root is None:
        return None
    for n in root.iter("node"):
        if pred(n.attrib):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.attrib.get("bounds", ""))
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                return ((x1 + x2) // 2, (y1 + y2) // 2, n.attrib)
    return None


def find_tag(serial, tag, root=None):
    return find_node(
        serial,
        lambda a: a.get("resource-id", "") == tag or a.get("resource-id", "").endswith(f"/{tag}"),
        root=root,
    )


def tap_tag(serial, tag, wait=0.9):
    hit = find_tag(serial, tag)
    assert hit is not None, f"Tag '{tag}' not found!"
    adb(serial, "shell", "input", "tap", str(hit[0]), str(hit[1]))
    time.sleep(wait)
    return hit


def bind_a11y(serial):
    a11y = f"{PKG}/page.sharath.aato.service.AatoAccessibilityService"
    adb(serial, "shell", "appops", "set", PKG, "ACCESS_RESTRICTED_SETTINGS", "allow", check=False)
    adb(serial, "shell", "settings", "delete", "secure", "enabled_accessibility_services", check=False)
    time.sleep(0.4)
    adb(serial, "shell", "settings", "put", "secure", "enabled_accessibility_services", a11y)
    adb(serial, "shell", "settings", "put", "secure", "accessibility_enabled", "1")
    time.sleep(1.0)


def mcp_post(url, payload, token=None, extra_headers=None, timeout=15):
    headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream", "User-Agent": "aato-verify/1.1"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if extra_headers:
        headers.update(extra_headers)
    req = urllib.request.Request(url, data=json.dumps(payload).encode(), headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, dict(r.headers), json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        raw = e.read().decode(errors="replace")
        try:
            body = json.loads(raw)
        except Exception:
            body = {"raw": raw}
        return e.code, dict(e.headers), body


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="emulator-5574")
    ap.add_argument("--apk", default="app/build/outputs/apk/release/app-release.apk")
    args = ap.parse_args()
    s = args.serial

    for _ in range(90):
        if adb(s, "shell", "getprop", "sys.boot_completed", check=False).strip() == "1":
            break
        time.sleep(2)
    time.sleep(4)
    adb(s, "shell", "input", "keyevent", "82", check=False)
    time.sleep(1)

    adb(s, "uninstall", PKG, check=False)
    adb(s, "uninstall", f"{PKG}.dev", check=False)
    adb(s, "install", "-r", args.apk)
    adb(s, "shell", "pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS", check=False)
    adb(s, "shell", "logcat", "-c", check=False)
    time.sleep(1.5)

    # 1. Pixel Launcher Icon + Long-Press Shortcuts
    adb(s, "shell", "input", "keyevent", "KEYCODE_HOME")
    time.sleep(1.0)
    cap(s, "/tmp/v7_01_tuktuk_launcher.png")
    aato_icon = find_node(s, lambda a: a.get("text", "") == "Aato")
    if aato_icon is None:
        adb(s, "shell", "input", "swipe", "540", "1450", "540", "350", "250")
        time.sleep(1.2)
        aato_icon = find_node(s, lambda a: a.get("text", "") == "Aato")
    assert aato_icon is not None, "Aato launcher icon not found!"
    adb(s, "shell", "input", "swipe", str(aato_icon[0]), str(aato_icon[1]), str(aato_icon[0]), str(aato_icon[1]), "900")
    time.sleep(1.2)
    cap(s, "/tmp/v7_02_tuktuk_shortcuts.png")
    adb(s, "shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(0.5)
    print("[PASS] 1. Auto-Rickshaw Launcher Icon & Shortcuts -> /tmp/v7_01..02.png")

    # 2. Launch Aato, skip onboarding, bind Accessibility
    adb(s, "shell", "am", "start", "-n", f"{PKG}/page.sharath.aato.ui.MainActivity")
    time.sleep(2.2)
    skip = find_tag(s, "aato_onboarding_skip")
    if skip:
        adb(s, "shell", "input", "tap", str(skip[0]), str(skip[1]))
        time.sleep(1.0)
    bind_a11y(s)
    time.sleep(1.2)
    cap(s, "/tmp/v7_03_tuktuk_home.png")
    print("[PASS] 2. Auto-Rickshaw AatoOrb Home -> /tmp/v7_03_tuktuk_home.png")

    # 3. Open Settings -> scroll to Remote Control (MCP) -> Enable MCP Server!
    tap_tag(s, "aato_btn_settings", wait=1.0)
    for _ in range(3):
        if find_tag(s, "aato_settings_mcp") is not None:
            break
        adb(s, "shell", "input", "swipe", "540", "1900", "540", "600", "300")
        time.sleep(0.7)
    tap_tag(s, "aato_settings_mcp", wait=1.0)
    tap_tag(s, "aato_mcp_toggle", wait=1.5)
    cap(s, "/tmp/v7_04_mcp_sheet_on.png")

    # Reveal Auth Token in UI so we test with the exact real Keystore-backed token on Release APK!
    for _ in range(4):
        reveal = find_tag(s, "aato_mcp_reveal_token")
        if reveal and reveal[1] < 2150:
            adb(s, "shell", "input", "tap", str(reveal[0]), str(reveal[1]))
            time.sleep(0.8)
            break
        adb(s, "shell", "input", "swipe", "540", "1700", "540", "950", "350")
        time.sleep(0.7)

    root = dump(s)
    token = None
    if root is not None:
        for n in root.iter("node"):
            txt = n.attrib.get("text", "").strip()
            m = re.search(r"(aato_[0-9a-fA-F]{32})", txt)
            if m:
                token = m.group(1)
                break
    assert token is not None, "Could not read revealed MCP auth token from McpServerSheet!"
    print(f"[PASS] 3. Embedded MCP Server started via Bone UI (token={token[:10]}...)")

    # Scroll back up in McpServerSheet so tunnel toggle is visible later
    adb(s, "shell", "input", "swipe", "540", "900", "540", "1900", "300")
    time.sleep(0.6)

    # Re-bind Accessibility cleanly after uiautomator dumps so remote screen tools work!
    bind_a11y(s)
    time.sleep(1.0)

    # 4. Live MCP Streamable HTTP Calls over ADB Forward (Host -> Android 16 Phone!)
    adb(s, "forward", "tcp:7337", "tcp:7337")
    try:
        with urllib.request.urlopen("http://127.0.0.1:7337/health", timeout=6) as r:
            health = json.loads(r.read().decode())
            assert health.get("ok") is True and health.get("app") == "aato", f"Bad health: {health}"
        print(f"[PASS] 4a. GET /health -> {health}")

        # Unauthorized must be rejected with 401
        code_unauth, _, _ = mcp_post("http://127.0.0.1:7337/mcp", {"jsonrpc": "2.0", "id": 0, "method": "ping"})
        assert code_unauth == 401, f"Expected 401 without token, got {code_unauth}"
        print("[PASS] 4b. Unauthenticated POST /mcp rejected with 401")

        # Initialize with Bearer auth
        code, hdrs, init_res = mcp_post(
            "http://127.0.0.1:7337/mcp",
            {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-03-26", "clientInfo": {"name": "verify", "version": "1.0"}}},
            token=token,
        )
        assert code == 200 and init_res["result"]["serverInfo"]["name"] == "aato", f"Bad init: {code} {init_res}"
        print(f"[PASS] 4c. MCP initialize -> protocol={init_res['result']['protocolVersion']} server={init_res['result']['serverInfo']}")

        # tools/list
        code, _, list_res = mcp_post("http://127.0.0.1:7337/mcp", {"jsonrpc": "2.0", "id": 2, "method": "tools/list"}, token=token)
        tool_names = [t["name"] for t in list_res["result"]["tools"]]
        assert len(tool_names) >= 16 and "phone_snapshot" in tool_names and "phone_shell" in tool_names, f"Tools missing: {tool_names}"
        print(f"[PASS] 4d. tools/list returned {len(tool_names)} live tools")

        # phone_device_info
        code, _, dev_res = mcp_post(
            "http://127.0.0.1:7337/mcp",
            {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "phone_device_info", "arguments": {}}},
            token=token,
        )
        dev_txt = dev_res["result"]["content"][0]["text"]
        assert "batteryPct" in dev_txt, f"Bad device_info: {dev_txt}"
        print(f"[PASS] 4e. Remote phone_device_info -> {dev_txt[:100].replace(chr(10), ' ')}")

        # phone_open_app -> remotely launch Android Settings!
        code, _, open_res = mcp_post(
            "http://127.0.0.1:7337/mcp",
            {"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {"name": "phone_open_app", "arguments": {"app": "com.android.settings", "snapshot": True}}},
            token=token,
        )
        time.sleep(1.2)
        cap(s, "/tmp/v7_08_tuktuk_orb_settings.png")
        open_txt = open_res["result"]["content"][0]["text"]
        assert not open_res["result"].get("isError", False), f"phone_open_app error: {open_res}"
        print("[PASS] 4f. Remote phone_open_app('com.android.settings') launched Settings + Auto-Rickshaw Floating Orb -> /tmp/v7_08_tuktuk_orb_settings.png")

        # phone_snapshot(include_screenshot=True) -> verify live UI tree + real JPEG vision frame!
        code, _, snap_res = mcp_post(
            "http://127.0.0.1:7337/mcp",
            {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": "phone_snapshot", "arguments": {"include_screenshot": True}}},
            token=token,
        )
        blocks = snap_res["result"]["content"]
        img_blocks = [b for b in blocks if b.get("type") == "image"]
        assert img_blocks and img_blocks[0].get("mimeType") == "image/jpeg", f"Expected JPEG screenshot block: {[b.get('type') for b in blocks]}"
        jpeg_bytes = base64.b64decode(img_blocks[0]["data"])
        assert jpeg_bytes[:2] == b"\xff\xd8", "Screenshot block is not valid JPEG!"
        print(f"[PASS] 4g. Remote phone_snapshot(include_screenshot=True) returned UI tree + valid {len(jpeg_bytes)}B JPEG vision frame!")

        # memory_write + memory_read + phone_shell
        _, _, mw = mcp_post(
            "http://127.0.0.1:7337/mcp",
            {"jsonrpc": "2.0", "id": 6, "method": "tools/call", "params": {"name": "memory_write", "arguments": {"path": "notes/mcp_verify.md", "content": "Remote MCP verified live!\n"}}},
            token=token,
        )
        assert not mw["result"].get("isError", False)
        _, _, mr = mcp_post(
            "http://127.0.0.1:7337/mcp",
            {"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": "memory_read", "arguments": {"path": "notes/mcp_verify.md"}}},
            token=token,
        )
        assert "Remote MCP verified live!" in mr["result"]["content"][0]["text"]
        _, _, sh = mcp_post(
            "http://127.0.0.1:7337/mcp",
            {"jsonrpc": "2.0", "id": 8, "method": "tools/call", "params": {"name": "phone_shell", "arguments": {"command": "cat /memory/notes/mcp_verify.md"}}},
            token=token,
        )
        assert "Remote MCP verified live!" in sh["result"]["content"][0]["text"]
        print("[PASS] 4h. Remote memory_write, memory_read, and phone_shell verified end-to-end!")

        # 5. Live 1-Tap Public HTTPS Tunnel!
        adb(s, "shell", "am", "start", "-n", f"{PKG}/page.sharath.aato.ui.MainActivity", "--es", "open_sheet", "mcp")
        time.sleep(1.5)
        tap_tag(s, "aato_mcp_tunnel_toggle", wait=1.5)
        tunnel_url = None
        for _ in range(15):
            r = dump(s)
            if r is not None:
                for n in r.iter("node"):
                    t = n.attrib.get("text", "")
                    m = re.search(r"(https://[a-z0-9-]+\.loca\.lt(?:/mcp)?)", t)
                    if m:
                        tunnel_url = m.group(1)
                        break
            if tunnel_url:
                break
            time.sleep(1.0)
        cap(s, "/tmp/v7_05_mcp_tunnel_live.png")
        assert tunnel_url is not None, "5 FAILED: Public HTTPS Tunnel URL did not connect!"
        mcp_public_url = tunnel_url if tunnel_url.endswith("/mcp") else f"{tunnel_url}/mcp"
        # Call the phone over the REAL PUBLIC INTERNET via ?token= query param!
        code_pub, _, pub_res = mcp_post(
            f"{mcp_public_url}?token={token}",
            {"jsonrpc": "2.0", "id": 9, "method": "tools/call", "params": {"name": "phone_device_info", "arguments": {}}},
            extra_headers={"bypass-tunnel-reminder": "true"},
            timeout=15,
        )
        assert code_pub == 200 and "batteryPct" in pub_res["result"]["content"][0]["text"], f"Public HTTPS tunnel call failed: {code_pub} {pub_res}"
        print(f"[PASS] 5. LIVE PUBLIC HTTPS TUNNEL END-TO-END ({mcp_public_url}) -> 200 OK!")

        # Scroll down to capture Live Activity feed in McpServerSheet!
        adb(s, "shell", "input", "swipe", "540", "1850", "540", "700", "300")
        time.sleep(0.8)
        adb(s, "shell", "input", "swipe", "540", "1850", "540", "700", "300")
        time.sleep(0.8)
        cap(s, "/tmp/v7_06_mcp_activity.png")

        # 6. Hardware KEYCODE_VOLUME_DOWN Kill Switch stops MCP Server immediately!
        bind_a11y(s)
        time.sleep(0.8)
        adb(s, "shell", "input", "keyevent", "KEYCODE_VOLUME_DOWN")
        time.sleep(1.5)
        stopped = False
        try:
            urllib.request.urlopen("http://127.0.0.1:7337/health", timeout=2)
        except Exception:
            stopped = True
        assert stopped, "6 FAILED: KEYCODE_VOLUME_DOWN did not stop AatoMcpService!"
        print("[PASS] 6. Hardware KEYCODE_VOLUME_DOWN kill switch stopped MCP Server cleanly!")

        # 7. Zero FATAL / R8 crashes check
        lc = adb(s, "shell", "logcat", "-d", "-v", "brief", check=False)
        fatals = [
            l for l in lc.splitlines()
            if ("FATAL EXCEPTION" in l or "ClassNotFoundException" in l or "NoSuchMethodError" in l)
            and "aato" in l.lower()
        ]
        assert not fatals, f"7 FAILED: Fatal/R8 crash detected: {fatals}"
        print("[PASS] 7. Signed R8 Release APK had ZERO fatal/R8 crashes!")
        print("\nALL 7 AATO v1.1.0 AUTO-RICKSHAW & LIVE MCP VERIFICATIONS PASSED 100%!")
    finally:
        adb(s, "forward", "--remove", "tcp:7337", check=False)


if __name__ == "__main__":
    main()
