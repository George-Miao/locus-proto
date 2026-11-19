"""Prototype enclosure. Run with build123d MCP execute_file, not plain Python.

Coordinates: X right, Y away from the USB edge, Z up. Dimensions are mm.
Official STEP references stay unchanged. Reserves are not measured hardware.
"""

from build123d import *
from bd_warehouse.fastener import SocketHeadCapScrew, ClearanceHole, TapHole
from augura.wall_thickness import wall_thickness_at
from copy import copy
from math import hypot, tan, radians
import json

# Source-backed board geometry. See model/SOURCES.md and assets/sources.json.
carrier_width = 50.8
carrier_depth = 63.5
thing_width = 22.86
thing_depth = 66.04
pcb_thickness = 1.6
carrier_holes = ((2.54, 2.54), (48.26, 2.54), (2.54, 60.96), (48.26, 60.96))
thing_holes = ((2.54, 2.54), (20.32, 2.54), (2.54, 55.88), (20.32, 55.88))
carrier_hole_diameter = 3.1
thing_hole_diameter = 3.048
# Thing Plus top-side placements from the EAGLE board file, in the same XY frame as the case.
thing_stat_xy = (7.65, 45.74)  # D2, blue, marked STAT.
thing_rgb_xy = (11.43, 46.13)  # D1, WS2812-2020, marked RGB.
flex_step_z = 8.48  # Inferred from the official mating housing faces, not a measured stack.
flex_component_z = 1.595
antenna_body_reserve = 21.2  # 20.2 max body plus 0.5 max tab on each opposing side.
antenna_max_height = 12.4
antenna_rf_target = 5.0
antenna_roof_gap = 0.5  # User-requested close roof; below the RF recommendation.

# User-supplied pack outline. Its 75 mm side runs parallel to the USB edge.
battery_width = 75.0
battery_depth = 55.0
battery_side_gap = 1.0  # Minimum lateral clearance at the specified placement.
battery_height = 5.0  # User approximation, not a measured maximum or swelling allowance.
battery_air_gap = 0.6
floor = 2.0
deck_thickness = 1.2
wall = 2.0
roof_thickness = 1.2
case_radius = 2.4  # The carrier has a square rear corner.
rim_chamfer = 0.8  # 45 degree bevel on the outer roof and floor edges only.
indicator_slot_width = 3.6  # One sight opening for both indicators. No light pipe.
board_gap = 3.0
board_wall_gap = 0.3  # Slip fit. The walls do not clamp the board edges.
jst_y = 17.78
jst_reach = 7.1  # Keep the existing space in front of the socket for the plug.
lead_notch_depth = 3.0
lead_notch_width = 4.0
underside_reserve = 3.0  # Unverified Thing SD/solder/header height below PCB.
underside_air_gap = 0.5
board_standoff = underside_reserve + underside_air_gap
board_post_radius = 2.5  # Keep the full post on the deck and clear the SD card.
carrier_front_post_radius = 2.1  # Clear the fitted SMA flange envelopes.
board_pilot_depth = 2.9
case_post_radius = 3.5
case_pilot_depth = 7.0  # Straight tap drill depth in the underside of the lid pillar.
case_screw_length = 16.0  # ISO 4762, measured below the head.
deck_edge_gap = 0.3
header_wire_height = 12.0  # Design limit above the board, not a header measurement.
usb_plug_width = 16.0
usb_plug_height = 10.0
usb_plug_reach = 20.0
sd_withdrawal = 15.0  # One nominal card length; service allowance, not maker travel.

# Shared datums. All ports face -Y; the Thing battery socket faces -X.
carrier_x = thing_width + board_gap
boards_right = carrier_x + carrier_width
carrier_y = thing_depth - carrier_depth  # Both rear edges use the same wall.
boards_back = thing_depth
case_x_min = -(jst_reach + board_wall_gap + wall)
case_x_max = boards_right + board_wall_gap + wall
case_y_min = -(board_wall_gap + wall)
case_y_max = boards_back + board_wall_gap + wall
case_width = case_x_max - case_x_min
case_depth = case_y_max - case_y_min
case_cx = (case_x_min + case_x_max) / 2
case_cy = (case_y_min + case_y_max) / 2
# Only the three wall-side mounting holes carry cover screws.
carrier_mounts = tuple((carrier_x+x, carrier_y+y) for x, y in carrier_holes)
thing_rear_mount = thing_holes[2]  # H2 takes a board screw, not a cover screw.
case_mounts = (thing_holes[0], carrier_mounts[1], carrier_mounts[3])
# A two-level step grows from the rear left corner of the tray. The lower
# shelf carries the deck. The upper shelf fits its corner notch and seats the PCB.
inner_left = case_x_min + wall
inner_back = case_y_max - wall
step_right = 4.0  # Contact ends 4 mm inside the left edge of the Thing PCB.
step_front = inner_back - 2.4
step_skirt_gap = 0.8  # Leave the upper seat clear of the removable lid.
step_lower_front = inner_back - 3.2
step_lower_right = step_right + 1.5
guide_radius = 2.3  # Clears the carrier SMA flange beside the front right hole.
# Place the pack behind the front Thing post and left of both carrier posts.
battery_right = carrier_mounts[1][0] - case_post_radius - battery_side_gap
battery_front = thing_holes[0][1] + case_post_radius + battery_side_gap
battery_cx = battery_right - battery_width/2
battery_cy = battery_front + battery_depth/2
battery_bottom = floor
battery_top = battery_bottom + battery_height
deck_bottom = battery_top + battery_air_gap
deck_top = deck_bottom + deck_thickness
pcb_bottom = deck_top + board_standoff
pcb_top = pcb_bottom + pcb_thickness
antenna_x = carrier_x + 25.4
antenna_y = carrier_y + 34.25
antenna_bottom = pcb_bottom + flex_step_z + flex_component_z
antenna_top = antenna_bottom + antenna_max_height
roof_bottom = antenna_top + antenna_roof_gap
case_top = roof_bottom + roof_thickness

board_screw = SocketHeadCapScrew('M2.5-0.45', length=4.0, fastener_type='iso4762', simple=True)
case_screw = SocketHeadCapScrew('M2.5-0.45', length=case_screw_length, fastener_type='iso4762', simple=True)
board_pilot = TapHole(board_screw, depth=board_pilot_depth, counter_sunk=False)
case_pilot = TapHole(case_screw, depth=case_pilot_depth, counter_sunk=False)
case_clear = ClearanceHole(case_screw, fit='Normal', depth=pcb_top+1, counter_sunk=False)
base_bore = ClearanceHole(case_screw, fit='Normal', depth=deck_bottom+1, counter_sunk=True)
head_seat_z = case_screw.screw_data['k']  # Catalogue counterbore puts the head flush with the base.
case_screw_engagement = head_seat_z + case_screw_length - pcb_top
assert 3.2 <= case_screw_engagement <= case_pilot_depth - 1.5
assert pcb_top + case_pilot.bounding_box().size.Z < roof_bottom


def block(width, depth, height, x=0, y=0, z=0):
    return Box(width, depth, height, align=(Align.CENTER, Align.CENTER, Align.MIN)).moved(
        Location((x, y, z)))


def slab(x0, x1, y0, y1, z0, z1):
    return block(x1-x0, y1-y0, z1-z0, (x0+x1)/2, (y0+y1)/2, z0)


def cylinder(radius, bottom, top, x, y):
    return Cylinder(radius, top-bottom, align=(Align.CENTER, Align.CENTER, Align.MIN)).moved(
        Location((x, y, bottom)))


def outline(inset, bottom, top):
    profile = RectangleRounded(case_width-2*inset, case_depth-2*inset, case_radius-inset)
    return extrude(profile, amount=top-bottom).moved(Location((case_cx, case_cy, bottom)))


def volume(shape):
    return sum(s.volume for s in shape.solids()) if shape is not None else 0.0


def cut(part, cutter):
    out = part.cut(cutter)
    assert volume(out) > 0 and out.is_valid, 'Invalid cut'
    return out


def fuse(part, addition):
    out = part.fuse(addition)
    assert len(out.solids()) == 1 and out.is_valid, 'Disconnected or invalid addition'
    return out


def shape_box(shape):
    bounds = shape.bounding_box()
    size = bounds.size
    return block(max(size.X, 0.0001), max(size.Y, 0.0001), max(size.Z, 0.0001),
                 bounds.center().X, bounds.center().Y, bounds.min.Z)


def imported_parts(path, placement):
    native = import_step(path)
    items = []
    for child in tuple(native.children):
        child.parent = None
        child.move(placement)
        items.append(child)
    assert items, 'The official STEP assembly has no named children'
    return items


# Preserve each official child's geometry and original colour.
carrier_items = imported_parts('model/assets/gnss-carrier.step',
                               Location((carrier_x + carrier_width, carrier_y, pcb_bottom), (0, 0, 90)))
flex_items = imported_parts('model/assets/dan-flex.step',
                            Location((carrier_x + 8.4, carrier_y + 12.25, pcb_bottom + flex_step_z)))
carrier_pcb = next(part for part in carrier_items if part.label.endswith('_PCB'))
flex_pcb = next(part for part in flex_items if part.label.endswith('_PCB'))
assert abs(carrier_pcb.bounding_box().size.X-carrier_width) < 0.001
assert abs(carrier_pcb.bounding_box().size.Y-carrier_depth) < 0.001
assert abs(flex_pcb.bounding_box().size.X-34.0) < 0.001
assert abs(flex_pcb.bounding_box().size.Y-44.0) < 0.001
dan_antenna = next(part for part in flex_items if part.label == 'DAN-F10N_AntennaModule')
flex_items.remove(dan_antenna)
gnss_carrier = Compound(children=carrier_items)
dan_flex = Compound(children=flex_items)

# Reconstruct the exact EAGLE Dimension-layer perimeter, including its 0.01 mm
# asymmetry at the upper right corner. Other Thing parts are labelled envelopes.
outline_segments = (
    ((0, 2.54), (0, 63.5), 0), ((0, 63.5), (2.54, 66.04), -90),
    ((2.54, 66.04), (20.31, 66.04), 0), ((20.31, 66.04), (22.86, 63.5), -90),
    ((22.86, 63.5), (22.86, 2.54), 0), ((22.86, 2.54), (20.32, 0), -90),
    ((20.32, 0), (2.54, 0), 0), ((2.54, 0), (0, 2.54), -90),
)
outline_edges = []
for start, end, angle in outline_segments:
    a, b = Vector(*start, 0), Vector(*end, 0)
    if not angle:
        outline_edges.append(Edge.make_line(a, b))
    else:
        dx, dy = end[0]-start[0], end[1]-start[1]
        chord = hypot(dx, dy)
        sag = chord / 2 * tan(radians(-angle / 4))
        mid = Vector((start[0]+end[0])/2-dy/chord*sag,
                     (start[1]+end[1])/2+dx/chord*sag, 0)
        outline_edges.append(Edge.make_three_point_arc(a, mid, b))
thing_pcb = extrude(Face(Wire(outline_edges)), amount=pcb_thickness, dir=(0, 0, 1)).moved(
    Location((0, 0, pcb_bottom)))
for x, y in thing_holes:
    thing_pcb = cut(thing_pcb, cylinder(thing_hole_diameter/2, pcb_bottom-0.1, pcb_top+0.1, x, y))
thing_pcb.color = Color(0.72, 0.04, 0.06)
thing_pcb.label = 'Thing PCB - EAGLE outline'
thing_visuals = [thing_pcb]
thing_envelopes = {
    'NINA-B306 maximum envelope': block(10.9, 15.9, 2.75, 11.23, 58.24, pcb_top),
    'USB-C body envelope': block(9.8, 8.1, 3.5, 11.43, 2.4, pcb_top),
    'battery JST body envelope': block(9.6, 8.8, 5.9, 4.956, 17.78, pcb_top),
    'Qwiic body envelope': block(4.3, 6.0, 3.1, 3.2, 8.89, pcb_top),
    'microSD underside reserve': block(11.5, 7.0, underside_reserve, 12.1412, 11.0,
                                      pcb_bottom-underside_reserve),
    'microSD inserted card': block(10.9, 15.0, 1.0, 11.7412, 6.45, pcb_bottom-2.0),
}
for name, part in thing_envelopes.items():
    part.label = name
    part.color = Color(0.68, 0.70, 0.72) if 'body' in name or 'NINA' in name else Color(0.2, 0.22, 0.24)
    thing_visuals.append(part)
thing_plus = Compound(children=thing_visuals)

# Lower tray: a broad battery bay, with no pouch clips or clamping bosses.
base = cut(outline(0, 0, deck_top), outline(wall, floor, deck_top+0.1))
base = base.chamfer(rim_chamfer, None, base.faces().sort_by(Axis.Z)[0].outer_wire().edges())
for x, y in case_mounts:
    base = fuse(base, cylinder(case_post_radius, floor-0.1, deck_bottom, x, y))
    base = cut(base, base_bore.moved(Location((x, y, 0), (180, 0, 0))))
base = fuse(base, slab(inner_left-0.1, step_lower_right, step_lower_front, inner_back+0.1,
                       floor-0.1, deck_bottom))
base = fuse(base, slab(inner_left+step_skirt_gap, step_right, step_front, inner_back-step_skirt_gap,
                       deck_bottom-0.1, pcb_bottom))

# All eight board holes have deck supports. Only the three cover screws pass through.
deck = outline(wall+deck_edge_gap, deck_bottom, deck_top)
carrier_post_radii = (carrier_front_post_radius, guide_radius, board_post_radius, board_post_radius)
mount_posts = tuple((x, y, board_post_radius) for x, y in thing_holes) + tuple(
    (x, y, radius) for (x, y), radius in zip(carrier_mounts, carrier_post_radii, strict=True))
all_board_mounts = tuple((x, y) for x, y, radius in mount_posts)
for x, y, radius in mount_posts:
    deck = fuse(deck, cylinder(radius, deck_top-0.1, pcb_bottom, x, y))
    if (x, y) in case_mounts:
        deck = cut(deck, case_clear.moved(Location((x, y, 0), (180, 0, 0))))
        continue
    deck = cut(deck, board_pilot.moved(Location((x, y, pcb_bottom))))
# The notch is open at both outside edges so the deck lifts clear of the fixed step.
deck = cut(deck, slab(inner_left-0.1, step_right+deck_edge_gap, step_front-deck_edge_gap,
                      inner_back+0.1, deck_bottom-0.1, deck_top+0.1))
# Open the lead notch to the edge instead of leaving a fragile narrow rim.
lead_edge = case_x_min + wall + deck_edge_gap
lead_slot = block(lead_notch_depth+0.1, lead_notch_width, deck_thickness+0.2,
                  lead_edge+(lead_notch_depth-0.1)/2, jst_y, deck_bottom-0.1)
deck = cut(deck, lead_slot)

# Cover prints outside-face down. Edge-open port notches need no enclosed tunnel.
lid = cut(outline(0, deck_top, case_top), outline(wall, deck_top-0.1, roof_bottom))
lid = lid.chamfer(rim_chamfer, None, lid.faces().sort_by(Axis.Z)[-1].outer_wire().edges())
thing_port = block(usb_plug_width, 25.0, pcb_bottom+9.2-deck_top,
                   11.43, case_y_min, deck_top-0.1)
# A common opening clears both USB sockets and the fitted SMA bodies. Narrow
# separate webs would conflict with plug overmolds and would be fragile to print.
carrier_port_width = 43.5
carrier_port = block(carrier_port_width, 25.0, pcb_bottom+9.2-deck_top,
                     carrier_x+25.4, case_y_min, deck_top-0.1)
lid = cut(lid, thing_port)
lid = cut(lid, carrier_port)
for x, y in case_mounts:
    lid = fuse(lid, cylinder(guide_radius, pcb_top, roof_bottom+0.1, x, y))
    lid = cut(lid, case_pilot.moved(Location((x, y, pcb_top), (180, 0, 0))))

# Keep the long sides parallel to the USB edge. Center the slot between the two LED rows.
sx, sy = thing_stat_xy
rx, ry = thing_rgb_xy
indicator_spacing = rx - sx
window = SlotCenterToCenter(indicator_spacing, indicator_slot_width)
lid = cut(lid, extrude(window, amount=roof_thickness+0.2).moved(
    Location(((sx+rx)/2, (sy+ry)/2, roof_bottom-0.1))))

# Check the full body footprints from the PCB to outside the lid, including the rotated 0603.
for (x, y), width, length in ((thing_stat_xy, 0.8, 1.6), (thing_rgb_xy, 2.2, 2.0)):
    sight = block(width, length, case_top-pcb_top+0.1, x, y, pcb_top)
    assert volume(sight & lid) < 0.00001, 'Lid blocks an indicator'
    assert all(volume(sight & item) < 0.00001 for item in thing_envelopes.values()), 'Blocked indicator'
assert lid.is_inside((15.7, 45.74, case_top-roof_thickness/2)), 'Window exposes the red power LED'

battery_reserve = block(battery_width, battery_depth, battery_height, battery_cx, battery_cy, battery_bottom)
# With the lid and deck removed, the pack plus its side clearance must fit straight down.
pack_path = block(battery_width+2*battery_side_gap, battery_depth+2*battery_side_gap,
                  pcb_bottom-floor+1, battery_cx, battery_cy, floor)
assert (battery_right-battery_width-battery_side_gap >= inner_left
        and battery_right+battery_side_gap <= case_x_max-wall
        and battery_front-battery_side_gap >= case_y_min+wall
        and battery_front+battery_depth+battery_side_gap <= inner_back)
assert volume(pack_path & base) < 0.00001, 'Battery or its side clearance hits the tray'
assert abs(clearance(battery_reserve, deck)['clearance']-battery_air_gap) < 0.00001
antenna_reserve = block(antenna_body_reserve, antenna_body_reserve, antenna_max_height,
                        antenna_x, antenna_y, antenna_bottom)
thing_top_reserve = extrude(Face(Wire(outline_edges)), amount=5.9, dir=(0, 0, 1)).moved(
    Location((0, 0, pcb_top)))
# Only the front Thing Plus pillar touches the top of this board.
thing_top_reserve = cut(thing_top_reserve, cylinder(guide_radius, pcb_top, pcb_top+5.9, *thing_holes[0]))
wire_space = block(board_gap-1.0, 44.0, header_wire_height,
                   thing_width+board_gap/2, 32.0, pcb_top)
battery_lead_space = block(2.0, 3.0, pcb_top+5.9-battery_top,
                           lead_edge+lead_notch_depth/2, jst_y, battery_top)
jst_plug_space = block(jst_reach, 12.0, 6.1, -jst_reach/2, jst_y, pcb_top)
sd_service = block(11.5, 15.0+sd_withdrawal, underside_reserve,
                    11.7412, 6.45-sd_withdrawal/2, pcb_bottom-underside_reserve)
usb_services = {
    'thing_usb_plug': block(usb_plug_width, usb_plug_reach, usb_plug_height,
                            11.43, -usb_plug_reach/2-1.4, pcb_bottom-1.5),
    'carrier_usb_plug_1': block(usb_plug_width, usb_plug_reach, usb_plug_height,
                                carrier_x+19.685, carrier_y-usb_plug_reach/2-1.25, pcb_bottom-1.5),
    'carrier_usb_plug_2': block(usb_plug_width, usb_plug_reach, usb_plug_height,
                                carrier_x+31.115, carrier_y-usb_plug_reach/2-1.25, pcb_bottom-1.5),
}

parts = {'base': base, 'deck': deck, 'lid': lid, 'gnss_carrier': gnss_carrier,
         'dan_flex': dan_flex, 'dan_antenna': dan_antenna, 'thing_plus': thing_plus,
         'battery_reserve': battery_reserve}
colors = {'base': (0.22, 0.28, 0.34), 'deck': (0.45, 0.52, 0.58),
          'lid': (0.72, 0.77, 0.81), 'battery_reserve': (0.92, 0.70, 0.2)}
for name, part in parts.items():
    part.label = name
    if name in colors:
        part.color = Color(*colors[name])
    show(part, name)

# Check known physical models against all plastic. Cheap bounding checks reject
# separated detailed solids before exact intersections. Surface-only STEP models
# also get an outer-box check, rather than silently disappearing from the test.
plastic = {'base': base, 'deck': deck, 'lid': lid}
# The plain shank must clear the base, deck and PCB up to the lid pilot.
shanks = Compound(children=[cylinder(case_screw.thread_diameter/2, head_seat_z, pcb_top, x, y)
                            for x, y in case_mounts])
targets = {**plastic, 'cover_screw_shanks': shanks}
assert all(volume(shanks & part) < 0.00001 for part in plastic.values()), 'Blocked screw path'
for x, y in case_mounts:
    assert not base.is_inside((x, y, 0.1)), 'Bottom entry is blocked'
    assert not lid.is_inside((x, y, pcb_top + case_screw_engagement)), 'Pilot is too short'
    assert lid.is_inside((x, y, case_top-roof_thickness/2)), 'Hole through roof'
    assert lid.is_inside((x+guide_radius-0.4, y, pcb_top+0.5)), 'Missing lid pillar'
# At H2 the board screw goes down from the PCB into the deck only.
hx, hy = thing_rear_mount
rear_screw = board_screw.moved(Location((hx, hy, pcb_top)))
rear_tip_z = rear_screw.bounding_box().min.Z
assert pcb_bottom-board_pilot_depth < rear_tip_z < pcb_bottom, 'H2 screw bottoms out or misses the post'
assert not deck.is_inside((hx, hy, rear_tip_z)), 'H2 pilot is too shallow'
assert deck.is_inside((hx+board_post_radius-0.3, hy, pcb_bottom-0.1)), 'Missing H2 board seat'
assert deck.is_inside((hx, hy, deck_bottom+0.1)), 'H2 pilot opens into the battery bay'
assert all(volume(rear_screw & part) < 0.00001
           for part in (thing_pcb, lid, base, battery_reserve, *thing_envelopes.values())), 'H2 screw interference'
# No cover pillar or exterior hole at H2.
for part, radius, low, high in ((base, case_post_radius, floor, deck_bottom),
                                (lid, guide_radius, pcb_top, roof_bottom)):
    assert volume(part & cylinder(radius, low, high, hx, hy)) < 0.00001, 'Unexpected cover pillar at H2'
assert base.is_inside((hx, hy, floor/2)) and lid.is_inside((hx, hy, case_top-roof_thickness/2))
# The base carries both seats. The deck must not trap the upper step when lifted.
seat_x = (thing_holes[2][0]+step_right)/2
seat_y = (step_front+inner_back-step_skirt_gap)/2
assert base.is_inside((seat_x, seat_y, pcb_bottom-0.1)) and thing_pcb.is_inside((seat_x, seat_y, pcb_bottom+0.1))
deck_seat_y = (step_lower_front+step_front-deck_edge_gap)/2
assert base.is_inside((seat_x, deck_seat_y, deck_bottom-0.1)) and deck.is_inside((seat_x, deck_seat_y, deck_bottom+0.1))
assert not deck.is_inside((seat_x, seat_y, deck_top-0.1))
for part, surface, inward in ((base, 0, 1), (lid, case_top, -1)):
    z = surface + inward*rim_chamfer/4
    assert not part.is_inside((case_x_min+rim_chamfer/4, case_cy, z)), 'Exterior rim is square'
    assert part.is_inside((case_x_min+rim_chamfer, case_cy, z)), 'Exterior bevel is too large'
collisions = []
checked_solids = 0
surface_box_checks = 0
surface_annotations = []
for group_name, group in (('carrier', carrier_items), ('DAN', flex_items+[dan_antenna])):
    for index, item in enumerate(group):
        shapes = list(item.solids())
        if not shapes and item.label.endswith(('_silkscreen', '_soldermask')):
            # These are trimmed zero-thickness coating graphics, not filled
            # board-sized blocks. Their bounding boxes would fill every hole.
            surface_annotations.append(item.label)
            continue
        if not shapes:
            if not item.faces():
                continue
            shapes = [shape_box(item)]
            surface_box_checks += 1
        for shape in shapes:
            checked_solids += 1
            bounds = shape_box(shape)
            for target_name, target in targets.items():
                if volume(bounds & target) < 0.00001:
                    continue
                overlap = volume(shape & target)
                if overlap > 0.00001:
                    collisions.append({'part': group_name+':'+str(index)+':'+item.label,
                                       'target': target_name, 'overlap_mm3': overlap})

reserved = {'battery': battery_reserve,
            'antenna_max': antenna_reserve, 'thing_pcb': thing_pcb,
            'thing_top': thing_top_reserve, **thing_envelopes,
            'battery_lead': battery_lead_space, 'jst_plug': jst_plug_space, 'wire_corridor': wire_space,
            'sd_service': sd_service, **usb_services}
reserve_checks = {}
for name, region in reserved.items():
    hits = {}
    for target_name, target in targets.items():
        overlap = volume(region & target)
        if overlap > 0.00001:
            hits[target_name] = overlap
    reserve_checks[name] = hits
for a, b in (('base', 'deck'), ('base', 'lid'), ('deck', 'lid')):
    overlap = volume(plastic[a] & plastic[b])
    if overlap > 0.00001:
        collisions.append({'parts': [a, b], 'overlap_mm3': overlap})

antenna_plastic_clearance = {name: clearance(antenna_reserve, part)['clearance']
                             for name, part in plastic.items()}
assert min(antenna_plastic_clearance.values()) >= antenna_roof_gap-0.00001
assert not collisions, 'Fitted model collision: '+json.dumps(collisions)
assert not any(reserve_checks.values()), 'Reserved space collision: '+json.dumps(reserve_checks)
assert header_wire_height < roof_bottom-pcb_top, 'Header/wire height exceeds the roof'

nina_antenna_space = block(8.0, 3.75, 2.75, 11.23, 64.115, pcb_top)
nina_clearance = {name: clearance(nina_antenna_space, part)['clearance']
                  for name, part in {**plastic, 'battery_reserve': battery_reserve}.items()}

# Sample the actual trimmed faces, as in ../locus. This is not an exhaustive
# manufacturability proof; augura's separate print reports remain part of output.
wall_samples = {}
for name, part in plastic.items():
    samples = []
    for face in part.faces():
        point = face.center()
        if face.distance_to(point) > 0.000001:
            continue
        thickness = wall_thickness_at(part, point, -face.normal_at(point))
        if thickness is not None:
            samples.append(thickness)
    assert samples and min(samples) >= 0.8-0.000001, name+': thin sampled wall '+str(min(samples))
    wall_samples[name] = {'minimum_mm': min(samples), 'samples': len(samples)}

base_print = base
deck_print = deck.moved(Location((0, 0, -deck_bottom)))
lid_print = lid.moved(Location((0, 0, case_top), (180, 0, 0)))
for name, part in (('base_print', base_print), ('deck_print', deck_print), ('lid_print', lid_print)):
    assert len(part.solids()) == 1 and part.is_valid and part.volume > 0, name
    assert abs(part.bounding_box().min.Z) < 0.000001, name+': not on the print bed'
    show(part, name)

result = Compound(children=[copy(part) for part in parts.values()])
result.label = 'Prototype assembly - includes an unverified battery reserve'
show(result, 'assembly')
exploded_parts = []
for name, part in parts.items():
    lift = {'base': 0, 'battery_reserve': 14, 'deck': 25, 'lid': 90}.get(name, 40)
    view_part = copy(part).moved(Location((0, 0, lift)))
    show(view_part, 'exploded_'+name)
    exploded_parts.append(view_part)
exploded = Compound(children=exploded_parts)
show(exploded, 'exploded')

report = {
    'cad_checks_pass': True,
    'physical_fit_approved': False,
    'case_mm': [case_width, case_depth, case_top],
    'outer_rim_chamfer_mm': rim_chamfer,
    'indicator_window': {'labels': ['STAT', 'RGB'], 'centres_xy_mm': [thing_stat_xy, thing_rgb_xy],
                         'axis': 'X', 'length_mm': indicator_spacing+indicator_slot_width, 'width_mm': indicator_slot_width},
    'case_bounds_xy_mm': [[case_x_min, case_x_max], [case_y_min, case_y_max]],
    'layout': 'Thing left, GNSS right, DAN above carrier, battery below; all USB mouths -Y',
    'pcb_bottom_mm': pcb_bottom,
    'deck_thickness_mm': deck_thickness,
    'board_gap_mm': board_gap,
    'plain_edge_to_wall_mm': board_wall_gap,
    'thing_left_edge_to_wall_mm': -case_x_min-wall,
    'lead_notch_depth_width_mm': [lead_notch_depth, lead_notch_width],
    'plug_clear_space_xyz_mm': [jst_reach, 12.0, 6.1],
    'carrier_pcb_mm': [carrier_width, carrier_depth, pcb_thickness],
    'thing_pcb_mm': [thing_width, thing_depth, pcb_thickness],
    'board_mount_centres_xy_mm': all_board_mounts,
    'board_standoff_mm': board_standoff,
    'corner_step': {'part': 'base', 'corner': 'rear left', 'deck_seat_z_mm': deck_bottom,
                    'pcb_seat_z_mm': pcb_bottom, 'projection_from_rear_wall_mm': inner_back-step_lower_front},
    'board_screws': {'count': len(mount_posts)-len(case_mounts), 'size': 'M2.5-0.45',
                     'length_mm': board_screw.length, 'pilot_depth_mm': board_pilot_depth,
                     'rear_thing_mount_xy_mm': thing_rear_mount, 'engagement_mm': pcb_bottom-rear_tip_z},
    'cover_screws': {'count': len(case_mounts), 'size': 'M2.5-0.45',
                     'shared_board_holes_xy_mm': case_mounts, 'length_mm': case_screw_length,
                     'entry': 'bottom', 'head_seat_z_mm': head_seat_z,
                     'engagement_mm': case_screw_engagement, 'pilot_depth_mm': case_pilot_depth,
                     'tip_clearance_mm': case_pilot_depth-case_screw_engagement},
    'battery_pack_mm': [battery_width, battery_depth, battery_height],
    'battery_center_xy_mm': [battery_cx, battery_cy],
    'battery_side_clearance_mm': battery_side_gap,
    'battery_height_source': 'User estimate: about 5 mm',
    'battery_to_deck_air_mm': battery_air_gap,
    'battery_compression_features': False,
    'battery_fit_verified': False,
    'flex_step_translation_z_mm': flex_step_z,
    'flex_stack_source': 'Inference from official STEP mating housing faces; physical gap unverified',
    'antenna_max_reserve_mm': [antenna_body_reserve, antenna_body_reserve, antenna_max_height],
    'antenna_cover_thickness_mm': roof_thickness,
    'antenna_roof_gap_mm': antenna_roof_gap,
    'antenna_rf_clearance_target_mm': antenna_rf_target,
    'antenna_rf_clearance_pass': all(value >= antenna_rf_target for value in antenna_plastic_clearance.values()),
    'antenna_to_plastic_mm': antenna_plastic_clearance,
    'underside_height_reserve_mm': underside_reserve,
    'underside_height_verified': False,
    'nina_antenna_clearance_mm': nina_clearance,
    'nina_antenna_target_mm': 10.0,
    'nina_antenna_clearance_pass': all(value >= 10.0 for value in nina_clearance.values()),
    'sd_withdrawal_design_allowance_mm': sd_withdrawal,
    'usb_plug_reserve_mm': [usb_plug_width, usb_plug_reach, usb_plug_height],
    'simultaneous_carrier_usb_plugs_verified': False,
    'wire_header_design_height_mm': header_wire_height,
    'reference_shape_checks': checked_solids,
    'reference_surface_box_checks': surface_box_checks,
    'surface_annotations_not_volume_checked': surface_annotations,
    'mount_post_radii_mm': [radius for x, y, radius in mount_posts],
    'unintended_intersections': collisions,
    'reserved_space_intersections': reserve_checks,
    'sampled_wall_thickness': wall_samples,
    'notes': [
        'Official GNSS STEP models are fitted references, not maximum-tolerance measured parts.',
        'Thing PCB outline and holes are from EAGLE; fitted bodies are labelled envelopes, not exact STEP.',
        'The pack outline is 75 x 55 mm. Its height, lead exit and swelling allowance need a physical check.',
        'The closed plastic roof is 0.5 mm above the maximum DAN reserve, below its 5 mm RF recommendation.',
        'Use nylon hardware near antennas. Wire bends, actual header height, plug overmolds and SD Z need a fit check.',
        'Remove the cover and disconnect the battery before servicing boards or removing the deck.',
        'The USB and service openings are not sealed. Radio and thermal performance are not verified.',
        'Compact battery-under-board layout does not meet every NINA-B3x6 10 mm casing/battery RF spacing target.',
    ],
}
print('FIT_REPORT '+json.dumps(report))


def export_preview(filename='model/build/preview.glb'):
    preview = Compound(children=[copy(part) for part in parts.values()])
    preview.label = 'Locus prototype case - reserves are not actual component models'
    assert export_gltf(preview, filename, binary=True, linear_deflection=0.1,
                       angular_deflection=0.15), 'Preview export failed'
    print('Preview exported: '+filename)


def export_print_plate(filename='model/build/case-print.3mf'):
    # Keep the original layout and 8 mm gaps. The three meshes are separate print objects.
    mesh = Mesher()
    for name, part, x, y in (
        ('base', base_print, 0, 0),
        ('lid', lid_print, 0, case_depth+8),
        ('deck', deck_print.rotate(Axis.Z, 90), case_width+8, 0),
    ):
        start = part.bounding_box().min
        placed = part.moved(Location((x-start.X, y-start.Y, -start.Z)))
        placed.label = name
        mesh.add_shape(placed)
    mesh.write(filename)
