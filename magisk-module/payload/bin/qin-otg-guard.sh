#!/system/bin/sh
# SPDX-License-Identifier: MIT
# qin-otg-guard.sh - manual OTG host-mode safety guard for Qin F22.
#
# Runs only while the user has explicitly enabled host mode with `qin-otg on`.
# It never probes or enables host mode on its own.
#
# Policy:
#  - External power present or unreadable (usb/online, ac/online or
#    charger/online != 0 while all three must be 0): immediately revert to
#    device mode (backend device op, power/control=auto), write state off, log a
#    safety message and exit.
#  - Non-empty USB child device list: mark saw_device=1, log once, keep host
#    mode enabled (idempotent action=1 / power/control=on).
#  - saw_device=1 and children disappear: immediately revert to device mode,
#    write state off, log "USB device disconnected; disabling OTG", exit.
#  - saw_device=0 and no children: keep host mode enabled and wait for a
#    device (allows enabling the tile before plugging a device in).
#
# Singleton: protected by an atomic mkdir lock + PID file in QIN_DATA.

QIN_SELF_DIR=${0%/*}
[ -f "$QIN_SELF_DIR/qin-otg-common.sh" ] || QIN_SELF_DIR="${QIN_OTG_MODDIR:-/data/adb/modules/qin_otg}/bin"
. "$QIN_SELF_DIR/qin-otg-common.sh"

if [ "${QIN_OTG_TEST_ALLOW_NONROOT:-0}" != "1" ]; then
	if [ "$(id -u 2>/dev/null)" != "0" ]; then
		echo "qin-otg-guard: must run as root" >&2
		exit 1
	fi
fi

qin_ensure_data_dir

# Acquire singleton lock; clean stale leftovers if no live guard owns them.
if ! mkdir "$QIN_LOCK_DIR" 2>/dev/null; then
	if qin_guard_pid >/dev/null 2>&1; then
		exit 0
	fi
	rm -f "$QIN_PID_FILE" 2>/dev/null
	rmdir "$QIN_LOCK_DIR" 2>/dev/null || rm -rf "$QIN_LOCK_DIR" 2>/dev/null
	if ! mkdir "$QIN_LOCK_DIR" 2>/dev/null; then
		exit 0
	fi
fi
printf '%s\n' "$$" > "$QIN_PID_FILE" 2>/dev/null
chmod 600 "$QIN_PID_FILE" 2>/dev/null

qin_stop_requested=0
qin_host_active=0

qin_cleanup() {
	# Never leave host mode behind if terminated while guarding.
	if [ "$qin_host_active" -eq 1 ]; then
		qin_ensure_device_mode || true
	fi
	_qin_cp=$(qin_read_value "$QIN_PID_FILE" 2>/dev/null) || _qin_cp=""
	if [ "$_qin_cp" = "$$" ]; then
		rm -f "$QIN_PID_FILE" 2>/dev/null
	fi
	rmdir "$QIN_LOCK_DIR" 2>/dev/null || true
}
trap 'qin_stop_requested=1' TERM INT HUP
trap 'qin_cleanup' EXIT

qin_saw_device=0
qin_log "guard: starting (pid $$)"

while [ "$qin_stop_requested" -eq 0 ]; do
	if [ "$(qin_read_state)" != "on" ]; then
		qin_log "guard: state is no longer on; stopping"
		break
	fi

	_qin_online=$(qin_power_online)
	if [ "$_qin_online" != "0" ]; then
		qin_ensure_device_mode || true
		qin_save_state off
		qin_log "guard: safety: external power state=$_qin_online while OTG host enabled; reverting to device mode"
		qin_host_active=0
		exit 0
	fi

	_qin_children=$(qin_usb_child_devices)
	if [ -n "$_qin_children" ]; then
		if [ "$qin_saw_device" -eq 0 ]; then
			qin_saw_device=1
			qin_log "guard: USB device connected ($(printf '%s' "$_qin_children" | tr '\n' ' ')); keeping OTG host mode"
		fi
		qin_host_active=1
		qin_ensure_host_mode || qin_log "guard: warning: host-mode re-assert failed"
	else
		if [ "$qin_saw_device" -eq 1 ]; then
			qin_ensure_device_mode || true
			qin_save_state off
			qin_log "guard: USB device disconnected; disabling OTG"
			qin_host_active=0
			exit 0
		fi
		# No device has ever appeared yet: keep host on and wait.
		qin_host_active=1
		qin_ensure_host_mode || qin_log "guard: warning: host-mode re-assert failed"
	fi

	sleep "$QIN_POLL"
done

qin_log "guard: stopping (pid $$)"
exit 0
