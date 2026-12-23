#!/bin/sh
# SPDX-License-Identifier: MIT
# test-qin-otg-module.sh - offline test harness for the Magisk module payload.
# Uses a fake sysfs tree and environment overrides; no device required.
set -u

REPO=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
T=$(mktemp -d "${TMPDIR:-/tmp}/qin_otg_test.XXXXXX") || exit 1
cleanup() {
	rm -rf "$T"
}
trap cleanup EXIT HUP INT TERM
mkdir -p "$T"
SYS="$T/sys"
DATA="$T/data"
MOD="$REPO/payload"
FAKEBIN="$T/fakebin"
export QIN_OTG_SYSFS="$SYS" QIN_OTG_DATA="$DATA" QIN_OTG_MODDIR="$MOD"
export QIN_OTG_TEST_ALLOW_NONROOT=1
export QIN_OTG_PROBE_WAIT=0.05 QIN_OTG_SETTLE_WAIT=0.05
export QIN_OTG_POLL=0.1 QIN_OTG_TILE_RETRIES=2 QIN_OTG_TILE_DELAY=0

mkdir -p "$SYS/module/qin_otg_trigger/parameters" "$SYS/module/usb20_host/parameters"
mkdir -p "$SYS/class/power_supply/usb" "$SYS/class/power_supply/ac" "$SYS/class/power_supply/charger"
mkdir -p "$SYS/bus/usb/devices/usb1/power" "$SYS/bus/usb/devices/1-0:1.0"
mkdir -p "$SYS/devices/platform/mt_usb/musb-hdrc/power" "$SYS/devices/platform/mt_usb/power"
mkdir -p "$SYS/class/dual_role_usb/dual-role-usb20" "$SYS/class/typec/port0" "$SYS/class/usb_role/usb20-role"
mkdir -p "$SYS/class/udc/musb-hdrc" "$T/configfs/g1"
printf 'musb-hdrc\n' > "$T/configfs/g1/UDC"
printf 'atm_gs0gs3\n' > "$T/usb_config_prop"

printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
printf '0\n' > "$SYS/module/usb20_host/parameters/option"
chmod 400 "$SYS/module/usb20_host/parameters/option"
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
printf '0\n' > "$SYS/class/power_supply/usb/online"
printf '0\n' > "$SYS/class/power_supply/ac/online"
printf '0\n' > "$SYS/class/power_supply/charger/online"
for pc in \
	"$SYS/bus/usb/devices/usb1/power/control" \
	"$SYS/devices/platform/mt_usb/musb-hdrc/power/control" \
	"$SYS/devices/platform/mt_usb/power/control"; do
	printf 'auto\n' > "$pc"
done
printf 'ufp\n' > "$SYS/class/dual_role_usb/dual-role-usb20/mode"
printf 'sink\n' > "$SYS/class/dual_role_usb/dual-role-usb20/power_role"
printf 'device\n' > "$SYS/class/dual_role_usb/dual-role-usb20/data_role"
printf 'device\n' > "$SYS/class/typec/port0/data_role"
printf 'sink\n' > "$SYS/class/typec/port0/power_role"
printf 'device\n' > "$SYS/class/usb_role/usb20-role/role"

mkdir -p "$FAKEBIN"
cat > "$FAKEBIN/cmd" <<EOS
#!/bin/sh
echo "\$*" >> "$T/cmd.log"
case "\$1 \$2" in
  "statusbar check-support") exit 0 ;;
  "statusbar add-tile") exit "\${FAKE_ADD_RC:-0}" ;;
esac
exit 0
EOS
cat > "$FAKEBIN/rmmod" <<EOS
#!/bin/sh
echo "\$*" >> "$T/rmmod.log"
exit 0
EOS
cat > "$FAKEBIN/insmod" <<EOS
#!/bin/sh
echo "\$*" >> "$T/insmod.log"
case "\$1" in
  *qin_otg_trigger.ko)
    mkdir -p "$SYS/module/qin_otg_trigger/parameters"
    printf '0\\n' > "$SYS/module/qin_otg_trigger/parameters/action"
    ;;
esac
exit 0
EOS
cat > "$FAKEBIN/analyzer" <<'EOS'
#!/bin/sh
echo "$*" >> "$QIN_OTG_TEST_LOG/analyzer.log"
SYS="$QIN_OTG_FAKE_SYS"
DATA="$QIN_OTG_FAKE_DATA"
status=""
out=""
prev=""
for a in "$@"; do
  case "$prev" in --status) status="$a" ;; --out-ko) out="$a" ;; esac
  prev="$a"
done
case " $* " in
  *" --load-only "*)
    mkdir -p "$SYS/module/qin_otg_trigger/parameters"
    printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
    exit 0
    ;;
esac
mkdir -p "$DATA"
if [ -n "$out" ] && [ ! -f "$out" ]; then
  printf 'fake-patched\n' > "$out"
fi
if [ -n "$status" ]; then
  cat > "$status" <<EOF2
analysis: ok
analysis message: analysis complete (fake)
missing: none
analyzer version: 1.0.0
kernel release: 4.14.186
vermagic: 4.14.186 SMP preempt mod_unload modversions ARMv7 p2v8
module_layout crc: 0x0d2c15cc
this_module size: 0x200
address musb_typec_host_connect: 0xc0818fdc
address musb_typec_host_disconnect: 0xc08190b0
address _set_vbus: 0xc0818de8
address typec_control: 0xc16d732c
load status: loaded
EOF2
fi
mkdir -p "$SYS/module/qin_otg_trigger/parameters"
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
exit 0
EOS
cat > "$FAKEBIN/getprop" <<EOS
#!/bin/sh
case "\$1" in
  sys.usb.controller|vendor.usb.controller) echo musb-hdrc ;;
  sys.usb.config) cat "$T/usb_config_prop" 2>/dev/null ;;
esac
exit 0
EOS
cat > "$FAKEBIN/setprop" <<EOS
#!/bin/sh
echo "\$*" >> "$T/setprop.log"
[ "\$1" = "sys.usb.config" ] || exit 0
old=\$(cat "$T/usb_config_prop" 2>/dev/null)
new=\$2
[ "\$old" != "\$new" ] || exit 0
printf '%s\\n' "\$new" > "$T/usb_config_prop"
if [ "\${FAKE_SETPROP_FAIL_BIND:-0}" != "1" ]; then
  case "\$new" in
    adb|mtp,adb) printf 'musb-hdrc\\n' > "$T/configfs/g1/UDC" ;;
    none) : > "$T/configfs/g1/UDC" ;;
  esac
fi
exit 0
EOS
chmod +x "$FAKEBIN/cmd" "$FAKEBIN/rmmod" "$FAKEBIN/insmod" "$FAKEBIN/analyzer" "$FAKEBIN/getprop" "$FAKEBIN/setprop"
PATH="$FAKEBIN:$PATH"
export PATH
export QIN_OTG_UDC_FILE="$T/configfs/g1/UDC"
export QIN_OTG_UDC_CLASS="$SYS/class/udc"
export QIN_OTG_USB_CONFIG_PROP="sys.usb.config"
export QIN_OTG_ANALYZER="$FAKEBIN/analyzer"
export QIN_OTG_FAKE_SYS="$SYS" QIN_OTG_FAKE_DATA="$DATA" QIN_OTG_TEST_LOG="$T"
export QIN_OTG_MARKER_FILE="$T/no_marker"
export QIN_OTG_VERSION_FILE="$T/no_version"
# Stock ko-shim analysis fixture (analyzer ok + patched copy present).
mkdir -p "$DATA"
printf 'fake-patched\n' > "$DATA/qin_otg_trigger.ko"
cat > "$DATA/analysis.status" <<'EOF'
analysis: ok
analysis message: analysis complete
missing: none
analyzer version: 1.0.0
analysis timestamp: 1700000000
kernel release: 4.14.186
kernel version: Linux version 4.14.186 test
image sha256: 1111111111111111111111111111111111111111111111111111111111111111
template sha256: 2222222222222222222222222222222222222222222222222222222222222222
vermagic: 4.14.186 SMP preempt mod_unload modversions ARMv7 p2v8
module_layout crc: 0x0d2c15cc
this_module size: 0x200
patched sha256: 3333333333333333333333333333333333333333333333333333333333333333
address musb_typec_host_connect: 0xc0818fdc
address musb_typec_host_disconnect: 0xc08190b0
address _set_vbus: 0xc0818de8
address typec_control: 0xc16d732c
load status: loaded
EOF

cli() { sh "$MOD/bin/qin-otg-cli.sh" "$@"; }
action() { tr -d '\r\n' < "$SYS/module/qin_otg_trigger/parameters/action" 2>/dev/null; }
state_file() { tr -d '\r\n' < "$DATA/state" 2>/dev/null; }
pcs() {
	printf '%s/%s/%s' \
		"$(tr -d '\r\n' < "$SYS/bus/usb/devices/usb1/power/control")" \
		"$(tr -d '\r\n' < "$SYS/devices/platform/mt_usb/musb-hdrc/power/control")" \
		"$(tr -d '\r\n' < "$SYS/devices/platform/mt_usb/power/control")"
}
set_online() { # usb ac charger
	printf '%s\n' "$1" > "$SYS/class/power_supply/usb/online"
	printf '%s\n' "$2" > "$SYS/class/power_supply/ac/online"
	printf '%s\n' "$3" > "$SYS/class/power_supply/charger/online"
}
write_option() { # value [mode]
	chmod 644 "$SYS/module/usb20_host/parameters/option" 2>/dev/null
	printf '%s\n' "$1" > "$SYS/module/usb20_host/parameters/option"
	chmod "${2:-400}" "$SYS/module/usb20_host/parameters/option"
}
guard_pid() {
	if [ -r "$DATA/guard.pid" ]; then
		p=$(tr -d ' \r\n' < "$DATA/guard.pid")
		case "$p" in ''|*[!0-9]*) return 1 ;; esac
		[ -d "/proc/$p" ] || return 1
		printf '%s' "$p"
		return 0
	fi
	return 1
}
wait_until() { # timeout_tenths command...
	n=$1; shift
	i=0
	while [ "$i" -lt "$n" ]; do
		"$@" && return 0
		sleep 0.05
		i=$((i + 1))
	done
	return 1
}
is_action() { [ "$(action)" = "$1" ]; }
is_state() { [ "$(state_file)" = "$1" ]; }
is_pcs() { [ "$(pcs)" = "$1" ]; }
no_guard() { ! guard_pid >/dev/null 2>&1; }

fail=0
check() { # desc expected actual
	if [ "$2" = "$3" ]; then
		echo "PASS: $1"
	else
		echo "FAIL: $1 (expected '$2', got '$3')"
		fail=1
	fi
}
check_true() { # desc command...
	desc=$1; shift
	if "$@"; then echo "PASS: $desc"; else echo "FAIL: $desc"; fail=1; fi
}

echo "=== state file semantics ==="
out=$(cli state); check "state missing -> off" "off" "$out"
cli off >/dev/null 2>&1
printf 'garbage\n' > "$DATA/state"
out=$(cli state); check "state invalid -> off" "off" "$out"
printf 'on\n' > "$DATA/state"
out=$(cli state); check "state on -> on" "on" "$out"
out=$(env -u QIN_OTG_TEST_ALLOW_NONROOT sh "$MOD/bin/qin-otg-cli.sh" state)
check "state works without root override" "on" "$out"
check "state file mode 600" "600" "$(stat -c '%a' "$DATA/state")"

echo "=== post-fs-data initialization ==="
PF="$T/pfdata"
QIN_OTG_DATA="$PF" sh "$MOD/post-fs-data.sh"
check "post-fs-data creates state off" "off" "$(tr -d '\r\n' < "$PF/state")"
check "post-fs-data dir mode 700" "700" "$(stat -c '%a' "$PF")"
check "post-fs-data state mode 600" "600" "$(stat -c '%a' "$PF/state")"
printf 'on\n' > "$PF/state"
QIN_OTG_DATA="$PF" sh "$MOD/post-fs-data.sh"
check "post-fs-data preserves existing on state" "on" "$(tr -d '\r\n' < "$PF/state")"

echo "=== initial status / auto rejection ==="
cli off >/dev/null 2>&1
cli status > "$T/status0.txt"
grep -q '^state: off$' "$T/status0.txt" || { echo FAIL status state; fail=1; }
grep -q '^guard: stopped$' "$T/status0.txt" || { echo FAIL status guard; fail=1; }
grep -q '^kernel module: loaded (action=0)$' "$T/status0.txt" || { echo FAIL status module; fail=1; }
grep -q '^external power: 0 (power_supply/usb online=0, ac online=0, charger online=0)$' "$T/status0.txt" || { echo FAIL status power; fail=1; }
grep -q '^power/control: usb1=auto musb-hdrc=auto mt_usb=auto$' "$T/status0.txt" || { echo FAIL status pc; fail=1; }
grep -q 'dual-role-usb20:' "$T/status0.txt" || { echo FAIL status role; fail=1; }
grep -q '^usb devices: none$' "$T/status0.txt" || { echo FAIL status usb none; fail=1; }

out=$(cli auto 2>&1); rc=$?
check "auto rejected rc nonzero" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
echo "$out" | grep -q "auto.*not supported" || { echo "FAIL: auto rejection message"; echo "$out"; fail=1; }

echo "=== ensure_device_mode: skip fresh action=0/vbus=N; write 2 when vbus=Y ==="
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
write_option 0 400
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
cli off >/dev/null 2>&1
check "off from fresh action=0/vbus=N does not write action=2" "0" "$(action)"
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
printf 'Y\n' > "$SYS/module/usb20_host/parameters/vbus_on"
cli off >/dev/null 2>&1
check "off writes action=2 when action=0 but vbus=Y" "2" "$(action)"
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"

echo "=== on refused when any external power node is 1 ==="
for node in usb ac charger; do
	cli off >/dev/null 2>&1
	case "$node" in
	usb) set_online 1 0 0 ;;
	ac) set_online 0 1 0 ;;
	charger) set_online 0 0 1 ;;
	esac
	out=$(cli on 2>&1); rc=$?
	check "on refused ($node=1) rc nonzero" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
	check "on refused ($node=1) state off" "off" "$(state_file)"
	check "on refused ($node=1) action unchanged 0" "0" "$(action)"
	check "on refused ($node=1) power auto" "auto/auto/auto" "$(pcs)"
	check_true "on refused ($node=1) no guard" no_guard
done
set_online 0 0 0

echo "=== on refused when power state unreadable/unknown ==="
cli off >/dev/null 2>&1
rm -f "$SYS/class/power_supply/charger/online"
out=$(cli on 2>&1); rc=$?
check "on refused (unknown) rc nonzero" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check "on refused (unknown) state off" "off" "$(state_file)"
check "on refused (unknown) action unchanged 0" "0" "$(action)"
check "on refused (unknown) power auto" "auto/auto/auto" "$(pcs)"
printf '0\n' > "$SYS/class/power_supply/charger/online"

echo "=== final host-mode gate refuses external power (TOCTOU) ==="
cli off >/dev/null 2>&1
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
set_online 1 0 0
( . "$MOD/bin/qin-otg-common.sh"; qin_force_host_mode ) >/dev/null 2>&1; rc=$?
check "force_host_mode refuses usb online at final gate" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check "force_host_mode leaves action 0 on refusal" "0" "$(action)"
set_online 0 0 1
( . "$MOD/bin/qin-otg-common.sh"; qin_ensure_host_mode ) >/dev/null 2>&1; rc=$?
check "ensure_host_mode refuses charger online at final gate" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check "ensure_host_mode leaves action 0 on refusal" "0" "$(action)"
set_online 0 0 0
( . "$MOD/bin/qin-otg-common.sh"; qin_force_host_mode ) >/dev/null 2>&1; rc=$?
check "force_host_mode allows explicit all-zero power" "0" "$rc"
check "force_host_mode writes action 1 when allowed" "1" "$(action)"
printf '2\n' > "$SYS/module/qin_otg_trigger/parameters/action"
set_online 0 0 0
cli off >/dev/null 2>&1

echo "=== gadget softconnect restore on host enable ==="
# Bound UDC (clean boot): no setprop calls.
printf 'musb-hdrc\n' > "$QIN_OTG_UDC_FILE"
printf 'atm_gs0gs3\n' > "$T/usb_config_prop"
rm -f "$T/setprop.log"
out=$(cli on 2>&1); rc=$?
check "udc bound on rc" "0" "$rc"
check_true "udc bound on does not call setprop" test ! -f "$T/setprop.log"
cli off >/dev/null 2>&1
# Missing UDC path (non-configfs/custom): helper is a no-op.
rm -f "$QIN_OTG_UDC_FILE" "$T/setprop.log"
out=$(cli on 2>&1); rc=$?
check "udc missing on rc" "0" "$rc"
check_true "udc missing on does not call setprop" test ! -f "$T/setprop.log"
cli off >/dev/null 2>&1
# Empty UDC after adbd unbind: rebind via sys.usb.config=adb.
: > "$QIN_OTG_UDC_FILE"
printf 'atm_gs0gs3\n' > "$T/usb_config_prop"
rm -f "$T/setprop.log"
out=$(cli on 2>&1); rc=$?
check "gadget rebind on rc" "0" "$rc"
check "gadget rebind state on" "on" "$(state_file)"
check "gadget rebind action 1" "1" "$(action)"
check "gadget rebind restores UDC" "musb-hdrc" "$(tr -d '\r\n' < "$QIN_OTG_UDC_FILE")"
check_true "gadget rebind setprop sys.usb.config adb" grep -q '^sys.usb.config adb$' "$T/setprop.log"
check_true "gadget rebind logged" grep -q 'gadget rebound' "$DATA/log"
cli off >/dev/null 2>&1
# Already adb but UDC empty: fallback non-none toggle retriggers init.
: > "$QIN_OTG_UDC_FILE"
printf 'adb\n' > "$T/usb_config_prop"
rm -f "$T/setprop.log"
out=$(cli on 2>&1); rc=$?
check "gadget rebind already-adb on rc" "0" "$rc"
check "gadget rebind already-adb restores UDC" "musb-hdrc" "$(tr -d '\r\n' < "$QIN_OTG_UDC_FILE")"
check_true "gadget fallback uses mtp,adb" grep -q '^sys.usb.config mtp,adb$' "$T/setprop.log"
check_true "gadget fallback ends at adb" grep -q '^sys.usb.config adb$' "$T/setprop.log"
cli off >/dev/null 2>&1
# Restore failure fails closed before touching host mode.
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
: > "$QIN_OTG_UDC_FILE"
printf 'atm_gs0gs3\n' > "$T/usb_config_prop"
rm -f "$T/setprop.log"
out=$(FAKE_SETPROP_FAIL_BIND=1 cli on 2>&1); rc=$?
check "gadget restore failure on rc" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check "gadget restore failure state off" "off" "$(state_file)"
check "gadget restore failure action untouched 0" "0" "$(action)"
check "gadget restore failure power auto" "auto/auto/auto" "$(pcs)"
check_true "gadget restore failure no guard" no_guard
check_true "gadget restore failure logged" grep -q 'softconnect restore failed' "$DATA/log"
# External power refusal must happen before any gadget rebind.
: > "$QIN_OTG_UDC_FILE"
printf 'atm_gs0gs3\n' > "$T/usb_config_prop"
rm -f "$T/setprop.log"
set_online 1 0 0
out=$(cli on 2>&1); rc=$?
check "gadget external power refusal rc" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check_true "gadget external power refusal does not rebind" test ! -f "$T/setprop.log"
set_online 0 0 0
# Restore clean bound fixture for following tests.
printf 'musb-hdrc\n' > "$QIN_OTG_UDC_FILE"
printf 'atm_gs0gs3\n' > "$T/usb_config_prop"
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"

echo "=== on works offline / status / guard waits with no device ever ==="
cli off >/dev/null 2>&1
out=$(cli on); rc=$?
check "on rc" "0" "$rc"
check "on state on" "on" "$(state_file)"
check "on action 1" "1" "$(action)"
check "on power on" "on/on/on" "$(pcs)"
pid=$(guard_pid || true)
check_true "on guard running" test -n "$pid"
check_true "on guard process alive" kill -0 "$pid"
cli status > "$T/status1.txt"
grep -q '^state: on$' "$T/status1.txt" || { echo FAIL status on state; fail=1; }
grep -q "^guard: running (pid $pid)$" "$T/status1.txt" || { echo FAIL status guard pid; fail=1; }
grep -q '^kernel module: loaded (action=1)$' "$T/status1.txt" || { echo FAIL status action1; fail=1; }
grep -q '^power/control: usb1=on musb-hdrc=on mt_usb=on$' "$T/status1.txt" || { echo FAIL status pcs on; fail=1; }
check "guard stays on with no device ever" "1" "$(sleep 0.5; action)"
check "state stays on with no device ever" "on" "$(sleep 0.1; state_file)"
check_true "guard remains alive with no device ever" kill -0 "$pid"

echo "=== guard singleton ==="
sh "$MOD/bin/qin-otg-guard.sh" >/dev/null 2>&1; rc=$?
check "second guard exits 0" "0" "$rc"
check "first guard pid unchanged" "$pid" "$(guard_pid)"
sleep 0.2
check_true "first guard still alive" kill -0 "$pid"

echo "=== guard holds while device present, disables on removal ==="
mkdir -p "$SYS/bus/usb/devices/1-1"
printf '046d\n' > "$SYS/bus/usb/devices/1-1/idVendor"
printf 'c08b\n' > "$SYS/bus/usb/devices/1-1/idProduct"
printf 'G502 HERO\n' > "$SYS/bus/usb/devices/1-1/product"
check_true "guard logs device connected" wait_until 40 grep -q 'USB device connected' "$DATA/log"
sleep 0.3
check "guard keeps host with device" "1" "$(action)"
check "guard keeps power on with device" "on/on/on" "$(pcs)"
check "guard keeps state on with device" "on" "$(state_file)"
check_true "guard alive with device" kill -0 "$pid"
cli status > "$T/status2.txt"
grep -q '1-1 046d:c08b G502 HERO' "$T/status2.txt" || { echo FAIL status device list; fail=1; }
rm -rf "$SYS/bus/usb/devices/1-1"
check_true "guard disables on removal (guard exits)" wait_until 60 no_guard
check "removal action 2" "2" "$(action)"
check "removal state off" "off" "$(state_file)"
check "removal power auto" "auto/auto/auto" "$(pcs)"
check_true "removal log message" grep -q 'USB device disconnected; disabling OTG' "$DATA/log"

echo "=== guard disables on external power (usb/ac/charger) ==="
for node in usb ac charger; do
	set_online 0 0 0
	cli on >/dev/null 2>&1 || { echo "FAIL: on before power test $node"; fail=1; }
	pid=$(guard_pid || true)
	check_true "guard running before $node power" test -n "$pid"
	case "$node" in
	usb) set_online 1 0 0 ;;
	ac) set_online 0 1 0 ;;
	charger) set_online 0 0 1 ;;
	esac
	check_true "guard exits on $node online" wait_until 60 no_guard
	check "guard reverts action=2 on $node online" "2" "$(action)"
	check "guard reverts state off on $node online" "off" "$(state_file)"
	check "guard reverts power auto on $node online" "auto/auto/auto" "$(pcs)"
	check_true "guard logs safety on $node online" grep -q 'safety: external power state=1' "$DATA/log"
done
set_online 0 0 0

echo "=== toggle ==="
cli off >/dev/null 2>&1
out=$(cli toggle); rc=$?
check "toggle off->on rc" "0" "$rc"
check "toggle off->on state" "on" "$(state_file)"
check "toggle off->on action" "1" "$(action)"
out=$(cli toggle); rc=$?
check "toggle on->off rc" "0" "$rc"
check "toggle on->off state" "off" "$(state_file)"
check "toggle on->off action" "2" "$(action)"
check_true "toggle on->off stops guard" no_guard
set_online 1 0 0
out=$(cli toggle 2>&1); rc=$?
check "toggle off->on refused while online" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check "toggle refused state off" "off" "$(state_file)"
check "toggle refused action 2" "2" "$(action)"
set_online 0 0 0

echo "=== off stops guard and is idempotent ==="
cli on >/dev/null 2>&1 || { echo FAIL on before off; fail=1; }
pid=$(guard_pid || true)
check_true "guard running before off" test -n "$pid"
out=$(cli off); rc=$?
check "off rc" "0" "$rc"
check "off state" "off" "$(state_file)"
check "off action" "2" "$(action)"
check "off power auto" "auto/auto/auto" "$(pcs)"
check_true "off removes guard pid file" test ! -f "$DATA/guard.pid"
sleep 0.2
check_true "off guard process gone" sh -c "! kill -0 $pid 2>/dev/null"
out=$(cli off); rc=$?
check "off twice rc" "0" "$rc"
check "off twice state" "off" "$(state_file)"

echo "=== stale lock/pid cleanup ==="
cli off >/dev/null 2>&1
mkdir -p "$DATA/guard.lock"
printf '999999\n' > "$DATA/guard.pid"
out=$(cli on 2>&1); rc=$?
check "on cleans stale lock/pid rc" "0" "$rc"
newpid=$(guard_pid || true)
check_true "on starts fresh guard after stale cleanup" test -n "$newpid"
check "new guard pid differs from stale" "1" "$([ "$newpid" != "999999" ] && echo 1 || echo 0)"
cli off >/dev/null 2>&1
# stale pid pointing at an unrelated live process must not be signaled
sleep 5 &
sleeppid=$!
mkdir -p "$DATA/guard.lock"
printf '%s\n' "$sleeppid" > "$DATA/guard.pid"
out=$(cli on 2>&1); rc=$?
check "on ignores stale non-guard pid rc" "0" "$rc"
check_true "unrelated pid not killed" kill -0 "$sleeppid"
kill "$sleeppid" 2>/dev/null
cli off >/dev/null 2>&1

echo "=== guard start failure reverts device mode/state off ==="
BAD="$T/badmod"
mkdir -p "$BAD/bin"
cp "$MOD/bin/qin-otg-common.sh" "$MOD/bin/qin-otg-cli.sh" "$BAD/bin/"
cp "$MOD/qin_otg_trigger.ko.template" "$BAD/"
QIN_OTG_MODDIR="$BAD" QIN_OTG_DATA="$DATA" QIN_OTG_SYSFS="$SYS" \
	sh "$BAD/bin/qin-otg-cli.sh" on >/dev/null 2>&1; rc=$?
check "on fails if guard missing" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check "guard failure action reverted to 2" "2" "$(action)"
check "guard failure power auto" "auto/auto/auto" "$(pcs)"
check "guard failure state off" "off" "$(state_file)"
check_true "guard failure no guard running" no_guard

echo "=== service.sh boot forces off + tile add ==="
cli on >/dev/null 2>&1 || { echo FAIL on before boot; fail=1; }
# Simulate reboot state: stale on state, host action/power, guard still alive;
# also remove action so service must load module via insmod.
printf 'on\n' > "$DATA/state"
printf '1\n' > "$SYS/bus/usb/devices/usb1/power/control"
printf 'on\n' > "$SYS/devices/platform/mt_usb/musb-hdrc/power/control"
printf 'on\n' > "$SYS/devices/platform/mt_usb/power/control"
rm -f "$SYS/module/qin_otg_trigger/parameters/action" "$T/insmod.log" "$T/cmd.log" "$T/analyzer.log"
QIN_OTG_MODDIR="$MOD" sh "$MOD/service.sh"
check "service forces state off" "off" "$(state_file)"
check "service leaves fresh device action 0" "0" "$(action)"
check "service forces power auto" "auto/auto/auto" "$(pcs)"
check_true "service stops guard" no_guard
grep -q -- '--load' "$T/analyzer.log" || { echo FAIL service analyzer load; fail=1; }
grep -q 'qin_otg_trigger.ko.template' "$T/analyzer.log" || { echo FAIL service analyzer template; fail=1; }
grep -q '^statusbar check-support$' "$T/cmd.log" || { echo FAIL tile check-support; fail=1; }
grep -q '^statusbar add-tile org.qin.f22.otg/.OtgTileService$' "$T/cmd.log" || { echo FAIL tile add-tile; fail=1; }
grep -q 'forcing safe device mode' "$DATA/log" || { echo FAIL service log; fail=1; }

echo "=== service.sh forces action=2 when stale host state exists ==="
printf '1\n' > "$SYS/module/qin_otg_trigger/parameters/action"
printf 'Y\n' > "$SYS/module/usb20_host/parameters/vbus_on"
printf 'on\n' > "$DATA/state"
QIN_OTG_MODDIR="$MOD" sh "$MOD/service.sh"
check "service stale host forces action 2" "2" "$(action)"
check "service stale host state off" "off" "$(state_file)"
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"

echo "=== uninstall fresh device action=0/vbus=N leaves action untouched ==="
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
write_option 0 400
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
sh "$MOD/uninstall.sh"
check "uninstall fresh action=0/vbus=N does not write action=2" "0" "$(action)"
check "uninstall fresh power auto" "auto/auto/auto" "$(pcs)"
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
printf 'Y\n' > "$SYS/module/usb20_host/parameters/vbus_on"
sh "$MOD/uninstall.sh"
check "uninstall writes action=2 when action=0 but vbus=Y" "2" "$(action)"
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"

echo "=== uninstall stops guard, device mode, rmmod, remove tile, rm data ==="
mkdir -p "$DATA"
printf 'fake-patched\n' > "$DATA/qin_otg_trigger.ko"
cat > "$DATA/analysis.status" <<'EOF'
analysis: ok
analysis message: analysis complete
missing: none
vermagic: 4.14.186 SMP preempt mod_unload modversions ARMv7 p2v8
module_layout crc: 0x0d2c15cc
this_module size: 0x200
address musb_typec_host_connect: 0xc0818fdc
address musb_typec_host_disconnect: 0xc08190b0
address _set_vbus: 0xc0818de8
address typec_control: 0xc16d732c
load status: loaded
EOF
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
cli on >/dev/null 2>&1 || { echo FAIL on before uninstall; fail=1; }
pid=$(guard_pid || true)
check_true "guard running before uninstall" test -n "$pid"
rm -f "$T/rmmod.log" "$T/cmd.log"
sh "$MOD/uninstall.sh"
check "uninstall action 2" "2" "$(action)"
check "uninstall power auto" "auto/auto/auto" "$(pcs)"
check_true "uninstall data dir removed" test ! -d "$DATA"
sleep 0.2
check_true "uninstall guard process gone" sh -c "! kill -0 $pid 2>/dev/null"
grep -q '^qin_otg_trigger$' "$T/rmmod.log" || { echo FAIL uninstall rmmod; fail=1; }
grep -q '^statusbar remove-tile org.qin.f22.otg/.OtgTileService$' "$T/cmd.log" || { echo FAIL uninstall remove-tile; fail=1; }

echo "=== ko-shim backend status/analysis fields ==="
mkdir -p "$DATA"
printf 'fake-patched\n' > "$DATA/qin_otg_trigger.ko"
write_status_ok() {
	cat > "$DATA/analysis.status" <<'EOF'
analysis: ok
analysis message: analysis complete
missing: none
analyzer version: 1.0.0
analysis timestamp: 1700000000
kernel release: 4.14.186
kernel version: Linux version 4.14.186 test
image sha256: 1111111111111111111111111111111111111111111111111111111111111111
template sha256: 2222222222222222222222222222222222222222222222222222222222222222
vermagic: 4.14.186 SMP preempt mod_unload modversions ARMv7 p2v8
module_layout crc: 0x0d2c15cc
this_module size: 0x200
patched sha256: 3333333333333333333333333333333333333333333333333333333333333333
address musb_typec_host_connect: 0xc0818fdc
address musb_typec_host_disconnect: 0xc08190b0
address _set_vbus: 0xc0818de8
address typec_control: 0xc16d732c
load status: loaded
EOF
}
write_status_ok
write_option 0 400
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
set_online 0 0 0
cli status > "$T/status_ko.txt"
grep -q '^operation: ko-shim$' "$T/status_ko.txt" || { echo FAIL status operation ko-shim; fail=1; }
grep -q '^analysis: ok$' "$T/status_ko.txt" || { echo FAIL status analysis ok; fail=1; }
grep -q '^address musb_typec_host_connect: 0xc0818fdc$' "$T/status_ko.txt" || { echo FAIL status address line; fail=1; }
grep -q '^load status: loaded$' "$T/status_ko.txt" || { echo FAIL status load line; fail=1; }

echo "=== ko-shim on refused for pending/running/incomplete/failed analysis ==="
for st in pending running incomplete failed; do
	write_option 0 400
	printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
	if [ "$st" = incomplete ]; then
		printf 'analysis: %s\nanalysis message: missing pattern\nmissing: typec_control\n' "$st" > "$DATA/analysis.status"
	else
		printf 'analysis: %s\nanalysis message: %s test message\nmissing: none\n' "$st" "$st" > "$DATA/analysis.status"
	fi
	rm -f "$T/analyzer.log" "$T/insmod.log"
	cli status > "$T/status_st.txt"
	grep -q "^analysis: $st$" "$T/status_st.txt" || { echo FAIL status analysis $st; fail=1; }
	[ "$st" != incomplete ] || grep -q '^missing: typec_control$' "$T/status_st.txt" || { echo FAIL status missing incomplete; fail=1; }
	out=$(cli on 2>&1); rc=$?
	check "on refused ($st) rc" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
	check "on refused ($st) state off" "off" "$(state_file)"
	check "on refused ($st) action untouched" "0" "$(action)"
	check_true "on refused ($st) no analyzer load" test ! -f "$T/analyzer.log"
	check_true "on refused ($st) no insmod" test ! -f "$T/insmod.log"
done
write_status_ok
# ok status but patched module missing -> refuse
rm -f "$DATA/qin_otg_trigger.ko" "$T/analyzer.log"
out=$(cli on 2>&1); rc=$?
check "on refused (patched missing) rc" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check "on refused (patched missing) action untouched" "0" "$(action)"
check_true "on refused (patched missing) no analyzer load" test ! -f "$T/analyzer.log"
printf 'fake-patched\n' > "$DATA/qin_otg_trigger.ko"

echo "=== ambiguous backend fails closed ==="
# marker present but option read-only
QIN_MARKER_VALUE="7f3c9a2e-4b1d-4e6a-9c5f-2d8b6a1e0f93"
printf '%s\n' "$QIN_MARKER_VALUE" > "$T/marker"
export QIN_OTG_MARKER_FILE="$T/marker" QIN_OTG_VERSION_FILE="$T/no_version"
write_option 0 400
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
rm -f "$T/analyzer.log"
cli status > "$T/status_amb.txt"
grep -q '^operation: unknown$' "$T/status_amb.txt" || { echo FAIL status ambiguous unknown; fail=1; }
grep -q '^analysis: failed$' "$T/status_amb.txt" || { echo FAIL status ambiguous analysis failed; fail=1; }
out=$(cli on 2>&1); rc=$?
check "ambiguous (marker+ro option) on rc" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check "ambiguous (marker+ro option) option untouched" "0" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
check "ambiguous (marker+ro option) action untouched" "0" "$(action)"
check_true "ambiguous no analyzer load" test ! -f "$T/analyzer.log"
# no marker but writable option
rm -f "$T/marker"
write_option 0 644
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
cli status > "$T/status_amb2.txt"
grep -q '^operation: unknown$' "$T/status_amb2.txt" || { echo FAIL status ambiguous2 unknown; fail=1; }
out=$(cli on 2>&1); rc=$?
check "ambiguous (rw option no marker) on rc" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check "ambiguous (rw option no marker) option untouched" "0" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
check_true "ambiguous2 no analyzer load" test ! -f "$T/analyzer.log"

echo "=== direct backend (marker + writable option 0644) ==="
printf '%s\n' "$QIN_MARKER_VALUE" > "$T/marker"
write_option 0 644
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
rm -f "$T/analyzer.log" "$T/insmod.log" "$T/rmmod.log"
cli status > "$T/status_direct.txt"
grep -q '^operation: direct$' "$T/status_direct.txt" || { echo FAIL status direct operation; fail=1; }
grep -q '^kernel module: in-tree (option=0)$' "$T/status_direct.txt" || { echo FAIL status direct module; fail=1; }
grep -q '^analysis: n/a$' "$T/status_direct.txt" || { echo FAIL status direct analysis n/a; fail=1; }
grep -q '^load status: n/a (in-tree)$' "$T/status_direct.txt" || { echo FAIL status direct load; fail=1; }
# Direct on writes option=1 only; action untouched.
out=$(cli on 2>&1); rc=$?
check "direct on rc" "0" "$rc"
check "direct on option 1" "1" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
check "direct on action untouched 0" "0" "$(action)"
check "direct on state on" "on" "$(state_file)"
check "direct on power on" "on/on/on" "$(pcs)"
check_true "direct on starts guard" test -n "$(guard_pid || true)"
check_true "direct on never invokes analyzer" test ! -f "$T/analyzer.log"
check_true "direct on never insmods" test ! -f "$T/insmod.log"
cli status > "$T/status_direct_on.txt"
grep -q '^kernel module: in-tree (option=1)$' "$T/status_direct_on.txt" || { echo FAIL status direct option1; fail=1; }
# Guard device removal reverts via option=2.
mkdir -p "$SYS/bus/usb/devices/1-2"
check_true "direct guard sees device" wait_until 40 grep -q 'USB device connected' "$DATA/log"
rm -rf "$SYS/bus/usb/devices/1-2"
check_true "direct guard exits on removal" wait_until 60 no_guard
check "direct removal option 2" "2" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
check "direct removal action untouched 0" "0" "$(action)"
check "direct removal state off" "off" "$(state_file)"
check "direct removal power auto" "auto/auto/auto" "$(pcs)"
# Direct off skips redundant write when option=0/2 and vbus=N.
write_option 0 644
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
cli off >/dev/null 2>&1
check "direct off fresh option 0/vbus=N keeps option 0" "0" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
printf 'Y\n' > "$SYS/module/usb20_host/parameters/vbus_on"
cli off >/dev/null 2>&1
check "direct off writes option 2 when option=0 but vbus=Y" "2" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
# Direct on refused external power leaves option untouched.
write_option 0 644
set_online 1 0 0
out=$(cli on 2>&1); rc=$?
check "direct on refused external power rc" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check "direct on refused leaves option 0" "0" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
check "direct on refused leaves action 0" "0" "$(action)"
check "direct on refused state off" "off" "$(state_file)"
set_online 0 0 0
# Direct TOCTOU final gate.
write_option 0 644
set_online 0 0 1
( . "$MOD/bin/qin-otg-common.sh"; qin_force_host_mode ) >/dev/null 2>&1; rc=$?
check "direct force_host_mode refuses charger online" "1" "$([ "$rc" -ne 0 ] && echo 1 || echo 0)"
check "direct force_host_mode leaves option 0" "0" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
set_online 0 0 0
( . "$MOD/bin/qin-otg-common.sh"; qin_force_host_mode ) >/dev/null 2>&1; rc=$?
check "direct force_host_mode allows all-zero power" "0" "$rc"
check "direct force_host_mode writes option 1" "1" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
cli off >/dev/null 2>&1
# Direct toggle.
out=$(cli toggle); rc=$?
check "direct toggle off->on rc" "0" "$rc"
check "direct toggle off->on option 1" "1" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
out=$(cli toggle); rc=$?
check "direct toggle on->off rc" "0" "$rc"
check "direct toggle on->off option 2" "2" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
check "direct toggle action untouched 0" "0" "$(action)"
# Direct service boot forces device mode without analyzer.
printf '1\n' > "$SYS/module/usb20_host/parameters/option"
chmod 644 "$SYS/module/usb20_host/parameters/option"
printf 'Y\n' > "$SYS/module/usb20_host/parameters/vbus_on"
printf 'on\n' > "$DATA/state"
rm -f "$T/analyzer.log"
QIN_OTG_MODDIR="$MOD" sh "$MOD/service.sh"
check "direct service stale host option 2" "2" "$(tr -d '\r\n' < "$SYS/module/usb20_host/parameters/option")"
check "direct service state off" "off" "$(state_file)"
check_true "direct service does not invoke analyzer" test ! -f "$T/analyzer.log"
printf 'N\n' > "$SYS/module/usb20_host/parameters/vbus_on"
# Restore stock-like ko-shim fixture for any future checks.
rm -f "$T/marker"
write_option 0 400
printf '0\n' > "$SYS/module/qin_otg_trigger/parameters/action"

if [ "$fail" -eq 0 ]; then
	echo "ALL TESTS PASSED"
else
	echo "SOME TESTS FAILED"
fi
exit "$fail"
