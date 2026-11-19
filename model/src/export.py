"""Generate, check, and export the case through the locked build123d MCP server."""

import asyncio
import hashlib
import json
import os
from pathlib import Path

from mcp.client.session import ClientSession
from mcp.client.stdio import StdioServerParameters, stdio_client

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / "model" / "build"
PARTS = ("base", "deck", "lid")


def json_report(text):
    """Tool reports may put a short human-readable heading before their JSON."""
    start = text.find("{")
    if start < 0:
        raise ValueError(f"No JSON report in: {text}")
    return json.loads(text[start:])


async def generate():
    BUILD.mkdir(parents=True, exist_ok=True)
    calls = []
    summary = {"complete": False, "calls": calls, "parts": {}}
    parameters = StdioServerParameters(
        command="uv",
        args=["run", "--locked", "--project", "model", "build123d-mcp"],
        cwd=ROOT,
        env={name: os.environ[name] for name in (
            "LD_LIBRARY_PATH", "UV_PYTHON", "UV_PYTHON_DOWNLOADS", "MPLBACKEND"
        ) if name in os.environ},
    )
    try:
        async with stdio_client(parameters) as streams:
            async with ClientSession(*streams, read_timeout_seconds=240) as session:
                initialized = await session.initialize()
                summary["server"] = initialized.server_info.model_dump(mode="json")

                async def call(name, arguments, report_name):
                    result = await session.call_tool(name, arguments)
                    text = "\n".join(
                        item.text for item in result.content if item.type == "text"
                    )
                    (BUILD / report_name).write_text(text + "\n", encoding="utf-8")
                    calls.append({"tool": name, "arguments": arguments,
                                  "report": report_name, "is_error": result.is_error})
                    print(f"{name}: {report_name}", flush=True)
                    if result.is_error or text.startswith("Error:"):
                        raise RuntimeError(text)
                    return text

                await call("version", {}, "versions.json")
                built = json_report(await call(
                    "execute_file", {"path": "model/src/build.py", "result_name": "result"},
                    "source-execution.json",
                ))
                if not built["ok"]:
                    raise RuntimeError(built["error"])
                summary["source_sha256"] = built["source_sha256"]
                line = next(line for line in built["output"].splitlines()
                            if line.startswith("FIT_REPORT "))
                fit = json.loads(line.removeprefix("FIT_REPORT "))
                (BUILD / "fit-report.json").write_text(
                    json.dumps(fit, indent=2) + "\n", encoding="utf-8"
                )
                if not fit["cad_checks_pass"]:
                    raise RuntimeError("The model's geometric clearance checks failed")

                for part in PARTS:
                    object_name = part + "_print"
                    await call("measure", {"object_name": object_name}, part + "-measure.json")
                    validity = json_report(await call(
                        "validate", {"object_name": object_name}, part + "-validate.txt"
                    ))
                    if not validity["passes_gate"]:
                        raise RuntimeError(f"{part} failed its validity gate")
                    banked = json_report(await call(
                        "bank_candidate", {
                            "filename": f"model/build/{part}.step", "object_name": object_name
                        }, part + "-step-gate.json"
                    ))
                    if not banked["banked"]:
                        raise RuntimeError(f"{part} failed its written STEP gate")
                    exported = await call("export", {
                        "filename": f"model/build/{part}.stl", "format": "stl",
                        "object_name": object_name,
                    }, part + "-stl-export.txt")
                    if "VALIDITY GATE FAIL" in exported:
                        raise RuntimeError(f"{part} STL export reported a failed gate")
                    await call("analyze_printability", {"object_name": object_name},
                               part + "-print-check.txt")
                    summary["parts"][part] = {"valid": True, "step_banked": True}

                await call("export", {
                    "filename": "model/build/assembly.step", "format": "step",
                    "object_name": "assembly",
                }, "assembly-export.txt")
                await call("execute", {"code": "export_preview()"}, "preview-export.txt")
                await call("execute", {"code": "export_print_plate()"}, "print-plate-export.txt")
                colors = {
                    "base": "#526779", "deck": "#a8bac8", "lid": "#d1dce4",
                    "gnss_carrier": "#c94c4c", "dan_flex": "#bb3e3e",
                    "dan_antenna": "#e9e5cf", "thing_plus": "#397ba8",
                    "battery_reserve": "#e4b943",
                }
                colors.update({"exploded_"+name: color for name, color in tuple(colors.items())})
                for filename, objects, direction in (
                    ("closed", "base,deck,lid,dan_antenna,dan_flex,gnss_carrier,thing_plus", "iso"),
                    ("layout", "deck,gnss_carrier,dan_flex,dan_antenna,thing_plus", "top"),
                    ("exploded", ",".join("exploded_"+name for name in (
                        "base", "battery_reserve", "deck", "gnss_carrier", "dan_flex",
                        "dan_antenna", "thing_plus", "lid")), "front"),
                    ("usb", "base,deck,lid,gnss_carrier,thing_plus", "front"),
                ):
                    await call("render_view", {
                        "objects": ",".join(name+":"+colors[name] for name in objects.split(",")),
                        "direction": direction, "quality": "standard",
                        "save_to": f"model/build/{filename}.png", "format": "png",
                        "azimuth": 180.0 if direction == "iso" else 0.0,
                    }, filename + "-render.txt")
                    if not (BUILD / (filename + ".png")).is_file():
                        raise RuntimeError(f"{filename} PNG render did not produce a file")

                artifacts = [*(BUILD / (p + suffix) for p in PARTS
                               for suffix in (".step", ".stl")),
                             BUILD / "assembly.step", BUILD / "preview.glb", BUILD / "case-print.3mf",
                             *(BUILD / (view + ".png")
                               for view in ("closed", "layout", "exploded", "usb"))]
                summary["artifacts"] = {
                    path.name: {"bytes": path.stat().st_size,
                                "sha256": hashlib.sha256(path.read_bytes()).hexdigest()}
                    for path in artifacts
                }
                summary["complete"] = True
    finally:
        (BUILD / "generation.json").write_text(
            json.dumps(summary, indent=2) + "\n", encoding="utf-8"
        )
    print("Case exports and reports: model/build/", flush=True)


if __name__ == "__main__":
    asyncio.run(generate())
