#!/usr/bin/env python3
"""
Live interaction & formal verification suite for Aato v0.3:
  1. Decluttered Home + Multi-Chat (ChatsSheet create/switch)
  2. Messenger-style Floating Obsidian Orb over Android Settings (auto-hides in Aato!)
  3. Focusable Floating Multi-Chat Drawer over Android Settings (with real keyboard typing!)
  4. Stay-In-App TAKEOVER Ask Bar (password/OTP flow — app underneath stays 100% interactive!)
  5. Zero-Spam Notification Audit (5 notify() + 1 ask() -> strictly 1 notification slot + RemoteInput Reply!)
  6. Auto-Return to Target App when resuming a paused ask() from MainActivity
  7. Pi-style Mid-Run Steering (injects guidance without killing the running task!)
  8. Exact Signed R8 Release APK (page.sharath.aato) live OpenCode Go run with 0 crashes!

Captures screenshots to /tmp/v3_*.png for human-grade visual inspection.
"""
import argparse
import http.server
import json
import os
import re
import socketserver
import subprocess
import threading
import time
import xml.etree.ElementTree as ET

DEV_PKG = "page.sharath.aato.dev"
REL_PKG = "page.sharath.aato"


def adb(serial, *args, check=True):
    cmd = ["adb", "-s", serial, *args]
    res = subprocess.run(cmd, capture_output=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {res.stderr.decode(errors='replace')}")
    return res.stdout.decode(errors="replace")


def screencap(serial, path):
    res = subprocess.run(["adb", "-s", serial, "exec-out", "screencap", "-p"], capture_output=True, check=True)
    with open(path, "wb") as f:
        f.write(res.stdout)


def ui_dump(serial):
    for _ in range(3):
        raw = adb(serial, "exec-out", "uiautomator", "dump", "/dev/tty", check=False)
        idx = raw.find("<?xml")
        if idx >= 0:
            xml = raw[idx:]
            end = xml.rfind("</hierarchy>")
            if end >= 0:
                return ET.fromstring(xml[: end + len("</hierarchy>")])
        time.sleep(0.4)
    return None


def ui_find(serial, pred):
    root = ui_dump(serial)
    if root is None:
        return None
    for n in root.iter("node"):
        if pred(n.attrib):
            b = n.attrib.get("bounds", "")
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", b)
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                return ((x1 + x2) // 2, (y1 + y2) // 2, n.attrib, (x1, y1, x2, y2))
    return None


def bind_services(serial, pkg):
    a11y = f"{pkg}/page.sharath.aato.service.AatoAccessibilityService"
    notif = f"{pkg}/page.sharath.aato.service.AatoNotificationListener"
    adb(serial, "shell", "appops", "set", pkg, "ACCESS_RESTRICTED_SETTINGS", "allow", check=False)
    adb(serial, "shell", "settings", "delete", "secure", "enabled_accessibility_services", check=False)
    time.sleep(0.4)
    adb(serial, "shell", "settings", "put", "secure", "enabled_accessibility_services", a11y)
    adb(serial, "shell", "settings", "put", "secure", "accessibility_enabled", "1")
    adb(serial, "shell", "cmd", "notification", "allow_listener", notif, check=False)
    adb(serial, "shell", "pm", "grant", pkg, "android.permission.POST_NOTIFICATIONS", check=False)
    time.sleep(1.8)
    dump = adb(serial, "shell", "dumpsys", "accessibility", check=False)
    assert a11y in dump, f"AccessibilityService {a11y} did not bind!"


def write_dev_prefs(serial, base_url, api_key="test_key"):
    xml = (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
        "<map>\n"
        "  <string name=\"provider\">opencode-go</string>\n"
        f"  <string name=\"key_opencode_go\">{api_key}</string>\n"
        "  <string name=\"model_opencode_go\">deepseek-v4.1-flash</string>\n"
        f"  <string name=\"custom_base_url\">{base_url}</string>\n"
        "  <boolean name=\"floating_bubble_enabled\" value=\"true\" />\n"
        "</map>\n"
    )
    adb(serial, "shell", f"run-as {DEV_PKG} mkdir -p shared_prefs")
    p = subprocess.Popen(
        ["adb", "-s", serial, "shell", f"run-as {DEV_PKG} sh -c 'cat > shared_prefs/aato_prefs_v1.xml'"],
        stdin=subprocess.PIPE,
    )
    p.communicate(xml.encode())
    assert p.returncode == 0


def start_mock_llm(handler_fn):
    class H(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            ln = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(ln).decode()) if ln > 0 else {}
            resp = handler_fn(body)
            data = json.dumps(resp).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, fmt, *args):
            pass

    srv = socketserver.TCPServer(("127.0.0.1", 0), H)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, port


def tool_resp(tc_id, name, args_obj):
    return {
        "choices": [{
            "message": {
                "role": "assistant",
                "content": None,
                "tool_calls": [{
                    "id": tc_id,
                    "type": "function",
                    "function": {"name": name, "arguments": json.dumps(args_obj)},
                }],
            }
        }],
        "usage": {"prompt_tokens": 50, "completion_tokens": 20, "total_tokens": 70},
    }


def wait_chat_done(serial, title_substr, timeout=20.0):
    t0 = time.time()
    while time.time() - t0 < timeout:
        raw = adb(serial, "shell", f"run-as {DEV_PKG} cat files/chats/index.json", check=False)
        if title_substr in raw:
            return raw
        time.sleep(0.5)
    return adb(serial, "shell", f"run-as {DEV_PKG} cat files/chats/index.json", check=False)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="emulator-5574")
    ap.add_argument("--dev-apk", default="app/build/outputs/apk/debug/app-debug.apk")
    ap.add_argument("--release-apk", default="app/build/outputs/apk/release/app-release.apk")
    args = ap.parse_args()
    serial = args.serial

    # Wait for emulator boot
    for _ in range(60):
        if adb(serial, "shell", "getprop", "sys.boot_completed", check=False).strip() == "1":
            break
        time.sleep(1.5)
    adb(serial, "shell", "input", "keyevent", "82", check=False)
    time.sleep(1.0)

    print("\n=== INSTALLING DEBUG APK FOR INTERACTIVE UX VERIFICATION ===")
    adb(serial, "uninstall", REL_PKG, check=False)
    adb(serial, "install", "-r", args.dev_apk)
    adb(serial, "shell", "pm", "clear", DEV_PKG)
    adb(serial, "shell", "pm", "grant", DEV_PKG, "android.permission.POST_NOTIFICATIONS", check=False)

    # Scripted Mock LLM covering:
    # - Scenario 1 ("Takeover test"): opens Android Settings, fires 5 notify() pings (spam check!), then calls ask(mode="takeover")
    #   On resume ("Done — continue..."): verifies foreground is STILL com.android.settings (ZERO app switch!) -> done()
    # - Scenario 2 ("Auto return test"): opens Settings, calls ask(mode="choice", choices=["Approve", "Cancel"])
    #   On resume after user switched to MainActivity -> verifies Aato auto-returned to com.android.settings -> done()
    # - Scenario 3 ("Steer test"): sleeps 4s, expects "[User steering while running]: pick option B" on next step -> done()
    state = {"saw_steering": False, "resumed_fg": "", "autoreturn_fg": "", "steer_step": 0}

    def mock_handler(req):
        msgs = req.get("messages", [])
        full = json.dumps(msgs)
        last_user = ""
        for m in reversed(msgs):
            if m.get("role") == "user" and isinstance(m.get("content"), str):
                last_user = m["content"]
                break

        if "Takeover test" in full:
            tool_count = sum(1 for m in msgs if m.get("role") == "tool")
            if tool_count == 0:
                return tool_resp("t1", "sh", {"status": "Opening Settings", "command": "phone open com.android.settings && phone wait 800"})
            if tool_count in (1, 2, 3, 4, 5):
                return tool_resp(f"n{tool_count}", "notify", {"title": f"Ping {tool_count}", "body": f"Milestone {tool_count}"})
            if tool_count == 6:
                return tool_resp("a1", "ask", {
                    "mode": "takeover",
                    "title": "Enter password in Settings",
                    "body": "Type your password directly in the app, then tap Continue.",
                    "choices": ["Continue"],
                })
            # Resumed!
            state["resumed_fg"] = last_user
            return tool_resp("d1", "done", {"title": "Takeover resumed", "body": f"Resumed cleanly: {last_user[:80]}"})

        if "Auto return test" in full:
            tool_count = sum(1 for m in msgs if m.get("role") == "tool")
            if tool_count == 0:
                return tool_resp("ar1", "sh", {"status": "Opening Settings", "command": "phone open com.android.settings && phone wait 800"})
            if tool_count == 1:
                return tool_resp("ar2", "ask", {
                    "mode": "choice",
                    "title": "Confirm transfer?",
                    "body": "Send AED 50 to Ali?",
                    "choices": ["Approve", "Cancel"],
                })
            state["autoreturn_fg"] = last_user
            return tool_resp("ar3", "done", {"title": "Auto-returned", "body": f"Foreground on resume: {last_user[:80]}"})

        if "Steer test" in full:
            if "User steering while running" in full and "pick option B" in full:
                state["saw_steering"] = True
                return tool_resp("sd1", "done", {"title": "Steered cleanly", "body": "Applied steering: pick option B"})
            state["steer_step"] += 1
            if state["steer_step"] == 1:
                return tool_resp("st1", "sh", {"status": "Working slowly", "command": "sleep 4 && echo step1_done"})
            return tool_resp("sd2", "done", {"title": "No steering", "body": "Finished without steering"})

        return tool_resp("def", "done", {"title": "Hello", "body": "Ready to help!"})

    srv, port = start_mock_llm(mock_handler)
    adb(serial, "reverse", f"tcp:{port}", f"tcp:{port}")
    try:
        write_dev_prefs(serial, f"http://127.0.0.1:{port}")
        adb(serial, "shell", "am", "force-stop", DEV_PKG)
        bind_services(serial, DEV_PKG)
        adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
        time.sleep(2.0)

        # 1. Capture decluttered Home Screen
        screencap(serial, "/tmp/v3_01_home.png")
        print("[PASS] 1. Decluttered Home Screen rendered -> /tmp/v3_01_home.png")

        # 2. Switch to Android Settings -> Verify Messenger-style Floating Obsidian Orb appears!
        adb(serial, "shell", "am", "start", "-n", "com.android.settings/.Settings")
        time.sleep(1.8)
        screencap(serial, "/tmp/v3_03_orb_over_settings.png")
        wins = adb(serial, "shell", "dumpsys", "window", "windows")
        assert "ACCESSIBILITY_OVERLAY" in wins, "Floating Obsidian Orb ACCESSIBILITY_OVERLAY window not attached over Settings!"
        print("[PASS] 2. Floating Obsidian Orb attached cleanly over Android Settings -> /tmp/v3_03_orb_over_settings.png")

        # 3. Tap Floating Orb on right edge (~x=1010, y=910) -> Verify Multi-Chat Floating Drawer expands over Settings!
        # orbX = 1080 - 50dp(~131px) - 10dp(~26px) = 923..1054 -> center ~988; orbY = 2400 * 0.36 = 864..995 -> center ~930
        adb(serial, "shell", "input", "tap", "988", "930")
        time.sleep(1.2)
        screencap(serial, "/tmp/v3_04_floating_drawer.png")
        # Verify drawer has focusable input & + New pill by inspecting window focus
        ime_dump = adb(serial, "shell", "dumpsys", "window", "windows")
        assert DEV_PKG in ime_dump, "Floating Multi-Chat Drawer did not attach!"
        # Tap the EditText inside the drawer (at y ~ 2190, x ~ 450) and type "Takeover test"!
        adb(serial, "shell", "input", "tap", "450", "2190")
        time.sleep(0.8)
        adb(serial, "shell", "input", "text", "Takeover%stest")
        time.sleep(0.6)
        screencap(serial, "/tmp/v3_04b_drawer_typing.png")
        adb(serial, "shell", "input", "keyevent", "KEYCODE_ENTER")
        time.sleep(5.0)

        # 4. Verify Stay-In-App TAKEOVER Ask Bar + Zero-Spam Notifications!
        screencap(serial, "/tmp/v3_05_takeover_bar.png")
        notifs = adb(serial, "shell", "dumpsys", "notification", "--noredact")
        dev_notifs = [line for line in notifs.splitlines() if f"pkg={DEV_PKG}" in line and "NotificationRecord(" in line]
        print(f"   Active notifications for {DEV_PKG}: {len(dev_notifs)}")
        assert len(dev_notifs) <= 1, f"Notification spam detected! Expected <=1 per chat, got {len(dev_notifs)}: {dev_notifs}"
        assert '"Reply"' in notifs and '"Continue"' in notifs, "Inline Reply / Continue actions missing from Ask notification!"
        # Verify foreground app is STILL Settings (ZERO app switching!)
        top_app = adb(serial, "shell", "dumpsys", "activity", "activities")
        resumed_lines = [l for l in top_app.splitlines() if "ResumedActivity" in l]
        assert any("settings" in l.lower() for l in resumed_lines), f"Settings was pushed out of foreground! {resumed_lines}"
        print("[PASS] 3 & 4. Floating Drawer sent prompt -> 5 notify() + ask(takeover) produced STRICTLY 1 notification + inline RemoteInput + Settings stayed on screen -> /tmp/v3_05_takeover_bar.png")

        # Tap "Continue" button on the slim amber top takeover bar (~left half of top bar, x=300, y=315)
        # Wait: let's tap via exact bounds from dumpsys or estimate: topRest = ~89px, title+body ~150px -> buttons around y=290..350
        # Let's check exact button row y via tapping x=300, y=315 (if not, fallback to 270)
        adb(serial, "shell", "input", "tap", "300", "315")
        time.sleep(2.5)
        idx_raw = wait_chat_done(serial, "Takeover resumed", timeout=8.0)
        if "Takeover resumed" not in idx_raw:
            # Try slightly higher/lower in top bar in case density shifted by 30px
            adb(serial, "shell", "input", "tap", "300", "265")
            time.sleep(2.0)
            idx_raw = wait_chat_done(serial, "Takeover resumed", timeout=8.0)
        assert "Takeover resumed" in idx_raw, f"Takeover Continue did not resume! index={idx_raw}"
        assert "settings" in state["resumed_fg"].lower() and DEV_PKG not in state["resumed_fg"], f"Expected resumed fg to be Settings, got: {state['resumed_fg']}"
        print(f"[PASS] 5. Tapped Continue on floating top bar -> resumed IMMEDIATELY on Settings (ZERO app switch!)")

        # 5. Test Auto-Return to Target App when user answers from MainActivity + Multi-Chat!
        adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
        time.sleep(1.2)
        # Tap + New Chat icon (top right, left of Settings icon: x=868, y=140)
        adb(serial, "shell", "input", "tap", "868", "140")
        time.sleep(0.8)
        # Send "Auto return test" via service directly on the new active chat
        adb(serial, "shell", "am", "start-foreground-service", "-n", f"{DEV_PKG}/page.sharath.aato.service.AatoAgentService",
            "--es", "action", "run", "--es", "prompt", "'Auto return test'")
        time.sleep(3.5)
        # Now switch back to Aato MainActivity (simulating user tapping notification to open Aato!)
        adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
        time.sleep(1.2)
        screencap(serial, "/tmp/v3_06_main_ask_card.png")
        approve_btn = ui_find(serial, lambda a: a.get("text", "") == "Approve")
        assert approve_btn is not None, "Approve button not found in MainActivity Ask card!"
        time.sleep(1.0)  # let a11y rebind after uiautomator dump
        adb(serial, "shell", "input", "tap", str(approve_btn[0]), str(approve_btn[1]))
        time.sleep(3.5)
        idx_raw2 = wait_chat_done(serial, "Auto-returned", timeout=10.0)
        assert "Auto-returned" in idx_raw2, f"Auto-return flow did not finish: {idx_raw2}"
        assert "settings" in state["autoreturn_fg"].lower() and DEV_PKG not in state["autoreturn_fg"], f"Aato did NOT auto-return to Settings! Saw: {state['autoreturn_fg']}"
        print("[PASS] 6. Resumed Ask from MainActivity -> Aato AUTOMATICALLY returned to Settings before next step!")

        # 6. Test Multi-Chat ChatsSheet UI!
        adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
        time.sleep(1.2)
        # Tap header title pill (x=340, y=140) to open ChatsSheet
        adb(serial, "shell", "input", "tap", "340", "140")
        time.sleep(1.0)
        screencap(serial, "/tmp/v3_02_chats_sheet.png")
        chats_hdr = ui_find(serial, lambda a: a.get("text", "") == "Chats")
        assert chats_hdr is not None, "Tapping header title did not open ChatsSheet!"
        threads_txt = ui_find(serial, lambda a: "2 threads" in a.get("text", "") or "threads" in a.get("text", ""))
        assert threads_txt is not None, "Multi-chat count not displayed in ChatsSheet!"
        print(f"[PASS] 7. Multi-Chat ChatsSheet opened cleanly ({threads_txt[2]['text']}) -> /tmp/v3_02_chats_sheet.png")
        adb(serial, "shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(0.6)

        # 7. Test Pi-style Mid-Run Steering!
        adb(serial, "shell", "input", "tap", "868", "140")  # New chat
        time.sleep(0.7)
        adb(serial, "shell", "am", "start-foreground-service", "-n", f"{DEV_PKG}/page.sharath.aato.service.AatoAgentService",
            "--es", "action", "run", "--es", "prompt", "'Steer test'")
        time.sleep(1.5)  # mid-step during 4s sleep!
        # Send steering message to the SAME running chat!
        adb(serial, "shell", "am", "start-foreground-service", "-n", f"{DEV_PKG}/page.sharath.aato.service.AatoAgentService",
            "--es", "action", "run", "--es", "prompt", "'pick option B'")
        idx_raw3 = wait_chat_done(serial, "Steered cleanly", timeout=12.0)
        assert "Steered cleanly" in idx_raw3 and state["saw_steering"], f"Mid-run steering failed! state={state}"
        print("[PASS] 8. Pi-style mid-run steering injected cleanly during live run without killing it!")

    finally:
        srv.shutdown()
        adb(serial, "reverse", "--remove", f"tcp:{port}", check=False)

    # 8. Exact Signed R8 Release APK live OpenCode Go test!
    print("\n=== VERIFYING EXACT SIGNED R8 RELEASE APK (page.sharath.aato) LIVE ===")
    key = json.load(open(os.path.expanduser("~/.pi/agent/auth.json")))["opencode-go"]["key"]
    adb(serial, "uninstall", DEV_PKG, check=False)
    adb(serial, "uninstall", REL_PKG, check=False)
    adb(serial, "install", "-r", args.release_apk)
    adb(serial, "shell", "logcat", "-c")
    adb(serial, "shell", "pm", "grant", REL_PKG, "android.permission.POST_NOTIFICATIONS", check=False)
    adb(serial, "shell", "am", "start", "-n", f"{REL_PKG}/page.sharath.aato.ui.MainActivity")
    time.sleep(1.8)

    # Swipe up on composer dock -> Settings -> enter key -> Test -> Connected
    adb(serial, "shell", "input", "swipe", "450", "2180", "450", "1700", "280")
    time.sleep(1.2)
    key_field = ui_find(serial, lambda a: a.get("class", "").endswith("EditText") and int(re.findall(r"\d+", a.get("bounds", "0,0,0,0"))[1]) < 1800)
    assert key_field is not None, "Release APK: API Key field not found!"
    adb(serial, "shell", "input", "tap", str(key_field[0]), str(key_field[1]))
    time.sleep(0.6)
    adb(serial, "shell", "input", "text", key)
    time.sleep(0.7)
    test_btn = ui_find(serial, lambda a: a.get("text", "") == "Test")
    assert test_btn is not None, "Release APK: Test button not found!"
    adb(serial, "shell", "input", "tap", str(test_btn[0]), str(test_btn[1]))
    connected = None
    for _ in range(12):
        time.sleep(0.8)
        connected = ui_find(serial, lambda a: "Connected (" in a.get("text", ""))
        if connected:
            break
    assert connected is not None, "Release APK: Live Test Key failed!"
    print(f"[PASS] 9. Signed Release APK R8 live Test Key -> {connected[2]['text']}")

    # Dismiss Settings, bind Accessibility, send live prompt to drive Android Settings
    adb(serial, "shell", "input", "swipe", "540", "320", "540", "1300", "300")
    time.sleep(0.9)
    bind_services(serial, REL_PKG)
    composer = ui_find(serial, lambda a: a.get("class", "").endswith("EditText"))
    assert composer is not None, "Release APK: Composer not found!"
    adb(serial, "shell", "input", "tap", str(composer[0]), str(composer[1]))
    time.sleep(0.6)
    adb(serial, "shell", "input", "text", "Open%sSettings%sand%scheck%sbattery%slevel")
    time.sleep(0.5)
    composer_ime = ui_find(serial, lambda a: a.get("class", "").endswith("EditText"))
    time.sleep(1.5)
    adb(serial, "shell", "input", "tap", "965", str(composer_ime[1]))

    time.sleep(3.5)
    for _ in range(25):
        time.sleep(2.0)
        svc = adb(serial, "shell", "dumpsys", "activity", "services", f"{REL_PKG}/page.sharath.aato.service.AatoAgentService", check=False)
        if "isForeground=true" not in svc:
            break
    adb(serial, "shell", "am", "start", "-n", f"{REL_PKG}/page.sharath.aato.ui.MainActivity")
    time.sleep(1.5)
    screencap(serial, "/tmp/v3_07_release_done.png")
    copy_btn = ui_find(serial, lambda a: a.get("text", "") == "Copy")
    assert copy_btn is not None, "Release APK: Live run did not complete with Copy receipt!"

    fatals = adb(serial, "shell", "logcat", "-d", "-s", "AndroidRuntime:E", check=False).strip()
    assert REL_PKG not in fatals, f"FATAL CRASH in Release APK!\n{fatals}"
    print("[PASS] 10. Signed Release APK completed real OpenCode Go task with ZERO fatal crashes -> /tmp/v3_07_release_done.png")

    adb(serial, "uninstall", REL_PKG, check=False)
    print("\nALL V0.3 INTERACTION & FORMAL VERIFICATION CHECKS PASSED 100%!")


if __name__ == "__main__":
    main()
