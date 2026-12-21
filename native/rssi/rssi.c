/*
 * numen-rssi: the signal the head unit's Wi-Fi access point last heard from each phone, for walk-away lock.
 *   numen-rssi <mac> [<mac> ...]  ->  one "<mac> <dBm>" line per phone the access point has a signal for
 * bcmdhd's WLC_GET_RSSI ioctl with the station's address (what Broadcom's `wl rssi <mac>` asks; the unit's wl prints
 * nothing, and nl80211 GET_STATION on this driver carries no signal in AP mode). Read-only. Built static for ARMv7
 * (native/rssi/build.sh); the TLS alignment and -fno-emulated-tls are what KitKat's static Bionic start-up demands.
 */
#include <linux/sockios.h>
#include <net/if.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

#define WLC_GET_RSSI 127

__thread char tls_pad __attribute__((aligned(32), used));

typedef struct {
    unsigned cmd;
    void *buf;
    unsigned len;
    unsigned char set;
    unsigned used;
    unsigned needed;
} wl_ioctl_t;

typedef struct {
    int val;
    unsigned char ea[6];
} scb_val_t;

int main(int argc, char **argv) {
    tls_pad = 0;
    int s = socket(AF_INET, SOCK_DGRAM, 0);
    if (s < 0) return 1;
    for (int i = 1; i < argc; i++) {
        unsigned v[6];
        scb_val_t sv;
        memset(&sv, 0, sizeof sv);
        if (sscanf(argv[i], "%x:%x:%x:%x:%x:%x", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5]) != 6) continue;
        for (int k = 0; k < 6; k++) sv.ea[k] = (unsigned char)v[k];
        wl_ioctl_t io = {WLC_GET_RSSI, &sv, sizeof sv, 0, 0, 0};
        struct ifreq ifr;
        memset(&ifr, 0, sizeof ifr);
        strncpy(ifr.ifr_name, "wlan0", IFNAMSIZ - 1);
        ifr.ifr_data = (void *)&io;
        if (ioctl(s, SIOCDEVPRIVATE, &ifr) == 0 && sv.val < 0 && sv.val > -127) printf("%s %d\n", argv[i], sv.val);
    }
    close(s);
    return 0;
}
