#!/usr/bin/env python3
"""
End-to-end Banking Compatibility Verification Suite on Android 16 Emulator.

Simulates 5 real-world banking app security checks against Aato:
  B1. Baseline reproduction: always-on AccessibilityService -> strict bank BLOCKS launch
  B2. Idle RASP flag hygiene: even with always-on A11y (zero ADB), idle Aato drops
      FLAG_REQUEST_FILTER_KEY_EVENTS, FLAG_REQUEST_ENHANCED_WEB_ACCESSIBILITY,
      FLAG_INCLUDE_NOT_IMPORTANT_VIEWS, and FLAG_REPORT_VIEW_IDS -> RASP check PASSES
  B3. Auto-hide Floating Orb over protected banking apps: zero TYPE_ACCESSIBILITY_OVERLAY
      windows attached & zero FLAG_WINDOW_IS_OBSCURED touches -> Overlay guard PASSES
  B4. Zero-ADB Auto-Pause (`autoPauseForBankingApps` via `disableSelf()`): opening a
      protected banking app automatically disables AatoAccessibilityService -> strict bank PASSES
  B5. On-Demand Screen Control (`WRITE_SECURE_SETTINGS`):
      - Idle -> strict bank PASSES (0 third-party accessibility services)
      - Agent run triggered -> Aato auto-enables A11y, completes real `phone snap` + `phone tap`
        task on `bank_obscured`, then auto-disables A11y on completion!
      - Post-run -> strict bank PASSES again!

Usage:
  python3 scripts/verify_banking.py --serial emulator-5554
"""
import argparse
import http.server
import json
import re
import subprocess
import sys
import threading
import time

AATO_PKG = "page.sharath.aato.dev"
AATO_SERVICE = f"{AATO_PKG}/page.sharath.aato.service.AatoAccessibilityService"
HARNESS_PKG = "page.sharath.aato.harness"
MOCK_PORT = 18109


def adb(serial, *args, check=True, input_bytes=None):
    cmd = ["adb", "-s", serial, *args]
    res = subprocess.run(cmd, input=input_bytes, capture_output=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {res.stderr.decode(errors='replace')}")
    return res.stdout.decode(errors="replace")


def write_prefs(serial, *, on_demand=False, hide_overlay=True, auto_pause=False, extra_pkgs=None):
    extra_xml = ""
    if extra_pkgs:
        items = "".join(f"<string>{p}</string>" for p in extra_pkgs)
        extra_xml = f'<set name="banking_extra_packages">{items}</set>'
    prefs = f"""<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="provider">opencode-go</string>
    <string name="key_opencode_go">harness_mock_key</string>
    <string name="model_opencode_go">deepseek-v4.1-flash-fast</string>
    <string name="custom_base_url">http://127.0.0.1:{MOCK_PORT}</string>
    <boolean name="onboarding_completed" value="true" />
    <boolean name="floating_bubble_enabled" value="true" />
    <boolean name="banking_on_demand_control" value="{str(on_demand).lower()}" />
    <boolean name="banking_hide_overlay" value="{str(hide_overlay).lower()}" />
    <boolean name="banking_auto_pause" value="{str(auto_pause).lower()}" />
    {extra_xml}
</map>
"""
    adb(
        serial,
        "shell",
        f"run-as {AATO_PKG} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/aato_prefs_v1.xml'",
        input_bytes=prefs.encode(),
    )


def set_a11y_enabled(serial, enabled: bool):
    if enabled:
        adb(serial, "shell", "appops", "set", AATO_PKG, "ACCESS_RESTRICTED_SETTINGS", "allow", check=False)
        adb(serial, "shell", "settings", "put", "secure", "enabled_accessibility_services", AATO_SERVICE)
        adb(serial, "shell", "settings", "put", "secure", "accessibility_enabled", "1")
    else:
        adb(serial, "shell", "settings", "delete", "secure", "enabled_accessibility_services", check=False)
        adb(serial, "shell", "settings", "put", "secure", "accessibility_enabled", "0")


def launch_harness(serial, mode: str):
    adb(
        serial,
        "shell",
        "am",
        "start",
        "-n",
        f"{HARNESS_PKG}/.TortureActivity",
        "--es",
        "mode",
        mode,
        "--activity-clear-top",
        "--activity-single-top",
    )


def read_harness_events(serial) -> list[dict]:
    raw = adb(serial, "shell", f"run-as {HARNESS_PKG} cat files/harness_events.json", check=False).strip()
    try:
        return json.loads(raw) if raw else []
    except Exception:
        return []


def has_aato_overlay_window(serial) -> bool:
    out = adb(serial, "shell", "dumpsys", "window", "windows", check=False)
    for line in out.splitlines():
        if AATO_PKG in line and ("TYPE_ACCESSIBILITY_OVERLAY" in line or "ty=ACCESSIBILITY_OVERLAY" in line):
            return True
    # Also check block-style dumpsys window entries
    blocks = out.split("Window #")
    for b in blocks[1:]:
        if AATO_PKG in b and ("ACCESSIBILITY_OVERLAY" in b) and ("isOnScreen=true" in b or "mHasSurface=true" in b):
            return True
    return False


def get_enabled_a11y_services(serial) -> str:
    return adb(serial, "shell", "settings", "get", "secure", "enabled_accessibility_services", check=False).strip()


class MockRunState:
    def __init__(self):
        self.turn = 0
        self.done = threading.Event()


MOCK_STATE = MockRunState()


class MockLLMHandler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        body = json.loads(self.rfile.read(length).decode())
        msgs = body.get("messages", [])
        last_tool = ""
        for m in reversed(msgs):
            if m.get("role") == "tool":
                last_tool = str(m.get("content", ""))
                break
        MOCK_STATE.turn += 1
        if MOCK_STATE.turn == 1:
            name, args = "sh", {"status": "Inspecting screen", "command": "phone snap"}
        elif MOCK_STATE.turn == 2:
            ref = "@e2"
            for line in last_tool.splitlines():
                if "view statement" in line.lower():
                    m = re.match(r"\s*(@e\d+)\b", line)
                    if m:
                        ref = m.group(1)
                        break
            name, args = "sh", {"status": "Tapping View Statement", "command": f"phone tap {ref} && phone wait 400"}
        else:
            name, args = "done", {"title": "Done", "body": "On-demand run completed"}
            MOCK_STATE.done.set()

        resp = {
            "id": f"bank_{MOCK_STATE.turn}",
            "choices": [{
                "index": 0,
                "finish_reason": "tool_calls",
                "message": {
                    "role": "assistant",
                    "content": None,
                    "tool_calls": [{
                        "id": f"tc_{MOCK_STATE.turn}",
                        "type": "function",
                        "function": {"name": name, "arguments": json.dumps(args)},
                    }],
                },
            }],
            "usage": {"prompt_tokens": 80, "completion_tokens": 25, "total_tokens": 105},
        }
        raw = json.dumps(resp).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def log_message(self, *args):
        pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", required=True)
    args = ap.parse_args()
    serial = args.serial

    adb(serial, "reverse", f"tcp:{MOCK_PORT}", f"tcp:{MOCK_PORT}")
    srv = http.server.HTTPServer(("127.0.0.1", MOCK_PORT), MockLLMHandler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()

    results = []

    def record_result(name: str, ok: bool, detail: str):
        results.append((name, ok, detail))
        print(f"[{'PASS' if ok else 'FAIL'}] {name}: {detail}")

    # ------------------------------------------------------------------
    # B1: Baseline reproduction — always-on A11y triggers strict bank block
    # ------------------------------------------------------------------
    adb(serial, "shell", "pm", "revoke", AATO_PKG, "android.permission.WRITE_SECURE_SETTINGS", check=False)
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    write_prefs(serial, on_demand=False, hide_overlay=True, auto_pause=False)
    set_a11y_enabled(serial, True)
    time.sleep(1.5)
    launch_harness(serial, "bank_strict_a11y")
    time.sleep(1.2)
    ev1 = read_harness_events(serial)
    ok1 = any(e["event"] == "BANK_BLOCKED_A11Y" for e in ev1)
    record_result("B1_baseline_strict_bank_detects_always_on_a11y", ok1, str([e["event"] for e in ev1]))

    # ------------------------------------------------------------------
    # B2: Idle RASP flag hygiene (zero ADB, always-on A11y, idle flags clean)
    # ------------------------------------------------------------------
    launch_harness(serial, "bank_flags_rasp")
    time.sleep(1.2)
    ev2 = read_harness_events(serial)
    ok2 = any(e["event"] == "BANK_RASP_FLAGS_CLEAN" for e in ev2) and not any(
        e["event"] == "BANK_RASP_FLAGS_FLAGGED" for e in ev2
    )
    record_result("B2_idle_rasp_flags_clean", ok2, str([(e["event"], e["detail"]) for e in ev2]))

    # ------------------------------------------------------------------
    # B3: Auto-hide Floating Orb over protected banking app
    # ------------------------------------------------------------------
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    write_prefs(serial, on_demand=False, hide_overlay=True, auto_pause=False, extra_pkgs=[HARNESS_PKG])
    set_a11y_enabled(serial, False)
    time.sleep(0.4)
    set_a11y_enabled(serial, True)
    time.sleep(1.5)
    # First go to Home so Floating Orb attaches on launcher
    adb(serial, "shell", "input", "keyevent", "KEYCODE_HOME")
    time.sleep(1.0)
    orb_on_home = has_aato_overlay_window(serial)
    # Now open protected banking overlay guard screen
    launch_harness(serial, "bank_overlay_guard")
    time.sleep(1.2)
    orb_on_bank = has_aato_overlay_window(serial)
    # Tap right edge where floating orb normally sits (x=960, y=900) and center (x=540, y=1100)
    adb(serial, "shell", "input", "tap", "960", "900")
    time.sleep(0.6)
    ev3 = read_harness_events(serial)
    ok3 = (not orb_on_bank) and any(e["event"] == "BANK_OVERLAY_TOUCH_CLEAN" for e in ev3) and not any(
        e["event"] == "OBSCURED_TOUCH_BLOCKED" for e in ev3
    )
    record_result(
        "B3_auto_hide_orb_over_protected_bank",
        ok3,
        f"orb_on_home={orb_on_home} orb_on_bank={orb_on_bank} events={[e['event'] for e in ev3]}",
    )

    # ------------------------------------------------------------------
    # B4: Zero-ADB Auto-Pause (`disableSelf()`) on opening protected bank
    # ------------------------------------------------------------------
    adb(serial, "shell", "pm", "revoke", AATO_PKG, "android.permission.WRITE_SECURE_SETTINGS", check=False)
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    write_prefs(serial, on_demand=False, hide_overlay=True, auto_pause=True, extra_pkgs=[HARNESS_PKG])
    set_a11y_enabled(serial, False)
    time.sleep(0.4)
    set_a11y_enabled(serial, True)
    time.sleep(1.5)
    adb(serial, "shell", "input", "keyevent", "KEYCODE_HOME")
    time.sleep(0.8)
    launch_harness(serial, "bank_strict_a11y")
    time.sleep(1.5)
    a11y_after_open = get_enabled_a11y_services(serial)
    # Re-open bank now that auto-pause disabled Aato
    launch_harness(serial, "bank_strict_a11y")
    time.sleep(1.2)
    ev4 = read_harness_events(serial)
    ok4 = (AATO_PKG not in a11y_after_open) and any(e["event"] == "BANK_OPENED_CLEAN" for e in ev4)
    record_result(
        "B4_zero_adb_auto_pause_disables_self",
        ok4,
        f"enabled_after='{a11y_after_open}' events={[e['event'] for e in ev4]}",
    )

    # ------------------------------------------------------------------
    # B5: On-Demand Screen Control (`WRITE_SECURE_SETTINGS`) full round-trip
    # ------------------------------------------------------------------
    adb(serial, "shell", "pm", "grant", AATO_PKG, "android.permission.WRITE_SECURE_SETTINGS")
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    write_prefs(serial, on_demand=True, hide_overlay=True, auto_pause=False)
    set_a11y_enabled(serial, False)
    time.sleep(0.8)

    # B5a: While idle, strict banking app opens cleanly!
    launch_harness(serial, "bank_strict_a11y")
    time.sleep(1.0)
    ev5_before = read_harness_events(serial)
    ok5_before = any(e["event"] == "BANK_OPENED_CLEAN" for e in ev5_before)

    # B5b: Trigger a real agent run on `bank_obscured` while A11y is OFF -> auto-enables, taps button, auto-disables!
    launch_harness(serial, "bank_obscured")
    time.sleep(1.0)
    MOCK_STATE.turn = 0
    MOCK_STATE.done.clear()
    adb(
        serial,
        "shell",
        "am",
        "start-foreground-service",
        "-n",
        f"{AATO_PKG}/page.sharath.aato.service.AatoAgentService",
        "--es",
        "action",
        "run",
        "--es",
        "prompt",
        "Tap View Statement in on-demand mode",
    )
    finished = MOCK_STATE.done.wait(timeout=18.0)
    time.sleep(1.5)
    ev5_run = read_harness_events(serial)
    a11y_after_run = get_enabled_a11y_services(serial)

    # B5c: Re-open strict banking app -> still 100% clean because Aato auto-disabled A11y!
    launch_harness(serial, "bank_strict_a11y")
    time.sleep(1.0)
    ev5_after = read_harness_events(serial)
    ok5_after = any(e["event"] == "BANK_OPENED_CLEAN" for e in ev5_after)
    ok5_run = finished and any(e["event"] == "BANK_BUTTON_CLICKED" for e in ev5_run) and (AATO_PKG not in a11y_after_run)
    record_result(
        "B5_on_demand_control_full_lifecycle",
        ok5_before and ok5_run and ok5_after,
        f"before={ok5_before} run_clicked={any(e['event'] == 'BANK_BUTTON_CLICKED' for e in ev5_run)} "
        f"a11y_after='{a11y_after_run}' after={ok5_after}",
    )

    srv.shutdown()
    passed = sum(1 for _, ok, _ in results if ok)
    print(f"\nBANKING VERIFICATION SUMMARY: {passed}/{len(results)} passed")
    sys.exit(0 if passed == len(results) else 1)


if __name__ == "__main__":
    main()
