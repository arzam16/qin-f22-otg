#!/system/bin/sh
# SPDX-License-Identifier: MIT
# qin_otg Magisk module - uninstall hook (dual backend).
# Stops the guard, returns USB to safe device mode, unloads the trigger
# module if possible, removes the tile best-effort, and deletes
# /data/adb/qin_otg.

SYS="${QIN_OTG_SYSFS:-/sys}"
DATA="${QIN_OTG_DATA:-/data/adb/qin_otg}"
PIDFILE="$DATA/guard.pid"
LOCKDIR="$DATA/guard.lock"
TILE_COMPONENT="org.qin.f22.otg/.OtgTileService"

# Stop guard only if the PID still belongs to qin-otg-guard.
pid=""
if [ -r "$PIDFILE" ]; then
	pid=$(cat "$PIDFILE" 2>/dev/null | tr -d ' \r\n')
fi
case "$pid" in
''|*[!0-9]*) pid="" ;;
esac
if [ -n "$pid" ] && [ -d "/proc/$pid" ]; then
	cmd=$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null) || cmd=""
	case "$cmd" in
	*qin-otg-guard*)
		kill -TERM "$pid" 2>/dev/null
		i=0
		while [ "$i" -lt 15 ] && [ -d "/proc/$pid" ]; do
			sleep 0.2
			i=$((i + 1))
		done
		if [ -d "/proc/$pid" ]; then
			kill -KILL "$pid" 2>/dev/null
		fi
		;;
	esac
fi

# Return to device mode and re-enable runtime power management through the
# shared idempotent helper. It skips action=2 when the trigger is fresh
# (action=0) and vbus_on=N, avoiding the stock kernel USB clock-refcount
# underflow that would leave the gadget unclocked.
QIN_OTG_SYSFS="$SYS"
QIN_OTG_DATA="$DATA"
export QIN_OTG_SYSFS QIN_OTG_DATA
. "${0%/*}/bin/qin-otg-common.sh"
qin_ensure_device_mode || true

# Unload trigger module only if it is actually loaded (ko-shim); direct mode
# uses the in-tree interface and never loads a .ko.
if [ -e "$SYS/module/qin_otg_trigger/parameters/action" ] && command -v rmmod >/dev/null 2>&1; then
	rmmod qin_otg_trigger 2>/dev/null
fi

# Best-effort remove the Quick Settings tile.
if command -v cmd >/dev/null 2>&1; then
	cmd statusbar remove-tile "$TILE_COMPONENT" >/dev/null 2>&1 || true
fi

rm -f "$PIDFILE" 2>/dev/null
rmdir "$LOCKDIR" 2>/dev/null || rm -rf "$LOCKDIR" 2>/dev/null
rm -rf "$DATA" 2>/dev/null
exit 0
