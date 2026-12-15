"""Compare registered shared JSON actions with the neighbouring desktop engine, not line counts."""
import ast
import json
from pathlib import Path
import re


def main():
    root = Path(__file__).resolve().parents[1]
    source = ast.parse((root.parent / "vmharvest/vmharvest/rules.py").read_text(encoding="utf-8"))
    collections = set()
    desktop = set()
    for node in source.body:
        if isinstance(node, ast.Assign):
            names = [target.id for target in node.targets if isinstance(target, ast.Name)]
            if "COLLECTION_ACTIONS" in names:
                collections = ast.literal_eval(node.value.args[0])
            if "STEP_ACTIONS" in names:
                desktop = {n.value for n in node.value.elts if isinstance(n, ast.Constant)} | collections
    engine = root / "app/src/main/java/com/vmharvest/agent/engine"
    runner = (engine / "StepRunner.kt").read_text(encoding="utf-8")
    run_one = runner.split("private fun runOne(", 1)[1].split("// --- 具体动作", 1)[0]
    android = set(re.findall(r'^\s*"([a-z_]+)"\s*->', run_one, re.M))
    code = (engine / "CollectionOps.kt").read_text(encoding="utf-8")
    registered = code.split("val actions = setOf(", 1)[1].split(")", 1)[0]
    android |= set(re.findall('"([a-z_]+)"', registered))
    excluded = {"window_control": "Windows HWND/window operations", "qr_capture": "PC worker QR-login transport; mobile gateway exposes phone-code login"}
    missing = sorted(desktop - android - excluded.keys())
    print(json.dumps({"desktop_json_actions": len(desktop), "android_shared_actions": len(android & desktop),
                      "missing_shared_actions": missing, "platform_specific": excluded}, ensure_ascii=False, indent=2))
    assert not missing, f"Shared JSON actions remain unregistered: {missing}"


if __name__ == "__main__":
    main()
