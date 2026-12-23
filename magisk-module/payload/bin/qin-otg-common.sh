#!/system/bin/sh
# SPDX-License-Identifier: MIT
# qin-otg-common.sh - shared helpers for the Qin F22 OTG Magisk module.
#
# POSIX sh compatible (works with Android mksh/toybox and dash for offline
# tests). All paths can be redirected with environment variables so the
# non-device logic can be tested against a fake sysfs tree:
#   QIN_OTG_SYSFS   (default /sys)
#   QIN_OTG_DATA    (default /data/adb/qin_otg)
#   QIN_OTG_MODDIR  (default /data/adb/modules/qin_otg)

QIN_SYS="${QIN_OTG_SYSFS:-/sys}"
QIN_DATA="${QIN_OTG_DATA:-/data/adb/qin_otg}"
QIN_MODDIR="${QIN_OTG_MODDIR:-/data/adb/modules/qin_otg}"

QIN_STATE_FILE="$QIN_DATA/state"
QIN_PID_FILE="$QIN_DATA/guard.pid"
QIN_LOCK_DIR="$QIN_DATA/guard.lock"
QIN_LOG_FILE="$QIN_DATA/log"

QIN_ACTION="$QIN_SYS/module/qin_otg_trigger/parameters/action"
QIN_VBUS="$QIN_SYS/module/usb20_host/parameters/vbus_on"
QIN_USB_ONLINE="$QIN_SYS/class/power_supply/usb/online"
QIN_AC_ONLINE="$QIN_SYS/class/power_supply/ac/online"
QIN_CHARGER_ONLINE="$QIN_SYS/class/power_supply/charger/online"

QIN_PC_USB1="$QIN_SYS/bus/usb/devices/usb1/power/control"
QIN_PC_HDRC="$QIN_SYS/devices/platform/mt_usb/musb-hdrc/power/control"
QIN_PC_MTUSB="$QIN_SYS/devices/platform/mt_usb/power/control"

# Ko-shim path: analyzer writes the verified patched copy under QIN_DATA.
# The module directory ships only the unpatched .ko.template; never insmod it.
QIN_KO="$QIN_DATA/qin_otg_trigger.ko"
QIN_TEMPLATE="$QIN_MODDIR/qin_otg_trigger.ko.template"
QIN_ANALYZER="${QIN_OTG_ANALYZER:-$QIN_MODDIR/bin/qin_otg_analyzer}"
QIN_ANALYSIS_STATUS="${QIN_OTG_ANALYSIS_STATUS:-$QIN_DATA/analysis.status}"

# In-tree direct control interface used by the custom Qin F22 kernel (option
# param 0644 + exact kernel marker). Stock kernels keep option 0400 and need
# the analyzer/patched-ko shim backend.
QIN_OPTION="$QIN_SYS/module/usb20_host/parameters/option"
QIN_MARKER_FILE="${QIN_OTG_MARKER_FILE:-/proc/qin_f22_marker}"
QIN_VERSION_FILE="${QIN_OTG_VERSION_FILE:-/proc/version}"
QIN_KERNEL_MARKER="7f3c9a2e-4b1d-4e6a-9c5f-2d8b6a1e0f93"

# Stock Android configfs gadget UDC and UDC class path. After adbd unbinds
# the gadget on USB disconnect, the kernel MUSB softconnect flag is cleared;
# see qin_restore_gadget_softconnect().
QIN_CONFIGFS_UDC="${QIN_OTG_UDC_FILE:-/config/usb_gadget/g1/UDC}"
QIN_UDC_CLASS="${QIN_OTG_UDC_CLASS:-$QIN_SYS/class/udc}"
QIN_USB_CONFIG_PROP="${QIN_OTG_USB_CONFIG_PROP:-sys.usb.config}"

# Tunables (seconds); overridable for offline tests only.
QIN_PROBE_WAIT="${QIN_OTG_PROBE_WAIT:-1}"
QIN_SETTLE_WAIT="${QIN_OTG_SETTLE_WAIT:-1}"
QIN_POLL="${QIN_OTG_POLL:-${QIN_OTG_POLL_DEVICE:-0.5}}"

qin_ensure_data_dir() {
	mkdir -p "$QIN_DATA" 2>/dev/null
	chmod 700 "$QIN_DATA" 2>/dev/null
	return 0
}

qin_log() {
	[ -n "$QIN_LOG_FILE" ] || return 0
	mkdir -p "$QIN_DATA" 2>/dev/null
	if [ -f "$QIN_LOG_FILE" ]; then
		_qin_sz=$(wc -c < "$QIN_LOG_FILE" 2>/dev/null | tr -d ' \r\n')
		case "$_qin_sz" in
		''|*[!0-9]*) _qin_sz=0 ;;
		esac
		if [ "$_qin_sz" -gt 262144 ]; then
			mv -f "$QIN_LOG_FILE" "$QIN_LOG_FILE.1" 2>/dev/null
		fi
	fi
	printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo '?')" "$*" >> "$QIN_LOG_FILE" 2>/dev/null
	return 0
}

qin_read_value() {
	[ -r "$1" ] || return 1
	_qin_rv=$(cat "$1" 2>/dev/null) || _qin_rv=""
	# Strip CR/LF only; sysfs values are single short tokens.
	_qin_rv=$(printf '%s' "$_qin_rv" | tr -d '\r\n')
	[ -n "$_qin_rv" ] || return 1
	printf '%s' "$_qin_rv"
	return 0
}

qin_write_value() {
	[ -e "$1" ] || return 1
	printf '%s\n' "$2" > "$1" 2>/dev/null
}

qin_module_loaded() {
	[ -e "$QIN_ACTION" ]
}

qin_file_mode() {
	stat -c %a "$1" 2>/dev/null | tr -d ' \r\n'
}

qin_marker_present() {
	if [ -r "$QIN_MARKER_FILE" ]; then
		_qin_m=$(head -n 1 "$QIN_MARKER_FILE" 2>/dev/null | tr -d '\r\n')
		[ "$_qin_m" = "$QIN_KERNEL_MARKER" ] && return 0
	fi
	if [ -r "$QIN_VERSION_FILE" ]; then
		grep -q -F "$QIN_KERNEL_MARKER" "$QIN_VERSION_FILE" 2>/dev/null && return 0
	fi
	return 1
}

qin_option_writable() {
	[ -e "$QIN_OPTION" ] || return 1
	# The custom kernel exposes option as 0644; stock kernels keep 0400.
	# Require the exact expected mode so unexpected permissions fail closed.
	[ "$(qin_file_mode "$QIN_OPTION")" = "644" ]
}

# Safe read-only backend detection. Never writes option/action/host mode.
# Prints: direct (custom marker + writable in-tree option), ko-shim (stock
# non-writable option 0400 needing analyzer/patched module), or ambiguous
# (unexpected/partial interface; caller must fail closed and not load/write).
qin_backend_detect() {
	_qin_has_opt=0
	[ -e "$QIN_OPTION" ] && _qin_has_opt=1
	_qin_marker=0
	qin_marker_present && _qin_marker=1
	if [ "$_qin_marker" -eq 1 ]; then
		if [ "$_qin_has_opt" -eq 1 ] && qin_option_writable && \
		   qin_read_value "$QIN_OPTION" >/dev/null 2>&1; then
			printf 'direct'
		else
			printf 'ambiguous'
		fi
		return 0
	fi
	if [ "$_qin_has_opt" -eq 1 ] && ! qin_option_writable && \
	   qin_read_value "$QIN_OPTION" >/dev/null 2>&1; then
		printf 'ko-shim'
	else
		printf 'ambiguous'
	fi
	return 0
}

qin_analysis_field() {
	# $1 = status key (e.g. "analysis" or "analysis message")
	[ -r "$QIN_ANALYSIS_STATUS" ] || return 1
	_qin_line=$(grep -m 1 -F "$1:" "$QIN_ANALYSIS_STATUS" 2>/dev/null | head -n 1)
	[ -n "$_qin_line" ] || return 1
	printf '%s' "$_qin_line" | sed 's/^[^:]*:[[:space:]]*//'
	return 0
}

qin_analysis_state() {
	_qin_a=$(qin_analysis_field analysis 2>/dev/null) || _qin_a="pending"
	case "$_qin_a" in
	ok|pending|running|incomplete|failed) printf '%s' "$_qin_a" ;;
	*) printf 'failed' ;;
	esac
}

# Load the already analyzed/validated patched module through the static
# analyzer's finit_module path. Never loads the unpatched template.
qin_load_patched_module() {
	if [ -e "$QIN_ACTION" ]; then
		return 0
	fi
	_qin_st=$(qin_analysis_state)
	if [ "$_qin_st" != "ok" ]; then
		qin_log "refusing module load: analysis state=$_qin_st ($(qin_analysis_field 'analysis message' 2>/dev/null || echo 'no message'))"
		return 1
	fi
	if [ ! -f "$QIN_KO" ]; then
		qin_log "patched kernel module missing: $QIN_KO (analysis ok but patch file absent)"
		return 1
	fi
	if [ ! -x "$QIN_ANALYZER" ]; then
		qin_log "analyzer binary missing/not executable: $QIN_ANALYZER"
		return 1
	fi
	"$QIN_ANALYZER" --load-only --data-dir "$QIN_DATA" \
		--out-ko "$QIN_KO" --status "$QIN_ANALYSIS_STATUS" \
		>> "$QIN_LOG_FILE" 2>&1 || true
	_qin_i=0
	while [ "$_qin_i" -lt 20 ]; do
		[ -e "$QIN_ACTION" ] && return 0
		sleep 0.1
		_qin_i=$((_qin_i + 1))
	done
	qin_log "patched module load did not create $QIN_ACTION"
	return 1
}

qin_ensure_module_loaded() {
	_qin_op=$(qin_backend_detect)
	case "$_qin_op" in
	direct)
		# Direct backend uses the in-tree interface; no .ko is loaded.
		return 0
		;;
	ko-shim)
		if [ -e "$QIN_ACTION" ]; then
			# Still require analysis ok before any host mode is permitted.
			[ "$(qin_analysis_state)" = "ok" ] && return 0
			qin_log "trigger loaded but analysis state=$(qin_analysis_state); refusing"
			return 1
		fi
		qin_load_patched_module
		return $?
		;;
	*)
		qin_log "refusing module load: ambiguous kernel backend interface"
		return 1
		;;
	esac
}

# Read one power_supply online node. Prints 0/1 and succeeds only for a
# readable 0/1 value; fails for missing, unreadable or invalid values.
qin_read_online_node() {
	[ -r "$1" ] || return 1
	_qin_ov=$(qin_read_value "$1" 2>/dev/null) || return 1
	case "$_qin_ov" in
	0|1) printf '%s' "$_qin_ov"; return 0 ;;
	*) return 1 ;;
	esac
}

# Print "1" if any external power node is 1, "0" if all three (usb, ac,
# charger) are readable and explicitly 0, otherwise "unknown". Host mode is
# only allowed on an explicit all-zero "0". On Qin F22 the stock charger
# driver may raise charger/online while usb/online stays 0, so all three must
# be checked.
qin_power_online() {
	_qin_usb=$(qin_read_online_node "$QIN_USB_ONLINE") || { printf 'unknown'; return 0; }
	_qin_ac=$(qin_read_online_node "$QIN_AC_ONLINE") || { printf 'unknown'; return 0; }
	_qin_chg=$(qin_read_online_node "$QIN_CHARGER_ONLINE") || { printf 'unknown'; return 0; }
	if [ "$_qin_usb" = "1" ] || [ "$_qin_ac" = "1" ] || [ "$_qin_chg" = "1" ]; then
		printf '1'
	else
		printf '0'
	fi
	return 0
}

# Restore the MUSB softconnect state after Android's adbd unbinds the USB
# gadget on disconnect. Without this, musb->softconnect stays 0 and the stock
# MUSB IRQ handler drops the first host CONNECT interrupt when an OTG device
# is plugged in, so host mode (VBUS on) never enumerates it. Rebinding the
# gadget through init's configfs property path sets softconnect=1 again,
# matching the clean boot state. Must only be called after external-power
# checks have passed and before host mode is written.
qin_restore_gadget_softconnect() {
	# No configfs gadget path (non-Android/custom setup): nothing to do.
	[ -e "$QIN_CONFIGFS_UDC" ] || return 0
	_qin_u=$(qin_read_value "$QIN_CONFIGFS_UDC" 2>/dev/null) || _qin_u=""
	# Non-empty UDC means the gadget is already bound (softconnect=1).
	[ -z "$_qin_u" ] || return 0

	_qin_ctrl=""
	for _qin_upath in "$QIN_UDC_CLASS"/*; do
		[ -d "$_qin_upath" ] || continue
		_qin_ctrl=${_qin_upath##*/}
		break
	done
	if [ -z "$_qin_ctrl" ]; then
		qin_log "gadget softconnect restore failed: no UDC in $QIN_UDC_CLASS"
		return 1
	fi
	if ! command -v setprop >/dev/null 2>&1; then
		qin_log "gadget softconnect restore failed: setprop unavailable"
		return 1
	fi

	_qin_cur=""
	if command -v getprop >/dev/null 2>&1; then
		_qin_cur=$(getprop "$QIN_USB_CONFIG_PROP" 2>/dev/null | tr -d '\r\n') || _qin_cur=""
	fi
	qin_log "gadget unbound ($QIN_CONFIGFS_UDC empty, controller=$_qin_ctrl); rebinding before host mode"

	# Prefer a direct change to adb (does not stop adbd). Fall back to a
	# non-none toggle when sys.usb.config is already adb so init reruns its
	# configfs action and writes the UDC again.
	if [ "$_qin_cur" != "adb" ]; then
		setprop "$QIN_USB_CONFIG_PROP" adb 2>/dev/null || true
		_qin_i=0
		while [ "$_qin_i" -lt 30 ]; do
			_qin_u=$(qin_read_value "$QIN_CONFIGFS_UDC" 2>/dev/null) || _qin_u=""
			if [ -n "$_qin_u" ]; then
				qin_log "gadget rebound (UDC=$_qin_u)"
				return 0
			fi
			sleep 0.1
			_qin_i=$((_qin_i + 1))
		done
	fi

	setprop "$QIN_USB_CONFIG_PROP" "mtp,adb" 2>/dev/null || true
	sleep 0.2
	setprop "$QIN_USB_CONFIG_PROP" adb 2>/dev/null || true
	_qin_i=0
	while [ "$_qin_i" -lt 30 ]; do
		_qin_u=$(qin_read_value "$QIN_CONFIGFS_UDC" 2>/dev/null) || _qin_u=""
		if [ -n "$_qin_u" ]; then
			qin_log "gadget rebound (UDC=$_qin_u)"
			return 0
		fi
		sleep 0.1
		_qin_i=$((_qin_i + 1))
	done
	qin_log "gadget rebind failed (UDC still empty); refusing host mode"
	return 1
}

# Child USB devices under /sys/bus/usb/devices, excluding root hubs
# (usb*) and all interface entries (names containing ':').
qin_usb_child_devices() {
	_qin_dir="$QIN_SYS/bus/usb/devices"
	[ -d "$_qin_dir" ] || return 0
	for _qin_p in "$_qin_dir"/*; do
		[ -e "$_qin_p" ] || continue
		_qin_n=${_qin_p##*/}
		case "$_qin_n" in
		usb*) continue ;;
		*:*) continue ;;
		esac
		printf '%s\n' "$_qin_n"
	done
	return 0
}

qin_power_control_get() {
	[ -r "$1" ] || { printf 'missing'; return 0; }
	_qin_pc=$(qin_read_value "$1" 2>/dev/null) || _qin_pc="missing"
	printf '%s' "$_qin_pc"
}

# Write "on" or "auto" to all root-hub/HCD power/control nodes that exist.
# A node already holding the requested value is left untouched (avoids
# pointless sysfs churn). Returns nonzero only if a write failed.
qin_power_control_set() {
	_qin_want="$1"
	_qin_rc=0
	for _qin_pc_path in "$QIN_PC_USB1" "$QIN_PC_HDRC" "$QIN_PC_MTUSB"; do
		[ -e "$_qin_pc_path" ] || continue
		_qin_cur=$(qin_read_value "$_qin_pc_path" 2>/dev/null) || _qin_cur=""
		if [ "$_qin_cur" != "$_qin_want" ]; then
			qin_write_value "$_qin_pc_path" "$_qin_want" || _qin_rc=1
		fi
	done
	return "$_qin_rc"
}

# --- backend-specific safe device / host mode operations --------------------

qin_ko_ensure_device_mode() {
	_qin_rc=0
	if qin_module_loaded; then
		_qin_cur=$(qin_read_value "$QIN_ACTION" 2>/dev/null) || _qin_cur=""
		if [ "$_qin_cur" != "2" ]; then
			_qin_vbus=$(qin_read_value "$QIN_VBUS" 2>/dev/null) || _qin_vbus=""
			if [ "$_qin_cur" = "0" ] && [ "$_qin_vbus" = "N" ]; then
				:
			else
				qin_write_value "$QIN_ACTION" 2 || _qin_rc=1
			fi
		fi
	fi
	qin_power_control_set auto || _qin_rc=1
	return "$_qin_rc"
}

qin_direct_ensure_device_mode() {
	_qin_rc=0
	_qin_o=$(qin_read_value "$QIN_OPTION" 2>/dev/null) || _qin_o=""
	_qin_v=$(qin_read_value "$QIN_VBUS" 2>/dev/null) || _qin_v=""
	case "$_qin_o" in
	0|2)
		if [ "$_qin_v" = "N" ]; then
			:
		else
			qin_write_value "$QIN_OPTION" 2 || _qin_rc=1
		fi
		;;
	*)
		qin_write_value "$QIN_OPTION" 2 || _qin_rc=1
		;;
	esac
	qin_power_control_set auto || _qin_rc=1
	return "$_qin_rc"
}

qin_ko_force_host_mode() {
	qin_module_loaded || return 1
	_qin_online=$(qin_power_online)
	if [ "$_qin_online" != "0" ]; then
		qin_log "host-mode refused at final gate (external power state=$_qin_online)"
		return 1
	fi
	qin_write_value "$QIN_ACTION" 1 || return 1
	qin_power_control_set on || true
	return 0
}

qin_direct_force_host_mode() {
	_qin_online=$(qin_power_online)
	if [ "$_qin_online" != "0" ]; then
		qin_log "direct host-mode refused at final gate (external power state=$_qin_online)"
		return 1
	fi
	qin_write_value "$QIN_OPTION" 1 || return 1
	qin_power_control_set on || true
	return 0
}

qin_ko_ensure_host_mode() {
	qin_module_loaded || return 1
	_qin_pw=$(qin_power_online)
	if [ "$_qin_pw" != "0" ]; then
		qin_log "host-mode re-assert refused at final gate (external power state=$_qin_pw)"
		return 1
	fi
	_qin_cur=$(qin_read_value "$QIN_ACTION" 2>/dev/null) || _qin_cur=""
	if [ "$_qin_cur" != "1" ]; then
		qin_write_value "$QIN_ACTION" 1 || return 1
	fi
	qin_power_control_set on || true
	return 0
}

qin_direct_ensure_host_mode() {
	_qin_pw=$(qin_power_online)
	if [ "$_qin_pw" != "0" ]; then
		qin_log "direct host-mode re-assert refused at final gate (external power state=$_qin_pw)"
		return 1
	fi
	_qin_cur=$(qin_read_value "$QIN_OPTION" 2>/dev/null) || _qin_cur=""
	if [ "$_qin_cur" != "1" ]; then
		qin_write_value "$QIN_OPTION" 1 || return 1
	fi
	qin_power_control_set on || true
	return 0
}

# Idempotent device-mode enforcement. Ko-shim skips redundant action=2 for a
# fresh device-mode trigger (action=0 + vbus_on=N) to avoid the stock MTK
# clock-refcount underflow. Direct mode skips option=2 when option is already
# 0/2 and vbus_on=N (the custom kernel also makes same-mode writes no-ops).
qin_ensure_device_mode() {
	_qin_op=$(qin_backend_detect)
	case "$_qin_op" in
	direct) qin_direct_ensure_device_mode ;;
	ko-shim) qin_ko_ensure_device_mode ;;
	*)
		# Ambiguous interface: never write option/action; restore safe PM only.
		qin_log "ambiguous kernel backend; leaving option/action untouched, power=auto"
		qin_power_control_set auto || true
		return 0
		;;
	esac
}

# Manual host-mode entry. Re-checks external power immediately before writing
# host mode (last-line TOCTOU gate).
qin_force_host_mode() {
	_qin_op=$(qin_backend_detect)
	case "$_qin_op" in
	direct) qin_direct_force_host_mode ;;
	ko-shim) qin_ko_force_host_mode ;;
	*)
		qin_log "host-mode refused: ambiguous kernel backend interface"
		return 1
		;;
	esac
}

# Idempotent host-mode enforcement for the steady host state.
qin_ensure_host_mode() {
	_qin_op=$(qin_backend_detect)
	case "$_qin_op" in
	direct) qin_direct_ensure_host_mode ;;
	ko-shim) qin_ko_ensure_host_mode ;;
	*)
		qin_log "host-mode re-assert refused: ambiguous kernel backend interface"
		return 1
		;;
	esac
}

qin_role_summary() {
	_qin_found=0
	for _qin_rbase in "$QIN_SYS/class/dual_role_usb"/* "$QIN_SYS/class/typec"/port* "$QIN_SYS/class/usb_role"/*; do
		[ -d "$_qin_rbase" ] || continue
		_qin_rname=${_qin_rbase##*/}
		_qin_parts=""
		for _qin_rf in mode power_role data_role role port_type; do
			[ -r "$_qin_rbase/$_qin_rf" ] || continue
			_qin_rv=$(qin_read_value "$_qin_rbase/$_qin_rf" 2>/dev/null) || continue
			_qin_parts="$_qin_parts $_qin_rf=$_qin_rv"
		done
		if [ -n "$_qin_parts" ]; then
			printf '%s:%s\n' "$_qin_rname" "$_qin_parts"
			_qin_found=1
		fi
	done
	[ "$_qin_found" -eq 1 ] || printf 'n/a\n'
	return 0
}

# Current manual state: exactly "on" or "off"; missing/invalid is "off".
qin_read_state() {
	_qin_s=""
	if [ -r "$QIN_STATE_FILE" ]; then
		_qin_s=$(qin_read_value "$QIN_STATE_FILE" 2>/dev/null) || _qin_s=""
	fi
	case "$_qin_s" in
	on) printf 'on' ;;
	*) printf 'off' ;;
	esac
	return 0
}

qin_save_state() {
	case "$1" in
	on|off) ;;
	*) return 1 ;;
	esac
	qin_ensure_data_dir
	printf '%s\n' "$1" > "$QIN_STATE_FILE" 2>/dev/null || return 1
	chmod 600 "$QIN_STATE_FILE" 2>/dev/null
	return 0
}

qin_pid_alive() {
	[ -n "$1" ] || return 1
	kill -0 "$1" 2>/dev/null || return 1
	[ -d "/proc/$1" ] || return 1
	return 0
}

qin_pid_is_guard() {
	[ -r "/proc/$1/cmdline" ] || return 1
	_qin_cmd=$(tr '\0' ' ' < "/proc/$1/cmdline" 2>/dev/null) || _qin_cmd=""
	case "$_qin_cmd" in
	*qin-otg-guard*) return 0 ;;
	*) return 1 ;;
	esac
}

# Print PID of the running guard daemon (verified via /proc cmdline), or fail.
qin_guard_pid() {
	[ -r "$QIN_PID_FILE" ] || return 1
	_qin_pid=$(qin_read_value "$QIN_PID_FILE" 2>/dev/null) || return 1
	case "$_qin_pid" in
	''|*[!0-9]*) return 1 ;;
	esac
	qin_pid_alive "$_qin_pid" || return 1
	qin_pid_is_guard "$_qin_pid" || return 1
	printf '%s' "$_qin_pid"
	return 0
}

qin_stop_guard() {
	_qin_pid=$(qin_guard_pid 2>/dev/null) || _qin_pid=""
	if [ -n "$_qin_pid" ]; then
		kill -TERM "$_qin_pid" 2>/dev/null
		_qin_i=0
		while [ "$_qin_i" -lt 25 ]; do
			qin_pid_alive "$_qin_pid" || break
			sleep 0.2
			_qin_i=$((_qin_i + 1))
		done
		if qin_pid_alive "$_qin_pid"; then
			kill -KILL "$_qin_pid" 2>/dev/null
			sleep 0.2
		fi
	fi
	rm -f "$QIN_PID_FILE" 2>/dev/null
	rmdir "$QIN_LOCK_DIR" 2>/dev/null || rm -rf "$QIN_LOCK_DIR" 2>/dev/null
	return 0
}

# Start the singleton guard daemon in the background. Prints its PID on success.
qin_start_guard() {
	_qin_pid=$(qin_guard_pid 2>/dev/null) || _qin_pid=""
	if [ -n "$_qin_pid" ]; then
		printf '%s' "$_qin_pid"
		return 0
	fi
	qin_ensure_data_dir
	rm -f "$QIN_PID_FILE" 2>/dev/null
	rmdir "$QIN_LOCK_DIR" 2>/dev/null || rm -rf "$QIN_LOCK_DIR" 2>/dev/null
	_qin_guard="$QIN_MODDIR/bin/qin-otg-guard.sh"
	if [ ! -f "$_qin_guard" ]; then
		qin_log "guard script missing: $_qin_guard"
		return 1
	fi
	if command -v nohup >/dev/null 2>&1; then
		nohup sh "$_qin_guard" </dev/null >/dev/null 2>&1 &
	else
		sh "$_qin_guard" </dev/null >/dev/null 2>&1 &
	fi
	_qin_i=0
	while [ "$_qin_i" -lt 25 ]; do
		_qin_pid=$(qin_guard_pid 2>/dev/null) || _qin_pid=""
		if [ -n "$_qin_pid" ]; then
			printf '%s' "$_qin_pid"
			return 0
		fi
		sleep 0.2
		_qin_i=$((_qin_i + 1))
	done
	qin_log "guard failed to start"
	return 1
}
