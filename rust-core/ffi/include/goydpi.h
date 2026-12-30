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
    GOYDPI_IO = 9, GOYDPI_NOT_STARTED = 10, GOYDPI_EMPTY = 11,
    GOYDPI_BUSY = 12, GOYDPI_RESTART_REQUIRED = 13, GOYDPI_INVALID_SITES = 14, GOYDPI_INTERNAL = 255
};
uint32_t GOYDPI_CALL goydpi_abi_version(void);
/* Borrowed UTF-8 strings until library unload. Never free. NULL on failure. */
const char *GOYDPI_CALL goydpi_v1_version(void);
const char *GOYDPI_CALL goydpi_v1_capabilities(void);
/* Readable, immutable UTF-8 bytes for this call only. Exclude trailing NUL. */
int32_t GOYDPI_CALL goydpi_v1_validate_profile(const uint8_t *data, size_t len);
int32_t GOYDPI_CALL goydpi_v1_start(const uint8_t *data, size_t len);
/* Full profile for future sessions. Port zero retains the current listener. */
int32_t GOYDPI_CALL goydpi_v1_reload(const uint8_t *data, size_t len);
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
enum {
    GOYDPI_EVENT_STARTED = 1, GOYDPI_EVENT_ADMITTED = 2,
    GOYDPI_EVENT_CLOSED = 3, GOYDPI_EVENT_LIMIT = 4,
    GOYDPI_EVENT_HANDSHAKE_REJECTED = 5, GOYDPI_EVENT_CONNECT_FAILED = 6,
    GOYDPI_EVENT_SESSION_ERROR = 7, GOYDPI_EVENT_SERVER_ERROR = 8,
    GOYDPI_EVENT_RELOADED = 9
};
enum {
    GOYDPI_SESSION_INVALID = 1, GOYDPI_SESSION_TIMEOUT = 2,
    GOYDPI_SESSION_EOF = 3, GOYDPI_SESSION_OTHER = 4
};
typedef struct {
    uint64_t sequence, session_id;
    uint32_t kind, code;
} goydpi_event_v1;
/* Removes one event. Output unchanged unless GOYDPI_OK. */
int32_t GOYDPI_CALL goydpi_v1_poll_event(goydpi_event_v1 *out);
/* UTF-8 lines: name SPACE https://host/path. No trailing NUL. Max 16384 bytes. */
/* get returns required bytes (0 on error). NULL or short buffer: no write. */
size_t GOYDPI_CALL goydpi_v1_check_sites_get(uint8_t *out, size_t capacity);
int32_t GOYDPI_CALL goydpi_v1_check_sites_set(const uint8_t *data, size_t len);
int32_t GOYDPI_CALL goydpi_v1_check_sites_reset(void);
/* One UTF-8 command, max 16384 bytes. Returns JSON byte count without NUL,
   0 on error. NULL or short out: no write. Buffers must not overlap. */
size_t GOYDPI_CALL goydpi_v1_preview_coverage(const uint8_t *data, size_t len, uint8_t *out, size_t capacity);
#ifdef __cplusplus
}
#endif
#endif
