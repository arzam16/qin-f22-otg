// SPDX-License-Identifier: GPL-2.0
/*
 * qin_otg_trigger - tiny out-of-tree trigger for Qin F22 (k39tv1_bsp, MT6739WA)
 * USB OTG host mode.
 *
 * The stock usb20_host driver exposes its "option" module parameter read-only
 * (0400) and Linux 4.14 drops the sysfs store callback for read-only params,
 * so root cannot write it.  This module provides a writable "action"
 * parameter (0644) that calls the in-tree MTK USB20 host helpers directly.
 *
 * TEMPLATE BUILD: this source ships with distinct placeholder addresses,
 * a placeholder module_layout CRC and a zeroed vermagic slot.  It is NOT
 * loadable as-is.  The device-side analyzer derives the running kernel's
 * addresses, patches a copy with exact addresses/vermagic/CRC and validates
 * ELF structure before loading.  The module deliberately imports no kernel
 * symbols (other than the loader's module_layout CRC).
 *
 * Note: this kernel builds usb20_host without CONFIG_USB_C_SWITCH, so
 * typec_control defaults to 0 and musb_is_host() ignores typec_req_host
 * (using the unwired IDDIG path instead).  Action 1/2 therefore set the
 * global typec_control=1 first so host_work() follows typec_req_host, and
 * also avoids host_work() calling enable_irq(0) on the unbound iddig IRQ.
 *
 * action values:
 *   1  -> typec_control=1; musb_typec_host_connect(0)     (host mode, VBUS on)
 *   2  -> typec_control=1; musb_typec_host_disconnect(0)  (device mode, VBUS off)
 *   10 -> _set_vbus(NULL, 1)             (primary charger OTG boost on)
 *   11 -> _set_vbus(NULL, 0)             (primary charger OTG boost off)
 */

#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/init.h>
#include <linux/moduleparam.h>
#include <linux/errno.h>

/* Distinct unpatched-template sentinels; analyzer requires each to occur
 * exactly once in .data and replaces it with the analyzed kernel address. */
#define QIN_ADDR_MUSB_TYPEC_HOST_CONNECT    0xdead0001UL
#define QIN_ADDR_MUSB_TYPEC_HOST_DISCONNECT 0xdead0002UL
#define QIN_ADDR__SET_VBUS                  0xdead0003UL
/* Global int typec_control in drivers/misc/mediatek/usb20/mt6739/usb20_host.c
 * (located from the kernel Image via the inlined musb_is_host() select). */
#define QIN_ADDR_TYPEC_CONTROL              0xdead0004UL

typedef void (*qin_host_connect_fn_t)(int delay);
typedef void (*qin_set_vbus_fn_t)(void *chg, int on);

/* Volatile holders keep the exact 32-bit addresses as literals in .data and
 * stop the compiler from synthesizing them from a shared base constant. */
static volatile unsigned long qin_addr_host_connect =
	QIN_ADDR_MUSB_TYPEC_HOST_CONNECT;
static volatile unsigned long qin_addr_host_disconnect =
	QIN_ADDR_MUSB_TYPEC_HOST_DISCONNECT;
static volatile unsigned long qin_addr_set_vbus =
	QIN_ADDR__SET_VBUS;
static volatile unsigned long qin_addr_typec_control =
	QIN_ADDR_TYPEC_CONTROL;

static inline void qin_set_typec_control(int on)
{
	*(volatile int *)qin_addr_typec_control = on;
}

static int qin_last_action;

static int qin_action_set(const char *val, const struct kernel_param *kp)
{
	unsigned int v = 0;
	int i = 0;
	int seen = 0;

	(void)kp;
	if (!val)
		return -EINVAL;

	while (val[i] == ' ' || val[i] == '\t')
		i++;
	if (!val[i])
		return -EINVAL;

	while (val[i] >= '0' && val[i] <= '9') {
		seen = 1;
		if (v > 100000)
			return -ERANGE;
		v = v * 10 + (unsigned int)(val[i] - '0');
		i++;
	}
	if (!seen)
		return -EINVAL;
	while (val[i] == ' ' || val[i] == '\t' ||
	       val[i] == '\n' || val[i] == '\r')
		i++;
	if (val[i] != '\0')
		return -EINVAL;

	switch (v) {
	case 1:
		qin_set_typec_control(1);
		((qin_host_connect_fn_t)qin_addr_host_connect)(0);
		break;
	case 2:
		qin_set_typec_control(1);
		((qin_host_connect_fn_t)qin_addr_host_disconnect)(0);
		break;
	case 10:
		((qin_set_vbus_fn_t)qin_addr_set_vbus)(0, 1);
		break;
	case 11:
		((qin_set_vbus_fn_t)qin_addr_set_vbus)(0, 0);
		break;
	default:
		return -EINVAL;
	}

	qin_last_action = (int)v;
	return 0;
}

static int qin_put_ascii(char *buffer, const char *s, int len)
{
	int i;

	for (i = 0; i < len; i++)
		buffer[i] = s[i];
	return len;
}

static int qin_action_get(char *buffer, const struct kernel_param *kp)
{
	(void)kp;
	switch (qin_last_action) {
	case 1:
		return qin_put_ascii(buffer, "1\n", 2);
	case 2:
		return qin_put_ascii(buffer, "2\n", 2);
	case 10:
		return qin_put_ascii(buffer, "10\n", 3);
	case 11:
		return qin_put_ascii(buffer, "11\n", 3);
	default:
		return qin_put_ascii(buffer, "0\n", 2);
	}
}

static int __init qin_otg_trigger_init(void)
{
	qin_last_action = 0;
	return 0;
}

static void __exit qin_otg_trigger_exit(void)
{
}

module_param_call(action, qin_action_set, qin_action_get, NULL, 0644);
MODULE_PARM_DESC(action, "1=host connect, 2=host disconnect, 10=vbus on, 11=vbus off");

module_init(qin_otg_trigger_init);
module_exit(qin_otg_trigger_exit);

MODULE_LICENSE("GPL");
MODULE_AUTHOR("Qin F22 OTG project");
MODULE_DESCRIPTION("Trigger MT6739 USB20 OTG host mode via writable module param");
