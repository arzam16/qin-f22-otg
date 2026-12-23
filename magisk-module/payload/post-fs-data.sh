#!/system/bin/sh
# SPDX-License-Identifier: MIT
# qin_otg Magisk module - early data directory setup (dual backend).
MODDIR=${0%/*}
DATA="${QIN_OTG_DATA:-/data/adb/qin_otg}"

mkdir -p "$DATA" 2>/dev/null
chmod 700 "$DATA" 2>/dev/null

# Initialize state to off only if missing; service.sh forces off at boot.
if [ ! -f "$DATA/state" ]; then
	printf 'off\n' > "$DATA/state" 2>/dev/null
fi
chmod 600 "$DATA/state" 2>/dev/null

# Best-effort ensure scripts/analyzer are executable (Magisk mounts module files).
chmod 0755 "$MODDIR/system/bin/qin-otg" \
	"$MODDIR/bin/qin-otg-cli.sh" \
	"$MODDIR/bin/qin-otg-common.sh" \
	"$MODDIR/bin/qin-otg-guard.sh" \
	"$MODDIR/bin/qin_otg_analyzer" 2>/dev/null
chmod 0644 "$MODDIR/qin_otg_trigger.ko.template" 2>/dev/null
exit 0
