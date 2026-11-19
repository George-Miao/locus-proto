# Prototype case

This case is for the SparkFun Thing Plus NINA-B306 and GNSS Flex carrier with the DAN-F10N module. It has no display opening or converter mount.

## Print

Print [case-print.3mf](build/case-print.3mf), or print [base.stl](build/base.stl), [deck.stl](build/deck.stl), and [lid.stl](build/lid.stl) separately. Keep the supplied orientation: base floor, deck underside, and lid outside face on the bed. `assembly.step` is a fit reference, not a print file.

PETG, a 0.4 mm nozzle, and 0.2 mm layers are an untested starting point. Check the three recessed screw seats under the base in the slicer. Remove support, burrs, and debris before fitting a battery.

## Assemble

Use the [top view](build/layout.png) for orientation: the Thing Plus is on the left, its battery socket faces left, and all three USB ports face the front. See the [exploded view](build/exploded.png) for the stacking order.

1. With power disconnected and no battery installed, tap the five blind board posts and three lid pillars M2.5-0.45. Test the board seats and screw fit. Use nylon hardware near the antennas.
2. Place an undamaged LiPo flat with its 75 mm side parallel to the USB edge, behind the front Thing Plus post and left of the carrier posts. The design assumes a 75 x 55 x 5 mm pack, with 1 mm or more around it and only 0.6 mm above. Check the actual thickness, protection circuit, and wire bend. Never clamp the pouch or fit a swollen pack.
3. Slide the battery wires, not the JST plug, sideways into the deck notch. Lower the deck around the rear-left step without pinching the insulation. It must not press on the pack.
4. Fit five M2.5 x 4 mm screws from above: both right holes and the rear-left hole (H2) on the Thing Plus, and both left outer holes on the carrier. Do not use longer screws. Seat the DAN module antenna up; do not add rigid spacers to force the stack height.
5. Follow the [wiring guide](../reference/wiring.md) before connecting power. Check that the lid seats freely. Hold it in place, turn the case over, and install three M2.5 x 16 mm ISO 4762 socket head screws from below, without washers. Stop when seated; do not pull parts into alignment with the screws.

## Fit limits

- The roof clears the modeled DAN antenna by only 0.5 mm, not the specified 5 mm. Do not press on the roof or add a metal cover. The layout also misses the NINA antenna's 10 mm clearance. Neither RF nor thermal performance has been tested.
- No physical print has been tested. Check the actual headers, solder joints, wires, battery plug, and SD socket. Two wide USB plugs may not fit the carrier side by side. Converter placement and insulation are not modeled.
- The case is not sealed. Remove the lid to service the SD card or wiring, and the deck to reach the battery. See the [CAD fit report](build/fit-report.json) and [model sources](SOURCES.md) for the assumptions behind these checks.

## Regenerate or view

From the project root, regenerate the files in `model/build/` from `model/src/build.py`:

```sh
nix develop path:. --no-write-lock-file --command uv sync --locked --project model
nix develop path:. --no-write-lock-file --command uv run --locked --project model python model/src/export.py
```

If export fails, do not use partial results. A finished run sets `complete` to `true` in `model/build/generation.json`.

To view the generated assembly, run this from the project root and open <http://127.0.0.1:8766>:

```sh
nix develop path:. --no-write-lock-file --command uv run --locked --project model python model/src/viewer.py --port 8766
```
