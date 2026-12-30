#ifndef GOYDPI_H
#define GOYDPI_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
#ifdef _WIN32
#define GOYDPI_CALL __cdecl
#else
#define GOYDPI_CALL
#endif
enum {
    GOYDPI_OK = 0, GOYDPI_NULL = 1, GOYDPI_TOO_LARGE = 2,
    GOYDPI_UTF8 = 3, GOYDPI_INVALID_PROFILE = 4,
    GOYDPI_UNSUPPORTED_PLATFORM = 5, GOYDPI_ALREADY_STARTED = 6,
    GOYDPI_PORT_BUSY = 7, GOYDPI_UNSUPPORTED_PLAN = 8,
    GOYDPI_IO = 9, GOYDPI_NOT_STARTED = 10, GOYDPI_INTERNAL = 255
};
uint32_t GOYDPI_CALL goydpi_abi_version(void);
/* Borrowed UTF-8 strings until library unload. Never free. NULL on failure. */
const char *GOYDPI_CALL goydpi_v1_version(void);
const char *GOYDPI_CALL goydpi_v1_capabilities(void);
/* Readable, immutable UTF-8 bytes for this call only. Exclude trailing NUL. */
int32_t GOYDPI_CALL goydpi_v1_validate_profile(const uint8_t *data, size_t len);
int32_t GOYDPI_CALL goydpi_v1_start(const uint8_t *data, size_t len);
/* Blocking, idempotent. Required before unloading the library. */
int32_t GOYDPI_CALL goydpi_v1_stop(void);
enum { GOYDPI_STOPPED = 0, GOYDPI_RUNNING = 1, GOYDPI_FAILED = 2 };
/* Returns a state, or 255 on internal error. */
int32_t GOYDPI_CALL goydpi_v1_status(void);
/* Host byte order. Zero when unavailable. */
uint16_t GOYDPI_CALL goydpi_v1_port(void);
typedef struct {
    uint64_t admitted, active, rejected_limit;
    uint64_t tcp_up, tcp_down, udp_up, udp_down;
} goydpi_stats_v1;
/* Caller owns out. Unchanged on error. */
int32_t GOYDPI_CALL goydpi_v1_stats(goydpi_stats_v1 *out);
#ifdef __cplusplus
}
#endif
#endif
