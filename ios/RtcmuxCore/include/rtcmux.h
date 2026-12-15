#ifndef RTCMUX_H
#define RTCMUX_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct RtcmuxStats {
    int32_t state;
    int32_t up_legs;
    int32_t total_legs;
    uint16_t bound_port;
    double min_rtt_ms;
    uint64_t rx_bytes;
    uint64_t tx_bytes;
    int64_t started_at_ms;
} RtcmuxStats;

int32_t rtcmux_validate_link(
    const char *link_cstr,
    char *label_buf,
    size_t label_cap,
    char *summary_buf,
    size_t summary_cap
);

int32_t rtcmux_start(
    const char *link_cstr,
    const char *bind_cstr,
    uint16_t port,
    uint32_t lanes,
    uint8_t allow_quic,
    uint8_t allow_ipv6
);

void rtcmux_stop(void);
void rtcmux_get_stats(RtcmuxStats *out);
size_t rtcmux_poll_logs(char *out_buf, size_t cap);
void rtcmux_clear_logs(void);
size_t rtcmux_last_error(char *out_buf, size_t cap);
void rtcmux_set_outbound_interface(const char *ifname_cstr, uint32_t ifindex);

#ifdef __cplusplus
}
#endif

#endif
