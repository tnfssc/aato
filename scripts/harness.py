#!/usr/bin/env python3
"""
Deterministic Android Automation Torture-Test Harness for Aato.

Exercises Aato's REAL AccessibilityService + OverlayController + AndroidShellSandbox + AgentSession
against `page.sharath.aato.harness` (simulating HDFC Bank tapjacking guards, Noon/Careem sticky footers,
bottom nav tabs, horizontal carousels, React Native hidden nodes, WebViews, pure-Canvas vision targets,
and IME search bars) and asserts ground-truth callbacks inside the target app!

Usage:
  python3 scripts/harness.py [--serial emulator-5574] [--only bank_obscured]
"""
import argparse
import http.server
import json
import os
import re
import subprocess
import sys
import threading
import time

AATO_PKG = "page.sharath.aato.dev"
HARNESS_PKG = "page.sharath.aato.harness"
MOCK_PORT = 18099


def adb(serial, *args, check=True, input_bytes=None):
    cmd = ["adb", "-s", serial, *args]
    res = subprocess.run(cmd, input=input_bytes, capture_output=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {res.stderr.decode(errors='replace')}")
    return res.stdout.decode(errors="replace")


def find_ref_in_snap(snap_text: str, needle: str) -> str | None:
    for line in snap_text.splitlines():
        if needle.lower() in line.lower():
            m = re.match(r"\s*(@e\d+)\b", line)
            if m:
                return m.group(1)
    return None


class ScriptedCase:
    def __init__(self, name: str, mode: str, planner, verifier):
        self.name = name
        self.mode = mode
        self.planner = planner  # fn(turn, last_tool_text) -> (tool_name, args_dict)
        self.verifier = verifier  # fn(events, trace) -> (passed: bool, reason: str)


def make_cases() -> list[ScriptedCase]:
    def bank_planner(turn, last):
        if turn == 1:
            return "sh", {"status": "Snapping bank screen", "command": "phone snap"}
        if turn == 2:
            ref = find_ref_in_snap(last, "View Statement") or "@e2"
            return "sh", {"status": "Tapping View Statement", "command": f"phone tap {ref} && phone wait 500 && phone swipe up && phone wait 600 && phone snap"}
        return "done", {"title": "Done", "body": "Completed bank_obscured"}

    def bank_verify(events, trace):
        names = [e["event"] for e in events]
        obscured = [e for e in events if e["event"] == "OBSCURED_TOUCH_BLOCKED"]
        ok = ("BANK_BUTTON_CLICKED" in names) and ("BANK_SCROLLED" in names) and not obscured
        return ok, f"events={names} obscured={len(obscured)}"

    def sticky_planner(turn, last):
        if turn == 1:
            return "sh", {"status": "Scrolling sticky feed", "command": "phone swipe up && phone wait 500 && phone swipe up && phone wait 500 && phone snap"}
        if turn == 2:
            ref = find_ref_in_snap(last, "Account") or "@e99"
            return "sh", {"status": "Tapping Account bottom tab", "command": f"phone tap {ref} && phone wait 500"}
        return "done", {"title": "Done", "body": "Completed sticky_feed"}

    def sticky_verify(events, trace):
        names = [e["event"] for e in events]
        ok = ("FEED_SCROLLED" in names) and ("BOTTOM_TAB_CLICKED" in names)
        return ok, f"events={names}"

    def carousel_planner(turn, last):
        if turn == 1:
            return "sh", {"status": "Swiping carousel left", "command": "phone snap && phone swipe left && phone wait 500 && phone swipe left && phone wait 400"}
        return "done", {"title": "Done", "body": "Completed carousel"}

    def carousel_verify(events, trace):
        names = [e["event"] for e in events]
        return ("CAROUSEL_SCROLLED" in names), f"events={names}"

    def nested_planner(turn, last):
        if turn == 1:
            return "sh", {"status": "Snapping nested & hidden views", "command": "phone snap"}
        if turn == 2:
            r1 = find_ref_in_snap(last, "Order #8841")
            r2 = find_ref_in_snap(last, "Download Invoice PDF")
            cmds = []
            if r1:
                cmds.append(f"phone tap {r1} && phone wait 400")
            if r2:
                cmds.append(f"phone tap {r2} && phone wait 400")
            if not cmds:
                cmds.append("echo MISSING_REFS")
            return "sh", {"status": "Tapping nested + hidden buttons", "command": " && ".join(cmds)}
        return "done", {"title": "Done", "body": "Completed nested_hidden"}

    def nested_verify(events, trace):
        names = [e["event"] for e in events]
        ok = ("NESTED_CARD_CLICKED" in names) and ("HIDDEN_VIEW_CLICKED" in names)
        return ok, f"events={names}"

    def webview_planner(turn, last):
        if turn == 1:
            return "sh", {"status": "Snapping WebView DOM", "command": "phone wait 800 && phone snap"}
        if turn == 2:
            ref = find_ref_in_snap(last, "Export CSV")
            cmd = f"phone tap {ref} && phone wait 500 && phone swipe up && phone wait 600" if ref else "phone swipe up && phone wait 600"
            return "sh", {"status": "Clicking WebView button & scrolling", "command": cmd}
        return "done", {"title": "Done", "body": "Completed webview"}

    def webview_verify(events, trace):
        names = [e["event"] for e in events]
        ok = ("WEBVIEW_BUTTON_CLICKED" in names) and ("WEBVIEW_SCROLLED" in names)
        return ok, f"events={names}"

    def canvas_planner(turn, last):
        if turn == 1:
            # Target button is drawn at x=58%..92%, y=62%..74% of content area (below ~100px status banner)
            # Normalized 0..1000 center is ~(750, 700)
            return "sh", {"status": "Tapping visual target (0..1000)", "command": "phone screenshot && phone tap 750 700 && phone wait 400"}
        return "done", {"title": "Done", "body": "Completed canvas_vision"}

    def canvas_verify(events, trace):
        names = [e["event"] for e in events]
        return ("CANVAS_TARGET_HIT" in names), f"events={[(e['event'], e['detail']) for e in events]}"

    def search_planner(turn, last):
        if turn == 1:
            return "sh", {"status": "Snapping search screen", "command": "phone snap"}
        if turn == 2:
            ref = find_ref_in_snap(last, "Search restaurants") or "@e2"
            return "sh", {"status": "Typing search query & submitting", "command": f"phone tap {ref} && phone wait 500 && phone type @focused shawarma --submit && phone wait 500"}
        return "done", {"title": "Done", "body": "Completed search_input"}

    def search_verify(events, trace):
        ok = any(e["event"] == "SEARCH_SUBMITTED" and "shawarma" in e.get("detail", "").lower() for e in events)
        return ok, f"events={[(e['event'], e['detail']) for e in events]}"

    def fallback_scroll_planner(turn, last):
        if turn == 1:
            return "sh", {"status": "Testing a11y scroll fallback", "command": "phone snap && phone swipe up && phone wait 400"}
        return "done", {"title": "Done", "body": "Completed a11y_scroll_fallback"}

    def fallback_scroll_verify(events, trace):
        names = [e["event"] for e in events]
        return ("A11Y_FALLBACK_SCROLLED" in names), f"events={names}"

    def click_ancestor_planner(turn, last):
        if turn == 1:
            return "sh", {"status": "Snapping nested card", "command": "phone snap"}
        if turn == 2:
            ref = find_ref_in_snap(last, "Order #8841") or "@e2"
            return "sh", {"status": "Testing pure a11y click ancestor", "command": f"phone click {ref} && phone wait 400"}
        return "done", {"title": "Done", "body": "Completed click_ancestor"}

    def click_ancestor_verify(events, trace):
        names = [e["event"] for e in events]
        return ("NESTED_CARD_CLICKED" in names), f"events={names}"

    return [
        ScriptedCase("T1_bank_obscured", "bank_obscured", bank_planner, bank_verify),
        ScriptedCase("T2_sticky_feed_and_bottom_tab", "sticky_feed", sticky_planner, sticky_verify),
        ScriptedCase("T3_horizontal_carousel", "horizontal_carousel", carousel_planner, carousel_verify),
        ScriptedCase("T4_nested_and_hidden_rn_views", "nested_hidden", nested_planner, nested_verify),
        ScriptedCase("T5_webview_click_and_scroll", "webview_app", webview_planner, webview_verify),
        ScriptedCase("T6_canvas_normalized_coords", "canvas_vision", canvas_planner, canvas_verify),
        ScriptedCase("T7_search_focused_type_submit", "search_input", search_planner, search_verify),
        ScriptedCase("T8_a11y_scroll_fallback", "a11y_scroll_fallback", fallback_scroll_planner, fallback_scroll_verify),
        ScriptedCase("T9_pure_a11y_click_ancestor", "nested_hidden", click_ancestor_planner, click_ancestor_verify),
    ]


class MockState:
    def __init__(self):
        self.case: ScriptedCase | None = None
        self.turn = 0
        self.done = threading.Event()
        self.trace = []


STATE = MockState()


class HarnessLLMHandler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        body = json.loads(self.rfile.read(length).decode())
        msgs = body.get("messages", [])
        last_tool = ""
        for m in reversed(msgs):
            if m.get("role") == "tool":
                last_tool = str(m.get("content", ""))
                break
        STATE.turn += 1
        STATE.trace.append({"turn": STATE.turn, "last_tool": last_tool[:400]})
        name, args = STATE.case.planner(STATE.turn, last_tool)
        if name == "done":
            STATE.done.set()
        resp = {
            "id": f"harness_{STATE.turn}",
            "choices": [{
                "index": 0,
                "finish_reason": "tool_calls",
                "message": {
                    "role": "assistant",
                    "content": None,
                    "tool_calls": [{
                        "id": f"tc_{STATE.turn}",
                        "type": "function",
                        "function": {"name": name, "arguments": json.dumps(args)},
                    }],
                },
            }],
            "usage": {"prompt_tokens": 100, "completion_tokens": 30, "total_tokens": 130},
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
    ap.add_argument("--serial", default="emulator-5574")
    ap.add_argument("--only", default="")
    args = ap.parse_args()
    serial = args.serial

    adb(serial, "reverse", f"tcp:{MOCK_PORT}", f"tcp:{MOCK_PORT}")

    # Point Aato at local harness mock server
    prefs = f"""<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="provider">opencode-go</string>
    <string name="key_opencode_go">harness_mock_key</string>
    <string name="model_opencode_go">deepseek-v4.1-flash-fast</string>
    <string name="custom_base_url">http://127.0.0.1:{MOCK_PORT}</string>
</map>
"""
    adb(serial, "shell", f"run-as {AATO_PKG} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/aato_prefs_v1.xml'", input_bytes=prefs.encode())
    adb(serial, "shell", "am", "force-stop", AATO_PKG)
    adb(serial, "shell", "appops", "set", AATO_PKG, "ACCESS_RESTRICTED_SETTINGS", "allow", check=False)
    adb(serial, "shell", "settings", "delete", "secure", "enabled_accessibility_services", check=False)
    time.sleep(0.4)
    adb(serial, "shell", "settings", "put", "secure", "enabled_accessibility_services", f"{AATO_PKG}/page.sharath.aato.service.AatoAccessibilityService")
    adb(serial, "shell", "settings", "put", "secure", "accessibility_enabled", "1")
    time.sleep(1.2)

    srv = http.server.HTTPServer(("127.0.0.1", MOCK_PORT), HarnessLLMHandler)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()

    cases = make_cases()
    if args.only:
        cases = [c for c in cases if args.only.lower() in c.name.lower() or args.only.lower() in c.mode.lower()]

    passed = 0
    failed = 0
    for case in cases:
        STATE.case = case
        STATE.turn = 0
        STATE.done.clear()
        STATE.trace = []

        # Launch torture activity in exact mode
        adb(serial, "shell", "am", "start", "-n", f"{HARNESS_PKG}/.TortureActivity", "--es", "mode", case.mode, "--activity-clear-top", "--activity-single-top")
        time.sleep(1.4)

        # Trigger AatoAgentService via Summon / start-foreground-service
        adb(
            serial, "shell", "am", "start-foreground-service",
            "-n", f"{AATO_PKG}/page.sharath.aato.service.AatoAgentService",
            "--es", "action", "run",
            "--es", "prompt", f"Run harness case {case.name}",
        )

        finished = STATE.done.wait(timeout=18.0)
        time.sleep(0.8)

        raw_events = adb(serial, "shell", f"run-as {HARNESS_PKG} cat files/harness_events.json", check=False).strip()
        try:
            events = json.loads(raw_events) if raw_events else []
        except Exception:
            events = []

        ok, detail = case.verifier(events, STATE.trace)
        if not finished:
            ok = False
            detail = f"TIMEOUT (turns={STATE.turn}) | {detail}"
        tag = "PASS" if ok else "FAIL"
        if ok:
            passed += 1
        else:
            failed += 1
        print(f"[{tag}] {case.name}: {detail}")
        if not ok:
            for tr in STATE.trace:
                print(f"       turn={tr['turn']} tool_out={tr['last_tool'][:220].replace(chr(10), ' | ')}")

    srv.shutdown()
    print(f"\nHARNESS SUMMARY: {passed}/{passed + failed} passed")
    sys.exit(0 if failed == 0 else 1)


if __name__ == "__main__":
    main()
