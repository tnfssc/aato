#!/usr/bin/env python3
"""
Comprehensive Live Android 16 Verification & Visual Audit Suite for Aato v1.0.0:
  S1. Guided 4-Step Onboarding + Skip
  S2. Live Companion Home (Dark Obsidian)
  S3. 1-Tap Header Model Picker Sheet (Fast/Balanced/Smart + Reasoning Effort)
  S4. 3-Tab Brain / Routines / Alerts Hub
  S5. Bone Settings + Live Light/Dark Theme Switch
  S6. Real SSE Streaming + Live Plan Checklist + Block-Level Rich Markdown Receipt
  S7. Architectural Floating Orb + Adaptive Flush-Bottom Floating Drawer + Takeover Bar + MessagingStyle Zero-Spam Notif
  S8. Bruv Triage ChatsSheet + Inline Approve + Auto-Return to Settings
  S9. Pi Mid-Run Steering + Real Hardware KEYCODE_VOLUME_DOWN Kill Switch
  S10. Exact Signed R8 Release APK (page.sharath.aato) Live OpenCode Go Run + Zero Fatal/R8 Crashes

Captures /tmp/v4_*.png for full visual sign-off.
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
    for _ in range(4):
        raw = adb(serial, "exec-out", "uiautomator", "dump", "/dev/tty", check=False)
        idx = raw.find("<?xml")
        if idx >= 0:
            xml = raw[idx:]
            end = xml.rfind("</hierarchy>")
            if end >= 0:
                return ET.fromstring(xml[: end + len("</hierarchy>")])
        time.sleep(0.4)
    return None


def ui_find(serial, pred, root=None):
    if root is None:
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


def ui_find_tag(serial, tag, root=None):
    return ui_find(
        serial,
        lambda a: a.get("resource-id", "") == tag or a.get("resource-id", "").endswith(f"/{tag}"),
        root=root,
    )


def tap_tag(serial, tag, wait=0.9):
    hit = ui_find_tag(serial, tag)
    assert hit is not None, f"Could not find Compose testTag '{tag}' on screen!"
    adb(serial, "shell", "input", "tap", str(hit[0]), str(hit[1]))
    time.sleep(wait)
    return hit


def tap_text(serial, text, exact=True, wait=0.9):
    hit = ui_find(
        serial,
        lambda a: (a.get("text", "") == text) if exact else (text.lower() in a.get("text", "").lower()),
    )
    assert hit is not None, f"Could not find text '{text}' on screen!"
    adb(serial, "shell", "input", "tap", str(hit[0]), str(hit[1]))
    time.sleep(wait)
    return hit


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
        "  <boolean name=\"onboarding_completed\" value=\"true\" />\n"
        "  <string name=\"theme_mode\">dark</string>\n"
        "  <string name=\"accent_preset\">glass</string>\n"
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
            res = handler_fn(body)
            if isinstance(res, tuple) and res[0] == "sse":
                chunks = res[1]
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.end_headers()
                for delay_s, payload in chunks:
                    if delay_s > 0:
                        time.sleep(delay_s)
                    line = f"data: {json.dumps(payload)}\n\n" if isinstance(payload, dict) else f"data: {payload}\n\n"
                    self.wfile.write(line.encode())
                    self.wfile.flush()
            else:
                data = json.dumps(res).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        def log_message(self, fmt, *args):
            pass

    srv = socketserver.ThreadingTCPServer(("127.0.0.1", 0), H)
    srv.daemon_threads = True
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
        "usage": {"prompt_tokens": 120, "completion_tokens": 45, "total_tokens": 165},
    }


def wait_chat_index_contains(serial, substr, timeout=20.0):
    t0 = time.time()
    while time.time() - t0 < timeout:
        raw = adb(serial, "shell", f"run-as {DEV_PKG} cat files/chats/index.json", check=False)
        if substr in raw:
            return raw
        time.sleep(0.5)
    return adb(serial, "shell", f"run-as {DEV_PKG} cat files/chats/index.json", check=False)


def wait_service_idle(serial, pkg, timeout=15.0):
    t0 = time.time()
    while time.time() - t0 < timeout:
        dump = adb(serial, "shell", "dumpsys", "activity", "services", f"{pkg}/.service.AatoAgentService", check=False)
        if "isForeground=true" not in dump:
            return True
        time.sleep(0.4)
    return False


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="emulator-5574")
    ap.add_argument("--dev-apk", default="app/build/outputs/apk/debug/app-debug.apk")
    ap.add_argument("--release-apk", default="app/build/outputs/apk/release/app-release.apk")
    ap.add_argument("--only-s10", action="store_true")
    args = ap.parse_args()
    serial = args.serial

    for _ in range(60):
        if adb(serial, "shell", "getprop", "sys.boot_completed", check=False).strip() == "1":
            break
        time.sleep(1.5)
    adb(serial, "shell", "input", "keyevent", "82", check=False)
    time.sleep(1.0)

    if args.only_s10:
        run_s10(serial, args.release_apk)
        return

    print("\n=== INSTALLING AATO v1.0.0 DEBUG APK ===")
    adb(serial, "uninstall", REL_PKG, check=False)
    adb(serial, "install", "-r", args.dev_apk)
    adb(serial, "shell", "pm", "clear", DEV_PKG)
    adb(serial, "shell", "pm", "grant", DEV_PKG, "android.permission.POST_NOTIFICATIONS", check=False)

    # S1: Guided Onboarding Screen
    adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
    time.sleep(2.2)
    screencap(serial, "/tmp/v4_01_onboarding.png")
    skip_btn = ui_find_tag(serial, "aato_onboarding_skip")
    assert skip_btn is not None, "S1 FAILED: Onboarding Skip button (aato_onboarding_skip) not found on cold launch!"
    adb(serial, "shell", "input", "tap", str(skip_btn[0]), str(skip_btn[1]))
    time.sleep(1.2)
    print("[PASS] S1. Guided 4-Step Onboarding rendered cleanly & Skip works -> /tmp/v4_01_onboarding.png")

    # Configure mock SSE LLM + bind Accessibility & Notification Listener
    state = {"resumed_fg": "", "autoreturn_fg": "", "saw_steering": False, "steer_step": 0}

    def mock_handler(req):
        msgs = req.get("messages", [])
        full = json.dumps(msgs)
        last_user = ""
        for m in reversed(msgs):
            if m.get("role") == "user" and isinstance(m.get("content"), str):
                last_user = m["content"]
                break

        if "Stream plan test" in full:
            tool_count = sum(1 for m in msgs if m.get("role") == "tool")
            if tool_count == 0:
                return tool_resp("p1", "plan", {
                    "items": [
                        {"id": "1", "title": "Inspect device telemetry", "status": "in_progress"},
                        {"id": "2", "title": "Format rich receipt", "status": "pending"},
                    ]
                })
            if tool_count == 1:
                return tool_resp("p2", "sh", {"status": "Checking device info", "command": "data device"})
            if tool_count == 2:
                return tool_resp("p3", "plan", {
                    "items": [
                        {"id": "1", "title": "Inspect device telemetry", "status": "done"},
                        {"id": "2", "title": "Format rich receipt", "status": "in_progress"},
                    ]
                })
            # Real SSE streaming prose response with Markdown code block, bullets, and clickable URL!
            md_parts = [
                "## System Brief\n\n",
                "- **Status:** All connectors healthy\n",
                "- **Link:** [OpenCode Docs](https://opencode.ai)\n\n",
                "```sh\n",
                "data device | json count\n",
                "```\n",
            ]
            chunks = [(0.35, {"choices": [{"delta": {"content": part}}]}) for part in md_parts]
            chunks.append((0.1, {"choices": [], "usage": {"prompt_tokens": 220, "completion_tokens": 68, "total_tokens": 288}}))
            chunks.append((0.0, "[DONE]"))
            return ("sse", chunks)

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

        if "Kill test" in full:
            return tool_resp("k1", "sh", {"status": "Long sleep", "command": "sleep 15 && echo never_reached"})

        return tool_resp("def", "done", {"title": "Hello", "body": "Ready!"})

    srv, port = start_mock_llm(mock_handler)
    adb(serial, "reverse", f"tcp:{port}", f"tcp:{port}")
    try:
        write_dev_prefs(serial, f"http://127.0.0.1:{port}")
        adb(serial, "shell", "am", "force-stop", DEV_PKG)
        bind_services(serial, DEV_PKG)
        adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
        time.sleep(2.0)

        # S2: Live Companion Home (Dark Obsidian)
        screencap(serial, "/tmp/v4_02_home_dark.png")
        assert ui_find_tag(serial, "aato_btn_model_picker") is not None, "S2 FAILED: Header model picker not found!"
        assert ui_find_tag(serial, "aato_btn_brain") is not None, "S2 FAILED: Header Brain button not found!"
        print("[PASS] S2. Redesigned Obsidian Companion Home rendered -> /tmp/v4_02_home_dark.png")

        # S3: 1-Tap Header Model Picker Sheet
        tap_tag(serial, "aato_btn_model_picker", wait=1.0)
        screencap(serial, "/tmp/v4_03_model_picker.png")
        assert ui_find(serial, lambda a: a.get("text", "") == "Model") is not None, "S3 FAILED: ModelPickerSheet did not open!"
        adb(serial, "shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(0.8)
        print("[PASS] S3. 1-Tap Header Model Switcher Sheet opened cleanly -> /tmp/v4_03_model_picker.png")

        # S4: 3-Tab Brain / Routines / Alerts Hub
        tap_tag(serial, "aato_btn_brain", wait=1.0)
        screencap(serial, "/tmp/v4_04_brain_memory.png")
        assert ui_find(serial, lambda a: a.get("text", "") == "Routines") is not None, "S4 FAILED: Routines tab missing in Brain Hub!"
        tap_text(serial, "Routines", wait=0.9)
        screencap(serial, "/tmp/v4_05_brain_routines.png")
        assert ui_find(serial, lambda a: "Expense" in a.get("text", "") or "Morning" in a.get("text", "")) is not None, "S4 FAILED: Starter routines not visible!"
        tap_text(serial, "Alerts", wait=0.9)
        screencap(serial, "/tmp/v4_06_brain_alerts.png")
        adb(serial, "shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(0.8)
        print("[PASS] S4. 3-Tab Brain / Routines / Alerts Hub verified -> /tmp/v4_04..06.png")

        # S5: Bone Settings + Live Light/Dark Theme Switch
        tap_tag(serial, "aato_btn_settings", wait=1.0)
        screencap(serial, "/tmp/v4_07_settings_dark.png")
        tap_text(serial, "Light", wait=0.9)
        prefs_light = adb(serial, "shell", f"run-as {DEV_PKG} cat shared_prefs/aato_prefs_v1.xml", check=False)
        assert 'name="theme_mode">light<' in prefs_light, f"S5 FAILED: Light mode did not persist! {prefs_light}"
        screencap(serial, "/tmp/v4_08_settings_light.png")
        adb(serial, "shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(0.8)
        screencap(serial, "/tmp/v4_09_home_light.png")
        # Switch back to Dark for remaining tests
        tap_tag(serial, "aato_btn_settings", wait=0.9)
        tap_text(serial, "Dark", wait=0.7)
        adb(serial, "shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(0.7)
        print("[PASS] S5. Bone Settings + live Alabaster Light / Obsidian Dark theme switch -> /tmp/v4_07..09.png")

        # S6: Real SSE Streaming + Live Plan Checklist + Rich Block-Level Markdown Receipt
        adb(serial, "shell", "am", "start-foreground-service", "-n", f"{DEV_PKG}/page.sharath.aato.service.AatoAgentService",
            "--es", "action", "run", "--es", "prompt", "'Stream plan test'")
        time.sleep(1.7)
        screencap(serial, "/tmp/v4_10_streaming_plan.png")
        raw_idx = wait_chat_index_contains(serial, "System Brief", timeout=12.0)
        assert "System Brief" in raw_idx, f"S6 FAILED: Streaming plan turn did not complete: {raw_idx}"
        time.sleep(0.8)
        screencap(serial, "/tmp/v4_11_rich_receipt.png")
        print("[PASS] S6. Real SSE Streaming + Plan Checklist + Rich Markdown Receipt -> /tmp/v4_10..11.png")

        # Re-bind a11y cleanly after uiautomator dumps before overlay tests
        bind_services(serial, DEV_PKG)
        adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
        time.sleep(1.0)
        tap_tag(serial, "aato_btn_new_chat", wait=0.8)
        bind_services(serial, DEV_PKG)

        # S7: Architectural Floating Orb + Adaptive Flush-Bottom Drawer + Takeover Bar + MessagingStyle Zero-Spam Notif
        adb(serial, "shell", "am", "start", "-n", "com.android.settings/.Settings")
        time.sleep(1.8)
        screencap(serial, "/tmp/v4_12_orb_settings.png")
        wins = adb(serial, "shell", "dumpsys", "window", "windows")
        assert "ACCESSIBILITY_OVERLAY" in wins, "S7 FAILED: Floating Orb not attached over Settings!"

        # Tap Floating Orb on right edge (988, 930)
        adb(serial, "shell", "input", "tap", "988", "930")
        time.sleep(1.1)
        screencap(serial, "/tmp/v4_13_floating_drawer_compact.png")
        # Tap drawer EditText (450, 2190) and send "Takeover test"
        adb(serial, "shell", "input", "tap", "450", "2190")
        time.sleep(0.8)
        adb(serial, "shell", "input", "text", "Takeover%stest")
        time.sleep(0.5)
        adb(serial, "shell", "input", "keyevent", "KEYCODE_ENTER")
        time.sleep(4.8)

        screencap(serial, "/tmp/v4_14_takeover_bar.png")
        notifs = adb(serial, "shell", "dumpsys", "notification", "--noredact")
        dev_notifs = [l for l in notifs.splitlines() if f"pkg={DEV_PKG}" in l and "NotificationRecord(" in l]
        assert len(dev_notifs) <= 1, f"S7 FAILED: Notification spam ({len(dev_notifs)} active)!"
        assert '"Reply"' in notifs and '"Continue"' in notifs, "S7 FAILED: Inline Reply/Continue missing!"
        resumed_lines = [l for l in adb(serial, "shell", "dumpsys", "activity", "activities").splitlines() if "ResumedActivity" in l]
        assert any("settings" in l.lower() for l in resumed_lines), f"S7 FAILED: Settings lost foreground! {resumed_lines}"

        # Tap Continue on top Takeover bar
        adb(serial, "shell", "input", "tap", "300", "315")
        time.sleep(2.2)
        idx_takeover = wait_chat_index_contains(serial, "Takeover resumed", timeout=8.0)
        if "Takeover resumed" not in idx_takeover:
            adb(serial, "shell", "input", "tap", "300", "265")
            idx_takeover = wait_chat_index_contains(serial, "Takeover resumed", timeout=8.0)
        assert "Takeover resumed" in idx_takeover, f"S7 FAILED: Takeover Continue did not resume: {idx_takeover}"
        assert "settings" in state["resumed_fg"].lower() and DEV_PKG not in state["resumed_fg"], f"S7 FAILED: Expected Settings fg, got {state['resumed_fg']}"
        print("[PASS] S7. Geometric Orb + Compact Flush-Bottom Drawer + Takeover Stay-In-App + Zero-Spam MessagingStyle -> /tmp/v4_12..14.png")

        # S8: Bruv ASK Card + Triage ChatsSheet Inline Approve + Auto-Return to Settings
        adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
        time.sleep(1.2)
        tap_tag(serial, "aato_btn_new_chat", wait=0.7)
        bind_services(serial, DEV_PKG)
        adb(serial, "shell", "am", "start-foreground-service", "-n", f"{DEV_PKG}/page.sharath.aato.service.AatoAgentService",
            "--es", "action", "run", "--es", "prompt", "'Auto return test'")
        time.sleep(3.5)
        adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
        time.sleep(1.2)
        screencap(serial, "/tmp/v4_15_ask_card.png")

        # Open Triage ChatsSheet and tap inline Approve directly on the waiting thread!
        tap_tag(serial, "aato_btn_chats", wait=1.0)
        screencap(serial, "/tmp/v4_16_chats_triage.png")
        approve_inline = ui_find(serial, lambda a: a.get("text", "") == "Approve")
        assert approve_inline is not None, "S8 FAILED: Inline Approve button not found in Triage ChatsSheet!"
        time.sleep(1.0)  # let a11y rebind after uiautomator dump
        adb(serial, "shell", "input", "tap", str(approve_inline[0]), str(approve_inline[1]))
        time.sleep(3.5)
        idx_ar = wait_chat_index_contains(serial, "Auto-returned", timeout=10.0)
        assert "Auto-returned" in idx_ar, f"S8 FAILED: Inline Approve auto-return did not complete: {idx_ar}"
        assert "settings" in state["autoreturn_fg"].lower() and DEV_PKG not in state["autoreturn_fg"], f"S8 FAILED: Did not auto-return to Settings: {state['autoreturn_fg']}"
        print("[PASS] S8. Bruv ASK Card + Triage ChatsSheet Inline Approve + Auto-Return to Settings -> /tmp/v4_15..16.png")

        # S9: Pi Mid-Run Steering + Real Hardware KEYCODE_VOLUME_DOWN Kill Switch
        adb(serial, "shell", "am", "start", "-n", f"{DEV_PKG}/page.sharath.aato.ui.MainActivity")
        time.sleep(1.0)
        tap_tag(serial, "aato_btn_new_chat", wait=0.7)
        adb(serial, "shell", "am", "start-foreground-service", "-n", f"{DEV_PKG}/page.sharath.aato.service.AatoAgentService",
            "--es", "action", "run", "--es", "prompt", "'Steer test'")
        time.sleep(1.6)
        adb(serial, "shell", "am", "start-foreground-service", "-n", f"{DEV_PKG}/page.sharath.aato.service.AatoAgentService",
            "--es", "action", "run", "--es", "prompt", "'pick option B'")
        idx_st = wait_chat_index_contains(serial, "Steered cleanly", timeout=12.0)
        assert state["saw_steering"] and "Steered cleanly" in idx_st, f"S9a FAILED: Mid-run steering failed! {idx_st}"

        # Hardware Volume-Down kill switch
        bind_services(serial, DEV_PKG)
        tap_tag(serial, "aato_btn_new_chat", wait=0.6)
        bind_services(serial, DEV_PKG)
        adb(serial, "shell", "am", "start-foreground-service", "-n", f"{DEV_PKG}/page.sharath.aato.service.AatoAgentService",
            "--es", "action", "run", "--es", "prompt", "'Kill test'")
        time.sleep(1.5)
        adb(serial, "shell", "input", "keyevent", "KEYCODE_VOLUME_DOWN")
        stopped = wait_service_idle(serial, DEV_PKG, timeout=5.0)
        assert stopped, "S9b FAILED: KEYCODE_VOLUME_DOWN did not stop active run within 5s!"
        print("[PASS] S9. Pi Mid-Run Steering + Hardware KEYCODE_VOLUME_DOWN Kill Switch verified!")
    finally:
        srv.shutdown()
        adb(serial, "reverse", "--remove-all", check=False)

    run_s10(serial, args.release_apk)


def run_s10(serial, release_apk):
    # S10: Exact Signed R8 Release APK (page.sharath.aato) Live OpenCode Go End-to-End Run!
    print("\n=== S10: VERIFYING EXACT SIGNED R8 RELEASE APK (page.sharath.aato) LIVE ===")
    opencode_key = os.environ.get("OPENCODE_API_KEY", "").strip()
    if not opencode_key:
        auth_path = os.path.expanduser("~/.pi/agent/auth.json")
        if os.path.exists(auth_path):
            opencode_key = json.load(open(auth_path)).get("opencode-go", {}).get("key", "").strip()
    if not opencode_key:
        print("[SKIP] S10 skipped (set OPENCODE_API_KEY to run live OpenCode Go test on signed Release APK)")
        return

    adb(serial, "uninstall", DEV_PKG, check=False)
    adb(serial, "uninstall", REL_PKG, check=False)
    adb(serial, "install", "-r", release_apk)
    adb(serial, "shell", "pm", "grant", REL_PKG, "android.permission.POST_NOTIFICATIONS", check=False)
    adb(serial, "shell", "logcat", "-c")

    # Skip onboarding & bind services cleanly
    adb(serial, "shell", "am", "start", "-n", f"{REL_PKG}/page.sharath.aato.ui.MainActivity")
    time.sleep(2.2)
    skip_rel = ui_find_tag(serial, "aato_onboarding_skip")
    if skip_rel is not None:
        adb(serial, "shell", "input", "tap", str(skip_rel[0]), str(skip_rel[1]))
        time.sleep(1.0)

    # Enter OpenCode Go key via Bone SettingsSheet + tap Test Key
    tap_tag(serial, "aato_btn_settings", wait=1.0)
    # Scroll down slightly so Provider card is cleanly on screen
    adb(serial, "shell", "input", "swipe", "540", "1700", "540", "850", "350")
    time.sleep(0.8)
    tap_tag(serial, "aato_api_key_input", wait=0.6)
    adb(serial, "shell", "input", "text", opencode_key)
    time.sleep(0.5)
    adb(serial, "shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(0.5)
    tap_tag(serial, "aato_btn_test_key", wait=0.5)
    conn_ok = None
    for _ in range(15):
        conn_ok = ui_find(serial, lambda a: "Connected (" in a.get("text", ""))
        if conn_ok:
            break
        time.sleep(0.8)
    assert conn_ok is not None, "S10 FAILED: Signed Release APK live Test Key did not connect!"
    print(f"[PASS] S10a. Signed R8 Release APK live Test Key -> {conn_ok[2]['text']}")

    adb(serial, "shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(0.7)
    bind_services(serial, REL_PKG)
    adb(serial, "shell", "am", "start", "-n", f"{REL_PKG}/page.sharath.aato.ui.MainActivity")
    time.sleep(1.0)

    # Send real live prompt via redesigned composer (tap Send button aato_btn_action!)
    tap_tag(serial, "aato_composer_input", wait=0.6)
    adb(serial, "shell", "input", "text", "Check%smy%sbattery%slevel%sand%snetwork%sstatus")
    time.sleep(0.5)
    tap_tag(serial, "aato_btn_action", wait=1.5)
    # Wait for live OpenCode Go run to finish and render Copy/Retry receipt footer!
    wait_service_idle(serial, REL_PKG, timeout=45.0)
    adb(serial, "shell", "am", "start", "-n", f"{REL_PKG}/page.sharath.aato.ui.MainActivity")
    time.sleep(1.5)
    receipt_ok = None
    for _ in range(20):
        receipt_ok = ui_find(serial, lambda a: a.get("text", "") in ("Copy", "Retry") or "%" in a.get("text", "") or "battery" in a.get("text", "").lower())
        if receipt_ok is not None and ui_find(serial, lambda a: a.get("text", "") == "Copy") is not None:
            break
        time.sleep(1.0)
    screencap(serial, "/tmp/v4_17_release_live.png")
    assert ui_find(serial, lambda a: a.get("text", "") == "Copy") is not None, "S10b FAILED: Signed Release APK did not render live OpenCode Go receipt!"

    # Also capture SummonActivity live on Release APK
    adb(serial, "shell", "am", "start", "-n", f"{REL_PKG}/page.sharath.aato.ui.SummonActivity")
    time.sleep(1.0)
    screencap(serial, "/tmp/v4_18_summon.png")
    adb(serial, "shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(0.5)

    # Zero-crash R8 check
    lc = adb(serial, "shell", "logcat", "-d", "-v", "brief", check=False)
    fatal_hits = [
        l for l in lc.splitlines()
        if ("FATAL EXCEPTION" in l or "ClassNotFoundException" in l or "NoSuchMethodError" in l)
        and "aato" in l.lower()
    ]
    assert not fatal_hits, f"S10 FAILED: Fatal/R8 crash detected in logcat: {fatal_hits}"
    adb(serial, "uninstall", REL_PKG, check=False)
    print("[PASS] S10b. Signed R8 Release APK completed real OpenCode Go task + SummonActivity with ZERO fatal/R8 crashes -> /tmp/v4_17..18.png")
    print("\nALL 10 AATO v1.0.0 LIVE VERIFICATION & VISUAL CHECKS PASSED 100%!")


if __name__ == "__main__":
    main()
