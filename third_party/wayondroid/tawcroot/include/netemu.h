/* `--fake-net`: an emulated loopback + eth0 for init sessions (netemu.c). */
#pragma once
#include <ucontext.h>
#include "dispatch.h"

/* The fake eth0, wlan0, and radio0 indices; lo is 1. */
#define TAWCROOT_NETEMU_ETH_INDEX 2
#define TAWCROOT_NETEMU_WLAN_INDEX 3
#define TAWCROOT_NETEMU_RADIO_INDEX 4

/* Shared Wi-Fi state file (<store>/vos-wifi.dat) updated by host HwBridge. */
#define NE_WIFI_MAGIC 0x4e425746u
#define NE_WIFI_MAX_APS 16
#define NE_WIFI_FLAG_CONNECTED 0x1u
#define NE_WIFI_FLAG_SECURED   0x2u

struct ne_wifi_ap {
	uint8_t  bssid[6];
	uint8_t  ssid_len;
	uint8_t  flags;
	uint32_t freq_mhz;
	int32_t  rssi_dbm;
	uint8_t  ssid[32];
};

struct ne_wifi_file {
	uint32_t magic;
	uint16_t mode;      /* 0 = off, 1 = host_mirror, 2 = simulated */
	uint16_t connected; /* 0 or 1 */
	uint32_t ap_count;  /* 0..NE_WIFI_MAX_APS */
	uint32_t seq;
	struct ne_wifi_ap aps[NE_WIFI_MAX_APS];
};

/* After --init: reset the link table, populate the fake /sys/class/net
 * and /proc/sys/net and bind them, and stack the traps netemu needs. */
long tawcroot_netemu_setup(void);

/* socket(AF_NETLINK, *, NETLINK_ROUTE) in a fake-net session: a stub
 * fd. TAWC_ENOSYS for every other socket. */
long tawcroot_netemu_socket(long domain, long type, long proto);

/* bind/connect/sendto/sendmsg/recvfrom/recvmsg/read/write/getsockname/
 * getpeername/getsockopt on a netlink stub (and bind to the fake
 * address), else TAWC_ENOSYS. */
long tawcroot_netemu_call(const tawcroot_syscall_args *a, ucontext_t *uc);

/* SIOC* interface ioctls, else TAWC_ENOSYS. */
long tawcroot_netemu_ioctl(int fd, unsigned cmd, long arg);

/* Lazy handlers (trapped from setup on). */
long tawcroot_netemu_setsockopt(const tawcroot_syscall_args *a, ucontext_t *uc);
long tawcroot_netemu_read(const tawcroot_syscall_args *a, ucontext_t *uc);
long tawcroot_netemu_writev(const tawcroot_syscall_args *a, ucontext_t *uc);
