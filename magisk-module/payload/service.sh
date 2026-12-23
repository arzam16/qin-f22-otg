#!/system/bin/sh
# SPDX-License-Identifier: MIT
# qin_otg Magisk module - late_start service (dual backend).
# Detects direct in-tree control (custom kernel: writable usb20_host option +
# marker) vs stock ko-shim (analyzer -> patched trigger module). In ko-shim
# mode the static analyzer analyzes the kernel image/vendor modules, patches
# and validates a copy of the template, and loads only the verified copy.
# NEVER insmods an unpatched template. Always forces safe device mode/state
# off and never enables host mode. Also best-effort adds the Quick Settings
# tile.

MODDIR=${0%/*}
SYS="${QIN_OTG_SYSFS:-/sys}"
DATA="${QIN_OTG_DATA:-/data/adb/qin_otg}"
LOG="$DATA/log"
TILE_COMPONENT="org.qin.f22.otg/.OtgTileService"
TILE_RETRIES="${QIN_OTG_TILE_RETRIES:-15}"
TILE_DELAY="${QIN_OTG_TILE_DELAY:-2}"

mkdir -p "$DATA" 2>/dev/null
chmod 700 "$DATA" 2>/dev/null

. "$MODDIR/bin/qin-otg-common.sh"

qin_service_log() {
	printf '%s service: %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo '?')" "$*" >> "$LOG" 2>/dev/null
}

# Best-effort ensure executables survive module installation.
chmod 0755 "$MODDIR/system/bin/qin-otg" \
	"$MODDIR/bin/qin-otg-cli.sh" \
	"$MODDIR/bin/qin-otg-common.sh" \
	"$MODDIR/bin/qin-otg-guard.sh" \
	"$MODDIR/bin/qin_otg_analyzer" 2>/dev/null
chmod 0644 "$MODDIR/qin_otg_trigger.ko.template" 2>/dev/null

ANALYZER="${QIN_OTG_ANALYZER:-$MODDIR/bin/qin_otg_analyzer}"
TEMPLATE="${QIN_OTG_TEMPLATE:-$MODDIR/qin_otg_trigger.ko.template}"
PATCHED="$DATA/qin_otg_trigger.ko"
STATUS="${QIN_OTG_ANALYSIS_STATUS:-$DATA/analysis.status}"
VENDOR="${QIN_OTG_VENDOR_DIR:-/vendor/lib/modules}"
CFG="${QIN_OTG_CONFIG:-/proc/config.gz}"

# Wait for rootfs/sysfs to settle after boot (bounded).
i=0
while [ ! -d "$SYS/class/power_supply" ] && [ "$i" -lt 30 ]; do
	sleep 1
	i=$((i + 1))
done
i=0
while [ ! -e "$SYS/bus/usb/devices/usb1/power/control" ] && [ "$i" -lt 20 ]; do
	sleep 1
	i=$((i + 1))
done

OP=$(qin_backend_detect)
qin_service_log "backend detected: $OP"

case "$OP" in
direct)
	qin_service_log "direct in-tree usb20_host option backend: skipping analyzer/ko-shim"
	;;
ko-shim)
	# Preserve an existing analysis.status (cache) unless missing/empty; the
	# analyzer atomically writes running/ok/incomplete/failed itself.
	if [ ! -s "$STATUS" ] || ! grep -q '^analysis:' "$STATUS" 2>/dev/null; then
		_tmp="$STATUS.tmp.$$"
		if printf 'analysis: pending\nanalysis message: waiting for analyzer\nmissing: unknown\n' > "$_tmp" 2>/dev/null; then
			mv -f "$_tmp" "$STATUS" 2>/dev/null || rm -f "$_tmp" 2>/dev/null
		fi
	fi
	if [ ! -x "$ANALYZER" ]; then
		qin_service_log "missing analyzer binary: $ANALYZER"
		printf 'analysis: failed\nanalysis message: analyzer binary missing\nmissing: all\n' > "$STATUS" 2>/dev/null
	elif [ ! -f "$TEMPLATE" ]; then
		qin_service_log "missing module template: $TEMPLATE"
		printf 'analysis: failed\nanalysis message: module template missing\nmissing: template\n' > "$STATUS" 2>/dev/null
	else
		qin_service_log "running analyzer (template=$TEMPLATE)"
		# Build argv without eval: positional parameters are local to this script.
		set -- --data-dir "$DATA" --out-ko "$PATCHED" --status "$STATUS" \
			--template "$TEMPLATE" --vendor-dir "$VENDOR" --config "$CFG" --load
		if [ -n "${QIN_OTG_BOOT_IMAGE:-}" ]; then
			set -- "$@" --boot "$QIN_OTG_BOOT_IMAGE"
		fi
		if [ -n "${QIN_OTG_KALLSYMS:-}" ]; then
			set -- "$@" --kallsyms "$QIN_OTG_KALLSYMS"
		fi
		"$ANALYZER" "$@" >> "$LOG" 2>&1
		arc=$?
		qin_service_log "analyzer exit status=$arc (analysis state=$(qin_analysis_state))"
	fi
	;;
*)
	qin_service_log "ambiguous kernel backend interface: refusing analyzer/ko-shim/module load"
	;;
esac

# Always force safe device mode / state off at boot (manual default).
qin_service_log "forcing safe device mode (state off)"
QIN_OTG_SYSFS="$SYS" QIN_OTG_MODDIR="$MODDIR" QIN_OTG_DATA="$DATA" \
	sh "$MODDIR/bin/qin-otg-cli.sh" off >> "$LOG" 2>&1
rc=$?
qin_service_log "off command exit status=$rc"

# Best-effort add the Quick Settings tile; app may not be installed yet.
qin_add_tile() {
	if ! command -v cmd >/dev/null 2>&1; then
		qin_service_log "tile add skipped: cmd not available"
		return 0
	fi
	_i=0
	while [ "$_i" -lt "$TILE_RETRIES" ]; do
		if cmd statusbar check-support >/dev/null 2>&1; then
			if cmd statusbar add-tile "$TILE_COMPONENT" >/dev/null 2>&1; then
				qin_service_log "tile add requested: $TILE_COMPONENT"
				return 0
			fi
		fi
		_i=$((_i + 1))
		[ "$_i" -lt "$TILE_RETRIES" ] || break
		if [ "$TILE_DELAY" != "0" ]; then
			sleep "$TILE_DELAY"
		fi
	done
	qin_service_log "tile add failed (statusbar not ready or app not installed yet): $TILE_COMPONENT"
	return 0
}
qin_add_tile
exit 0
