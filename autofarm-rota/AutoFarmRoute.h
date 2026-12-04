#pragma once

#include <stdint.h>

#if defined(_WIN32) && defined(AUTOFARM_BUILD_DLL)
#define AUTOFARM_API __declspec(dllexport)
#elif defined(_WIN32)
#define AUTOFARM_API __declspec(dllimport)
#else
#define AUTOFARM_API
#endif

#ifdef __cplusplus
extern "C" {
#endif

typedef struct AutoFarmRoute AutoFarmRoute;

typedef enum AutoFarmRouteStatus {
    AUTOFARM_OFF,
    AUTOFARM_WALKING,
    AUTOFARM_FARMING,
    AUTOFARM_INVALID_INI,
    AUTOFARM_ACTION_FAILED
} AutoFarmRouteStatus;

/* Call on the game thread. Callbacks return nonzero on success and must
   not call back into the route. The context must outlive the route. */
typedef struct AutoFarmGame {
    void *context;
    int (*move)(void *, int32_t, int32_t, int32_t);
    int (*stop_move)(void *);
    int (*set_farm)(void *, int enabled);
} AutoFarmGame;

AUTOFARM_API AutoFarmRoute *AutoFarmCreate(AutoFarmGame game);
AUTOFARM_API void AutoFarmDestroy(AutoFarmRoute *route);
AUTOFARM_API AutoFarmRouteStatus AutoFarmEnable(AutoFarmRoute *route, const char *ini_path);
AUTOFARM_API AutoFarmRouteStatus AutoFarmDisable(AutoFarmRoute *route);
/* Feed current character coordinates only while the character is in game. */
AUTOFARM_API AutoFarmRouteStatus AutoFarmUpdate(AutoFarmRoute *route,
                                              int32_t x, int32_t y, int32_t z);

#ifdef __cplusplus
}
#endif
