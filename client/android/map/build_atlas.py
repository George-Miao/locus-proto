"""Build the shipped overview with Python 3 and tippecanoe 2.79.0 on PATH.

Usage: python3 build_atlas.py /path/to/natural-earth-vector/geojson output.pmtiles
Inputs are unmodified GeoJSON files from the Natural Earth v5.1.2 release.
This is a maintainer tool, not an app or Gradle build step.
"""

import hashlib
import json
import math
from pathlib import Path
import subprocess
import sys


# Git blob IDs in nvkelso/natural-earth-vector at v5.1.2.
INPUTS = {
    "ne_50m_admin_0_countries_lakes": "6132dd30a3213de56f502600aeb518bab2181ee5",
    "ne_50m_admin_1_states_provinces": "1a362ae0bfbe1f2768071e58a2905a5561039703",
    "ne_50m_admin_1_states_provinces_lines": "41da0731acea59ed0ffc499e517e185a0d033a14",
    "ne_50m_rivers_lake_centerlines": "6f9d88ea3498448c7f29f458ce42a771a36bd6be",
    "ne_10m_populated_places_simple": "4da9c6b27b5cd41d7c930ea9cd0c1f84548b65fb",
    "ne_10m_roads": "6f294f88d319791af216bcc394aed19a6b0148d6",
}
MAX_ZOOM = 6  # Higher zooms overzoom the regional overview; this is not a street gazetteer.


def point(x, y):
    return {"type": "Point", "coordinates": [x, y]}


def layers(name, feature):
    p, shape = feature["properties"], feature["geometry"]
    if name == "ne_50m_admin_0_countries_lakes":
        yield "land", 0, shape, {}
        yield "country", max(0, p["MIN_LABEL"] - 1.5), point(p["LABEL_X"], p["LABEL_Y"]), {
            "name": p["NAME_EN"], "rank": p["LABELRANK"],
        }
    elif name == "ne_50m_admin_1_states_provinces":
        yield "region", max(4, p["min_label"]), point(p["longitude"], p["latitude"]), {
            "name": p["name"], "rank": p["labelrank"],
        }
    elif name == "ne_50m_admin_1_states_provinces_lines":
        yield "boundary", max(3, p["MIN_ZOOM"]), shape, {}
    elif name == "ne_50m_rivers_lake_centerlines":
        yield "river", max(3, p["min_zoom"]), shape, {}
    elif name == "ne_10m_populated_places_simple":
        yield "city", max(3, p["min_zoom"]), shape, {"name": p["name"], "rank": -p["pop_max"]}
    elif name == "ne_10m_roads" and p["scalerank"] <= 6 and not p["type"].startswith("Ferry"):
        yield "road", max(4, p["min_zoom"]), shape, {}


def build(directory, output):
    cmd = [
        "tippecanoe", "-Z0", f"-z{MAX_ZOOM}", "-r1", "--no-progress-indicator",
        "--attribution=Made with Natural Earth", "--name=Locus regional overview", "-o", output,
    ]
    with subprocess.Popen(cmd, stdin=subprocess.PIPE, text=True, encoding="utf-8") as tiles:
        for name, blob in INPUTS.items():
            raw = (directory / (name + ".geojson")).read_bytes()
            if hashlib.sha1(f"blob {len(raw)}\0".encode() + raw).hexdigest() != blob:
                raise ValueError(f"{name}: expected Natural Earth v5.1.2 blob {blob}")
            for feature in json.loads(raw)["features"]:
                for layer, zoom, geometry, properties in layers(name, feature):
                    record = {"type": "Feature", "geometry": geometry, "properties": properties,
                              "tippecanoe": {"layer": layer, "minzoom": min(MAX_ZOOM, math.ceil(zoom))}}
                    tiles.stdin.write(json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n")
        tiles.stdin.close()
        if tiles.wait() != 0:
            raise SystemExit("tippecanoe could not build the atlas")


if __name__ == "__main__":
    build(Path(sys.argv[1]), sys.argv[2])
