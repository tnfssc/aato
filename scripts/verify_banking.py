#!/usr/bin/env python3
"""
End-to-end Banking Compatibility & Lockscreen Verification Suite on Android 16 Emulator.

Simulates 7 real-world banking / RASP / lockscreen scenarios against Aato:
  B1. Baseline reproduction: always-on AccessibilityService -> strict bank BLOCKS launch
  B2. Idle RASP flag hygiene: even with always-on A11y (zero ADB), idle Aato drops
      FLAG_REQUEST_FILTER_KEY_EVENTS, FLAG_REQUEST_ENHANCED_WEB_ACCESSIBILITY,
      FLAG_INCLUDE_NOT_IMPORTANT_VIEWS, and FLAG_REPORT_VIEW_IDS -> RASP check PASSES
  B3. Auto-hide Floating Orb over protected banking apps: zero TYPE_ACCESSIBILITY_OVERLAY
      windows attached & zero FLAG_WINDOW_IS_OBSCURED touches -> Overlay guard PASSES
  B4. Zero-ADB Auto-Pause (`autoPauseForBankingApps` via `disableSelf()` + Deep Component Hiding):
      opening a protected banking app automatically disables AatoAccessibilityService AND hides
      both Accessibility & Notification components -> Full 6-check RASP gauntlet PASSES
  B5. On-Demand Screen Control (`WRITE_SECURE_SETTINGS` + Deep Component Hiding):
      - Idle -> Full 6-check RASP gauntlet PASSES (0 enabled & 0 installed sideloaded A11y/Notif!)
      - Agent run triggered -> Aato re-enables component, auto-binds A11y, completes real
        `phone snap` + `phone tap` task on `bank_obscured`, then tears down & hides component again!
      - Post-run -> Full 6-check RASP gauntlet PASSES again!
  B6. Deep Component Resume: triggering `ACTION_RESUME_CONTROL` restores components & Notification
      Listener cleanly (zero lockout!).
  B7. Lockscreen Hard Gate: locking the screen immediately detaches Aato's floating orb overlay
      AND blocks screen actions on the lockscreen; unlocking restores cleanly.

Usage:
  python3 scripts/verify_banking.py --serial emulator-5574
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
AATO_NOTIF_SERVICE = f"{AATO_PKG}/page.sharath.aato.service.AatoNotificationListener"
HARNESS_PKG = "page.sharath.aato.harness"
MOCK_PORT = 18109


def adb(serial, *args, check=True, input_bytes=None):
    cmd = ["adb", "-s", serial, *args]
    res = subprocess.run(cmd, input=input_bytes, capture_output=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {res.stderr.decode(errors='replace')}")
    return res.stdout.decode(errors="replace")


def write_prefs(
    serial,
    *,
    on_demand=False,
    hide_overlay=True,
    auto_pause=False,
    deep_shield=True,
    pause_notifs=True,
    extra_pkgs=None,
):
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
    <boolean name="banking_on_demand_explicit" value="true" />
    <boolean name="banking_hide_overlay" value="{str(hide_overlay).lower()}" />
    <boolean name="banking_auto_pause" value="{str(auto_pause).lower()}" />
    <boolean name="banking_deep_shield" value="{str(deep_shield).lower()}" />
    <boolean name="banking_pause_notifs" value="{str(pause_notifs).lower()}" />
    {extra_xml}
</map>
"""
    adb(
        serial,
        "shell",
        f"run-as {AATO_PKG} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/aato_prefs_v1.xml'",
        input_bytes=prefs.encode(),
    )


def ensure_components_enabled(serial):
    pm_dump = adb(serial, "shell", "dumpsys", "package", AATO_PKG, check=False)
    if "disabledComponents:" not in pm_dump:
        return
    # Open MainActivity briefly (with bankingPausedByUser=false & onDemand=false) so Aato
    # cleanly re-enables its own PackageManager components just like a real user opening the app!
    adb(
        serial,
        "shell",
        "am",
        "start",
        "-n",
        f"{AATO_PKG}/page.sharath.aato.ui.MainActivity",
        check=False,
    )
    for _ in range(15):
        time.sleep(0.25)
        pm_dump = adb(serial, "shell", "dumpsys", "package", AATO_PKG, check=False)
        if "disabledComponents:" not in pm_dump:
            break
    time.sleep(0.8)
    adb(serial, "shell", "input", "keyevent", "KEYCODE_HOME", check=False)
    time.sleep(0.6)


def set_a11y_enabled(serial, enabled: bool):
    if enabled:
        ensure_components_enabled(serial)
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
        self.last_tool = ""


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
        MOCK_STATE.last_tool = last_tool
        MOCK_STATE.turn += 1
        if MOCK_STATE.turn == 1:
            name, args = "sh", {"status": "Inspecting screen", "command": "phone snap"}
        elif MOCK_STATE.turn == 2:
            if "locked" in last_tool.lower():
                name, args = "done", {"title": "Locked", "body": last_tool}
                MOCK_STATE.done.set()
            else:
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

    # Make sure screen is unlocked before starting
    adb(serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP", check=False)
    adb(serial, "shell", "wm", "dismiss-keyguard", check=False)
    time.sleep(0.5)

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
    adb(serial, "shell", "input", "keyevent", "KEYCODE_HOME")
    time.sleep(1.0)
    orb_on_home = has_aato_overlay_window(serial)
    launch_harness(serial, "bank_overlay_guard")
    time.sleep(1.8)
    orb_on_bank = has_aato_overlay_window(serial)
    adb(serial, "shell", "input", "tap", "960", "900")
    time.sleep(0.6)
    ev3 = read_harness_events(serial)
    ok3 = orb_on_home and (not orb_on_bank) and any(e["event"] == "BANK_OVERLAY_TOUCH_CLEAN" for e in ev3) and not any(
        e["event"] == "OBSCURED_TOUCH_BLOCKED" for e in ev3
    )
    record_result(
        "B3_auto_hide_orb_over_protected_bank",
        ok3,
        f"orb_on_home={orb_on_home} orb_on_bank={orb_on_bank} events={[e['event'] for e in ev3]}",
    )

    # ------------------------------------------------------------------
    # B4: Zero-ADB Auto-Pause + Deep Component Hiding vs FULL 6-check RASP Gauntlet
    #     (enabled a11y + installed sideload a11y + queryIntentServices a11y + notif listener!)
    # ------------------------------------------------------------------
    adb(serial, "shell", "pm", "revoke", AATO_PKG, "android.permission.WRITE_SECURE_SETTINGS", check=False)
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    write_prefs(serial, on_demand=False, hide_overlay=True, auto_pause=True, deep_shield=True, pause_notifs=True, extra_pkgs=[HARNESS_PKG])
    set_a11y_enabled(serial, False)
    time.sleep(0.4)
    set_a11y_enabled(serial, True)
    time.sleep(1.5)
    adb(serial, "shell", "input", "keyevent", "KEYCODE_HOME")
    time.sleep(0.8)
    launch_harness(serial, "bank_full_rasp_suite")
    time.sleep(2.4)
    # Re-open bank now that auto-pause disabled A11y + hid both Accessibility & Notification components
    launch_harness(serial, "bank_full_rasp_suite")
    time.sleep(1.2)
    ev4 = read_harness_events(serial)
    ok4 = any(e["event"] == "BANK_FULL_RASP_PASSED" for e in ev4)
    record_result(
        "B4_zero_adb_deep_auto_pause_passes_full_rasp_gauntlet",
        ok4,
        str([(e["event"], e["detail"]) for e in ev4]),
    )

    # ------------------------------------------------------------------
    # B5: On-Demand Screen Control + Deep Component Teardown round-trip
    #     Starts directly from B4's hidden-component state (both A11y & Notif disabled in PM!)
    # ------------------------------------------------------------------
    adb(serial, "shell", "pm", "grant", AATO_PKG, "android.permission.WRITE_SECURE_SETTINGS")
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    write_prefs(serial, on_demand=True, hide_overlay=True, auto_pause=True, deep_shield=True, pause_notifs=True)
    time.sleep(0.5)

    # B5a: While idle & hidden, full 6-check RASP gauntlet passes!
    launch_harness(serial, "bank_full_rasp_suite")
    time.sleep(1.0)
    ev5_before = read_harness_events(serial)
    ok5_before = any(e["event"] == "BANK_FULL_RASP_PASSED" for e in ev5_before)

    # B5b: Trigger real agent run on `bank_obscured` while component is DISABLED & A11y is OFF ->
    #      Aato re-enables component, waits for AMS, binds A11y, snaps & taps button, then disables & hides again!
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
        "Tap View Statement in on-demand deep shield mode",
    )
    finished = MOCK_STATE.done.wait(timeout=22.0)
    time.sleep(2.0)
    ev5_run = read_harness_events(serial)
    a11y_after_run = get_enabled_a11y_services(serial)

    # B5c: Re-open full 6-check RASP gauntlet -> passes again!
    launch_harness(serial, "bank_full_rasp_suite")
    time.sleep(1.0)
    ev5_after = read_harness_events(serial)
    ok5_after = any(e["event"] == "BANK_FULL_RASP_PASSED" for e in ev5_after)
    ok5_run = finished and any(e["event"] == "BANK_BUTTON_CLICKED" for e in ev5_run) and (AATO_PKG not in a11y_after_run)
    record_result(
        "B5_on_demand_deep_shield_full_lifecycle",
        ok5_before and ok5_run and ok5_after,
        f"before={ok5_before} run_clicked={any(e['event'] == 'BANK_BUTTON_CLICKED' for e in ev5_run)} "
        f"a11y_after='{a11y_after_run}' after={[(e['event'], e['detail']) for e in ev5_after]}",
    )

    # ------------------------------------------------------------------
    # B6: Component visibility check after On-Demand teardown (verified disabled in PM)
    # ------------------------------------------------------------------
    pm_dump = adb(serial, "shell", "dumpsys", "package", AATO_PKG, check=False)
    ok6 = "page.sharath.aato.service.AatoAccessibilityService" in pm_dump.split("disabledComponents:")[-1].split("\n\n")[0] if "disabledComponents:" in pm_dump else False
    record_result("B6_deep_shield_hides_component_in_pm", ok6, f"disabled_in_pm={ok6}")

    # ------------------------------------------------------------------
    # B7: Lockscreen Hard Gate (orb detaches on lock + screen actions blocked while locked)
    # ------------------------------------------------------------------
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    write_prefs(serial, on_demand=False, hide_overlay=True, auto_pause=False, deep_shield=True)
    set_a11y_enabled(serial, True)
    time.sleep(2.4)
    adb(serial, "shell", "input", "keyevent", "KEYCODE_HOME")
    time.sleep(1.8)
    orb_before_lock = has_aato_overlay_window(serial)

    # Enable real Android keyguard lockscreen on emulator, lock, and wake onto lockscreen!
    adb(serial, "shell", "locksettings", "set-disabled", "false", check=False)
    time.sleep(0.3)
    try:
        adb(serial, "shell", "input", "keyevent", "KEYCODE_SLEEP")
        time.sleep(1.2)
        adb(serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP")
        time.sleep(1.2)
        orb_on_lockscreen = has_aato_overlay_window(serial)

        # Trigger agent run while locked -> `phone snap` MUST be blocked by lockscreen gate!
        MOCK_STATE.turn = 0
        MOCK_STATE.last_tool = ""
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
            "Try inspecting lockscreen",
        )
        lock_done = MOCK_STATE.done.wait(timeout=14.0)
        lock_blocked_snap = "locked" in MOCK_STATE.last_tool.lower()

        # Unlock cleanly (swipe up on swipe keyguard + dismiss-keyguard)
        adb(serial, "shell", "wm", "dismiss-keyguard", check=False)
        adb(serial, "shell", "input", "swipe", "540", "1900", "540", "600", "250", check=False)
        time.sleep(1.6)
        orb_after_unlock = has_aato_overlay_window(serial)
    finally:
        adb(serial, "shell", "locksettings", "set-disabled", "true", check=False)
        adb(serial, "shell", "wm", "dismiss-keyguard", check=False)

    ok7 = orb_before_lock and (not orb_on_lockscreen) and lock_done and lock_blocked_snap and orb_after_unlock
    record_result(
        "B7_lockscreen_hard_gate",
        ok7,
        f"orb_before={orb_before_lock} orb_locked={orb_on_lockscreen} blocked_snap={lock_blocked_snap} orb_after_unlock={orb_after_unlock} last_tool={MOCK_STATE.last_tool[:120]!r}",
    )

    # ------------------------------------------------------------------
    # B8: Notification Access Detection & Auto-Rebind (even after force-stop!)
    # ------------------------------------------------------------------
    set_a11y_enabled(serial, False)
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    write_prefs(serial, on_demand=False, hide_overlay=True, auto_pause=False, deep_shield=True, pause_notifs=False)
    ensure_components_enabled(serial)
    adb(serial, "shell", "cmd", "notification", "allow_listener", AATO_NOTIF_SERVICE, check=False)
    time.sleep(0.6)
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    time.sleep(0.6)
    # Launch Settings sheet directly and verify Notifications tile shows Active (NOT Off!)
    adb(
        serial,
        "shell",
        "am",
        "start",
        "-n",
        f"{AATO_PKG}/page.sharath.aato.ui.MainActivity",
        "--es",
        "open_sheet",
        "settings",
    )
    time.sleep(2.5)
    ui_xml = ""
    for _ in range(5):
        adb(serial, "shell", "rm", "-f", "/data/local/tmp/aato_settings_ui.xml", check=False)
        adb(serial, "shell", "uiautomator", "dump", "/data/local/tmp/aato_settings_ui.xml", check=False)
        ui_xml = adb(serial, "shell", "cat", "/data/local/tmp/aato_settings_ui.xml", check=False)
        if "aato_connector_notifs" in ui_xml:
            break
        time.sleep(1.0)
    # Find the aato_connector_notifs node and verify its status text is Active / logged (not Off!)
    notif_tile_ok = False
    m_tile = re.search(r'resource-id="aato_connector_notifs".*?</node>', ui_xml, re.S)
    tile_snippet = m_tile.group(0) if m_tile else ""
    if ("Active" in tile_snippet or "logged" in tile_snippet) and 'text="Off"' not in tile_snippet:
        notif_tile_ok = True
    # Clean up listener permission
    adb(serial, "shell", "cmd", "notification", "disallow_listener", AATO_NOTIF_SERVICE, check=False)
    record_result(
        "B8_notification_access_detected_and_rebound",
        notif_tile_ok,
        f"matched={bool(m_tile)} has_active={'Active' in tile_snippet or 'logged' in tile_snippet}",
    )

    # ------------------------------------------------------------------
    # B9: Paused Resume Pill in StreamScreen shows exact banking app reason
    # ------------------------------------------------------------------
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    set_a11y_enabled(serial, False)
    prefs_paused = f"""<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="provider">opencode-go</string>
    <string name="key_opencode_go">harness_mock_key</string>
    <string name="model_opencode_go">deepseek-v4.1-flash-fast</string>
    <string name="custom_base_url">http://127.0.0.1:{MOCK_PORT}</string>
    <boolean name="onboarding_completed" value="true" />
    <boolean name="banking_on_demand_control" value="false" />
    <boolean name="banking_on_demand_explicit" value="true" />
    <boolean name="banking_paused_by_user" value="true" />
    <string name="banking_paused_reason_app">ENBD X</string>
</map>
"""
    adb(
        serial,
        "shell",
        f"run-as {AATO_PKG} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/aato_prefs_v1.xml'",
        input_bytes=prefs_paused.encode(),
    )
    time.sleep(0.5)
    adb(
        serial,
        "shell",
        "am",
        "start",
        "-n",
        f"{AATO_PKG}/page.sharath.aato.ui.MainActivity",
    )
    time.sleep(2.5)
    stream_xml = ""
    for _ in range(4):
        adb(serial, "shell", "rm", "-f", "/data/local/tmp/aato_stream_ui.xml", check=False)
        adb(serial, "shell", "uiautomator", "dump", "/data/local/tmp/aato_stream_ui.xml", check=False)
        stream_xml = adb(serial, "shell", "cat", "/data/local/tmp/aato_stream_ui.xml", check=False)
        if "aato_paused_resume_pill" in stream_xml:
            break
        time.sleep(1.0)
    ok9 = ("aato_paused_resume_pill" in stream_xml) and ("ENBD X" in stream_xml)
    record_result(
        "B9_paused_resume_pill_shows_reason_in_stream",
        ok9,
        f"has_pill={'aato_paused_resume_pill' in stream_xml} has_reason={'ENBD X' in stream_xml}",
    )

    srv.shutdown()
    passed = sum(1 for _, ok, _ in results if ok)
    print(f"\nBANKING VERIFICATION SUMMARY: {passed}/{len(results)} passed")
    sys.exit(0 if passed == len(results) else 1)


if __name__ == "__main__":
    main()
