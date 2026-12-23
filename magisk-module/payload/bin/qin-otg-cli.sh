#!/system/bin/sh
# SPDX-License-Identifier: MIT
# qin-otg-cli.sh - "qin-otg on|off|toggle|state|status|help" (dual backend).
#
# Invoked through /system/bin/qin-otg (which executes this script with sh).

QIN_SELF_DIR=${0%/*}
[ -f "$QIN_SELF_DIR/qin-otg-common.sh" ] || QIN_SELF_DIR="${QIN_OTG_MODDIR:-/data/adb/modules/qin_otg}/bin"
. "$QIN_SELF_DIR/qin-otg-common.sh"

qin_usage() {
	cat <<'USAGE'
Usage: qin-otg <command>

Manual USB OTG control for Qin F22 (no automatic probing). Supports both
backend interfaces:
  direct  - custom kernel with writable in-tree usb20_host option + marker
  ko-shim - stock read-only option kernel using analyzer-patched trigger .ko
  on      Manually enable USB host mode (5 V VBUS) and start the safety
          guard. Refused unless usb/online, ac/online and charger/online
          are all readable and 0. The guard reverts to device mode if
          external power appears or if a connected USB device is removed.
  off     Force USB device mode, stop the guard, state off.
  toggle  If state is on -> off; otherwise -> on. Exit status mirrors on/off.
  state   Print exactly "on" or "off" (missing/invalid state = off).
  status  Show state, guard PID, operation backend (direct/ko-shim/
          unknown), kernel interface, VBUS, external power, power/control,
          role, USB devices and analyzer/load status.
  help    Show this help.

Note: "auto" mode (automatic idle probing) is not supported; OTG control is manual-only.
Run as root, e.g.:  su -c 'qin-otg status'
State and log are stored in /data/adb/qin_otg/.
USAGE
}

qin_need_root() {
	if [ "${QIN_OTG_TEST_ALLOW_NONROOT:-0}" = "1" ]; then
		return 0
	fi
	if [ "$(id -u 2>/dev/null)" != "0" ]; then
		echo "qin-otg: must be run as root (try: su -c 'qin-otg $1')" >&2
		return 1
	fi
	return 0
}

qin_cmd_status() {
	_qin_state=$(qin_read_state)
	_qin_live=$(qin_guard_pid 2>/dev/null) || _qin_live=""
	_qin_op=$(qin_backend_detect)
	_qin_online=$(qin_power_online)
	_qin_usb_raw=$(qin_read_value "$QIN_USB_ONLINE" 2>/dev/null) || _qin_usb_raw="n/a"
	_qin_ac_raw=$(qin_read_value "$QIN_AC_ONLINE" 2>/dev/null) || _qin_ac_raw="n/a"
	_qin_chg_raw=$(qin_read_value "$QIN_CHARGER_ONLINE" 2>/dev/null) || _qin_chg_raw="n/a"
	_qin_vbus=$(qin_read_value "$QIN_VBUS" 2>/dev/null) || _qin_vbus="n/a"

	printf 'state: %s\n' "$_qin_state"
	printf 'guard: %s\n' "$([ -n "$_qin_live" ] && printf 'running (pid %s)' "$_qin_live" || printf 'stopped')"
	case "$_qin_op" in
	direct|ko-shim) printf 'operation: %s\n' "$_qin_op" ;;
	*) printf 'operation: unknown\n' ;;
	esac
	case "$_qin_op" in
	direct)
		_qin_opt=$(qin_read_value "$QIN_OPTION" 2>/dev/null) || _qin_opt="?"
		printf 'kernel module: in-tree (option=%s)\n' "$_qin_opt"
		;;
	ko-shim)
		if qin_module_loaded; then
			_qin_act=$(qin_read_value "$QIN_ACTION" 2>/dev/null) || _qin_act="?"
			printf 'kernel module: loaded (action=%s)\n' "$_qin_act"
		else
			printf 'kernel module: not loaded\n'
		fi
		;;
	*)
		printf 'kernel module: unavailable (ambiguous backend interface)\n'
		;;
	esac
	printf 'vbus_on: %s\n' "$_qin_vbus"
	printf 'external power: %s (power_supply/usb online=%s, ac online=%s, charger online=%s)\n' "$_qin_online" "$_qin_usb_raw" "$_qin_ac_raw" "$_qin_chg_raw"
	printf 'power/control: usb1=%s musb-hdrc=%s mt_usb=%s\n' \
		"$(qin_power_control_get "$QIN_PC_USB1")" \
		"$(qin_power_control_get "$QIN_PC_HDRC")" \
		"$(qin_power_control_get "$QIN_PC_MTUSB")"
	printf 'role:\n'
	qin_role_summary | while IFS= read -r _qin_line; do
		printf '  %s\n' "$_qin_line"
	done
	_qin_children=$(qin_usb_child_devices)
	if [ -z "$_qin_children" ]; then
		printf 'usb devices: none\n'
	else
		printf 'usb devices:\n'
		for _qin_dev in $_qin_children; do
			_qin_vid=$(qin_read_value "$QIN_SYS/bus/usb/devices/$_qin_dev/idVendor" 2>/dev/null) || _qin_vid="????"
			_qin_pid=$(qin_read_value "$QIN_SYS/bus/usb/devices/$_qin_dev/idProduct" 2>/dev/null) || _qin_pid="????"
			_qin_prod=$(qin_read_value "$QIN_SYS/bus/usb/devices/$_qin_dev/product" 2>/dev/null) || _qin_prod=""
			if [ -n "$_qin_prod" ]; then
				printf '  %s %s:%s %s\n' "$_qin_dev" "$_qin_vid" "$_qin_pid" "$_qin_prod"
			else
				printf '  %s %s:%s\n' "$_qin_dev" "$_qin_vid" "$_qin_pid"
			fi
		done
	fi
	case "$_qin_op" in
	direct)
		printf 'analysis: n/a\n'
		printf 'analysis message: direct in-tree control (no analyzer/ko-shim needed)\n'
		printf 'missing: none\n'
		printf 'load status: n/a (in-tree)\n'
		;;
	ko-shim)
		if [ -r "$QIN_ANALYSIS_STATUS" ]; then
			cat "$QIN_ANALYSIS_STATUS" 2>/dev/null
		else
			printf 'analysis: pending\n'
			printf 'analysis message: waiting for analyzer initialization\n'
			printf 'missing: unknown\n'
		fi
		;;
	*)
		printf 'analysis: failed\n'
		printf 'analysis message: ambiguous kernel backend interface (marker/option capability mismatch)\n'
		printf 'missing: none\n'
		printf 'load status: n/a (refused)\n'
		;;
	esac
	return 0
}

qin_refuse_on() {
	# Leave the phone safely in device mode / state off on any refusal.
	qin_ensure_data_dir
	qin_stop_guard
	qin_ensure_device_mode || true
	qin_save_state off || true
	return 0
}

qin_cmd_on() {
	# Safety check BEFORE touching host mode. All three nodes must be 0.
	_qin_online=$(qin_power_online)
	if [ "$_qin_online" != "0" ]; then
		if [ "$_qin_online" = "1" ]; then
			echo "qin-otg: refusing host mode: external USB/AC/charger power is online." >&2
		else
			echo "qin-otg: refusing host mode: external power state is unknown/unreadable (safe default)." >&2
		fi
		echo "qin-otg: disconnect external power and retry; left in device mode, state off." >&2
		qin_refuse_on
		qin_log "cli: on refused (external power state=$_qin_online); device mode, state off"
		return 1
	fi
	qin_ensure_data_dir
	_qin_op=$(qin_backend_detect)
	case "$_qin_op" in
	direct)
		:
		;;
	ko-shim)
		_qin_an=$(qin_analysis_state)
		if [ "$_qin_an" != "ok" ]; then
			_qin_amsg=$(qin_analysis_field 'analysis message' 2>/dev/null) || _qin_amsg=""
			echo "qin-otg: refusing host mode: kernel analysis state=$_qin_an${_qin_amsg:+ ($_qin_amsg)}." >&2
			qin_refuse_on
			qin_log "cli: on refused (analysis state=$_qin_an); device mode, state off"
			return 1
		fi
		if [ ! -f "$QIN_KO" ]; then
			echo "qin-otg: refusing host mode: analyzed patched kernel module is missing." >&2
			qin_refuse_on
			qin_log "cli: on refused (patched module missing); device mode, state off"
			return 1
		fi
		;;
	*)
		echo "qin-otg: refusing host mode: ambiguous kernel backend interface." >&2
		qin_refuse_on
		qin_log "cli: on refused (ambiguous backend); safe state off"
		return 1
		;;
	esac
	if ! qin_ensure_module_loaded; then
		echo "qin-otg: failed to prepare kernel backend (see $QIN_LOG_FILE)" >&2
		qin_refuse_on
		return 1
	fi
	# Re-check after module load to narrow the race window.
	_qin_online=$(qin_power_online)
	if [ "$_qin_online" != "0" ]; then
		echo "qin-otg: refusing host mode: external power state changed to $_qin_online." >&2
		qin_refuse_on
		qin_log "cli: on refused after module load (external power state=$_qin_online); device mode, state off"
		return 1
	fi
	if ! qin_restore_gadget_softconnect; then
		echo "qin-otg: refusing host mode: could not restore USB gadget pull-up state." >&2
		qin_refuse_on
		qin_log "cli: on refused (gadget softconnect restore failed); device mode, state off"
		return 1
	fi
	# Re-check external power after any gadget-rebind delay.
	_qin_online=$(qin_power_online)
	if [ "$_qin_online" != "0" ]; then
		echo "qin-otg: refusing host mode: external power state changed to $_qin_online." >&2
		qin_refuse_on
		qin_log "cli: on refused after gadget restore (external power state=$_qin_online); device mode, state off"
		return 1
	fi
	qin_stop_guard
	if ! qin_force_host_mode; then
		_qin_gate_online=$(qin_power_online)
		if [ "$_qin_gate_online" != "0" ]; then
			echo "qin-otg: refusing host mode: external power appeared before enabling (state=$_qin_gate_online)." >&2
			qin_ensure_device_mode || true
			qin_save_state off || true
			qin_log "cli: on refused at final gate (external power state=$_qin_gate_online); device mode, state off"
			return 1
		fi
		echo "qin-otg: failed to write host mode (see $QIN_LOG_FILE)" >&2
		qin_ensure_device_mode || true
		qin_save_state off || true
		qin_log "cli: on failed to write host mode"
		return 1
	fi
	# Let the host session start, then re-assert power/control=on (root hub
	# can runtime-suspend right after host_work).
	if [ "$QIN_PROBE_WAIT" != "0" ]; then
		sleep "$QIN_PROBE_WAIT"
	fi
	qin_power_control_set on || true
	if [ "$QIN_SETTLE_WAIT" != "0" ]; then
		sleep "$QIN_SETTLE_WAIT"
	fi
	qin_power_control_set on || true
	# Final power check after settling; if power appeared, abort safely.
	_qin_online=$(qin_power_online)
	if [ "$_qin_online" != "0" ]; then
		echo "qin-otg: external power appeared during host enable; reverting to device mode." >&2
		qin_ensure_device_mode || true
		qin_save_state off || true
		qin_log "cli: on aborted after settle (external power state=$_qin_online)"
		return 1
	fi
	if ! qin_save_state on; then
		echo "qin-otg: failed to save state" >&2
		qin_ensure_device_mode || true
		qin_save_state off || true
		return 1
	fi
	_qin_pid=$(qin_start_guard 2>/dev/null) || _qin_pid=""
	if [ -z "$_qin_pid" ]; then
		echo "qin-otg: failed to start guard daemon; reverting to device mode." >&2
		qin_ensure_device_mode || true
		qin_save_state off || true
		qin_log "cli: on failed to start guard; reverted to device mode, state off"
		return 1
	fi
	qin_log "cli: on (manual host mode, guard pid $_qin_pid)"
	printf 'qin-otg: host mode enabled (state=on, guard pid %s, vbus_on=%s)\n' "$_qin_pid" "$(qin_read_value "$QIN_VBUS" 2>/dev/null || echo '?')"
	return 0
}

qin_cmd_off() {
	qin_ensure_data_dir
	qin_stop_guard
	qin_save_state off || {
		echo "qin-otg: failed to save state" >&2
		return 1
	}
	if ! qin_ensure_device_mode; then
		echo "qin-otg: warning: some device-mode writes failed" >&2
		qin_log "cli: off completed with write errors"
	else
		qin_log "cli: off (device mode restored, state off)"
	fi
	sleep "$QIN_SETTLE_WAIT"
	printf 'qin-otg: device mode restored (state=off, vbus_on=%s)\n' "$(qin_read_value "$QIN_VBUS" 2>/dev/null || echo '?')"
	return 0
}

qin_cmd_toggle() {
	if [ "$(qin_read_state)" = "on" ]; then
		qin_cmd_off
	else
		qin_cmd_on
	fi
}

_qin_cmd="${1:-help}"
case "$_qin_cmd" in
help|-h|--help)
	qin_usage
	exit 0
	;;
state)
	qin_read_state
	printf '\n'
	exit 0
	;;
auto)
	echo "qin-otg: 'auto' mode is not supported: automatic idle probing is disabled. Use on/off/toggle (manual OTG with safety guard)." >&2
	exit 2
	;;
on|off|toggle|status)
	qin_need_root "$_qin_cmd" || exit 1
	qin_ensure_data_dir
	case "$_qin_cmd" in
	on) qin_cmd_on ;;
	off) qin_cmd_off ;;
	toggle) qin_cmd_toggle ;;
	status) qin_cmd_status ;;
	esac
	exit $?
	;;
*)
	echo "qin-otg: unknown command: $_qin_cmd" >&2
	qin_usage >&2
	exit 2
	;;
esac
