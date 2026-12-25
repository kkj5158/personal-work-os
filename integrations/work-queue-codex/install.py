
"""Render the reviewed Codex hook definition without touching existing configuration."""
import argparse
import json
from pathlib import Path
import shlex
import subprocess
import sys

parser = argparse.ArgumentParser()
parser.add_argument("destination", type=Path, help="New standalone hooks.json file to review")
args = parser.parse_args()
collector = Path(__file__).with_name("collector.py").resolve()
parts = [sys.executable, "-B", str(collector)]
if sys.platform == "win32":
    if any(any(ch in part for ch in "&|<>^%!\"\r\n") for part in parts):
        parser.error("Unsupported metacharacter in Windows hook path")
    command = subprocess.list2cmdline(parts)
else:
    command = shlex.join(parts)
template = json.loads(Path(__file__).with_name("hooks.json").read_text(encoding="utf-8"))
for groups in template["hooks"].values():
    for group in groups:
        for handler in group["hooks"]:
            handler["command"] = command
args.destination.parent.mkdir(parents=True, exist_ok=True)
with args.destination.open("x", encoding="utf-8") as file:
    json.dump(template, file, ensure_ascii=False, indent=2)
    file.write("\n")
print("Review and trust the exact hook in the normal Codex /hooks browser.")
