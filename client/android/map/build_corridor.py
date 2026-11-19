"""Build the local NYC-Boston street atlas from TIGER/Line county archives.

Maintainer tool only. See assets/atlas/SOURCES.txt for inputs and commands.
"""

import hashlib
import json
from pathlib import Path
import subprocess
import sys

import shapefile
from shapely import make_valid, prepare
from shapely.affinity import scale
from shapely.geometry import LineString, mapping, shape


# A regional selection window, not navigation geometry. Approximate town/area
# centers from Midtown through coastal CT, Hartford, Sturbridge and Boston.
AXIS = [(-73.98, 40.75), (-73.90, 40.81), (-73.80, 40.90), (-73.65, 41.01),
        (-73.54, 41.05), (-73.42, 41.10), (-73.19, 41.18), (-73.09, 41.25),
        (-72.98, 41.34), (-72.81, 41.50), (-72.68, 41.76), (-72.29, 41.90),
        (-72.08, 42.10), (-71.84, 42.20), (-71.45, 42.30), (-71.23, 42.35),
        (-71.06, 42.36)]
# Scale longitude for the local latitude before buffering roughly 7 km.
WINDOW = scale(scale(LineString(AXIS), xfact=0.75, origin=(0, 0)).buffer(0.063),
               xfact=1 / 0.75, origin=(0, 0))
prepare(WINDOW)

# TIGER/Line MTFCCs. Leave parking aisles, private roads and footpaths out.
ROADS = {
    "S1100": ("primary", 6), "S1200": ("secondary", 8),
    "S1400": ("street", 11), "S1630": ("ramp", 10),
    "S1640": ("service", 12), "S1730": ("service", 13),
}


def clipped(geom, family):
    if not WINDOW.intersects(geom):
        return
    if not WINDOW.covers(geom):
        if not geom.is_valid:
            geom = make_valid(geom)
        geom = WINDOW.intersection(geom)
    # A line/polygon touching the boundary can intersect it in a point/line.
    def parts(g):
        if g.geom_type in (family, "Multi" + family) and not g.is_empty:
            yield g
        elif g.geom_type == "GeometryCollection":
            for child in g.geoms:
                yield from parts(child)
    yield from parts(geom)


def records(archive):
    roads = archive.stem.endswith("_roads")
    with shapefile.Reader(str(archive)) as sf:
        for feature in sf.iterShapeRecords(bbox=WINDOW.bounds):
            record = feature.record
            if roads:
                if record.MTFCC not in ROADS:
                    continue
                kind, zoom = ROADS[record.MTFCC]
                props = {"kind": kind}
                if record.FULLNAME:
                    props["name"] = record.FULLNAME
                layer, family = "roads", "LineString"
            else:
                zoom = 6 if record.AWATER >= 1000000 else 9 if record.AWATER >= 50000 else 11
                props, layer, family = {}, "hydro", "Polygon"
            for piece in clipped(shape(feature.shape.__geo_interface__), family):
                yield layer, zoom, piece, props


def build(directory, output):
    files = []
    for row in Path(__file__).with_name("corridor-2024.sha256").read_text().splitlines():
        digest, filename = row.split()
        archive = directory / filename
        with archive.open("rb") as src:
            if hashlib.file_digest(src, "sha256").hexdigest() != digest:
                raise ValueError(f"{archive}: not the pinned TIGER/Line archive")
        files.append(archive)

    def features():
        yield "coverage", 6, WINDOW, {}
        for archive in files:
            yield from records(archive)

    cmd = ["tippecanoe", "-Z6", "-z13", "-r1", "--no-progress-indicator",
           "--attribution=U.S. Census Bureau, TIGER/Line 2024",
           "--name=Locus NYC-Boston corridor", "-o", output]
    with subprocess.Popen(cmd, stdin=subprocess.PIPE, text=True, encoding="utf-8") as tiles:
        for layer, zoom, geom, props in features():
            record = {"type": "Feature", "geometry": mapping(geom), "properties": props,
                      "tippecanoe": {"layer": layer, "minzoom": zoom}}
            tiles.stdin.write(json.dumps(record, separators=(",", ":")) + "\n")
        tiles.stdin.close()
        if tiles.wait():
            raise SystemExit("tippecanoe could not build the corridor atlas")


if __name__ == "__main__":
    build(Path(sys.argv[1]), sys.argv[2])
