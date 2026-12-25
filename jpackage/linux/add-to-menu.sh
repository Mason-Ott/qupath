#!/bin/sh
# Adds this copy of QuPath to the applications menu, with its icon. Run it again after moving the folder.
here=$(dirname "$(readlink -f "$0")")
apps="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
mkdir -p "$apps"
cat > "$apps/qupath-tile-review.desktop" <<ENTRY
[Desktop Entry]
Type=Application
Name=QuPath Tile Review
Comment=Review slide tiles and compare slides
Exec="$here/bin/QuPath" %f
Icon=$here/lib/QuPath.png
Terminal=false
StartupWMClass=qupath.lib.gui.QuPathApp
Categories=Science;MedicalSoftware;
ENTRY
echo "Added to the menu: QuPath Tile Review"
