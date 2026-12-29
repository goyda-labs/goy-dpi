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
    GOYDPI_UNSUPPORTED_PLATFORM = 5, GOYDPI_INTERNAL = 255
};
uint32_t GOYDPI_CALL goydpi_abi_version(void);
/* Borrowed UTF-8 strings until library unload. Never free. NULL on failure. */
const char *GOYDPI_CALL goydpi_v1_version(void);
const char *GOYDPI_CALL goydpi_v1_capabilities(void);
/* Readable, immutable UTF-8 bytes for this call only. Exclude trailing NUL. */
int32_t GOYDPI_CALL goydpi_v1_validate_profile(const uint8_t *data, size_t len);
#ifdef __cplusplus
}
#endif
#endif
