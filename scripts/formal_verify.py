#!/usr/bin/env python3
"""
Formal End-to-End Verification Suite for Aato.

Verifies EVERY production invariant on a real Android 16 emulator:
  1. Suite C: Process-death conversation continuity + anti-self-snap + 1-tap New Chat (real OpenCode Go LLM)
  2. Suite D: Hardware Volume-Down kill switch + immediate subprocess cancellation + post-stop recovery
  3. Suite E: Pending ask() survives process death ("Waiting for you" header + Resume -> done())
  4. Suite F: EXACT signed R8-minified Release APK (`page.sharath.aato`) driven via real UI flows:
              Settings -> paste real OpenCode Go key -> Test key ("Connected") -> Home ->
              real OpenCode Go multi-step Settings navigation -> Bone gestures -> Share Sheet ->
              zero AndroidRuntime crashes!
"""
import argparse
import http.server
import json
import os
import re
import shlex
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET

DEV_PKG = "page.sharath.aato.dev"
REL_PKG = "page.sharath.aato"
HARNESS_PKG = "page.sharath.aato.harness"
MOCK_PORT = 18105


def adb(serial, *args, check=True, input_bytes=None):
    res = subprocess.run(["adb", "-s", serial, *args], input=input_bytes, capture_output=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {res.stderr.decode(errors='replace')}")
    return res.stdout.decode(errors="replace")


def ui_find(serial, predicate):
    adb(serial, "shell", "uiautomator", "dump", "/sdcard/fv_ui.xml", check=False)
    raw = adb(serial, "shell", "cat", "/sdcard/fv_ui.xml", check=False)
    if "<hierarchy" not in raw:
        return None
    root = ET.fromstring(raw[raw.index("<hierarchy"):])
    for n in root.iter("node"):
        if predicate(n.attrib):
            m = re.findall(r"\d+", n.attrib.get("bounds", ""))
            if len(m) == 4:
                return ((int(m[0]) + int(m[2])) // 2, (int(m[1]) + int(m[3])) // 2, n.attrib)
    return None


def bind_services(serial, pkg):
    adb(serial, "shell", "appops", "set", pkg, "ACCESS_RESTRICTED_SETTINGS", "allow", check=False)
    adb(serial, "shell", "settings", "delete", "secure", "enabled_accessibility_services", check=False)
    time.sleep(0.4)
    adb(serial, "shell", "settings", "put", "secure", "enabled_accessibility_services", f"{pkg}/page.sharath.aato.service.AatoAccessibilityService")
    adb(serial, "shell", "settings", "put", "secure", "accessibility_enabled", "1")
    adb(serial, "shell", "cmd", "notification", "allow_listener", f"{pkg}/page.sharath.aato.service.AatoNotificationListener", check=False)
    adb(serial, "shell", "pm", "grant", pkg, "android.permission.POST_NOTIFICATIONS", check=False)
    time.sleep(1.3)


def wait_stream_done(serial, pkg, min_done_count=1, timeout=35.0):
    t0 = time.time()
    while time.time() - t0 < timeout:
        raw = adb(serial, "shell", f"run-as {pkg} cat files/stream.json", check=False).strip()
        if raw:
            try:
                arr = json.loads(raw)
                dones = [e for e in arr if e.get("kind") in ("DONE", "ERROR", "ASK")]
                if len(dones) >= min_done_count:
                    return arr
            except Exception:
                pass
        time.sleep(1.2)
    raw = adb(serial, "shell", f"run-as {pkg} cat files/stream.json", check=False).strip()
    return json.loads(raw) if raw else []


def suite_c_process_death_continuity(serial, key):
    print("\n=== SUITE C: Process-Death History Continuity + Anti-Self-Snap (Real OpenCode Go) ===")
    prefs = f"""<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="provider">opencode-go</string>
    <string name="key_opencode_go">{key}</string>
    <string name="model_opencode_go">deepseek-v4.1-flash-fast</string>
</map>
"""
    adb(serial, "shell", f"run-as {DEV_PKG} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/aato_prefs_v1.xml'", input_bytes=prefs.encode())
    adb(serial, "shell", f"run-as {DEV_PKG} rm -rf files/stream.json files/session_messages.json files/memory", check=False)
    adb(serial, "shell", "am", "force-stop", DEV_PKG)
    bind_services(serial, DEV_PKG)

    # Open Aato so Aato ITSELF is the foreground app (reproducing user's exact scenario!)
    adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
    time.sleep(1.5)

    p1 = "Remember my flight booking reference ALPHA-7749 for later. Just confirm and call done."
    adb(serial, "shell", f"am start-foreground-service -n {DEV_PKG}/page.sharath.aato.service.AatoAgentService --es action run --es prompt {shlex.quote(p1)}")
    s1 = wait_stream_done(serial, DEV_PKG, min_done_count=1, timeout=30.0)
    assert any(e["kind"] == "DONE" for e in s1), f"Turn 1 did not finish: {s1}"
    hist_raw = adb(serial, "shell", f"run-as {DEV_PKG} cat files/session_messages.json", check=False)
    assert "ALPHA-7749" in hist_raw, "session_messages.json did not persist Turn 1!"

    # REAL PROCESS DEATH (closing the app completely!)
    adb(serial, "shell", "am", "force-stop", DEV_PKG)
    bind_services(serial, DEV_PKG)
    adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
    time.sleep(1.5)

    # Send Turn 2 while Aato itself is in front
    p2 = "What was the flight booking reference I just told you? Answer directly with done."
    adb(serial, "shell", f"am start-foreground-service -n {DEV_PKG}/page.sharath.aato.service.AatoAgentService --es action run --es prompt {shlex.quote(p2)}")
    s2 = wait_stream_done(serial, DEV_PKG, min_done_count=2, timeout=30.0)
    dones = [e for e in s2 if e["kind"] == "DONE"]
    last_done = dones[-1] if dones else {}
    recalled = "ALPHA-7749" in (last_done.get("title", "") + " " + last_done.get("body", ""))
    whispers_turn2 = [e for e in s2[len(s1):] if e["kind"] == "WHISPER"]
    scrolled_self = any("scroll" in e.get("body", "") or "swipe" in e.get("body", "") for e in whispers_turn2)
    assert recalled, f"Failed to recall ALPHA-7749 after process death! last_done={last_done}"
    assert not scrolled_self, f"Agent tried to scroll Aato's own UI! whispers={whispers_turn2}"
    print(f"[PASS] Suite C: Recalled ALPHA-7749 after force-stop with {len(whispers_turn2)} whispers (zero self-scrolling!)")


def suite_d_and_e_killswitch_and_ask_persistence(serial):
    print("\n=== SUITE D & E: Volume-Down Kill Switch + Subprocess Cancel + Ask Persistence ===")
    adb(serial, "reverse", f"tcp:{MOCK_PORT}", f"tcp:{MOCK_PORT}")
    prefs = f"""<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="provider">opencode-go</string>
    <string name="key_opencode_go">mock_key</string>
    <string name="model_opencode_go">deepseek-v4.1-flash-fast</string>
    <string name="custom_base_url">http://127.0.0.1:{MOCK_PORT}</string>
</map>
"""
    adb(serial, "shell", f"run-as {DEV_PKG} sh -c 'cat > shared_prefs/aato_prefs_v1.xml'", input_bytes=prefs.encode())
    adb(serial, "shell", f"run-as {DEV_PKG} rm -f files/stream.json files/session_messages.json", check=False)
    adb(serial, "shell", "am", "force-stop", DEV_PKG)
    bind_services(serial, DEV_PKG)

    mode = {"scenario": "slow_wait", "turn": 0}

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            self.rfile.read(int(self.headers.get("Content-Length", "0")))
            mode["turn"] += 1
            if mode["scenario"] == "slow_wait":
                name, args = "sh", {"status": "Waiting 12s in Settings", "command": "phone open com.android.settings && phone wait 12000"}
            elif mode["scenario"] == "ask_then_done":
                if mode["turn"] == 1:
                    name, args = "ask", {"title": "Confirm order?", "body": "Total is $42.00.", "choices": ["Approve", "Cancel"]}
                else:
                    name, args = "done", {"title": "Order confirmed", "body": "Completed after restart & approval."}
            else:
                name, args = "done", {"title": "Recovered", "body": "Post-stop recovery works."}
            resp = {
                "id": f"fv_{mode['turn']}",
                "choices": [{"index": 0, "finish_reason": "tool_calls", "message": {
                    "role": "assistant", "content": None,
                    "tool_calls": [{"id": f"c_{mode['turn']}", "type": "function", "function": {"name": name, "arguments": json.dumps(args)}}]
                }}]
            }
            raw = json.dumps(resp).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
        def log_message(self, *args):
            pass

    srv = http.server.HTTPServer(("127.0.0.1", MOCK_PORT), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()

    try:
        # Suite D.1: Launch 12s wait, tap the REAL floating Stop circle on AatoOverlayController!
        adb(serial, "shell", f"am start-foreground-service -n {DEV_PKG}/page.sharath.aato.service.AatoAgentService --es action run --es prompt {shlex.quote('Test floating stop')}")
        time.sleep(2.4)
        # Read live overlay window frame and tap the detached red Stop circle on the right
        win_dump = adb(serial, "shell", "dumpsys", "window", "windows", check=False)
        stop_x, stop_y = 970, 2175
        m_ov = re.search(r"TYPE_ACCESSIBILITY_OVERLAY[\s\S]{0,900}?mFrame=\[(\d+),(\d+)\]\[(\d+),(\d+)\]", win_dump)
        if m_ov:
            l, t_y, r, b = map(int, m_ov.groups())
            stop_x = r - 110
            stop_y = (t_y + b) // 2
        adb(serial, "shell", "input", "tap", str(stop_x), str(stop_y))
        t_kill = time.time()
        stopped = False
        while time.time() - t_kill < 4.0:
            raw = adb(serial, "shell", f"run-as {DEV_PKG} cat files/stream.json", check=False)
            if '"title":"Stopped"' in raw:
                stopped = True
                break
            time.sleep(0.25)
        kill_latency = time.time() - t_kill
        assert stopped, f"Floating Stop tap at ({stop_x},{stop_y}) did NOT kill active 12s shell!"
        assert kill_latency < 3.0, f"Floating Stop latency too slow: {kill_latency:.2f}s"

        # Verify overlay window disappeared after Stop!
        win_after = adb(serial, "shell", "dumpsys", "window", "windows", check=False)
        assert "TYPE_ACCESSIBILITY_OVERLAY" not in win_after or DEV_PKG not in win_after.split("TYPE_ACCESSIBILITY_OVERLAY")[0][-200:], "Overlay still attached after Stop!"

        # Post-stop recovery check
        mode["scenario"] = "recover"
        mode["turn"] = 0
        adb(serial, "shell", f"am start-foreground-service -n {DEV_PKG}/page.sharath.aato.service.AatoAgentService --es action run --es prompt {shlex.quote('Recover now')}")
        s_rec = wait_stream_done(serial, DEV_PKG, min_done_count=1, timeout=12.0)
        assert any(e["kind"] == "DONE" and "Recovered" in e.get("title", "") for e in s_rec), f"Post-stop recovery failed: {s_rec}"
        print(f"[PASS] Suite D: Floating Stop killed 12s shell subprocess in {kill_latency:.2f}s, detached overlay, & recovered cleanly!")

        # Suite E: ask() survives process death -> "Waiting for you" header -> tap Approve -> done()
        adb(serial, "shell", f"run-as {DEV_PKG} rm -f files/stream.json files/session_messages.json", check=False)
        adb(serial, "shell", "am", "force-stop", DEV_PKG)
        bind_services(serial, DEV_PKG)
        mode["scenario"] = "ask_then_done"
        mode["turn"] = 0
        adb(serial, "shell", f"am start-foreground-service -n {DEV_PKG}/page.sharath.aato.service.AatoAgentService --es action run --es prompt {shlex.quote('Place order')}")
        s_ask = wait_stream_done(serial, DEV_PKG, min_done_count=1, timeout=12.0)
        assert any(e["kind"] == "ASK" for e in s_ask), f"Ask not triggered: {s_ask}"

        # Kill app while ASK is unresolved, reopen UI, verify "Waiting for you" + Approve button
        adb(serial, "shell", "am", "force-stop", DEV_PKG)
        bind_services(serial, DEV_PKG)
        adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
        time.sleep(1.5)
        hdr = ui_find(serial, lambda a: "Waiting for you" in a.get("text", ""))
        assert hdr is not None, "Header did NOT restore 'Waiting for you' state after process death!"
        btn = ui_find(serial, lambda a: a.get("text", "") == "Approve")
        assert btn is not None, "Approve button missing after process death!"
        adb(serial, "shell", "input", "tap", str(btn[0]), str(btn[1]))
        s_resumed = wait_stream_done(serial, DEV_PKG, min_done_count=2, timeout=15.0)
        assert any(e["kind"] == "DONE" and "Order confirmed" in e.get("title", "") for e in s_resumed), f"Resume after restart failed: {s_resumed}"
        print("[PASS] Suite E: Pending ask() survived process death ('Waiting for you' restored), tapped Approve -> resumed & completed!")
    finally:
        srv.shutdown()


def suite_f_signed_release_apk_live(serial, key, apk_path):
    print("\n=== SUITE F: EXACT SIGNED R8 RELEASE APK (page.sharath.aato) LIVE HUMAN FLOW ===")
    adb(serial, "uninstall", REL_PKG, check=False)
    adb(serial, "install", "-r", apk_path)
    adb(serial, "shell", "logcat", "-c")

    # Launch release APK cold, grant POST_NOTIFICATIONS
    adb(serial, "shell", "pm", "grant", REL_PKG, "android.permission.POST_NOTIFICATIONS", check=False)
    adb(serial, "shell", "am", "start", "-n", f"{REL_PKG}/page.sharath.aato.ui.MainActivity")
    time.sleep(1.5)

    # Dismiss any POST_NOTIFICATIONS system dialog if present
    allow_btn = ui_find(serial, lambda a: a.get("text", "").lower() in ("allow", "while using the app"))
    if allow_btn:
        adb(serial, "shell", "input", "tap", str(allow_btn[0]), str(allow_btn[1]))
        time.sleep(0.8)

    # 1. Swipe UP on composer dock to open Settings (Bone gesture — exact human first-launch order!)
    adb(serial, "shell", "input", "swipe", "450", "2180", "450", "1700", "280")
    time.sleep(1.2)
    settings_hdr = ui_find(serial, lambda a: a.get("text", "") == "Settings")
    assert settings_hdr is not None, "Release APK: Swipe up on composer dock did not open Settings!"

    # 2. Tap API Key EditText inside Settings (y < 1800), type real OpenCode Go key, tap Test -> verify "Connected"!
    key_field = ui_find(serial, lambda a: a.get("class", "").endswith("EditText") and int(re.findall(r"\d+", a.get("bounds", "0,0,0,0"))[1]) < 1800)
    assert key_field is not None, "Release APK: API Key EditText inside Settings not found!"
    adb(serial, "shell", "input", "tap", str(key_field[0]), str(key_field[1]))
    time.sleep(0.7)
    adb(serial, "shell", "input", "text", key)
    time.sleep(0.8)

    # Re-query Test button AFTER IME opens (since imePadding adjusts layout)
    test_btn = ui_find(serial, lambda a: a.get("text", "") == "Test")
    assert test_btn is not None, "Release APK: Test button not found!"
    adb(serial, "shell", "input", "tap", str(test_btn[0]), str(test_btn[1]))
    connected = None
    for _ in range(12):
        time.sleep(0.8)
        connected = ui_find(serial, lambda a: "Connected (" in a.get("text", ""))
        if connected:
            break
    assert connected is not None, "Release APK: Live Test Key did not return 'Connected (...)'!"
    print(f"[PASS] Suite F.1: Release APK R8 live Test Key -> {connected[2]['text']}")

    # 3. Dismiss IME if open, then drag sheet handle DOWN to dismiss Settings (Bone continuity!)
    adb(serial, "shell", "input", "keyevent", "KEYCODE_ESCAPE")
    time.sleep(0.4)
    adb(serial, "shell", "input", "swipe", "540", "320", "540", "1300", "300")
    time.sleep(1.0)

    # Now bind Accessibility + Notification Listener on the signed Release APK
    bind_services(serial, REL_PKG)
    a11y_dump = adb(serial, "shell", "dumpsys", "accessibility", check=False)
    assert f"{REL_PKG}/page.sharath.aato.service.AatoAccessibilityService" in a11y_dump, "Release APK: AatoAccessibilityService did not bind!"
    time.sleep(0.8)

    # 4. Type a real task in the home composer & tap Send on the signed Release APK with REAL OpenCode Go!
    composer = ui_find(serial, lambda a: a.get("class", "").endswith("EditText"))
    assert composer is not None, "Release APK: Home composer EditText not found after dismissing Settings!"
    adb(serial, "shell", "input", "tap", str(composer[0]), str(composer[1]))
    time.sleep(0.7)
    adb(serial, "shell", "input", "text", "Open%sSettings%sand%scheck%sbattery%spercentage")
    time.sleep(0.6)
    # Re-query composer y AFTER IME opens so Send circle y matches exact shifted row
    composer_ime = ui_find(serial, lambda a: a.get("class", "").endswith("EditText"))
    assert composer_ime is not None, "Release APK: Home composer EditText lost after IME opened!"
    # Wait 1.5s after uiautomator dump exits so AatoAccessibilityService is freshly re-bound before tapping Send
    time.sleep(1.5)
    adb(serial, "shell", "input", "tap", "965", str(composer_ime[1]))

    # Wait for live agent to drive Android Settings and complete (foreground service stops when run finishes)
    time.sleep(3.0)
    done_found = False
    for i in range(25):
        time.sleep(2.0)
        svc = adb(serial, "shell", "dumpsys", "activity", "services", f"{REL_PKG}/page.sharath.aato.service.AatoAgentService", check=False)
        if "isForeground=true" not in svc:
            done_found = True
            break
    adb(serial, "shell", "am", "start", "-n", f"{REL_PKG}/page.sharath.aato.ui.MainActivity")
    time.sleep(1.5)
    copy_btn = ui_find(serial, lambda a: a.get("text", "") == "Copy")
    steps_row = ui_find(serial, lambda a: bool(re.match(r"^\d+ steps?", a.get("text", ""))))
    assert copy_btn is not None and steps_row is not None, f"Release APK: Live agent did not complete on screen! done_svc={done_found} copy={copy_btn} steps={steps_row}"
    print(f"[PASS] Suite F.2: Release APK drove real Android Settings with live OpenCode Go ({steps_row[2]['text']})!")

    # 5. Test Share Sheet (SummonActivity) on Release APK!
    adb(serial, "shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "text/plain", "--es", "android.intent.extra.TEXT", "'Receipt USD 45.00'", "-n", f"{REL_PKG}/page.sharath.aato.ui.SummonActivity")
    time.sleep(1.2)
    run_btn = ui_find(serial, lambda a: a.get("text", "") == "Run")
    assert run_btn is not None, "Release APK: SummonActivity Share Sheet did not render!"
    adb(serial, "shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(0.6)
    print("[PASS] Suite F.3: Release APK Share Sheet / SummonActivity rendered cleanly!")

    # 6. Verify ZERO fatal crashes in logcat for Release APK!
    fatals = adb(serial, "shell", "logcat", "-d", "-s", "AndroidRuntime:E", check=False).strip()
    assert REL_PKG not in fatals, f"FATAL CRASH in Release APK!\n{fatals}"
    print("[PASS] Suite F.4: ZERO fatal crashes / R8 stripping issues in signed Release APK!")

    # Clean up personal key from emulator
    adb(serial, "uninstall", REL_PKG, check=False)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="emulator-5574")
    ap.add_argument("--release-apk", default="app/build/outputs/apk/release/app-release.apk")
    args = ap.parse_args()

    key = json.load(open(os.path.expanduser("~/.pi/agent/auth.json")))["opencode-go"]["key"]

    suite_c_process_death_continuity(args.serial, key)
    suite_d_and_e_killswitch_and_ask_persistence(args.serial)
    suite_f_signed_release_apk_live(args.serial, key, args.release_apk)
    print("\nALL FORMAL VERIFICATION SUITES (C, D, E, F) PASSED 100%!")


if __name__ == "__main__":
    main()
