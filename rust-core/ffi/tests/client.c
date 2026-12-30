#include "goydpi.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

int main(void) {
    const uint8_t profile[] = "version=1\nport=0\nplan=direct";
    const uint8_t command[] = "--filter-tcp=~1-65535 --lua-desync=multisplit:pos=1";
    uint8_t json[512] = {0};
    size_t n = goydpi_v1_preview_coverage(command, sizeof command - 1, NULL, 0);
    assert(n > 0 && n < sizeof json);
    assert(goydpi_v1_preview_coverage(command, sizeof command - 1, json, n) == n);
    assert(strstr((const char *)json, "\"status\":\"empty\"") != NULL);
    assert(goydpi_abi_version() == 1);
    assert(goydpi_v1_version() != NULL);
    const char *report = goydpi_v1_capabilities();
    assert(report && strstr(report, "\"schema\":1"));
    assert(goydpi_v1_validate_profile(profile, sizeof profile - 1) == GOYDPI_OK);
    assert(goydpi_v1_validate_profile(NULL, 0) == GOYDPI_NULL);
    assert(goydpi_v1_start(profile, sizeof profile - 1) == GOYDPI_OK);
    assert(goydpi_v1_status() == GOYDPI_RUNNING);
    assert(goydpi_v1_port() != 0);
    goydpi_event_v1 event;
    assert(sizeof event == 24);
    assert(goydpi_v1_poll_event(NULL) == GOYDPI_NULL);
    assert(goydpi_v1_poll_event(&event) == GOYDPI_OK);
    assert(event.kind == GOYDPI_EVENT_STARTED && event.sequence == 1);
    assert(goydpi_v1_poll_event(&event) == GOYDPI_EMPTY);
    assert(event.sequence == 1);
    assert(goydpi_v1_reload(profile, sizeof profile - 1) == GOYDPI_OK);
    assert(goydpi_v1_poll_event(&event) == GOYDPI_OK);
    assert(event.kind == GOYDPI_EVENT_RELOADED && event.sequence == 2);
    goydpi_stats_v1 stats;
    assert(sizeof stats == 7 * sizeof(uint64_t));
    assert(goydpi_v1_stats(&stats) == GOYDPI_OK);
    assert(stats.active == 0 && stats.tcp_up == 0);
    assert(goydpi_v1_stop() == GOYDPI_OK);
    assert(goydpi_v1_status() == GOYDPI_STOPPED);
    puts("PASS: C header and dynamic linking");
    return 0;
}
