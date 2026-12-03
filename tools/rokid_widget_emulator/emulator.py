#!/usr/bin/env python3
"""Offline model of the observed Rokid AIX widget commands.

This is a deterministic state-machine simulator, NOT the Rokid AIX CLI or
Rokid's proprietary widget host. It models only manifest registration,
launch-widget placement, install/update, and widget-layout show.
"""
from __future__ import annotations
import argparse
import json
import os
import sys
import zipfile
from pathlib import Path

DEFAULT_STATE = Path(os.environ.get("ROKID_WIDGET_STATE", ".rokid-widget-state.json"))


def load_manifest(path: Path) -> dict:
    if path.is_dir():
        candidates = [path / "app.json", path / "aiui" / "revision-voice" / "app.json"]
        for candidate in candidates:
            if candidate.exists():
                return json.loads(candidate.read_text(encoding="utf-8"))
    if path.suffix.lower() == ".json":
        return json.loads(path.read_text(encoding="utf-8"))
    if path.is_file() and zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as archive:
            names = archive.namelist()
            for name in ("app.json", "aiui/revision-voice/app.json"):
                if name in names:
                    return json.loads(archive.read(name).decode("utf-8"))
            raise ValueError("AIX archive has no app.json at a recognized path")
    raise FileNotFoundError(f"Cannot read app.json/AIX package: {path}")


def read_state(path: Path) -> dict:
    if not path.exists():
        return {"installed": False, "manifest": None, "layout": [], "history": []}
    return json.loads(path.read_text(encoding="utf-8"))


def write_state(path: Path, state: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(state, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def widgets_by_path(manifest: dict) -> dict:
    return {item["path"]: item for item in manifest.get("widgets", [])}


def command_launch(args) -> int:
    manifest = load_manifest(Path(args.package))
    registered = widgets_by_path(manifest)
    if args.widget not in registered:
        print(f"ERROR: widget is not registered in app.json: {args.widget}")
        return 2
    widget = registered[args.widget]
    state = read_state(args.state)
    state["installed"] = True
    state["manifest"] = manifest
    entry = {
        "path": args.widget,
        "family": widget.get("family", "unknown"),
        "placement": widget.get("placement", "persistent"),
        "position": args.position,
        "displayName": widget.get("displayName", args.widget),
    }
    state["layout"] = [x for x in state["layout"] if x["path"] != args.widget]
    state["layout"].append(entry)
    state["layout"].sort(key=lambda x: (x["position"], x["path"]))
    state["history"].append({"command": "launch-widget", **entry})
    write_state(args.state, state)
    print("SIMULATED: widget placement accepted")
    print(json.dumps(entry, ensure_ascii=False))
    print("NOTE: this confirms only the emulator's model, not Rokid device behavior.")
    return 0


def command_show(args) -> int:
    state = read_state(args.state)
    if not state["layout"]:
        print("Widget layout: empty (simulated state)")
        return 0
    print("Widget layout (simulated):")
    for item in state["layout"]:
        print(f'  position={item["position"]}  {item["placement"]:<10} {item["family"]:<4} {item["path"]}  [{item["displayName"]}]')
    print(f'Total: {len(state["layout"])} widget(s)')
    return 0


def command_install(args) -> int:
    manifest = load_manifest(Path(args.package))
    state = read_state(args.state)
    previous = state.get("manifest") or {}
    state["installed"] = True
    state["manifest"] = manifest
    registered = widgets_by_path(manifest)
    state["layout"] = [x for x in state["layout"] if x["path"] in registered]
    state["history"].append({
        "command": "install",
        "agentName": manifest.get("agentName"),
        "widgets": sorted(registered.keys()),
        "layoutRetained": len(state["layout"]),
        "previousAgentName": previous.get("agentName"),
    })
    write_state(args.state, state)
    print("SIMULATED: package installed/updated")
    print("Registered widgets:")
    for item in manifest.get("widgets", []):
        print(f'  {item.get("path")} family={item.get("family")} placement={item.get("placement")}')
    print(f'Existing layout entries retained: {len(state["layout"])}')
    print("NOTE: retention policy is an explicit simulator assumption; verify on Rokid.")
    return 0


def build_parser():
    parser = argparse.ArgumentParser(description="Offline Rokid widget-layout simulator")
    parser.add_argument("--state", type=Path, default=DEFAULT_STATE, help="state JSON file")
    sub = parser.add_subparsers(dest="command", required=True)
    launch = sub.add_parser("launch-widget")
    launch.add_argument("package", help="AIX ZIP or directory containing app.json")
    launch.add_argument("widget", help="registered widget path")
    launch.add_argument("--position", type=int, required=True)
    launch.set_defaults(func=command_launch)
    show = sub.add_parser("widget-layout")
    show_sub = show.add_subparsers(dest="layout_action", required=True)
    show_cmd = show_sub.add_parser("show")
    show_cmd.set_defaults(func=command_show)
    install = sub.add_parser("install")
    install.add_argument("package")
    install.set_defaults(func=command_install)
    return parser


def main(argv=None):
    args = build_parser().parse_args(argv)
    try:
        return args.func(args)
    except (OSError, ValueError, KeyError, json.JSONDecodeError) as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
