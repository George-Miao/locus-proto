"""Serve the MCP model export at a local web address."""

import argparse
import base64
import hashlib
import io
import json
import mimetypes
import struct
import tarfile
import threading
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import unquote, urlsplit

SOURCE = Path(__file__).resolve().parent
OUTPUT = SOURCE.parent / "build"
MODEL = OUTPUT / "preview.glb"
VERSION = "0.179.1"
VENDOR = OUTPUT / "vendor" / f"three-{VERSION}"
INTEGRITY = "5y/elSIQbrvKOISxpwXCR4sQqHtGiOI+MKLc3SsBdDXA2hz3Mdp3X59aUp8DyybMa34aeBwbFTpdoLJaUDEWSw=="
VENDOR_FILES = (
    "build/three.module.js",
    "build/three.core.js",
    "examples/jsm/controls/OrbitControls.js",
    "examples/jsm/loaders/GLTFLoader.js",
    "examples/jsm/utils/BufferGeometryUtils.js",
    "LICENSE",
)
LOCK = threading.Lock()
mesh = b""
stamp = None
revision = 0


def install_assets():
    """Get the fixed Three.js files. Do not run package scripts."""
    if all((VENDOR / name).is_file() for name in VENDOR_FILES):
        return
    archive = OUTPUT / "vendor" / f"three-{VERSION}.tgz"
    archive.parent.mkdir(parents=True, exist_ok=True)
    if archive.is_file():
        data = archive.read_bytes()
    else:
        url = f"https://registry.npmjs.org/three/-/three-{VERSION}.tgz"
        with urllib.request.urlopen(url, timeout=30) as response:
            data = response.read()
    digest = base64.b64encode(hashlib.sha512(data).digest()).decode("ascii")
    if digest != INTEGRITY:
        raise ValueError("The Three.js package hash is not correct")
    archive.write_bytes(data)
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as package:
        for name in VENDOR_FILES:
            member = package.getmember("package/" + name)
            if not member.isfile():
                raise ValueError("The Three.js package has an incorrect file")
            target = VENDOR / name
            target.parent.mkdir(parents=True, exist_ok=True)
            with package.extractfile(member) as source:
                target.write_bytes(source.read())


def model_state():
    """Keep the last complete mesh while a new export is in progress."""
    global mesh, stamp, revision
    with LOCK:
        error = None
        building = False
        try:
            info = MODEL.stat()
            next_stamp = (info.st_mtime_ns, info.st_size)
            if next_stamp != stamp:
                data = MODEL.read_bytes()
                if (len(data) < 12 or data[:4] != b"glTF"
                        or struct.unpack_from("<II", data, 4) != (2, len(data))):
                    building = True
                else:
                    mesh = data
                    stamp = next_stamp
                    revision = info.st_mtime_ns // 1_000
            if not building and (SOURCE / "build.py").stat().st_mtime_ns > info.st_mtime_ns:
                error = "The model source changed. Export the web preview again."
        except FileNotFoundError:
            error = "No model export. Call export_preview through MCP."
        return {"building": building, "revision": revision, "error": error}, mesh


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.serve(False)

    def do_HEAD(self):
        self.serve(True)

    def serve(self, head_only):
        path = unquote(urlsplit(self.path).path)
        if path == "/api/status":
            state, _ = model_state()
            data = json.dumps(state).encode("utf-8")
            content_type = "application/json"
        elif path == "/model.glb":
            _, data = model_state()
            if not data:
                self.send_error(503, "No complete model export")
                return
            content_type = "model/gltf-binary"
        elif path == "/favicon.ico":
            self.send_response(204)
            self.end_headers()
            return
        else:
            fixed = {"/": SOURCE / "viewer.html", "/viewer.js": SOURCE / "viewer.js"}
            file = fixed.get(path)
            if path.startswith("/vendor/"):
                name = path.removeprefix("/vendor/")
                if name in VENDOR_FILES:
                    file = VENDOR / name
            if file is None or not file.is_file():
                self.send_error(404)
                return
            data = file.read_bytes()
            content_type = mimetypes.guess_type(file)[0] or "application/octet-stream"
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if not head_only:
            self.wfile.write(data)

    def log_message(self, format, *args):
        if len(args) > 1 and args[1] != "200":
            super().log_message(format, *args)


def main():
    parser = argparse.ArgumentParser(description="Open the local 3D web preview")
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    install_assets()
    with ThreadingHTTPServer(("127.0.0.1", args.port), Handler) as server:
        print(f"Local CAD viewer: http://127.0.0.1:{args.port}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
